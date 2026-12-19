// Park 服务（移动端载荷专用）
//
// TV / iOS 的 nodejs-mobile 一进程只能 node_start 一次（见 iOS NodeBridge 注释），
// 所以 Park 引擎不能"另起一个进程"，而是由宿主 wrapper 在同一个 node 进程里
// require 本文件 —— 与弹幕服务并存，各监听各的端口。
//
// 与 PC 的 server/drpy/server.js 的差别：这里**只有** Park 引擎 + 直播 m3u，
// 没有 drpy worker（移动端的 .js 源走 QuickJS / drpy 主服务，不经这里）。
//
// 源脚本：PARKRT_SOURCES 指向 appData/park-sources（导入源包时由 Java 下载），
// 不依赖远程拉取（nodejs-mobile 的 process.execPath 不可执行，execFileSync 会失败；
// sync-fetch 兜底已支持，但本地优先）。

const http = require('http')
const parkEngine = require('./park-engine')
const hgxEngine = require('./hgx-engine')
const hppEngine = require('./hpp-engine')
const catEngine = require('./cat-engine')

const PORT = Number(process.env.PARK_PORT || 19332)
const BIND = process.env.PARK_BIND || '127.0.0.1'
const REQ_TIMEOUT_MS = Number(process.env.PARKRT_TIMEOUT_MS || 15000)

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj)
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Access-Control-Allow-Origin': '*',
  })
  res.end(body)
}

function withTimeout(promise, ms, label) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(label + ' 超时 ' + ms + 'ms')), ms)
    promise.then(
      (v) => { clearTimeout(timer); resolve(v) },
      (e) => { clearTimeout(timer); reject(e) }
    )
  })
}

function decodeHeader(req, name) {
  const v = req.headers[name] || ''
  try { return v ? decodeURIComponent(v) : '' } catch (_) { return v }
}

function catProxy(req, res, url) {
  const target = url.searchParams.get('url') || ''
  let u
  try { u = new URL(target) } catch (_) {
    return sendJson(res, 400, { code: -1, msg: 'bad cat proxy url' })
  }
  if (u.protocol !== 'http:' || !/^(127\.0\.0\.1|localhost)$/i.test(u.hostname)
      || !u.pathname.startsWith('/spider/') || !catEngine.hasPort(u.port)) {
    return sendJson(res, 403, { code: -1, msg: 'cat proxy target not allowed' })
  }
  catEngine.touchPort(u.port)
  const headers = {}
  for (const k of ['range', 'if-range', 'accept', 'user-agent']) {
    if (req.headers[k]) headers[k] = req.headers[k]
  }
  const upstream = http.request({
    host: '127.0.0.1',
    port: Number(u.port),
    path: u.pathname + u.search,
    method: req.method,
    headers,
  }, (r) => {
    const h = {}
    for (const k of ['content-type', 'content-length', 'content-range', 'accept-ranges', 'last-modified', 'etag', 'cache-control']) {
      if (r.headers[k]) h[k] = r.headers[k]
    }
    res.writeHead(r.statusCode || 502, h)
    if (req.method === 'HEAD') { r.resume(); return res.end() }
    r.pipe(res)
  })
  upstream.on('error', (e) => {
    if (!res.headersSent) return sendJson(res, 502, { code: -1, msg: 'cat proxy: ' + String((e && e.message) || e) })
    try { res.destroy() } catch (_) { /* ignore */ }
  })
  req.on('aborted', () => { try { upstream.destroy() } catch (_) { /* ignore */ } })
  upstream.end()
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1')

  if (req.method === 'GET' && (url.pathname === '/health' || url.pathname === '/')) {
    return sendJson(res, 200, { ok: true, service: 'meow-park', version: '0.1.0' })
  }

  // 直播 m3u（与 drpy 的 /live.m3u 同语义，供移动端直连或经宿主代理）
  if (req.method === 'GET' && url.pathname === '/live.m3u') {
    try {
      const body = await parkEngine.liveM3u()
      res.writeHead(200, {
        'Content-Type': 'audio/x-mpegurl; charset=utf-8',
        'Content-Length': Buffer.byteLength(body),
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'no-cache',
      })
      return res.end(body)
    } catch (e) {
      return sendJson(res, 200, { code: -1, msg: 'live m3u: ' + e.message })
    }
  }

  // 猫源导入（移动端 fallback：宿主默认走 19342 的 drpy，没起来时才会落到这里）
  if (url.pathname === '/cat/import') {
    if (req.method !== 'POST') return sendJson(res, 405, { code: -1, msg: 'use POST /cat/import' })
    let raw = ''
    for await (const chunk of req) raw += chunk
    let inObj = {}
    try { inObj = raw && raw.trim() ? JSON.parse(raw) : {} } catch (_) {
      return sendJson(res, 200, { ok: false, error: 'bad json body' })
    }
    const targetUrl = String(inObj.url || '').trim()
    if (!targetUrl) return sendJson(res, 200, { ok: false, error: 'missing url' })
    try {
      return sendJson(res, 200, await catEngine.importSource(targetUrl))
    } catch (e) {
      return sendJson(res, 200, { ok: false, error: String((e && e.message) || e) })
    }
  }

  if ((req.method === 'GET' || req.method === 'HEAD') && url.pathname === '/cat/proxy') {
    return catProxy(req, res, url)
  }

  if (req.method !== 'POST') return sendJson(res, 405, { code: -1, msg: 'method not allowed' })

  const parts = url.pathname.split('/').filter(Boolean).map(decodeURIComponent)
  if (parts.length !== 2) return sendJson(res, 404, { code: -1, msg: 'use POST /{site}/{action}' })
  const [site, action] = parts
  const api = decodeURIComponent(req.headers['x-drpy-api'] || '')
  const ext = decodeHeader(req, 'x-drpy-ext')
  /*
   * 同一个端口服务三个引擎：
   *   park:<key>  → Park 源脚本（park-sources/<key>.js）
   *   hgx:<id>    → HGhubX v1 源包（hgx-sources/<id>.json）
   *   hpp:<id>    → HPP 插件（hpp-sources/<id>.js，单文件 ES 模块）
   * 都由本进程承载，TV/iOS 的网关把 parkRuntimeAddr / hgxRuntimeAddr
   * 都写到这个端口（见 GatewayServer.ensureParkRuntime）。
   */
  const isHgx = api.startsWith('hgx:')
  const isHpp = api.startsWith('hpp:')
  const isCat = api.startsWith('cat:')
  const key = api.startsWith('park:') ? api.slice(5)
    : (isHgx ? api.slice(4) : (isHpp ? api.slice(4) : (isCat ? api.slice(4) : site)))

  let raw = ''
  for await (const chunk of req) raw += chunk
  let body = {}
  try {
    body = raw ? JSON.parse(raw) : {}
  } catch (_) {
    return sendJson(res, 200, { code: -1, msg: 'body 不是 JSON' })
  }

  try {
    if (isCat) {
      const out = await catEngine.handle(key, ext, action, body)
      if (typeof out === 'string') {
        res.writeHead(200, {
          'Content-Type': 'application/json; charset=utf-8',
          'Content-Length': Buffer.byteLength(out || ''),
          'Access-Control-Allow-Origin': '*',
        })
        return res.end(out || '')
      }
      return sendJson(res, 200, out)
    }
    if (isHgx) {
      // 引擎内部有 7s 动作超时（见 hgx-engine），这里不再包一层，避免双重超时文案
      const out = hgxEngine.handle(key, action, body)
      return sendJson(res, 200, out)
    }
    if (isHpp) {
      // HPP 引擎自己限时（hpp-engine 的 ACTION_TIMEOUT_MS），错误自己抛可读文案
      const out = await hppEngine.handle(key, action, body)
      return sendJson(res, 200, out)
    }
    const out = await withTimeout(parkEngine.handle(key, action, body), REQ_TIMEOUT_MS, action)
    return sendJson(res, 200, out)
  } catch (e) {
    return sendJson(res, 200, { code: -1, msg: (e && e.message) || String(e) })
  }
})

server.listen(PORT, BIND, () => {
  console.log('[park] listening on ' + BIND + ':' + PORT)
})
