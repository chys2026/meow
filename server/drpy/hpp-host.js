// HPP 1.0 宿主原语（hpp-engine 专用）
//
// HPP（HGhub Plugin Protocol）插件是单文件 ES 模块：
//   export const meta = {...}
//   export default function (hg) { return { home, catalog, search, media, ... } }
//
// 本文件只做"宿主能力"这一层（hg.*），动作映射在 hpp-engine.js。
//
// ★ 安全边界（如实记录，与 hgx-host 同口径）：
//   插件代码跑在 vm 上下文里，语法上看不到 require/process/Buffer，但 **vm 不是
//   安全沙箱**。HPP 生态的信任前提是"源可信度 = 源来源可信度"。
//
// ★ 与 hgx-host 的关键差别：
//   · hgx 的 host.* 是同步的；HPP 的 hg.* 是 Promise 形态（插件 await 它）
//   · HPP 的 http.fetch 是完整请求对象（method/query/body/responseType/retry…）
//   · HPP 的 html.parse 返回带方法的节点（select/first/text/attr…），不是裸数组

'use strict'

const fs = require('fs')
const path = require('path')
const net = require('net')
const nodeCrypto = require('crypto')
const { parseHTML } = require('linkedom')
const { syncRequest } = require('./sync-http')

/** 单次响应上限（协议默认 2 MiB，最大 8 MiB） */
const MAX_RESPONSE_BYTES = 2 * 1024 * 1024
const MAX_RESPONSE_BYTES_HARD = 8 * 1024 * 1024
/** 单次 fetch 的硬上限（见下） */
const FETCH_TIMEOUT_MAX = 6000
/**
 * ★ 为什么 fetch 的 timeoutMs 上限是 6 秒而不是协议默认的 15 秒：
 *   后端 callScriptRuntime 的 SCRIPT_RUNTIME_TIMEOUT_MS 是 8 秒，宿主侧同步
 *   HTTP 不可中断（阻塞在 C 里）。给 15 秒只会让后端先超时、用户看到笼统的
 *   "运行时超时"，不如引擎先掐掉、回一条可读原因。
 */
const HOST_VERSION = '1.0.0'
const PROTOCOL_VERSION = '1.0.0'

/** 测试与内网部署用：允许 http 源（默认只认 https） */
const ALLOW_HTTP = (process.env.HPP_ALLOW_HTTP || '').trim() === '1'
/** 测试与内网部署用：允许私网地址（默认拒绝） */
const ALLOW_PRIVATE = (process.env.HPP_ALLOW_PRIVATE || '').trim() === '1'

/** 私网 / 保留地址判定：SSRF 的第一道闸（与 hgx-host 同一张表） */
function isPrivateHost(hostname) {
  const h = String(hostname || '').toLowerCase().replace(/^\[|\]$/g, '')
  if (!h) return true
  if (h === 'localhost' || h.endsWith('.localhost')) return true
  if (h.endsWith('.local') || h.endsWith('.internal')) return true
  if (net.isIP(h) === 4) {
    const p = h.split('.').map(Number)
    if (p[0] === 10 || p[0] === 127 || p[0] === 0) return true
    if (p[0] === 169 && p[1] === 254) return true
    if (p[0] === 172 && p[1] >= 16 && p[1] <= 31) return true
    if (p[0] === 192 && p[1] === 168) return true
    if (p[0] === 100 && p[1] >= 64 && p[1] <= 127) return true
    return false
  }
  if (net.isIP(h) === 6) {
    if (h === '::1' || h === '::') return true
    if (/^f[cd][0-9a-f]{2}:/.test(h)) return true
    if (/^fe[89ab][0-9a-f]:/.test(h)) return true
    return false
  }
  return false
}

/** 错误码表：retryable 缺省按协议表推断 */
const RETRYABLE = {
  AUTH_REQUIRED: false,
  AUTH_INVALID: false,
  AUTH_EXPIRED: false,
  NOT_FOUND: false,
  CONTENT_LOCKED: false,
  RATE_LIMITED: true,
  UPSTREAM_ERROR: true,
  UPSTREAM_CHANGED: false,
  INTERACTION_REQUIRED: false,
  NETWORK: true,
  TIMEOUT: true,
  CANCELLED: false,
  INVALID_ARGUMENT: false,
  STORAGE_FULL: false,
  UNSUPPORTED: false,
  INTERNAL: true,
}

class PluginError extends Error {
  constructor(code, message, options) {
    super(message || code || 'INTERNAL')
    this.name = 'PluginError'
    this.code = String(code || 'INTERNAL')
    if (!Object.prototype.hasOwnProperty.call(RETRYABLE, this.code)) this.code = 'INTERNAL'
    const o = options || {}
    this.retryable = o.retryable !== undefined ? !!o.retryable : RETRYABLE[this.code]
    this.retryAfterSec = o.retryAfterSec
    this.details = o.details
  }
}

/** 把任意入参转成 Buffer（Uint8Array / string） */
function toBuf(v) {
  if (Buffer.isBuffer(v)) return v
  if (typeof v === 'string') return Buffer.from(v, 'utf8')
  if (v instanceof Uint8Array) return Buffer.from(v.buffer, v.byteOffset, v.byteLength)
  if (v == null) return Buffer.alloc(0)
  return Buffer.from(String(v), 'utf8')
}

/** 输出 Uint8Array（插件侧拿到的就是普通 TypedArray） */
function toU8(buf) {
  return new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength)
}

function sleepSync(ms) {
  try {
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, Math.max(0, ms))
  } catch (_) {
    /* 极老环境无 Atomics：跳过退避 */
  }
}

// ───────────────────────────────────────────── cookie 罐

function safeName(id) {
  return String(id || '').replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 128) || 'plugin'
}

function makeJar(id, stateDir) {
  const file = path.join(stateDir, safeName(id) + '.cookies.json')
  let list = []
  try {
    if (fs.existsSync(file)) {
      const p = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (Array.isArray(p)) list = p
    }
  } catch (_) { /* 读失败按空 */ }

  function save() {
    try {
      fs.mkdirSync(stateDir, { recursive: true })
      fs.writeFileSync(file, JSON.stringify(list), 'utf8')
    } catch (_) { /* 持久化失败不阻断请求 */ }
  }

  function domainMatch(host, c) {
    const d = String(c.domain || '').toLowerCase().replace(/^\./, '')
    if (!d) return false
    if (c.hostOnly) return host === d
    return host === d || host.endsWith('.' + d)
  }

  function pathMatch(pathname, c) {
    const p = c.path || '/'
    if (pathname === p) return true
    return pathname.startsWith(p.endsWith('/') ? p : p + '/')
  }

  function alive(c) {
    return !c.expiresAt || Number(c.expiresAt) > Date.now()
  }

  function matches(url) {
    let u
    try { u = new URL(url) } catch (_) { return [] }
    const host = u.hostname.toLowerCase()
    const pathname = u.pathname || '/'
    return list.filter((c) => domainMatch(host, c) && pathMatch(pathname, c) && alive(c) &&
      (!c.secure || u.protocol === 'https:'))
  }

  return {
    get(url) {
      return matches(url).map((c) => ({
        name: c.name, value: c.value,
        domain: c.domain, path: c.path, hostOnly: !!c.hostOnly,
        expiresAt: c.expiresAt, secure: !!c.secure, httpOnly: !!c.httpOnly,
      }))
    },
    set(url, cookie) {
      let u
      try { u = new URL(url) } catch (_) { throw new PluginError('INVALID_ARGUMENT', 'cookie url 不合法') }
      const c = cookie || {}
      if (!c.name) throw new PluginError('INVALID_ARGUMENT', 'cookie.name 缺失')
      const host = u.hostname.toLowerCase()
      const entry = {
        name: String(c.name), value: String(c.value == null ? '' : c.value),
        domain: c.domain ? String(c.domain).toLowerCase() : host,
        hostOnly: c.domain ? !!c.hostOnly : true,
        path: c.path || '/',
        expiresAt: c.expiresAt,
        secure: !!c.secure, httpOnly: !!c.httpOnly,
      }
      list = list.filter((x) => !(x.name === entry.name && x.domain === entry.domain && x.path === entry.path))
      list.push(entry)
      save()
    },
    clear(url) {
      if (!url) { list = []; save(); return }
      let u
      try { u = new URL(url) } catch (_) { return }
      const host = u.hostname.toLowerCase()
      const pathname = u.pathname || '/'
      list = list.filter((c) => !(domainMatch(host, c) && pathMatch(pathname, c)))
      save()
    },
    headerFor(url) {
      const m = matches(url)
      if (!m.length) return ''
      return m.map((c) => c.name + '=' + c.value).join('; ')
    },
    storeSetCookie(url, setCookies) {
      for (const raw of setCookies || []) {
        try {
          const parts = String(raw).split(';')
          const nv = parts.shift()
          const eq = nv.indexOf('=')
          if (eq <= 0) continue
          const name = nv.slice(0, eq).trim()
          const value = nv.slice(eq + 1).trim()
          const c = { name, value }
          let host
          try { host = new URL(url).hostname.toLowerCase() } catch (_) { host = '' }
          c.domain = host
          c.hostOnly = true
          c.path = '/'
          for (const p of parts) {
            const s = p.trim()
            const i = s.indexOf('=')
            const k = (i < 0 ? s : s.slice(0, i)).trim().toLowerCase()
            const v = i < 0 ? '' : s.slice(i + 1).trim()
            if (k === 'domain' && v) { c.domain = v.replace(/^\./, '').toLowerCase(); c.hostOnly = false }
            else if (k === 'path' && v) c.path = v
            else if (k === 'expires') { const t = Date.parse(v); if (Number.isFinite(t)) c.expiresAt = t }
            else if (k === 'max-age') { const n = parseInt(v, 10); if (Number.isFinite(n)) c.expiresAt = Date.now() + n * 1000 }
            else if (k === 'secure') c.secure = true
            else if (k === 'httponly') c.httpOnly = true
          }
          list = list.filter((x) => !(x.name === c.name && x.domain === c.domain && x.path === c.path))
          list.push(c)
        } catch (_) { /* 单条坏 cookie 跳过 */ }
      }
      save()
    },
  }
}

// ───────────────────────────────────────────── storage

function makeStorage(id, stateDir) {
  const file = path.join(stateDir, safeName(id) + '.storage.json')
  let data = {}
  try {
    if (fs.existsSync(file)) {
      const p = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (p && typeof p === 'object' && !Array.isArray(p)) data = p
    }
  } catch (e) {
    console.warn('[hpp] storage 读取失败，按空处理 ' + file + ': ' + (e && e.message))
  }

  function flush() {
    try {
      fs.mkdirSync(stateDir, { recursive: true })
      const tmp = file + '.' + process.pid + '.' + Date.now() + '.tmp'
      fs.writeFileSync(tmp, JSON.stringify(data), 'utf8')
      fs.renameSync(tmp, file)
    } catch (e) {
      throw new PluginError('STORAGE_FULL', 'storage 写入失败：' + ((e && e.message) || e))
    }
  }

  function sizeOf(v) {
    try { return Buffer.byteLength(JSON.stringify(v), 'utf8') } catch (_) { return 0 }
  }

  return {
    async get(key) {
      const k = String(key == null ? '' : key)
      const e = data[k]
      if (!e) return undefined
      if (e.exp && Date.now() > e.exp) { delete data[k]; flush(); return undefined }
      return e.v
    },
    async set(key, value, options) {
      const k = String(key == null ? '' : key)
      if (!k) throw new PluginError('INVALID_ARGUMENT', 'storage key 不能为空')
      if (Buffer.byteLength(k, 'utf8') > 256) throw new PluginError('INVALID_ARGUMENT', 'storage key 超过 256 字节')
      const sz = sizeOf(value)
      if (sz > 256 * 1024) throw new PluginError('STORAGE_FULL', 'storage 单值超过 256 KiB')
      data[k] = { v: value, exp: options && options.ttlSec ? Date.now() + Number(options.ttlSec) * 1000 : 0 }
      flush()
    },
    async delete(key) {
      const k = String(key == null ? '' : key)
      if (Object.prototype.hasOwnProperty.call(data, k)) { delete data[k]; flush() }
    },
    async keys(prefix) {
      const p = prefix == null ? '' : String(prefix)
      return Object.keys(data).filter((k) => !p || k.startsWith(p))
    },
    async clear() { data = {}; flush() },
  }
}

// ───────────────────────────────────────────── crypto

function aesParams(p) {
  const key = toBuf(p.key)
  if (![16, 24, 32].includes(key.length)) throw new PluginError('INVALID_ARGUMENT', 'AES key 必须是 16/24/32 字节')
  const mode = String(p.mode || 'cbc').toLowerCase()
  if (!['cbc', 'ecb', 'ctr', 'gcm'].includes(mode)) throw new PluginError('INVALID_ARGUMENT', '不支持的 AES 模式：' + mode)
  const iv = p.iv != null ? toBuf(p.iv) : null
  if (mode === 'cbc' || mode === 'ctr') {
    if (!iv || iv.length !== 16) throw new PluginError('INVALID_ARGUMENT', mode + ' 需要 16 字节 IV')
  }
  if (mode === 'gcm' && (!iv || iv.length !== 12)) throw new PluginError('INVALID_ARGUMENT', 'gcm 需要 12 字节 IV')
  const padding = p.padding === 'none' ? 'none' : 'pkcs7'
  return { key, mode, iv, padding, aad: p.aad != null ? toBuf(p.aad) : null }
}

function makeCrypto() {
  return {
    digest(algorithm, data) {
      const alg = String(algorithm || '').toLowerCase()
      if (!['md5', 'sha1', 'sha256', 'sha512'].includes(alg)) throw new PluginError('INVALID_ARGUMENT', '不支持的摘要算法：' + algorithm)
      return toU8(nodeCrypto.createHash(alg).update(toBuf(data)).digest())
    },
    hmac(algorithm, key, data) {
      const alg = String(algorithm || '').toLowerCase()
      if (!['md5', 'sha1', 'sha256', 'sha512'].includes(alg)) throw new PluginError('INVALID_ARGUMENT', '不支持的摘要算法：' + algorithm)
      return toU8(nodeCrypto.createHmac(alg, toBuf(key)).update(toBuf(data)).digest())
    },
    aesEncrypt(params, data) {
      const p = aesParams(params || {})
      const alg = 'aes-' + (p.key.length * 8) + '-' + p.mode
      const c = p.mode === 'ecb' ? nodeCrypto.createCipheriv(alg, p.key, null) : nodeCrypto.createCipheriv(alg, p.key, p.iv)
      if (p.mode === 'gcm' && p.aad) c.setAAD(p.aad)
      if (p.padding === 'none' && (p.mode === 'cbc' || p.mode === 'ecb')) c.setAutoPadding(false)
      const enc = Buffer.concat([c.update(toBuf(data)), c.final()])
      if (p.mode === 'gcm') return toU8(Buffer.concat([enc, c.getAuthTag()]))
      return toU8(enc)
    },
    aesDecrypt(params, data) {
      const p = aesParams(params || {})
      const alg = 'aes-' + (p.key.length * 8) + '-' + p.mode
      const buf = toBuf(data)
      if (p.mode === 'gcm') {
        if (buf.length < 16) throw new PluginError('INVALID_ARGUMENT', 'gcm 密文缺少认证标签')
        const ct = buf.subarray(0, buf.length - 16)
        const tag = buf.subarray(buf.length - 16)
        const d = nodeCrypto.createDecipheriv(alg, p.key, p.iv)
        if (p.aad) d.setAAD(p.aad)
        d.setAuthTag(tag)
        return toU8(Buffer.concat([d.update(ct), d.final()]))
      }
      const d = p.mode === 'ecb' ? nodeCrypto.createDecipheriv(alg, p.key, null) : nodeCrypto.createDecipheriv(alg, p.key, p.iv)
      if (p.padding === 'none' && (p.mode === 'cbc' || p.mode === 'ecb')) d.setAutoPadding(false)
      return toU8(Buffer.concat([d.update(buf), d.final()]))
    },
    rsaEncrypt(params, data) {
      const p = params || {}
      const pub = String(p.publicKey || '')
      if (!/-----BEGIN (RSA )?PUBLIC KEY-----/.test(pub)) throw new PluginError('INVALID_ARGUMENT', 'publicKey 必须是公钥 PEM')
      const padName = String(p.padding || 'pkcs1')
      let padding = nodeCrypto.constants.RSA_PKCS1_PADDING
      const opts = { key: pub, padding }
      if (padName === 'oaep-sha1') { opts.padding = nodeCrypto.constants.RSA_PKCS1_OAEP_PADDING; opts.oaepHash = 'sha1' }
      else if (padName === 'oaep-sha256') { opts.padding = nodeCrypto.constants.RSA_PKCS1_OAEP_PADDING; opts.oaepHash = 'sha256' }
      else if (padName !== 'pkcs1') throw new PluginError('INVALID_ARGUMENT', '不支持的 RSA 填充：' + padName)
      try {
        return toU8(nodeCrypto.publicEncrypt(opts, toBuf(data)))
      } catch (e) {
        throw new PluginError('INVALID_ARGUMENT', 'RSA 加密失败：' + ((e && e.message) || e))
      }
    },
    randomBytes(length) {
      const n = Math.max(1, Math.min(Number(length) || 16, 65536))
      return toU8(nodeCrypto.randomBytes(n))
    },
    randomUUID() {
      return nodeCrypto.randomUUID()
    },
  }
}

// ───────────────────────────────────────────── codec

function b64UrlSafe(s) {
  return s.replace(/\+/g, '-').replace(/\//g, '_')
}

function makeCodec() {
  return {
    base64Encode(data, options) {
      let s = toBuf(data).toString('base64')
      if (options && options.urlSafe) s = b64UrlSafe(s)
      if (options && options.pad === false) s = s.replace(/=+$/, '')
      return s
    },
    base64Decode(text) {
      const s = String(text == null ? '' : text).replace(/-/g, '+').replace(/_/g, '/').replace(/\s+/g, '')
      return toU8(Buffer.from(s, 'base64'))
    },
    hexEncode(data) { return toBuf(data).toString('hex') },
    hexDecode(text) { return toU8(Buffer.from(String(text == null ? '' : text), 'hex')) },
    utf8Encode(text) { return toU8(Buffer.from(String(text == null ? '' : text), 'utf8')) },
    utf8Decode(data) { return toBuf(data).toString('utf8') },
    decodeText(data, charset) {
      const cs = String(charset || 'utf-8')
      try {
        return new TextDecoder(cs).decode(toBuf(data))
      } catch (_) {
        return toBuf(data).toString('utf8')
      }
    },
  }
}

// ───────────────────────────────────────────── html

/** linkedom 节点 → 协议要求的 HtmlNode（方法形态，不是属性） */
function wrapNode(node) {
  if (!node) return null
  const tagOf = () => {
    try {
      if (node.nodeType === 9) return '#document'
      const t = node.tagName || node.nodeName || ''
      return String(t).toLowerCase()
    } catch (_) { return '' }
  }
  const wrapList = (list) => {
    const out = []
    for (let i = 0; i < (list ? list.length : 0); i++) out.push(wrapNode(list[i]))
    return out
  }
  return {
    get tag() { return tagOf() },
    select(selector) {
      try {
        return wrapList(node.querySelectorAll(String(selector)))
      } catch (e) {
        throw new PluginError('INVALID_ARGUMENT', 'CSS 选择器不合法：' + selector)
      }
    },
    first(selector) {
      try {
        return wrapNode(node.querySelector(String(selector)))
      } catch (e) {
        throw new PluginError('INVALID_ARGUMENT', 'CSS 选择器不合法：' + selector)
      }
    },
    text() {
      const t = String(node.textContent == null ? '' : node.textContent)
      return t.replace(/\s+/g, ' ').trim()
    },
    ownText() {
      let out = ''
      const kids = node.childNodes || []
      for (let i = 0; i < kids.length; i++) {
        const k = kids[i]
        if (k && k.nodeType === 3) out += String(k.nodeValue || k.textContent || '')
      }
      return out.replace(/\s+/g, ' ').trim()
    },
    attr(name) {
      try {
        const v = node.getAttribute ? node.getAttribute(String(name)) : null
        return v == null ? null : String(v)
      } catch (_) { return null }
    },
    attrs() {
      const out = {}
      try {
        const list = node.attributes || []
        for (let i = 0; i < list.length; i++) {
          const a = list[i]
          if (a && a.name) out[a.name] = String(a.value)
        }
      } catch (_) { /* ignore */ }
      return out
    },
    html() {
      try { return String(node.innerHTML == null ? '' : node.innerHTML) } catch (_) { return '' }
    },
    outerHtml() {
      try { return String(node.outerHTML == null ? '' : node.outerHTML) } catch (_) { return '' }
    },
    parent() {
      try { return wrapNode(node.parentNode || null) } catch (_) { return null }
    },
    children() {
      try { return wrapList(node.children || []) } catch (_) { return [] }
    },
  }
}

function makeHtml() {
  return {
    parse(html) {
      const s = String(html == null ? '' : html)
      if (Buffer.byteLength(s, 'utf8') > 8 * 1024 * 1024) {
        throw new PluginError('INVALID_ARGUMENT', 'html.parse 输入超过 8 MiB')
      }
      return wrapNode(parseHTML(s).document)
    },
  }
}

// ───────────────────────────────────────────── http

function headersToObj(h) {
  const out = {}
  try {
    for (const [k, v] of h.entries()) out[String(k).toLowerCase()] = String(v)
  } catch (_) { /* ignore */ }
  return out
}

function makeHttp(meta, jar, cacheStore, guard) {
  const allowInsecure = !!meta.allowInsecureHttp

  function assertUrl(raw) {
    let u
    try { u = new URL(String(raw)) } catch (_) { throw new PluginError('INVALID_ARGUMENT', 'url 不是合法地址') }
    if (u.username || u.password) throw new PluginError('INVALID_ARGUMENT', 'url 不允许带凭据')
    if (u.protocol !== 'https:' && !(allowInsecure && u.protocol === 'http:') && !ALLOW_HTTP) {
      throw new PluginError('INVALID_ARGUMENT', '只允许 https（' + u.protocol + '）')
    }
    if (!ALLOW_PRIVATE && isPrivateHost(u.hostname)) {
      throw new PluginError('NETWORK', '拒绝私网地址 ' + u.hostname)
    }
    return u
  }

  function buildUrl(req) {
    let u = assertUrl(req.url)
    if (req.query && typeof req.query === 'object') {
      const usp = new URLSearchParams()
      for (const k of Object.keys(req.query)) {
        const v = req.query[k]
        if (v === undefined || v === null) continue
        usp.append(k, String(v))
      }
      const qs = usp.toString()
      if (qs) u = new URL(u.toString() + (u.search ? '&' : '?') + qs)
    }
    return u
  }

  function buildBody(req, headers) {
    if (req.body === undefined || req.body === null) return undefined
    if (typeof req.body === 'string') return req.body
    if (req.body instanceof Uint8Array || Buffer.isBuffer(req.body)) return toBuf(req.body)
    if (typeof req.body === 'object') {
      if (Object.prototype.hasOwnProperty.call(req.body, 'json')) {
        if (!Object.keys(headers).some((k) => k.toLowerCase() === 'content-type')) {
          headers['Content-Type'] = 'application/json'
        }
        return JSON.stringify(req.body.json)
      }
      if (Object.prototype.hasOwnProperty.call(req.body, 'form')) {
        if (!Object.keys(headers).some((k) => k.toLowerCase() === 'content-type')) {
          headers['Content-Type'] = 'application/x-www-form-urlencoded'
        }
        const usp = new URLSearchParams()
        for (const k of Object.keys(req.body.form || {})) usp.append(k, String(req.body.form[k]))
        return usp.toString()
      }
    }
    return String(req.body)
  }

  function decode(buf, charset) {
    try {
      return new TextDecoder(charset || 'utf-8').decode(buf)
    } catch (_) {
      return buf.toString('utf8')
    }
  }

  return {
    async fetch(request) {
      const req = request && typeof request === 'object' ? request : {}
      const signal = req.signal
      if (signal && signal.aborted) throw new PluginError('CANCELLED', '调用已取消')
      /*
       * 动作预算：handle 的软 deadline（它到点后同一条被放弃的调用链不应继续打上游）。
       * 见 hpp-engine 的 doHome：getSections 超预算被放弃后，链还会在微任务里续跑。
       */
      if (guard && guard.deadlineAt && Date.now() > guard.deadlineAt) {
        throw new PluginError('CANCELLED', '调用已超时（动作预算）')
      }
      const u = buildUrl(req)
      const method = String(req.method || 'GET').toUpperCase()
      const headers = Object.assign({}, req.headers || {})
      if (!Object.keys(headers).some((k) => k.toLowerCase() === 'user-agent')) {
        headers['User-Agent'] = 'HGhub/' + HOST_VERSION
      }
      if (req.credentials !== 'omit') {
        const cookie = jar.headerFor(u.toString())
        if (cookie && !Object.keys(headers).some((k) => k.toLowerCase() === 'cookie')) headers['Cookie'] = cookie
      }
      const body = buildBody(req, headers)
      if ((method === 'GET' || method === 'HEAD') && body !== undefined) {
        throw new PluginError('INVALID_ARGUMENT', method + ' 不允许带请求体')
      }
      const timeoutMs = Math.max(1000, Math.min(Number(req.timeoutMs) || 15000, 30000, FETCH_TIMEOUT_MAX))
      const maxBytes = Math.max(1024, Math.min(Number(req.maxBytes) || MAX_RESPONSE_BYTES, MAX_RESPONSE_BYTES_HARD))
      const retry = Math.max(0, Math.min(Number(req.retry) || 0, 2))
      const responseType = String(req.responseType || 'text')
      const redirect = req.redirect === 'manual' ? 'manual' : 'follow'

      // 简单 GET 内存缓存（ttlSec）
      const cacheKey = req.cache && Number(req.cache.ttlSec) > 0 && method === 'GET'
        ? u.toString() + '|' + JSON.stringify(headers)
        : ''
      if (cacheKey) {
        const hit = cacheStore.get(cacheKey)
        if (hit && hit.exp > Date.now()) return Object.assign({}, hit.res, { fromCache: true })
      }

      let attempt = 0
      let lastErr = null
      for (;;) {
        if (signal && signal.aborted) throw new PluginError('CANCELLED', '调用已取消')
        try {
          const res = syncRequest(u.toString(), { method, headers, body, timeout: timeoutMs, redirect })
          const status = res.status || 0
          if (status >= 500 && attempt < retry) {
            attempt++
            sleepSync(attempt === 1 ? 400 : 1200)
            continue
          }
          const buf = res.buffer ? res.buffer() : Buffer.from('')
          if (buf.length > maxBytes) {
            throw new PluginError('UPSTREAM_ERROR', '响应 ' + buf.length + 'B 超过 maxBytes ' + maxBytes)
          }
          const setCookies = typeof res.headers.getSetCookie === 'function' ? res.headers.getSetCookie() : []
          if (req.credentials !== 'omit' && setCookies.length) jar.storeSetCookie(u.toString(), setCookies)
          const hdrs = headersToObj(res.headers)
          let data
          if (responseType === 'bytes') {
            data = toU8(buf)
          } else {
            const text = decode(buf, req.charset || undefined)
            if (responseType === 'json') {
              try { data = JSON.parse(text) } catch (_) {
                throw new PluginError('UPSTREAM_CHANGED', '响应不是合法 JSON')
              }
            } else data = text
          }
          const out = {
            status,
            ok: status >= 200 && status < 300,
            url: res.url || u.toString(),
            headers: hdrs,
            setCookies,
            data,
            fromCache: false,
          }
          if (cacheKey) cacheStore.set(cacheKey, { exp: Date.now() + Number(req.cache.ttlSec) * 1000, res: out })
          /*
           * ★ 让出一次事件循环再返回（2026-12-17 实测）。
           * 同步 HTTP 走 syncRequest 是阻塞的，整条 await 链全在微任务里跑 ——
           * setTimeout 的定时器（withTimeout 的超时预算）永远没机会触发，
           * 结果就是 HOME_BUDGET_MS 形同虚设、插件要等所有请求跑完才回。
           * setImmediate 让事件循环走一圈：定时器先到点，超时才会真的生效。
           */
          await new Promise((resolve) => setImmediate(resolve))
          return out
        } catch (e) {
          if (e instanceof PluginError) {
            if (e.code === 'UPSTREAM_CHANGED' || e.code === 'UPSTREAM_ERROR' || e.code === 'CANCELLED' || e.code === 'INVALID_ARGUMENT') throw e
          }
          lastErr = e
          if (attempt < retry) {
            attempt++
            sleepSync(attempt === 1 ? 400 : 1200)
            continue
          }
          const msg = String((e && e.message) || e)
          if (/timeout/i.test(msg)) throw new PluginError('TIMEOUT', '请求超时：' + u.host)
          throw new PluginError('NETWORK', '网络请求失败（' + u.host + '）：' + msg)
        }
      }
    },
  }
}

// ───────────────────────────────────────────── 宿主对象

function platformName() {
  const p = process.platform
  if (p === 'win32') return 'windows'
  if (p === 'darwin') return 'macos'
  if (p === 'linux') return 'linux'
  if (p === 'android') return 'android'
  return 'linux'
}

/**
 * 建一个插件的宿主对象 hg。
 *
 * @param {object} meta 插件 meta
 * @param {{stateDir:string, version?:string, features?:string[]}} opts
 */
function createHost(meta, opts) {
  const m = meta || {}
  const id = String(m.id || '')
  const stateDir = (opts && opts.stateDir) || process.env.HPPRT_STATE || path.join(process.cwd(), 'hpp-state')
  const appVersion = (opts && opts.version) || '0.0.0'

  const jar = makeJar(id, stateDir)
  const storage = makeStorage(id, stateDir)
  const cacheStore = new Map()
  const guard = (opts && opts.guard) || null
  const settingsDefaults = {}
  if (Array.isArray(m.settings)) {
    for (const s of m.settings) {
      if (s && s.key) settingsDefaults[s.key] = s.default
    }
  }

  const endpointState = { current: null }

  return {
    env: {
      protocol: PROTOCOL_VERSION,
      app: { name: 'meow', version: appVersion },
      plugin: { id, version: String(m.version || '') },
      platform: platformName(),
      locale: 'zh-CN',
      features: ['charset.legacy'],
      media: {
        codecs: ['h264'],
        formats: ['hls', 'progressive'],
      },
    },
    endpoint: {
      get current() { return endpointState.current },
      url(p) {
        if (!endpointState.current || !endpointState.current.url) {
          throw new PluginError('UNSUPPORTED', '当前没有可用线路')
        }
        const path = String(p == null ? '' : p)
        if (!path.startsWith('/') || path.startsWith('//')) {
          throw new PluginError('INVALID_ARGUMENT', 'endpoint.url 只接受以单个 / 开头的路径')
        }
        return String(endpointState.current.url).replace(/\/$/, '') + path
      },
    },
    http: makeHttp(m, jar, cacheStore, guard),
    cookies: {
      async get(params) { return jar.get((params && params.url) || '') },
      async set(params) { jar.set((params && params.url) || '', params && params.cookie) },
      async clear(params) { jar.clear(params && params.url) },
    },
    storage,
    crypto: makeCrypto(),
    codec: makeCodec(),
    html: makeHtml(),
    settings: {
      get(key) { return Object.prototype.hasOwnProperty.call(settingsDefaults, key) ? settingsDefaults[key] : undefined },
      getAll() { return Object.assign({}, settingsDefaults) },
    },
    log: {
      debug() {}, info() {}, warn() {}, error() {},
    },
    webview: {
      async open() { throw new PluginError('UNSUPPORTED', '当前宿主不支持网页登录（webview）') },
    },
    PluginError,
    // 内部：引擎设置当前线路用（不暴露给插件）
    __setEndpoint(v) { endpointState.current = v || null },
  }
}

module.exports = { createHost, PluginError, isPrivateHost, HOST_VERSION, PROTOCOL_VERSION }
