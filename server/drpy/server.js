/**
 * drpy 运行时的 HTTP 外壳。
 *
 * 契约与我们的后端同形：`POST /{site}/{action}`，body 就是前端原本发给
 * `/api/{site}/{action}` 的那份 JSON。后端用 `X-DRPY-Api` / `X-DRPY-Ext`
 * 两个头告诉我们要加载哪个脚本、用什么 ext。
 *
 * 为什么不在这个进程里做"站点表"：站点表在后端（config.sites.json），
 * 两边各存一份必然漂移。运行时只是"执行器"，配置只有一份。
 */
'use strict'

const http = require('http')
const fs = require('fs')
const os = require('os')
const path = require('path')
const { Worker } = require('worker_threads')

const PORT = Number(process.env.DRPY_PORT || 9330)
const STARTED_AT = Date.now()

/**
 * worker 池大小：按 CPU 核数自适应，默认 `min(24, max(4, 核数 × 2))`。
 *
 * 每个 worker 是独立 JS 线程，且各自把 host（cheerio/sync-fetch/crypto-js）
 * 加载进内存 —— 实测每个约占 40–80MB。原来写死 24（预建 12），在 4 核 3.9GB
 * 的 ARM NAS 上直接把可用内存吃到接近 0，任务在 GC/换页里全部超时：
 * 实测 OECT 1.2.26 一轮搜索 js 源 0 成功、28 次 timedOut，后端探活也因
 * 800ms 超时判"运行时不可用"→ 整批脚本源被跳过。
 *
 * 现在 4 核 → 池 4（预建 2，约 150-200MB），16 核 PC 是 16。实测 OECT 上
 * 池 8 仍然并发超时（4 核被 Java+3 个 node 分掉，可用内存只剩几百 MB）。
 * 需要更大/更小时用 DRPY_POOL 覆盖。
 */
const CPU = (os.cpus() || []).length || 4
const POOL_SIZE = Number(process.env.DRPY_POOL || Math.max(2, Math.min(24, CPU)))
/**
 * 单请求硬超时。
 *
 * ★ 超时后必须**终止 worker 并重建**，不能只回个错误就算了：
 * workload 是同步阻塞的，`terminate()` 是唯一能真正打断它的手段
 * （和在 Java 侧对 sync-fetch 的结论一致 —— 见 docs/28 §10.6）。
 *
 * ★ 必须**短于后端的单源超时**（后端 SCRIPT_RUNTIME_TIMEOUT_MS = 8s）。
 * 踩过（2026-10-30 OECT 实测）：原来这里 12 秒 > 后端 8 秒，于是后端先放弃、
 * 返回空串并记一次超时，而 worker 还在跑到 12 秒 —— 每次都白等 4 秒。
 * 症状是 `slow drpy_js_*` 全是整齐的 8000ms（后端超时的值），
 * 看起来像"drpy 没响应"，实际是两边超时没对齐。
 *
 * 6 秒 = 给后端 8 秒留 2 秒余量：drpy 先返回
 * `{"code":-1,"msg":"drpy task timeout"}`，后端拿到明确答复
 * （而不是干等满 8 秒），worker 也立刻被回收重建。
 */
const TASK_TIMEOUT_MS = Number(process.env.DRPY_TASK_TIMEOUT || 6_000)

/** 空闲 worker 列表。 */
const idle = []
/** 所有在跑的 worker（含 idle），用于健康统计与关闭。 */
const all = new Set()
/** 请求排队数，超过上限直接 503 —— 让后端快速失败而不是干等。 */
const MAX_QUEUE = Number(process.env.DRPY_MAX_QUEUE || 200)
let waiting = 0
const queue = []
/** 累计统计，给 /health 看。 */
const stat = { served: 0, failed: 0, timedOut: 0, restarted: 0 }

function spawnWorker() {
  const w = new Worker(path.join(__dirname, 'worker.js'))
  w._busy = false
  w._current = null
  w.on('error', (e) => {
    console.error('[drpy] worker error:', e && e.message)
    retire(w)
  })
  w.on('exit', () => {
    const wasKnown = all.delete(w)
    const i = idle.indexOf(w)
    if (i >= 0) idle.splice(i, 1)
    /*
     * worker 自己退出（脚本调 process.exit、OOM 被杀等）时也要补位。
     *
     * `retire()` 里已经补过位的不要再补，否则池子会无限膨胀 ——
     * 用 wasKnown 区分：retire 会先 all.delete，所以走到这里时
     * wasKnown 为 false 就说明是 retire 发起的。
     *
     * 补位同样要**先喂排队者**（理由见 retire 的注释）。
     */
    if (wasKnown && all.size < POOL_SIZE) {
      const nw = spawnWorker()
      if (queue.length) {
        const next = queue.shift()
        waiting--
        next.resolve(nw)
      } else {
        idle.push(nw)
      }
    }
  })
  all.add(w)
  return w
}

/** 丢弃一个（可能已卡死的）worker：terminate 是唯一能打断同步阻塞的手段。 */
function retire(w) {
  all.delete(w)
  const i = idle.indexOf(w)
  if (i >= 0) idle.splice(i, 1)
  const cur = w._current
  w._current = null
  w._busy = false
  try {
    w.terminate()
  } catch (e) {
    /* 已经死了就算了 */
  }
  if (cur) {
    stat.timedOut++
    clearTimeout(cur.timer)
    cur.resolve(`{"code":-1,"msg":"drpy task timeout (worker killed)"}`)
  }
  /*
   * ★ 补位时**必须先喂排队者**，不能直接塞回 idle。
   *
   * 踩过（2026-10-30 OECT 实测）：原来只做 `idle.push(spawnWorker())`，
   * 于是排队者永远拿不到 worker（它们只在 release 里被唤醒，而 retire
   * 走不到 release），新补的 worker 静静躺在 idle 里。
   * 症状是 `/health` 的 `queued` 只增不减 —— 实测静置时
   * `busy=0` 但 `queued=44` 一直不消失，且后续搜索越来越慢。
   */
  if (all.size < POOL_SIZE) {
    const nw = spawnWorker()
    if (queue.length) {
      const next = queue.shift()
      waiting--
      next.resolve(nw)
    } else {
      idle.push(nw)
    }
  }
}

function acquire() {
  if (idle.length) return Promise.resolve(idle.pop())
  if (all.size < POOL_SIZE) return Promise.resolve(spawnWorker())
  if (waiting >= MAX_QUEUE) return Promise.reject(new Error('drpy queue full'))
  waiting++
  return new Promise((resolve, reject) => {
    queue.push({ resolve, reject })
  })
}

function release(entry) {
  // 优先唤醒排队者，没有就放回 idle
  if (queue.length) {
    const next = queue.shift()
    waiting--
    next.resolve(entry.w)
    return
  }
  if (all.has(entry.w) && !entry.w._busy) idle.push(entry.w)
}

/**
 * 在 worker 里跑一次源调用。
 *
 * 返回的永远是 JSON 字符串（错误也包成 `{"code":-1,...}`），
 * 与改前的 HTTP 响应语义一致，后端不需要改解析。
 */
async function runInWorker(api, ext, action, body) {
  const w = await acquire()
  return new Promise((resolve) => {
    let done = false
    const finish = (text) => {
      if (done) return
      done = true
      clearTimeout(timer)
      w._current = null
      w._busy = false
      if (all.has(w)) release({ w })
      resolve(text)
    }
    const timer = setTimeout(() => {
      /*
       * 超时：这个 worker 十有八九卡在 sync-fetch 里，terminate 后补一个新的。
       * 不复用是刻意的 —— sync-fetch 用的是共享内存等待，
       * 即便外层不 import 了，那个 worker 也可能永远不返回。
       */
      stat.timedOut++
      retire(w)
      finish(`{"code":-1,"msg":"drpy task timeout after ${TASK_TIMEOUT_MS}ms"}`)
    }, TASK_TIMEOUT_MS)

    w._busy = true
    w._current = { resolve: finish, timer }
    const onMsg = (m) => {
      w.off('message', onMsg)
      if (m && m.ok) {
        stat.served++
        finish(m.text || '{}')
      } else {
        stat.failed++
        const msg = String((m && m.error) || 'unknown')
          .replace(/\\/g, '\\\\')
          .replace(/"/g, '\\"')
        finish(`{"code":-1,"msg":"${msg}"}`)
      }
    }
    w.once('message', onMsg)
    w.postMessage({
      id: Math.random().toString(36).slice(2),
      api,
      ext,
      action,
      body,
    })
  })
}

function send(res, code, body, type = 'application/json; charset=utf-8') {
  const data = Buffer.from(body, 'utf8')
  res.writeHead(code, {
    'Content-Type': type,
    'Content-Length': data.length,
    'Access-Control-Allow-Origin': '*',
  })
  res.end(data)
}

function sendJson(res, code, obj) {
  send(res, code, JSON.stringify(obj))
}

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = []
    req.on('data', (c) => chunks.push(c))
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
  })
}

function decodeHeader(req, name) {
  const v = req.headers[name] || ''
  // 后端用 URLEncoder 编过（避免中文 ext 在头里乱码），这里对应解码
  try {
    return v ? decodeURIComponent(v) : ''
  } catch (e) {
    return v
  }
}

/** 共享令牌。设了就必须带；没设则只允许本机来源（见 authorized）。 */
const DRPY_TOKEN = (process.env.DRPY_TOKEN || process.env.MEOW_AUTH_TOKEN || '').trim()

/** 请求方是不是本机（回环地址/本机网卡） */
function isLoopback(req) {
  const a = (req.socket && req.socket.remoteAddress) || ''
  return a === '127.0.0.1' || a === '::1' || a === '::ffff:127.0.0.1'
}

/**
 * 请求方是不是同一个私有网络里（Docker 网桥 / 内网）。
 *
 * <p>只在 {@code DRPY_TRUST_PRIVATE=1} 时启用，给容器部署用：pyrt 与 drpy
 * 是两个容器，pyrt 的源地址是 172.x（docker 网桥），永远不是回环 —— 只放行
 * 回环会让 pyrt 转发 .js 一律 403（实测 2026-11-27：升级镜像后 `.js` 源全报
 * `drpy forward: HTTP Error 403`）。
 *
 * <p>★ 安全性前提：此时**必须**把宿主机端口绑到 127.0.0.1（compose 里已是
 * `127.0.0.1:${DRPY_PORT}:9330`）。否则 Docker 的 DNAT 会让来自局域网的请求
 * 也显示成网桥网关地址（172.x.0.1），私有网段判定就成了"谁都能执行脚本"。
 */
function isPrivatePeer(req) {
  const a = (req.socket && req.socket.remoteAddress) || ''
  if (a.startsWith('::ffff:')) return isPrivatePeer({ socket: { remoteAddress: a.slice(7) } })
  if (a.startsWith('10.')) return true
  if (a.startsWith('192.168.')) return true
  const m = /^172\.(\d+)\./.exec(a)
  if (m) {
    const n = parseInt(m[1], 10)
    return n >= 16 && n <= 31
  }
  return false
}

const TRUST_PRIVATE = (process.env.DRPY_TRUST_PRIVATE || '').trim() === '1'

/**
 * 这个请求能不能执行脚本。
 *
 * <p>三种放行方式，任一即可：
 * <ol>
 *   <li>带了正确的 {@code X-DRPY-Token}（跨机部署靠它）</li>
 *   <li>没配 token，且请求来自本机回环（本机浏览器/同机进程）</li>
 *   <li>没配 token，{@code DRPY_TRUST_PRIVATE=1} 且请求来自私有网段（容器间）</li>
 * </ol>
 *
 * <p>为什么不再"无条件放行"：这个端点的请求头里能塞任意 JS 源码，
 * 等于把一个执行入口开给整个局域网（见下文 DRPY_STRIP_REMOTE 附近的说明）。
 */
function authorized(req) {
  if (DRPY_TOKEN) {
    const got = (req.headers['x-drpy-token'] || '').trim()
    return got === DRPY_TOKEN
  }
  if (isLoopback(req)) return true
  return TRUST_PRIVATE && isPrivatePeer(req)
}

// Park 引擎：源脚本跟源链走（PARKRT_SOURCE_BASE），引擎随本进程启动即具备
const parkEngine = require('./park-engine')
// HGhubX 引擎：包跟源链走（HGXRT_SOURCE_BASE / HGXRT_SOURCES），与 Park 共用进程
const hgxEngine = require('./hgx-engine')
// HPP 引擎（HGhub Plugin Protocol）：单文件 ES 模块，跟源链走（HPPRT_SOURCE_BASE / HPPRT_SOURCES）
const hppEngine = require('./hpp-engine')
// 红果短剧门面（/hongguo/cms|stream|health）：内置源，复用本进程的 Node 能力
const hongguoCms = require('./hongguo-cms')
// 猫源（猫爪 / 猫影视 / xiugou-tv `.js.md5` Node 整包源）：独立 Worker 承载
const catEngine = require('./cat-engine')

function catProxy(req, res, url) {
  if (!authorized(req)) return sendJson(res, 403, { code: -1, msg: 'drpy: unauthorized' })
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
  const started = Date.now()
  const url = new URL(req.url, 'http://127.0.0.1')
  const parts = url.pathname.split('/').filter(Boolean)

  // 直播 m3u 动态生成：park 引擎实时拉各直播源（带 10 分钟缓存 + 在途合并）。
  // 必须在"仅 POST"判断之前 —— 猫窝直播页是 GET。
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
      return sendJson(res, 200, `{"code":-1,"msg":"live m3u: ${e.message}"}`)
    }
  }

  // 猫源导入：POST /cat/import {url}（宿主在预览/导入 .js.md5 配置时调用）
  if (url.pathname === '/cat/import') {
    if (req.method !== 'POST') return sendJson(res, 405, { code: -1, msg: 'use POST /cat/import' })
    if (!authorized(req)) return sendJson(res, 403, { code: -1, msg: 'drpy: unauthorized' })
    try {
      const raw = await readBody(req)
      let inObj = {}
      try { inObj = raw && raw.trim() ? JSON.parse(raw) : {} } catch (_) {
        return sendJson(res, 200, { ok: false, error: 'bad json body' })
      }
      const targetUrl = String(inObj.url || '').trim()
      if (!targetUrl) return sendJson(res, 200, { ok: false, error: 'missing url' })
      const out = await catEngine.importSource(targetUrl)
      if (process.env.DRPY_DEBUG === '1') {
        console.log(`[drpy] cat import ${targetUrl} -> ${out.count} sites`)
      }
      return sendJson(res, 200, out)
    } catch (e) {
      return sendJson(res, 200, { ok: false, error: String((e && e.message) || e) })
    }
  }

  // 猫源本机代理转发：GET/HEAD /cat/proxy?url=http://127.0.0.1:<catPort>/...
  if ((req.method === 'GET' || req.method === 'HEAD') && url.pathname === '/cat/proxy') {
    return catProxy(req, res, url)
  }

  if (url.pathname === '/health' || url.pathname === '/') {
    return sendJson(res, 200, {
      ok: true,
      service: 'meow-drpy',
      // caps：本运行时只执行 .js；.py 需要 pyrt（宿主据此给准确错误）
      py: false,
      js: true,
      // ★ 这个接口必须在**主线程**回答且不查任何源状态。
      // 改前它在主线程里等 spider 缓存，而 spider 一旦卡在 sync-fetch 上，
      // 连健康检查都超时 → 容器报 unhealthy 但 CPU 只有 2%（实测 OECT）。
      workers: all.size,
      idle: idle.length,
      busy: all.size - idle.length,
      queued: waiting,
      served: stat.served,
      failed: stat.failed,
      timedOut: stat.timedOut,
      uptime: Math.floor((Date.now() - STARTED_AT) / 1000),
    })
  }

  // 红果短剧门面：GET /hongguo/{cms,stream,health}，不走 POST /{site}/{action} 分发
  if (hongguoCms.handle(req, res, url)) return

  if (req.method !== 'POST' || parts.length < 2) {
    return sendJson(res, 404, { code: -1, msg: 'use POST /{site}/{action}' })
  }

  const site = decodeURIComponent(parts[0])
  const action = decodeURIComponent(parts[1])

  /*
   * ★ 令牌校验（2026-10-30 安全审计修的 C1）。
   *
   * 原来这个服务：
   *   · server.listen(PORT, '0.0.0.0') —— 整个局域网可达
   *   · 直接拿 X-DRPY-Api 头当脚本地址（可以是 `js:<任意源码>`）
   *   · 沙箱里 `__req('child_process')` 能直接拿到 Node 的 require
   * 三者合起来 = **任意能连上端口的人远程执行任意命令**（实测
   * `X-DRPY-Api: js:...execSync('echo pwned')` 的响应体就是执行结果）。
   *
   * 现在：设了 DRPY_TOKEN 就必须带 X-DRPY-Token，不设则只允许本机来源。
   * 两条任何一条满足即可，避免老部署（没配 token）直接不可用。
   */
  if (!authorized(req)) {
    return sendJson(res, 403, { code: -1, msg: 'drpy: unauthorized' })
  }

  const api = decodeHeader(req, 'x-drpy-api')
  const ext = decodeHeader(req, 'x-drpy-ext')
  const raw = await readBody(req)

  if (!api) return sendJson(res, 400, { code: -1, msg: 'missing X-DRPY-Api header' })

  let body
  try {
    body = raw.trim() ? JSON.parse(raw) : {}
  } catch (e) {
    return sendJson(res, 200, `{"code":-1,"msg":"bad json body"}`)
  }

  let text
  try {
    // park: 前缀 = Hentai-Park 插件（Park.register 格式），宿主契约跟 drpy 规则
    // 完全不同（标准 DOM + Park 全局），不进 worker，走内置 Park 引擎模块。
    // 源脚本从源镜像（PARKRT_SOURCE_BASE）按 key 拉取落缓存。
    if (api.startsWith('park:')) {
      const out = await parkEngine.handle(api.slice(5), action, body)
      // park 引擎返回对象（CatVod JSON），drpy 的 runInWorker 返回字符串 ——
      // send 只吃字符串，这里先序列化。实测直接传对象会在 send 的
      // byteLength 上抛 "Received an instance of Object"。
      text = typeof out === 'string' ? out : JSON.stringify(out)
      stat.ok++
      if (process.env.DRPY_DEBUG === '1') {
        console.log(`[drpy] park ${site}/${action} -> ${String(text).length}B`)
      }
      send(res, 200, text || '{}')
      return
    }
    /*
     * hgx: 前缀 = HGhubX v1 源包（manifest + 内联 code），B 方案的第三个引擎。
     * 与 park 一样不进 worker：包代码要在自己的 vm 上下文里跑（引擎内部限时），
     * 塞进规则 worker 会互相污染全局与超时语义。
     */
    if (api.startsWith('hgx:')) {
      const out = hgxEngine.handle(api.slice(4), action, body)
      text = typeof out === 'string' ? out : JSON.stringify(out)
      stat.ok++
      if (process.env.DRPY_DEBUG === '1') {
        console.log(`[drpy] hgx ${site}/${action} -> ${String(text).length}B`)
      }
      send(res, 200, text || '{}')
      return
    }
    /*
     * hpp: 前缀 = HGhub Plugin Protocol 插件（单文件 ES 模块，Minireel/HGhub 格式）。
     * 与 park/hgx 一样不进 worker：插件代码要在引擎自己的 vm 上下文里跑（内部限时）。
     * 错误自己兜成 {code:-1,msg}，避免落到下面的通用 catch 被打成 "drpy overloaded"。
     */
    if (api.startsWith('hpp:')) {
      try {
        const out = await hppEngine.handle(api.slice(4), action, body)
        text = typeof out === 'string' ? out : JSON.stringify(out)
        stat.ok++
        if (process.env.DRPY_DEBUG === '1') {
          console.log(`[drpy] hpp ${site}/${action} -> ${String(text).length}B`)
        }
        send(res, 200, text || '{}')
      } catch (e) {
        stat.failed++
        send(res, 200, JSON.stringify({ code: -1, msg: String((e && e.message) || e) }))
      }
      return
    }
    /*
     * cat: 前缀 = 猫源（猫爪 / 猫影视 / xiugou-tv `.js.md5` Node 整包源）。
     * 具体 bundle 地址/校验值/路由在 ext 里；引擎用独立 Worker 承载 bundle。
     */
    if (api.startsWith('cat:')) {
      try {
        const out = await catEngine.handle(api.slice(4), ext, action, body)
        text = typeof out === 'string' ? out : JSON.stringify(out)
        stat.ok++
        if (process.env.DRPY_DEBUG === '1') {
          console.log(`[drpy] cat ${site}/${action} -> ${String(text).length}B`)
        }
        send(res, 200, text || '{}')
      } catch (e) {
        stat.failed++
        sendJson(res, 200, { code: -1, msg: String((e && e.message) || e) })
      }
      return
    }
    text = await runInWorker(api, ext, action, body)
  } catch (e) {
    /*
     * 队列满：立刻回错误，让后端快速失败。
     * 绝不能在这里排队等待 —— 后端每源只有 1~8 秒预算，
     * 排在几百个卡死请求后面等于必然超时，还会把后端并发槽也拖住。
     */
    stat.failed++
    return sendJson(res, 200, `{"code":-1,"msg":"drpy overloaded: ${e.message}"}`)
  }
  if (process.env.DRPY_DEBUG === '1') {
    console.log(`[drpy] ${site}/${action} ${Date.now() - started}ms -> ${String(text).length}B`)
  }
  send(res, 200, text || '{}')
})

/*
 * 绑 127.0.0.1 而不是 0.0.0.0（2026-10-30 安全审计）。
 *
 * 后端与 drpy 永远同机（Docker 里是同一 network 的两个容器，PC 是同一台机器），
 * 绑回环不影响功能；而绑通配会让整个局域网都能打这个端点 ——
 * 它接受请求头里的任意 JS 源码并执行（见 authorized 的注释）。
 *
 * 确实需要跨机（比如把 drpy 单独放一台机器）时设 DRPY_BIND=0.0.0.0，
 * 并且**必须同时设 DRPY_TOKEN**，否则等于开放匿名代码执行。
 */
const BIND = process.env.DRPY_BIND || '127.0.0.1'
server.listen(PORT, BIND, () => {
  console.log(`[drpy] listening on http://${BIND}:${PORT} pool=${POOL_SIZE} timeout=${TASK_TIMEOUT_MS}ms`)
  /*
   * 移动端（TV 本机网关）没有"改 policy.json"的能力：node 进程与网关是两个
   * 进程，网关也拿不到 node 的内部状态。listen 成功后再把地址落到一个状态
   * 文件，Java 侧 ApiServer.drpyRuntimeAddr() 每次请求前读它。
   * 路径由 meow-entry.cjs 通过 MEOW_DRPY_STATE 传入；PC/Docker 不设，跳过。
   *
   * ★ 必须等 listen 回调：先写文件后 listen 失败（端口被占）会让后端把
   *   请求发到一个没人监听的端口，表现为每个 .js 源都先吃一次连接拒绝。
   */
  const stateFile = process.env.MEOW_DRPY_STATE || ''
  if (stateFile) {
    try {
      fs.writeFileSync(stateFile, JSON.stringify({ addr: `http://127.0.0.1:${PORT}`, at: Date.now() }))
      console.log('[drpy] state -> ' + stateFile)
    } catch (e) {
      console.warn('[drpy] state write failed: ' + (e && e.message))
    }
  }
  if (BIND !== '127.0.0.1' && !DRPY_TOKEN) {
    console.warn('[drpy] ★ 监听在 ' + BIND + ' 但没有设 DRPY_TOKEN：任何能连上端口的人都能执行任意脚本')
  }
  // 预建少量 worker（避免首轮搜索现开线程拖慢），其余按需长出来。
  // ★ 不要预建一半：每个 worker 都占 40–80MB 内存，弱 NAS 上预建 12 个
  //   会让第一轮搜索还没开始就把内存吃满（见 POOL_SIZE 注释）。
  // ★ 移动端（meow-entry.cjs）设 DRPY_PREWARM=0：弹幕与 drpy 同进程，
  //   开机就预建 2 个 worker 等于白吃 80–160MB；按需长出来只多付一次
  //   ~50ms 的 spawn，比把 :node 挤死划算。
  const prewarmEnv = process.env.DRPY_PREWARM
  const prewarm = prewarmEnv != null
    ? Math.max(0, Math.min(4, Number(prewarmEnv) || 0))
    : Math.min(4, Math.max(2, Math.floor(POOL_SIZE / 2)))
  for (let i = 0; i < prewarm; i++) idle.push(spawnWorker())
  console.log(`[drpy] prewarmed ${prewarm} worker(s), cpus=${CPU}`)
})
