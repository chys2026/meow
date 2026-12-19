'use strict'

/*
 * 猫源引擎（drpy 内置）：支持 Fongmi / 猫影视 / 猫爪 / xiugou-tv 的
 * Node 整包配置源（入口形如 `https://host/path/index.js.md5`）。
 *
 * 架构：
 *   - 导入：`importSource(url)` 下载并校验 index.js / index.config.js（MD5），
 *     在一个独立 Worker 线程里启动猫源 bundle（按远程配置下载真身 bundle），
 *     读取 bundle 的 `/config` 展开为站点列表；
 *   - 调用：每个站点 ext 里带 `{bundleUrl, md5, configMd5, route, siteExt}`，
 *     引擎按需启动/复用 Worker，把 CatVod 的 home/category/search/detail/play
 *     转成猫源 bundle 的 HTTP 路由调用；
 *   - 隔离：Worker 内只监听 127.0.0.1 随机端口；bundle 看到的 cwd/网卡/进程
 *     都是源独立目录；profile 持久化在 `CATRT_DATA/sources/<id>/state/`。
 */

const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const http = require('node:http')
const https = require('node:https')
const crypto = require('node:crypto')
const { Worker } = require('node:worker_threads')

const DATA_DIR = path.resolve(process.env.CATRT_DATA || path.join(os.tmpdir(), 'meow-catnode'))
const MAX_SOURCES = Math.max(1, parseInt(process.env.CATRT_MAX_SOURCES || '2', 10) || 2)
const BOOT_TIMEOUT_MS = Math.max(5000, parseInt(process.env.CATRT_BOOT_TIMEOUT_MS || '90000', 10) || 90000)
const ACTION_TIMEOUT_MS = Math.max(1500, parseInt(process.env.CATRT_ACTION_TIMEOUT_MS || '6500', 10) || 6500)
const IMPORT_HTTP_TIMEOUT_MS = Math.max(5000, parseInt(process.env.CATRT_IMPORT_TIMEOUT_MS || '30000', 10) || 30000)

const records = new Map() // key -> record
let reqSeq = 0

function sha256Hex(s) {
  return crypto.createHash('sha256').update(String(s)).digest('hex')
}

function md5Hex(buf) {
  return crypto.createHash('md5').update(buf).digest('hex')
}

function md5OfFile(file) {
  try {
    return md5Hex(fs.readFileSync(file))
  } catch (_) {
    return ''
  }
}

function ensureDir(dir) {
  try { fs.mkdirSync(dir, { recursive: true }) } catch (_) { /* ignore */ }
}

function writeAtomic(file, data) {
  ensureDir(path.dirname(file))
  const tmp = file + '.tmp-' + process.pid + '-' + Date.now() + '-' + crypto.randomBytes(3).toString('hex')
  fs.writeFileSync(tmp, data)
  try {
    fs.renameSync(tmp, file)
  } catch (e) {
    try { fs.unlinkSync(tmp) } catch (_) { /* ignore */ }
    if (!fs.existsSync(file)) throw e
  }
}

function httpFetchBuffer(rawUrl, opts) {
  const o = opts || {}
  const timeoutMs = o.timeoutMs || 20000
  const maxBytes = o.maxBytes || 20 * 1024 * 1024
  const maxRedirects = o.maxRedirects == null ? 5 : o.maxRedirects
  const deadline = Date.now() + timeoutMs
  return new Promise((resolve, reject) => {
    let done = false
    const fail = (err) => {
      if (done) return
      done = true
      reject(err)
    }
    const go = (urlStr, redirects) => {
      let u
      try { u = new URL(urlStr) } catch (e) { return fail(new Error('猫源地址不是合法 URL：' + urlStr)) }
      if (u.protocol !== 'http:' && u.protocol !== 'https:') {
        return fail(new Error('猫源地址只支持 http/https：' + urlStr))
      }
      const left = deadline - Date.now()
      if (left <= 0) return fail(Object.assign(new Error('猫源下载超时'), { code: 'ETIMEDOUT' }))
      const lib = u.protocol === 'https:' ? https : http
      const headers = Object.assign({
        'User-Agent': o.userAgent || 'meow-cat/1.0',
        'Accept': '*/*',
        'Accept-Encoding': 'identity',
      }, o.headers || {})
      if (o.range) headers.Range = o.range
      let req
      try {
        req = lib.request(u, { method: o.method || 'GET', headers, timeout: left }, (res) => {
          const status = res.statusCode || 0
          if (status >= 300 && status < 400 && res.headers && res.headers.location && redirects > 0) {
            res.resume()
            try {
              const next = new URL(String(res.headers.location), u).toString()
              return go(next, redirects - 1)
            } catch (e) {
              return fail(new Error('猫源下载重定向地址无效：' + res.headers.location))
            }
          }
          if (status < 200 || status >= 300) {
            res.resume()
            return fail(new Error('HTTP ' + status + '：' + urlStr))
          }
          const chunks = []
          let size = 0
          res.on('data', (c) => {
            size += c.length
            if (size > maxBytes) {
              try { res.destroy() } catch (_) { /* ignore */ }
              return fail(new Error('猫源文件过大（>' + maxBytes + 'B）：' + urlStr))
            }
            chunks.push(c)
          })
          res.on('error', fail)
          res.on('aborted', () => fail(new Error('猫源下载中断：' + urlStr)))
          res.on('end', () => {
            if (done) return
            if (typeof res.complete === 'boolean' && !res.complete) return fail(new Error('猫源下载不完整：' + urlStr))
            done = true
            resolve({ status, headers: res.headers || {}, body: Buffer.concat(chunks), url: u.toString() })
          })
        })
      } catch (e) {
        return fail(e)
      }
      req.on('timeout', () => {
        try { req.destroy(Object.assign(new Error('猫源下载超时'), { code: 'ETIMEDOUT' })) } catch (_) { /* ignore */ }
      })
      req.on('error', fail)
      req.end()
    }
    go(String(rawUrl), maxRedirects)
  })
}

function normalizeMd5Text(buf, what) {
  const s = Buffer.isBuffer(buf) ? buf.toString('utf8').trim() : String(buf || '').trim()
  const m = s.match(/\b([a-f0-9]{32})\b/i)
  if (!m) throw new Error('猫源校验文件不是 32 位 MD5（' + what + '）：' + s.slice(0, 80))
  return m[1].toLowerCase()
}

function deriveCatUrls(sourceUrl) {
  let u
  try { u = new URL(String(sourceUrl).trim()) } catch (_) { throw new Error('猫源地址不是合法 URL：' + sourceUrl) }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') throw new Error('猫源地址只支持 http/https')
  if (!/\.js\.md5$/i.test(u.pathname)) {
    throw new Error('猫源配置地址应以 .js.md5 结尾（例：https://host/cat/index.js.md5）')
  }
  const selfUrl = u.toString()
  const scriptU = new URL(selfUrl)
  scriptU.pathname = scriptU.pathname.replace(/\.md5$/i, '')
  scriptU.hash = ''
  const scriptUrl = scriptU.toString()
  const configU = new URL(scriptUrl)
  configU.pathname = configU.pathname.replace(/\.js$/i, '.config.js')
  configU.hash = ''
  const configUrl = configU.toString()
  const configMd5U = new URL(configUrl)
  configMd5U.pathname = configMd5U.pathname + '.md5'
  configMd5U.hash = ''
  return { selfUrl, scriptUrl, configUrl, configMd5Url: configMd5U.toString() }
}

function sourcePaths(sourceUrl, md5, configMd5) {
  const sourceId = sha256Hex(String(sourceUrl).trim()).slice(0, 24)
  const root = path.join(DATA_DIR, 'sources', sourceId)
  const codeDir = path.join(root, 'code', md5 + '-' + configMd5)
  return {
    sourceId,
    root,
    stateDir: path.join(root, 'state'),
    cacheDir: path.join(root, 'cache'),
    codeDir,
    bundleFile: path.join(codeDir, 'index.js'),
    configFile: path.join(codeDir, 'index.config.js'),
  }
}

async function fetchAndVerifyScript(url, expectedMd5, maxBytes) {
  const r = await httpFetchBuffer(url, {
    timeoutMs: IMPORT_HTTP_TIMEOUT_MS,
    maxBytes: maxBytes || 12 * 1024 * 1024,
    userAgent: 'catpaw-shell/1.0',
  })
  const got = md5Hex(r.body)
  if (expectedMd5 && got !== expectedMd5) {
    throw new Error('猫源文件校验失败（' + url + '）：期望 ' + expectedMd5 + '，实际 ' + got)
  }
  return { body: r.body, md5: got }
}

/* 确保源文件已下载并通过 MD5 校验。import 时 expected 从 .md5 远端读取；
 * 后续 action 用 ext 里固化的 md5，缺失文件时重新下载并校验，失败提示重导。 */
async function ensureSourceFiles(desc, forImport) {
  const urls = deriveCatUrls(desc.sourceUrl || desc.bundleUrl)
  let md5 = String(desc.md5 || '').toLowerCase()
  let configMd5 = String(desc.configMd5 || '').toLowerCase()
  if (!/^[a-f0-9]{32}$/.test(md5)) {
    if (!forImport) throw new Error('猫源配置缺少 index.js 校验值，请重新导入猫源配置')
    const r = await httpFetchBuffer(urls.selfUrl, { timeoutMs: IMPORT_HTTP_TIMEOUT_MS, maxBytes: 4096, userAgent: 'catpaw-shell/1.0' })
    md5 = normalizeMd5Text(r.body, urls.selfUrl)
  }
  if (!/^[a-f0-9]{32}$/.test(configMd5)) {
    if (!forImport) throw new Error('猫源配置缺少 index.config.js 校验值，请重新导入猫源配置')
    const r = await httpFetchBuffer(urls.configMd5Url, { timeoutMs: IMPORT_HTTP_TIMEOUT_MS, maxBytes: 4096, userAgent: 'catpaw-shell/1.0' })
    configMd5 = normalizeMd5Text(r.body, urls.configMd5Url)
  }
  const p = sourcePaths(urls.selfUrl, md5, configMd5)
  ensureDir(p.codeDir)
  ensureDir(p.stateDir)
  ensureDir(p.cacheDir)

  if (md5OfFile(p.bundleFile) !== md5) {
    let r
    try {
      r = await fetchAndVerifyScript(urls.scriptUrl, md5, 12 * 1024 * 1024)
    } catch (e) {
      const prefix = forImport ? '' : '猫源脚本更新或校验失败，请在设置中重新导入猫源配置：'
      throw new Error(prefix + String((e && e.message) || e))
    }
    writeAtomic(p.bundleFile, r.body)
  }
  if (md5OfFile(p.configFile) !== configMd5) {
    let r
    try {
      r = await fetchAndVerifyScript(urls.configUrl, configMd5, 4 * 1024 * 1024)
    } catch (e) {
      const prefix = forImport ? '' : '猫源配置更新或校验失败，请在设置中重新导入猫源配置：'
      throw new Error(prefix + String((e && e.message) || e))
    }
    writeAtomic(p.configFile, r.body)
  }
  return Object.assign({ sourceUrl: urls.selfUrl, md5, configMd5 }, p)
}

function removeRecord(key, entry) {
  const cur = records.get(key)
  if (cur && entry && cur !== entry) return
  if (cur) {
    try { if (cur.worker) cur.worker.terminate() } catch (_) { /* ignore */ }
    records.delete(key)
  }
}

function evictOneIfNeeded() {
  if (records.size < MAX_SOURCES) return
  let victim = null
  for (const rec of records.values()) {
    if (!rec.ready || rec.active > 0) continue
    if (!victim || rec.lastUsed < victim.lastUsed) victim = rec
  }
  if (!victim) throw new Error('猫源同时运行数量已达上限（' + MAX_SOURCES + '），请稍后重试')
  removeRecord(victim.key, victim)
}

function startWorker(files, entry) {
  return new Promise((resolve, reject) => {
    const workerPath = path.join(__dirname, 'cat-worker.js')
    const env = Object.assign({}, process.env, {
      CATPAW_CACHE_DIR: files.cacheDir,
      CATVOD_DISABLE_AUTOSTART: '1',
      HOST: '127.0.0.1',
      PORT: '0',
      DEV_HTTP_PORT: '0',
      NODE_ENV: 'production',
      CATNODE_STATE_DIR: files.stateDir,
    })
    let worker
    try {
      worker = new Worker(workerPath, {
        workerData: {
          stateDir: files.stateDir,
          cacheDir: files.cacheDir,
          bundleFile: files.bundleFile,
          configFile: files.configFile,
        },
        env,
      })
    } catch (e) {
      return reject(new Error('猫源 Worker 启动失败：' + String((e && e.message) || e)))
    }
    entry.worker = worker
    let settled = false
    const timer = setTimeout(() => {
      if (settled) return
      settled = true
      try { worker.terminate() } catch (_) { /* ignore */ }
      reject(new Error('猫源启动超时（' + Math.round(BOOT_TIMEOUT_MS / 1000) + 's）'))
    }, BOOT_TIMEOUT_MS)
    if (typeof timer.unref === 'function') timer.unref()

    const finish = (err) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      if (err) reject(err)
      else resolve()
    }
    worker.on('message', (m) => {
      if (!m || typeof m !== 'object') return
      if (m.type === 'ready' && !settled) {
        entry.port = Number(m.port) || 0
        entry.controlPort = Number(m.controlPort) || 0
        if (!entry.port) return finish(new Error('猫源服务没有返回端口'))
        finish(null)
        return
      }
      if (m.type === 'error' && !settled) {
        finish(new Error(String(m.message || '猫源 Worker 启动失败')))
        return
      }
      if ((m.type === 'fatal' || m.type === 'error') && settled) {
        // 运行期崩溃：清理记录，下一次调用会重新拉起
        if (records.get(entry.key) === entry) {
          records.delete(entry.key)
        }
      }
    })
    worker.on('error', (e) => {
      if (!settled) finish(new Error('猫源 Worker 异常：' + String((e && e.message) || e)))
      else if (records.get(entry.key) === entry) records.delete(entry.key)
    })
    worker.on('exit', (code) => {
      if (!settled) finish(new Error('猫源 Worker 提前退出（code=' + code + '）'))
      else if (records.get(entry.key) === entry) records.delete(entry.key)
    })
  })
}

async function ensureRecord(desc) {
  const urls = deriveCatUrls(desc.sourceUrl || desc.bundleUrl)
  const md5 = String(desc.md5 || '').toLowerCase()
  const configMd5 = String(desc.configMd5 || '').toLowerCase()
  const sourceId = sha256Hex(urls.selfUrl).slice(0, 24)
  const key = sourceId + '|' + md5 + '|' + configMd5
  const hit = records.get(key)
  if (hit) {
    hit.lastUsed = Date.now()
    if (hit.ready) return hit
    return hit.readyPromise
  }
  evictOneIfNeeded()
  const entry = {
    key,
    sourceId,
    sourceUrl: urls.selfUrl,
    md5,
    configMd5,
    ready: false,
    active: 0,
    lastUsed: Date.now(),
    inits: new Map(),
    worker: null,
    port: 0,
    controlPort: 0,
  }
  records.set(key, entry)
  entry.readyPromise = (async () => {
    const files = await ensureSourceFiles({ sourceUrl: urls.selfUrl, md5, configMd5 }, false)
    await startWorker(files, entry)
    entry.ready = true
    return entry
  })().catch((e) => {
    if (records.get(key) === entry) records.delete(key)
    try { if (entry.worker) entry.worker.terminate() } catch (_) { /* ignore */ }
    throw e
  })
  return entry.readyPromise
}

function requestCatText(port, method, urlPath, body, timeoutMs, reqId) {
  return new Promise((resolve, reject) => {
    const data = body == null ? null : Buffer.from(typeof body === 'string' ? body : JSON.stringify(body))
    const headers = {
      'Accept': 'application/json',
      'Host': '127.0.0.1:' + port,
    }
    if (data) {
      headers['Content-Type'] = 'application/json'
      headers['Content-Length'] = data.length
    }
    if (reqId) headers['x-meow-cat-request'] = String(reqId)
    let done = false
    const fail = (e) => {
      if (done) return
      done = true
      reject(e)
    }
    let req
    try {
      req = http.request({ host: '127.0.0.1', port, path: urlPath, method, headers }, (res) => {
        const chunks = []
        let size = 0
        res.on('data', (c) => {
          size += c.length
          if (size > 24 * 1024 * 1024) {
            try { res.destroy() } catch (_) { /* ignore */ }
            return fail(new Error('猫源响应过大'))
          }
          chunks.push(c)
        })
        res.on('error', fail)
        res.on('end', () => {
          if (done) return
          done = true
          const text = Buffer.concat(chunks).toString('utf8')
          resolve({ status: res.statusCode || 0, headers: res.headers || {}, text })
        })
      })
    } catch (e) {
      return fail(e)
    }
    req.setTimeout(Math.max(200, timeoutMs), () => {
      try { req.destroy(Object.assign(new Error('猫源请求超时'), { code: 'ETIMEDOUT' })) } catch (_) { /* ignore */ }
    })
    req.on('error', fail)
    if (data) req.write(data)
    req.end()
  })
}

async function collectEvents(controlPort, reqId) {
  if (!controlPort || !reqId) return []
  try {
    const r = await requestCatText(controlPort, 'GET', '/events?id=' + encodeURIComponent(reqId), null, 800, null)
    if (r.status !== 200) return []
    const j = JSON.parse(r.text)
    return Array.isArray(j.events) ? j.events : []
  } catch (_) {
    return []
  }
}

async function requestCatJson(port, controlPort, method, urlPath, body, timeoutMs, reqId) {
  const r = await requestCatText(port, method, urlPath, body, timeoutMs, reqId)
  const events = reqId ? await collectEvents(controlPort, reqId) : []
  if (r.status === 404) {
    const e = new Error('猫源站点未实现该接口（404）')
    e.missingRoute = true
    e.status = 404
    throw e
  }
  if (r.status < 200 || r.status >= 300) {
    let detail = r.text.trim().slice(0, 300)
    try {
      const j = JSON.parse(r.text)
      if (j && (j.message || j.msg)) detail = String(j.message || j.msg)
    } catch (_) { /* ignore */ }
    throw new Error('猫源返回 HTTP ' + r.status + (detail ? '：' + detail : ''))
  }
  const text = r.text.trim()
  if (!text) return { obj: {}, events }
  try {
    return { obj: JSON.parse(text), events }
  } catch (_) {
    throw new Error('猫源返回了非 JSON 内容：' + text.slice(0, 160))
  }
}

function withTimeout(promise, ms, message) {
  return new Promise((resolve, reject) => {
    let done = false
    const timer = setTimeout(() => {
      if (done) return
      done = true
      reject(new Error(message || '超时'))
    }, Math.max(1, ms))
    if (typeof timer.unref === 'function') timer.unref()
    Promise.resolve(promise).then(
      (v) => {
        if (done) return
        done = true
        clearTimeout(timer)
        resolve(v)
      },
      (e) => {
        if (done) return
        done = true
        clearTimeout(timer)
        reject(e)
      }
    )
  })
}

function pageNum(v) {
  const n = parseInt(String(v == null || v === '' ? '1' : v), 10)
  return Number.isFinite(n) && n > 0 ? n : 1
}

function normalizeRoute(route) {
  let r = String(route || '').trim()
  if (!r) return ''
  if (r === '@settings') return r
  if (!r.startsWith('/')) r = '/' + r
  while (r.length > 1 && r.endsWith('/')) r = r.slice(0, -1)
  return r
}

/* 把猫源返回里的本机地址转换成宿主机可用的形式：
 *   - /imageProxy?url=...&customHeaders=... → 解出目标 URL + @Referer/@User-Agent
 *     （宿主 /api/proxy/image 会拒绝 127.0.0.1，且 Docker 下猫源端口在另一个容器）；
 *   - /website/* 的配置二维码图片在图片代理里取不到，先清空避免破图。 */
function rewriteMediaUrl(catPort, value) {
  if (typeof value !== 'string' || !value) return value
  let u
  try {
    if (/^\/imageProxy(\?|$)/i.test(value) || /^\/website(\/|$)/i.test(value)) {
      u = new URL(value, 'http://127.0.0.1:' + String(catPort || '') + '/')
    } else if (/^https?:\/\//i.test(value)) {
      u = new URL(value)
    } else {
      return value
    }
  } catch (_) { return value }
  if (!/^(127\.0\.0\.1|localhost)$/i.test(u.hostname)) return value
  if (String(u.port || '') !== String(catPort || '')) return value
  if (/^\/imageProxy$/i.test(u.pathname)) {
    const target = u.searchParams.get('url') || u.searchParams.get('u') || ''
    if (!target) return ''
    let out = target
    const rawHeaders = u.searchParams.get('customHeaders') || u.searchParams.get('headers') || ''
    if (rawHeaders) {
      try {
        const h = JSON.parse(rawHeaders)
        if (h && typeof h === 'object') {
          const ref = h.Referer || h.referer || h.REFERER
          const ua = h['User-Agent'] || h['user-agent'] || h['USER-AGENT']
          if (ref) out += '@Referer=' + String(ref)
          if (ua) out += '@User-Agent=' + String(ua)
        }
      } catch (_) { /* ignore */ }
    }
    return out
  }
  if (/^\/website(\/|$)/i.test(u.pathname)) return ''
  return value
}

/* 猫源本机代理地址（如 /spider/.../proxy/cenc?src=...）在 Docker/远程 Web 下
 * 客户端访问不到 127.0.0.1:<catPort>，统一改写成宿主同源代理端点：
 *   /api/cat/proxy?url=<encoded 127.0.0.1:<catPort>/...>
 * PlayView 对 /api/ 开头的地址不套 /api/proxy/stream，交给宿主代理转发。 */
function rewritePlayUrl(catPort, value) {
  if (typeof value !== 'string') return value
  const v = value.trim()
  if (!v) return v
  let u
  try { u = new URL(v) } catch (_) { return v }
  if (!/^(127\.0\.0\.1|localhost)$/i.test(u.hostname)) return v
  if (String(u.port || '') !== String(catPort || '')) return v
  return '/api/cat/proxy?url=' + encodeURIComponent(v)
}

function parseQualityPairsFromString(s) {
  if (typeof s !== 'string' || !s.includes(',')) return null
  const parts = s.split(',')
  if (parts.length < 2) return null
  const pairs = []
  let i = 0
  while (i < parts.length) {
    if (i + 1 >= parts.length) return null
    const name = parts[i].trim()
    let urlPart = parts[i + 1].trim()
    if (!name || /^https?:\/\//i.test(name) || !/^https?:\/\//i.test(urlPart)) return null
    // 有些源地址本身带未编码逗号：直到下一段满足「标签 + http 地址」才切分
    while (i + 3 < parts.length) {
      const nextName = parts[i + 2].trim()
      const nextUrl = parts[i + 3].trim()
      if (nextName && !/^https?:\/\//i.test(nextName) && /^https?:\/\//i.test(nextUrl)) break
      urlPart += ',' + parts[i + 2].trim()
      i++
    }
    pairs.push({ name, url: urlPart })
    i += 2
  }
  return pairs.length ? pairs : null
}

function qualitiesFromArray(arr) {
  if (!Array.isArray(arr) || !arr.length) return null
  const out = []
  // 成对写法：[label, url, label, url]
  let paired = arr.length >= 2 && arr.length % 2 === 0
  for (let i = 0; paired && i < arr.length; i += 2) {
    const a = arr[i]
    const b = arr[i + 1]
    if (typeof a !== 'string' || typeof b !== 'string' || /^https?:\/\//i.test(a) || !/^https?:\/\//i.test(b)) {
      paired = false
    }
  }
  if (paired) {
    for (let i = 0; i < arr.length; i += 2) out.push({ name: String(arr[i] || ''), url: String(arr[i + 1] || '') })
    return out.filter((q) => q.url)
  }
  for (const item of arr) {
    if (typeof item === 'string' && /^https?:\/\//i.test(item)) out.push({ name: '', url: item })
    else if (item && typeof item === 'object') {
      const u = item.url || item.v || ''
      if (typeof u === 'string' && /^https?:\/\//i.test(u)) out.push({ name: String(item.name || item.n || ''), url: u })
    }
  }
  return out.length ? out : null
}

function normalizePlayResult(catPort, obj) {
  if (!obj || typeof obj !== 'object') return obj
  let pairs = null
  const raw = obj.url
  if (typeof raw === 'string') {
    pairs = parseQualityPairsFromString(raw)
    if (!pairs) obj.url = rewritePlayUrl(catPort, raw)
  } else if (Array.isArray(raw)) {
    pairs = qualitiesFromArray(raw)
  } else if (raw && typeof raw === 'object' && Array.isArray(raw.values)) {
    pairs = qualitiesFromArray(raw.values.map((v) => ({ name: v && (v.n || v.name), url: v && (v.v || v.url) })))
  }
  if (pairs && pairs.length) {
    const qualities = pairs
      .map((q) => ({ name: q.name || '', url: rewritePlayUrl(catPort, q.url) }))
      .filter((q) => q.url)
    if (qualities.length) {
      obj.qualities = qualities
      obj.url = qualities[0].url
    }
  }
  if (typeof obj.url === 'string') obj.url = rewritePlayUrl(catPort, obj.url)
  return obj
}

function deepRewriteMedia(node, catPort, depth) {
  if (!node || typeof node !== 'object' || depth > 16) return
  if (Array.isArray(node)) {
    for (let i = 0; i < node.length; i++) deepRewriteMedia(node[i], catPort, depth + 1)
    return
  }
  for (const k of ['vod_pic', 'pic', 'cover', 'vod_pic_slide']) {
    if (typeof node[k] === 'string') node[k] = rewriteMediaUrl(catPort, node[k])
  }
  for (const k of Object.keys(node)) {
    const v = node[k]
    if (v && typeof v === 'object') deepRewriteMedia(v, catPort, depth + 1)
  }
}

async function initRoute(entry, route, siteExt, timeoutMs) {
  if (entry.inits.has(route)) return entry.inits.get(route)
  const p = (async () => {
    try {
      // init 失败只影响当前站点；调用方会收到可读错误并在下次重试
      const payload = { ext: siteExt == null ? '' : siteExt }
      await requestCatJson(entry.port, entry.controlPort, 'POST', route + '/init', payload, Math.max(300, timeoutMs || ACTION_TIMEOUT_MS), 'init-' + (++reqSeq))
    } catch (e) {
      if (!e || !e.missingRoute) throw e
    }
  })()
  entry.inits.set(route, p)
  try {
    await p
  } catch (e) {
    entry.inits.delete(route)
    throw e
  }
}

function settingsPrefixed(port) {
  return 'http://127.0.0.1:' + port + '/website'
}

function settingsResponse(port, action, body) {
  const b = body && typeof body === 'object' ? body : {}
  if (action === 'home') {
    return {
      class: [{ type_id: 'settings', type_name: '配置' }],
      filters: {},
      list: [{
        vod_id: 'cat-config',
        vod_name: '猫源配置中心',
        vod_pic: '',
        vod_remarks: '本机网页配置',
        type_name: '配置',
        vod_year: '',
      }],
    }
  }
  if (action === 'detail') {
    const url = settingsPrefixed(port)
    return {
      list: [{
        vod_id: 'cat-config',
        vod_name: '猫源配置中心',
        vod_pic: '',
        vod_content: '请在浏览器打开本机网页完成站点和网盘配置：\n' + url +
          '\n配置保存在当前猫源独立目录。完成后返回应用刷新站点。不要向他人发送 Cookie 或 Token。',
        vod_remarks: '本机网页配置',
        vod_year: '',
        vod_area: '',
        vod_actor: '',
        vod_director: '',
        vod_play_from: '',
        vod_play_url: '',
      }],
    }
  }
  if (action === 'category' || action === 'search') {
    return { page: pageNum(b.page || b.pg || 1), pagecount: 1, limit: 0, total: 0, list: [] }
  }
  if (action === 'play') throw new Error('猫源配置中心不可播放')
  if (action === 'action') return ''
  return { list: [] }
}

function parseDescriptor(ext) {
  if (!ext) throw new Error('猫源站点缺少来源配置（ext），请重新导入猫源配置')
  let d
  try { d = typeof ext === 'string' ? JSON.parse(ext) : ext } catch (_) { throw new Error('猫源站点来源配置损坏，请重新导入猫源配置') }
  if (!d || typeof d !== 'object') throw new Error('猫源站点来源配置损坏，请重新导入猫源配置')
  const sourceUrl = String(d.bundleUrl || d.url || d.sourceUrl || '').trim()
  const md5 = String(d.md5 || '').toLowerCase()
  const configMd5 = String(d.configMd5 || '').toLowerCase()
  const route = normalizeRoute(d.route)
  if (!sourceUrl || !/^https?:\/\//i.test(sourceUrl)) throw new Error('猫源站点缺少配置地址，请重新导入猫源配置')
  if (!/^[a-f0-9]{32}$/.test(md5) || !/^[a-f0-9]{32}$/.test(configMd5)) {
    throw new Error('猫源站点缺少校验信息，请重新导入猫源配置')
  }
  if (!route) throw new Error('猫源站点缺少路由信息，请重新导入猫源配置')
  return { sourceUrl, bundleUrl: sourceUrl, md5, configMd5, route, siteExt: d.siteExt }
}

async function handleAction(desc, action, body) {
  const deadline = Date.now() + ACTION_TIMEOUT_MS
  const entry = await withTimeout(ensureRecord(desc), ACTION_TIMEOUT_MS, '猫源启动超时（首次启动请稍后重试）')
  if (!entry || !entry.ready) throw new Error('猫源尚未就绪')
  entry.active++
  entry.lastUsed = Date.now()
  try {
    if (desc.route === '@settings') return settingsResponse(entry.port, action, body)
    const b = body && typeof body === 'object' ? body : {}
    const left = () => Math.max(300, deadline - Date.now())
    await withTimeout(initRoute(entry, desc.route, desc.siteExt, left()), left(), '猫源站点初始化超时')
    let method = action
    let payload = {}
    if (action === 'home') {
      method = 'home'
      payload = { filter: !!b.filter }
    } else if (action === 'category') {
      method = 'category'
      const filters = (b.filters && typeof b.filters === 'object')
        ? b.filters
        : ((b.extend && typeof b.extend === 'object') ? b.extend : {})
      payload = {
        id: String(b.id != null ? b.id : (b.tid != null ? b.tid : (b.cate != null ? b.cate : ''))),
        page: pageNum(b.page != null ? b.page : b.pg),
        filter: !!b.filter,
        filters,
      }
    } else if (action === 'search') {
      method = 'search'
      const wd = String(b.wd != null ? b.wd : (b.key != null ? b.key : (b.q != null ? b.q : ''))).trim()
      if (!wd) return { page: 1, pagecount: 0, limit: 0, total: 0, list: [] }
      payload = { wd, quick: b.quick === true, page: pageNum(b.page != null ? b.page : b.pg) }
    } else if (action === 'detail') {
      method = 'detail'
      let id = b.id
      if (id == null && Array.isArray(b.ids)) id = b.ids[0]
      if (id == null && b.ids != null) id = b.ids
      payload = { id: String(id == null ? '' : id) }
    } else if (action === 'play') {
      method = 'play'
      payload = {
        flag: String(b.flag || ''),
        id: String(b.id == null ? '' : b.id),
        flags: Array.isArray(b.flags) ? b.flags : [],
      }
    } else if (action === 'action') {
      method = 'action'
      payload = { action: String(b.action != null ? b.action : (b.id != null ? b.id : '')) }
    } else {
      throw new Error('猫源不支持的动作：' + action)
    }

    const reqId = 'r-' + Date.now() + '-' + (++reqSeq)
    let res
    try {
      res = await requestCatJson(entry.port, entry.controlPort, 'POST', desc.route + '/' + method, payload, left(), reqId)
    } catch (e) {
      if (e && e.missingRoute) {
        throw new Error('猫源站点未实现 ' + method + ' 接口')
      }
      throw e
    }
    let obj = res.obj
    if (typeof obj === 'string') {
      try { obj = JSON.parse(obj) } catch (_) { /* keep string */ }
    }
    if (action === 'play' && obj && typeof obj === 'object') {
      obj = normalizePlayResult(entry.port, obj)
    } else if (action === 'detail' && obj && Array.isArray(obj.list)) {
      // openInternalWebview 事件：把配置页 URL 追加到详情文案，确保详情页能看到
      const web = (res.events || []).find((ev) => ev && ev.type === 'openWeb' && ev.url)
      if (web) {
        const first = obj.list[0]
        if (first && typeof first === 'object') {
          const cur = String(first.vod_content || '')
          if (!cur.includes(web.url)) {
            first.vod_content = (cur ? cur + '\n' : '') + '本机配置页：' + web.url
          }
        }
      }
    }
    deepRewriteMedia(obj, entry.port, 0)
    return obj
  } finally {
    entry.active = Math.max(0, entry.active - 1)
    entry.lastUsed = Date.now()
  }
}

async function handle(api, ext, action, body) {
  // api 形态为 `cat:node`；具体源信息在 ext 里（每个站点一份）
  const desc = parseDescriptor(ext)
  return handleAction(desc, action, body)
}

/* 导入入口：读取 .js.md5 → 下载校验 index.js / index.config.js → 启动 Worker →
 * 请求 bundle 的 /config → 返回展开后的站点表。 */
async function importSource(rawUrl) {
  const url = String(rawUrl || '').trim()
  const urls = deriveCatUrls(url)
  let md5 = ''
  let configMd5 = ''
  try {
    const r1 = await httpFetchBuffer(urls.selfUrl, { timeoutMs: IMPORT_HTTP_TIMEOUT_MS, maxBytes: 4096, userAgent: 'catpaw-shell/1.0' })
    md5 = normalizeMd5Text(r1.body, urls.selfUrl)
    const r2 = await httpFetchBuffer(urls.configMd5Url, { timeoutMs: IMPORT_HTTP_TIMEOUT_MS, maxBytes: 4096, userAgent: 'catpaw-shell/1.0' })
    configMd5 = normalizeMd5Text(r2.body, urls.configMd5Url)
    await ensureSourceFiles({ sourceUrl: urls.selfUrl, md5, configMd5 }, true)
  } catch (e) {
    throw new Error('猫源下载/校验失败：' + String((e && e.message) || e))
  }
  const entry = await ensureRecord({ sourceUrl: urls.selfUrl, md5, configMd5 })
  entry.lastUsed = Date.now()
  const reqId = 'config-' + Date.now() + '-' + (++reqSeq)
  let res
  try {
    res = await requestCatJson(entry.port, entry.controlPort, 'GET', '/config', null, 20000, reqId)
  } catch (e) {
    throw new Error('读取猫源 /config 失败：' + String((e && e.message) || e))
  }
  const cfg = res.obj && typeof res.obj === 'object' ? res.obj : {}
  const video = cfg.video && typeof cfg.video === 'object' ? cfg.video : {}
  const rawSites = Array.isArray(video.sites) ? video.sites : (Array.isArray(cfg.sites) ? cfg.sites : [])
  const sites = []
  for (const s of rawSites) {
    if (!s || typeof s !== 'object') continue
    if (s.enable === false) continue
    const route = String(s.api || '').trim()
    if (!route) continue
    const item = {
      key: String(s.key || route),
      name: String(s.name || s.key || route),
      type: Number(s.type || 3) || 3,
      api: route,
    }
    for (const k of ['searchable', 'quickSearch', 'filterable', 'changeable', 'playerType', 'style']) {
      if (s[k] !== undefined && s[k] !== null) item[k] = s[k]
    }
    if (s.ext !== undefined && s.ext !== null) item.ext = s.ext
    sites.push(item)
  }
  if (!sites.length) throw new Error('猫源 /config 没有返回任何启用站点')
  return {
    ok: true,
    url: urls.selfUrl,
    md5,
    configMd5,
    sourceId: entry.sourceId,
    sites,
    count: sites.length,
  }
}

function hasPort(port) {
  const p = String(port || '')
  if (!p) return false
  for (const rec of records.values()) {
    if (rec.ready && String(rec.port || '') === p) return true
  }
  return false
}

/** 播放代理每取一片都轻触一下：让正在播放的源成为 LRU 最新，别被新源动作挤掉。 */
function touchPort(port) {
  const p = String(port || '')
  if (!p) return false
  for (const rec of records.values()) {
    if (rec.ready && String(rec.port || '') === p) {
      rec.lastUsed = Date.now()
      return true
    }
  }
  return false
}

async function shutdown() {
  for (const rec of Array.from(records.values())) {
    try { if (rec.worker) rec.worker.terminate() } catch (_) { /* ignore */ }
  }
  records.clear()
}

module.exports = {
  handle,
  importSource,
  shutdown,
  hasPort,
  touchPort,
  // 供测试/诊断
  _internal: {
    deriveCatUrls,
    normalizeMd5Text,
    rewriteMediaUrl,
    rewritePlayUrl,
    normalizePlayResult,
    sourcePaths,
    DATA_DIR,
    ACTION_TIMEOUT_MS,
  },
}