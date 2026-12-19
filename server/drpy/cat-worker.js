'use strict'

/*
 * 猫源（猫爪 / 猫影视 / xiugou-tv `.js.md5` 配置源）Worker 运行壳。
 *
 * 一个 Worker 线程承载一个猫源版本：隔离全局变量、监听端口与未捕获异常，
 * 不污染 drpy 主进程（同步 HTTP 池、弹幕等）。
 *
 * 与宿主的分工：
 *   - cat-engine.js 负责下载/校验 index.js、index.config.js、启动/回收 Worker；
 *   - 本文件只负责把猫源 bundle 启动成一个只监听 127.0.0.1 临时端口的服务，
 *     并通过 control server 提供 messageToDart（profile 持久化、openWeb 事件）。
 *   - Worker ready 后，cat-engine 直接向 bundle 的 /spider/... 端口发请求。
 */

const fs = require('node:fs')
const path = require('node:path')
const http = require('node:http')
const https = require('node:https')
const net = require('node:net')
const os = require('node:os')
const crypto = require('node:crypto')
const { AsyncLocalStorage } = require('node:async_hooks')
const { parentPort, workerData } = require('node:worker_threads')

const DATA = workerData || {}
const stateDir = String(DATA.stateDir || '')
const cacheDir = String(DATA.cacheDir || '')
const bundleFile = String(DATA.bundleFile || '')
const configFile = String(DATA.configFile || '')

const origNetListen = net.Server.prototype.listen
const requestContext = new AsyncLocalStorage()
let reqSeq = 0
let controlPort = 0
let catServer = null
let profile = loadProfile()
let plugin = null

function post(msg) {
  try { parentPort.postMessage(msg) } catch (_) { /* ignore */ }
}

function readProfile() {
  try {
    const raw = fs.readFileSync(path.join(stateDir, 'host-profile.json'), 'utf8')
    const obj = JSON.parse(raw)
    return obj && typeof obj === 'object' ? obj : {}
  } catch (_) {
    return {}
  }
}

function loadProfile() {
  try { fs.mkdirSync(stateDir, { recursive: true }) } catch (_) { /* ignore */ }
  return readProfile()
}

function saveProfile(obj) {
  try {
    fs.mkdirSync(stateDir, { recursive: true })
    const tmp = path.join(stateDir, 'host-profile.json.tmp')
    fs.writeFileSync(tmp, JSON.stringify(obj && typeof obj === 'object' ? obj : {}))
    fs.renameSync(tmp, path.join(stateDir, 'host-profile.json'))
  } catch (_) { /* ignore */ }
}

function json(res, code, obj) {
  try {
    const s = JSON.stringify(obj)
    res.writeHead(code, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(s),
    })
    res.end(s)
  } catch (_) {
    try { res.destroy() } catch (__) { /* ignore */ }
  }
}

function readReq(req, limit) {
  return new Promise((resolve, reject) => {
    let size = 0
    const chunks = []
    req.on('data', (c) => {
      size += c.length
      if (size > (limit || 4 * 1024 * 1024)) {
        reject(new Error('body too large'))
        try { req.destroy() } catch (_) { /* ignore */ }
        return
      }
      chunks.push(c)
    })
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    req.on('error', reject)
  })
}

/* 事件按请求 ID 收集：messageToDart 是在另一条 HTTP 请求里进来的，
 * 靠 http.request 钩子把当前 AsyncLocalStorage 里的 requestId 带过去。 */
const events = new Map()
function addEvent(reqId, ev) {
  const id = String(reqId || '')
  if (!id) return
  const list = events.get(id) || []
  list.push(Object.assign({ at: Date.now() }, ev))
  events.set(id, list)
  if (events.size > 256) {
    const now = Date.now()
    for (const [k, v] of events) {
      if (!v.length || now - v[v.length - 1].at > 120000) events.delete(k)
    }
    while (events.size > 256) {
      const first = events.keys().next().value
      if (first === undefined) break
      events.delete(first)
    }
  }
}

function startControlServer() {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1')
    if (req.method === 'GET' && u.pathname === '/events') {
      const id = String(u.searchParams.get('id') || '')
      const arr = events.get(id) || []
      events.delete(id)
      return json(res, 200, { events: arr })
    }
    if (req.method === 'POST' && u.pathname === '/msg') {
      let body
      try {
        const raw = await readReq(req, 8 * 1024 * 1024)
        body = raw ? JSON.parse(raw) : {}
      } catch (e) {
        return json(res, 200, { success: false, code: -1, message: 'bad message body' })
      }
      const action = String((body && body.action) || '')
      const opt = body && body.opt
      const reqId = String(req.headers['x-meow-cat-request'] || '')
      if (action === 'queryProfile') {
        profile = readProfile()
        return json(res, 200, profile && typeof profile === 'object' ? profile : {})
      }
      if (action === 'saveProfile') {
        // opt 就是持久化对象（含猫源自己的 profile 字段/更新时间）；原样存
        profile = opt && typeof opt === 'object' ? opt : {}
        saveProfile(profile)
        return json(res, 200, { success: true, code: 0 })
      }
      if (action === 'openInternalWebview' || action === 'openWebview') {
        const url = String((opt && (opt.url || opt.Url)) || '')
        if (/^https?:\/\//i.test(url)) addEvent(reqId, { type: 'openWeb', url })
        return json(res, 200, { success: true, code: 0 })
      }
      if (action === 'toast' || action === 'showToast') {
        const text = typeof opt === 'string' ? opt : String((opt && (opt.message || opt.msg || opt.text)) || '')
        if (text) addEvent(reqId, { type: 'toast', message: text })
        return json(res, 200, { success: true, code: 0 })
      }
      if (action === 'getPlayInfo') {
        // 猫源会尝试把播放信息推给端上做自动弹幕；猫窝已有自己的弹幕链路，
        // 这里返回空信息让它直接跳过（避免它再走其他端专属分支）。
        return json(res, 200, { success: true, code: 0, title: '', episodeName: '', fileName: '', flag: '' })
      }
      return json(res, 200, { success: false, code: -1, message: 'unsupported action: ' + action })
    }
    return json(res, 404, { success: false, code: -1 })
  })
  return new Promise((resolve, reject) => {
    srv.once('error', reject)
    origNetListen.call(srv, { port: 0, host: '127.0.0.1', exclusive: true }, () => {
      const a = srv.address()
      controlPort = a && typeof a === 'object' ? a.port : 0
      resolve(srv)
    })
  })
}

/* axios 的 node adapter 走 http.request：给发往 control server 的 /msg 请求
 * 补上当前正在执行的猫源动作 requestId，control server 才能把事件归属到这次调用。 */
function installHttpHook() {
  const origRequest = http.request
  const origGet = http.get
  function pathOf(args) {
    const first = args[0]
    try {
      if (typeof first === 'string') return new URL(first, 'http://127.0.0.1').pathname
      if (first instanceof URL) return first.pathname
      if (first && typeof first === 'object') {
        if (first.path) return String(first.path).split('?')[0]
        if (first.href) return new URL(String(first.href)).pathname
      }
    } catch (_) { /* ignore */ }
    return ''
  }
  function inject(args) {
    const rid = requestContext.getStore()
    if (!rid) return
    if (pathOf(args) !== '/msg') return
    const first = args[0]
    if (typeof first === 'string' || first instanceof URL) {
      const opts = args[1]
      if (opts && typeof opts === 'object') {
        opts.headers = Object.assign({}, opts.headers || {}, { 'x-meow-cat-request': String(rid) })
      }
    } else if (first && typeof first === 'object') {
      first.headers = Object.assign({}, first.headers || {}, { 'x-meow-cat-request': String(rid) })
    }
  }
  http.request = function (...args) {
    try { inject(args) } catch (_) { /* ignore */ }
    return origRequest.apply(this, args)
  }
  http.get = function (...args) {
    try { inject(args) } catch (_) { /* ignore */ }
    return origGet.apply(this, args)
  }
}

function installIsolationHooks() {
  // 进程级 chdir 在 Worker 里不可用；覆盖 cwd 让 bundle 的数据目录落到源自己的状态目录
  try {
    if (stateDir) {
      process.cwd = () => stateDir
    }
  } catch (_) { /* ignore */ }
  // 不暴露宿主真实网卡信息：猫源生成的本机配置/二维码地址统一按回环地址计算
  try {
    os.networkInterfaces = () => ({
      lo: [{
        address: '127.0.0.1',
        netmask: '255.0.0.0',
        family: 'IPv4',
        mac: '00:00:00:00:00:00',
        internal: true,
        cidr: '127.0.0.1/8',
      }],
    })
  } catch (_) { /* ignore */ }
  // 除控制服务外，bundle 内任何 server 都只允许绑定回环
  net.Server.prototype.listen = function (...args) {
    try {
      const first = args[0]
      if (first && typeof first === 'object' && !Array.isArray(first)) {
        if (!first.host) args[0] = Object.assign({}, first, { host: '127.0.0.1' })
      }
    } catch (_) { /* ignore */ }
    return origNetListen.apply(this, args)
  }
  // 屏蔽 bundle 大量 console 日志（真身启动会打印很长的站点配置）
  const noop = () => {}
  try {
    const con = globalThis.console
    if (con) {
      con.log = noop
      con.info = noop
      con.warn = noop
      con.error = noop
      con.debug = noop
      con.trace = noop
    }
  } catch (_) { /* ignore */ }
  try {
    if (process.stdout && typeof process.stdout.write === 'function') {
      process.stdout.write = () => true
    }
    if (process.stderr && typeof process.stderr.write === 'function') {
      process.stderr.write = () => true
    }
  } catch (_) { /* ignore */ }
}

function installCatServerFactory() {
  globalThis.catServerFactory = function factory(handler) {
    const s = http.createServer(function (req, res) {
      const rid = String(req.headers['x-meow-cat-request'] || ('auto-' + (++reqSeq)))
      requestContext.run(rid, () => {
        try {
          handler(req, res)
        } catch (e) {
          try {
            res.statusCode = 500
            res.setHeader('Content-Type', 'application/json; charset=utf-8')
            res.end(JSON.stringify({ code: -1, msg: String((e && e.message) || e) }))
          } catch (_) { /* ignore */ }
        }
      })
    })
    // Fastify 会让 server.listen({port, host})；这里忽略端口/主机，固定随机回环端口
    s.listen = function (...args) {
      const cb = args.find((x) => typeof x === 'function')
      const next = [{ port: 0, host: '127.0.0.1', exclusive: true }]
      if (cb) next.push(cb)
      return origNetListen.apply(s, next)
    }
    catServer = s
    return s
  }
}

function waitForListening(server, timeoutMs) {
  return new Promise((resolve, reject) => {
    if (!server) return reject(new Error('猫源 bundle 没有创建 HTTP 服务'))
    if (server.listening) {
      const a = server.address()
      return resolve(a && typeof a === 'object' ? a.port : 0)
    }
    let done = false
    const timer = setTimeout(() => {
      if (done) return
      done = true
      reject(new Error('猫源服务监听超时'))
    }, timeoutMs || 15000)
    if (typeof timer.unref === 'function') timer.unref()
    const finish = (err, port) => {
      if (done) return
      done = true
      clearTimeout(timer)
      if (err) reject(err)
      else resolve(port)
    }
    server.once('listening', () => {
      const a = server.address()
      finish(null, a && typeof a === 'object' ? a.port : 0)
    })
    server.once('error', (e) => finish(e || new Error('listen failed')))
  })
}

async function boot() {
  if (!bundleFile || !configFile) throw new Error('猫源 Worker 缺少 bundleFile/configFile')
  fs.mkdirSync(stateDir, { recursive: true })
  fs.mkdirSync(cacheDir, { recursive: true })
  // 环境要在 require bundle 之前设好：bundle 可能在模块初始化阶段读取
  process.env.CATPAW_CACHE_DIR = cacheDir
  process.env.CATVOD_DISABLE_AUTOSTART = '1'
  process.env.HOST = '127.0.0.1'
  process.env.PORT = '0'
  process.env.DEV_HTTP_PORT = '0'
  process.env.NODE_ENV = 'production'

  const control = await startControlServer()
  globalThis.catDartServerPort = () => controlPort
  installIsolationHooks()
  installHttpHook()
  installCatServerFactory()

  // 用 require 加载校验过的本地下发文件；真实 bundle 由引导壳按远程配置下载到 cacheDir
  const cfgMod = require(configFile)
  const clientConfig = cfgMod && cfgMod.default && typeof cfgMod.default === 'object'
    ? cfgMod.default
    : (cfgMod && typeof cfgMod === 'object' ? cfgMod : {})
  plugin = require(bundleFile)
  if (!plugin || typeof plugin.start !== 'function') {
    throw new Error('猫源 index.js 未导出 start()')
  }
  await plugin.start(Object.assign({}, clientConfig, { debug: false }))
  const port = await waitForListening(catServer, 15000)
  if (!port) throw new Error('猫源服务没有获得可用端口')
  post({ type: 'ready', port, controlPort })
  return { port, controlPort }
}

try {
  installIsolationHooks()
  boot().catch((e) => {
    post({ type: 'error', message: String((e && e.message) || e), stack: String((e && e.stack) || '') })
    try { if (catServer) catServer.close() } catch (_) { /* ignore */ }
    // 让 Worker 自行退出；cat-engine 会收到 exit 并清理缓存记录
    setTimeout(() => { try { process.exit(1) } catch (_) { /* ignore */ } }, 20)
  })
  process.on('unhandledRejection', (e) => {
    // 猫源后台任务偶尔 reject 不该把整个源 Worker 带走
    try { post({ type: 'warn', message: String((e && e.message) || e) }) } catch (_) { /* ignore */ }
  })
  process.on('uncaughtException', (e) => {
    post({ type: 'fatal', message: String((e && e.message) || e) })
    try { process.exit(1) } catch (_) { /* ignore */ }
  })
} catch (e) {
  post({ type: 'error', message: String((e && e.message) || e), stack: String((e && e.stack) || '') })
}

// 保存给调试/未来优雅停机使用（保持引用，避免 lint 误判）
module.exports = { get port() { return controlPort }, get stateDir() { return stateDir } }