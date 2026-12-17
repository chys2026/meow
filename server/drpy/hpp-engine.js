// HPP 1.0 引擎 · drpy 内置形态（2026-12-17）
//
// HPP = HGhub Plugin Protocol（Minireel/HGhub）：插件是**单文件 ES 模块**
//   export const meta = {...}
//   export default function (hg) { return { home, catalog, search, media, ... } }
// 站点 api 是 `hpp:<meta.id>`，与 `park:` / `hgx:` 同进程、同端口。
//
// 与 hgx（HGhubX v1）的关键差别：
//   · 插件是 ESM（export const / export default），要转成 CJS 形态再进 vm
//   · 能力方法是**异步**的（返回 Promise）；handle() 是 async
//   · 宿主 API 是 Promise 形态的 hg.*（见 hpp-host.js）
//   · 分类/列表是 cursor 游标模型，CatVod 是页码模型 —— 引擎里做页码↔游标映射
//
// ★ 时限：动作 7 秒（不是协议建议的 15 秒）。后端 callScriptRuntime 的
//   SCRIPT_RUNTIME_TIMEOUT_MS 是 8 秒，引擎先超时才能回一条可读原因。

'use strict'

const fs = require('fs')
const os = require('os')
const path = require('path')
const vm = require('vm')
const nodeCrypto = require('crypto')
const { createHost, PluginError } = require('./hpp-host')

const SOURCES_DIR = process.env.HPPRT_SOURCES || ''
const CACHE_DIR = (process.env.HPPRT_CACHE || path.join(os.tmpdir(), 'meow-hpp-cache')).replace(/\/$/, '')
const STATE_DIR = process.env.HPPRT_STATE || path.join(CACHE_DIR, 'state')
const SOURCE_BASE = (process.env.HPPRT_SOURCE_BASE || '').replace(/\/$/, '')
const ACTION_TIMEOUT_MS = Number(process.env.HPPRT_TIMEOUT_MS || 7000)
const INIT_TIMEOUT_MS = Math.min(5000, ACTION_TIMEOUT_MS)

/** 占位地址的保留域：永远解析不到，保证 detail 里的地址不会被真播 */
const PLACEHOLDER_HOST = 'hpp.invalid'
/** 占位播放地址缓存：90 秒（低于常见 HLS 令牌有效期） */
const PLAY_CACHE_TTL = 90 * 1000
/** 插件源码上限（协议 2 MiB） */
const MAX_SOURCE_BYTES = 2 * 1024 * 1024
/** 页码 → 游标 缓存上限 */
const CURSOR_CACHE_MAX = 2048

/** id → { pack, mtime, file } */
const plugins = new Map()
/** `${pluginId}|${kind}|${key}|${page}` → cursor */
const cursors = new Map()
/** `${packId}|${mediaId}|${playlistId}|${episodeId}` → { at, out } */
const playCache = new Map()

function ensureCacheDir() {
  try {
    fs.mkdirSync(CACHE_DIR, { recursive: true })
    return CACHE_DIR
  } catch (_) {
    return os.tmpdir()
  }
}

/** 从源镜像拉一个插件落缓存（与 hgx-engine 的 fetchRemotePack 同构） */
function fetchRemotePlugin(id, dest) {
  if (!SOURCE_BASE) return null
  try {
    const url = SOURCE_BASE + '/' + encodeURIComponent(id) + '.js'
    const r = require('./sync-http').syncRequest(url, { timeout: 15000 })
    const text = r && r.ok ? r.text() : ''
    if (!text || text.indexOf('export') < 0) return null
    fs.writeFileSync(dest, text, 'utf8')
    console.log('[hpp] fetched plugin ' + id + ' ← ' + url + ' (' + text.length + 'B)')
    return dest
  } catch (e) {
    console.warn('[hpp] 拉插件失败 ' + id + ': ' + ((e && e.message) || e))
    return null
  }
}

/** id 白名单 + 三处查找：源目录 → 缓存 → 源镜像 */
function pluginFile(id) {
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(id)) return null
  if (SOURCES_DIR) {
    const f = path.join(SOURCES_DIR, id + '.js')
    if (fs.existsSync(f)) return f
  }
  const cached = path.join(ensureCacheDir(), id + '.js')
  if (fs.existsSync(cached)) return cached
  return fetchRemotePlugin(id, cached)
}

/**
 * 插件源码（ES 模块）→ 可在 vm 里当普通脚本跑的形态。
 *
 * 只做两件事：
 *   · `export const meta = ...` → `const meta = ...`
 *   · `export default ...` → `module.exports.default = ...`
 * 以及把其它 `export const/function/class` 的 export 前缀去掉。
 * 不支持 `import`（协议要求单文件自包含）与 `export { ... }`。
 */
function esmToCjs(src) {
  if (/^\s*import\s/m.test(src)) {
    throw new Error('HPP 插件不允许 import（必须单文件自包含）')
  }
  let out = src
  out = out.replace(/^\s*export\s+default\s+/m, 'module.exports.default = ')
  out = out.replace(/^\s*export\s+(async\s+)?function\s+/gm, '$1function ')
  out = out.replace(/^\s*export\s+(const|let|var)\s+/gm, '$1 ')
  out = out.replace(/^\s*export\s+class\s+/gm, 'class ')
  if (/^\s*export\s+/m.test(out)) {
    throw new Error('HPP 插件含不支持的 export 形式')
  }
  return out
}

function readPlugin(id) {
  const hit = plugins.get(id)
  const file = pluginFile(id)
  if (!file) throw new Error('HPP 插件不存在：' + id)
  let mtime = 0
  try {
    mtime = fs.statSync(file).mtimeMs
  } catch (_) {
    mtime = 0
  }
  if (hit && hit.mtime === mtime && hit.file === file) return hit.pack
  const raw = fs.readFileSync(file, 'utf8')
  if (Buffer.byteLength(raw, 'utf8') > MAX_SOURCE_BYTES) {
    throw new Error('HPP 插件源码超过 2 MiB 上限：' + id)
  }
  const pack = { id, file, source: raw }
  plugins.set(id, { pack, mtime, file })
  return pack
}

/** 建一个新上下文：ECMAScript 内建 + 协议要求的全局对象（没有 require/process/Buffer） */
function createContext(pack) {
  const timers = new Set()
  const sandbox = {
    console: { log() {}, info() {}, warn() {}, error() {}, debug() {} },
    setTimeout(fn, ms) {
      const args = Array.prototype.slice.call(arguments, 2)
      const t = setTimeout(() => {
        timers.delete(t)
        try { if (typeof fn === 'function') fn.apply(null, args) } catch (_) { /* ignore */ }
      }, Math.max(0, Number(ms) || 0))
      timers.add(t)
      return t
    },
    clearTimeout(t) {
      timers.delete(t)
      try { clearTimeout(t) } catch (_) { /* ignore */ }
    },
    queueMicrotask: typeof queueMicrotask === 'function' ? queueMicrotask : (fn) => Promise.resolve().then(fn),
    TextEncoder: typeof TextEncoder !== 'undefined' ? TextEncoder : undefined,
    TextDecoder: typeof TextDecoder !== 'undefined' ? TextDecoder : undefined,
    URL: typeof URL !== 'undefined' ? URL : undefined,
    URLSearchParams: typeof URLSearchParams !== 'undefined' ? URLSearchParams : undefined,
    atob: typeof atob === 'function' ? atob : undefined,
    btoa: typeof btoa === 'function' ? btoa : undefined,
    AbortController: typeof AbortController !== 'undefined' ? AbortController : undefined,
    AbortSignal: typeof AbortSignal !== 'undefined' ? AbortSignal : undefined,
    structuredClone: typeof structuredClone === 'function' ? structuredClone : undefined,
    crypto: {
      getRandomValues(arr) { return nodeCrypto.randomFillSync(arr) },
      randomUUID() { return nodeCrypto.randomUUID() },
    },
    module: { exports: {} },
  }
  sandbox.exports = sandbox.module.exports
  vm.createContext(sandbox, { name: 'hpp:' + pack.id })
  return { sandbox, timers }
}

/** 执行插件模块，拿 module.exports（meta + default 工厂） */
function evaluate(pack, ctx) {
  let cjs
  try {
    cjs = esmToCjs(pack.source)
  } catch (e) {
    throw new Error('HPP 插件语法不支持（' + pack.id + '）：' + ((e && e.message) || e))
  }
  const code = cjs + '\n;if (typeof meta !== "undefined") module.exports.meta = meta;\n'
  const script = new vm.Script(code, { filename: pack.id + '.js' })
  try {
    script.runInContext(ctx.sandbox, { timeout: INIT_TIMEOUT_MS })
  } catch (e) {
    throw new Error('HPP 插件初始化失败（' + pack.id + '）：' + ((e && e.message) || e))
  }
  return ctx.sandbox.module.exports
}

function validateMeta(id, meta) {
  if (!meta || typeof meta !== 'object') throw new Error('HPP 插件缺少 meta 导出（' + id + '）')
  if (String(meta.id || '') !== id) throw new Error('meta.id(' + meta.id + ') 与文件名(' + id + ') 不一致')
  if (Number(meta.protocol) !== 1) throw new Error('meta.protocol 必须是 1（实际 ' + meta.protocol + '）')
  if (!meta.name) throw new Error('meta.name 缺失（' + id + '）')
  if (!meta.version) throw new Error('meta.version 缺失（' + id + '）')
  return meta
}

function withTimeout(p, ms, label) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      reject(new Error('HPP 调用超时（' + label + ' > ' + ms + 'ms）'))
    }, ms)
    Promise.resolve(p).then(
      (v) => { clearTimeout(timer); resolve(v) },
      (e) => { clearTimeout(timer); reject(e) }
    )
  })
}

/** 调插件对象上的一个方法（namespace.method），带同步段 vm 超时与整体 Promise 超时 */
function callMethod(pack, ctx, api, methodPath, params, callCtx, timeoutMs) {
  const segs = String(methodPath).split('.')
  let owner = api
  let fn = api
  for (let i = 0; i < segs.length; i++) {
    if (fn == null) return Promise.resolve(undefined)
    owner = fn
    fn = fn[segs[i]]
  }
  if (typeof fn !== 'function') return Promise.resolve(undefined)
  ctx.sandbox.__hppTarget = fn
  ctx.sandbox.__hppOwner = owner
  ctx.sandbox.__hppParams = params || {}
  ctx.sandbox.__hppCallCtx = callCtx
  let ret
  try {
    const script = new vm.Script('__hppTarget.call(__hppOwner, __hppParams, __hppCallCtx)', {
      filename: pack.id + '#' + methodPath,
    })
    ret = script.runInContext(ctx.sandbox, { timeout: timeoutMs })
  } catch (e) {
    const msg = String((e && e.message) || e)
    // vm 的同步超时是英文文案，归一化成与 withTimeout 一致的中文可读原因
    if (/Script execution timed out/i.test(msg)) {
      return Promise.reject(new Error('HPP 调用超时（' + methodPath + ' > ' + timeoutMs + 'ms）'))
    }
    return Promise.reject(e)
  }
  return withTimeout(Promise.resolve(ret), timeoutMs, methodPath)
}

// ───────────────────────────────────────────── CatVod 映射

function sanitizeLabel(s) {
  return String(s == null ? '' : s).replace(/[$#|]/g, ' ').replace(/\s+/g, ' ').trim()
}

function coverOf(v) {
  if (!v) return ''
  if (typeof v === 'string') return v
  if (typeof v === 'object' && v.url) return String(v.url)
  return ''
}

function toVod(item) {
  if (!item || typeof item !== 'object') return null
  const id = item.id != null ? String(item.id) : ''
  if (!id) return null
  const tags = Array.isArray(item.tags) ? item.tags.map(String).filter(Boolean) : []
  const eps = Number(item.episodeCount || item.totalEpisodes || 0) || 0
  let remarks = ''
  if (item.status === 'finished') remarks = eps > 1 ? '已完结 ' + eps + ' 集' : '已完结'
  else if (eps > 1) remarks = '更新至 ' + eps + ' 集'
  if (!remarks && item.badge) remarks = String(item.badge)
  return {
    vod_id: id,
    vod_name: String(item.title || id),
    vod_pic: coverOf(item.cover),
    vod_remarks: remarks,
    vod_class: tags.join(','),
    vod_tag: tags.join(','),
    vod_score: item.score != null ? String(item.score) : '',
    vod_content: String(item.description || ''),
    vod_actor: item.author && item.author.name ? String(item.author.name) : '',
    vod_year: item.year != null ? String(item.year) : '',
    type_name: tags.length ? tags[0] : '',
  }
}

function pageItems(data) {
  const arr = data && Array.isArray(data.items) ? data.items : []
  const out = []
  for (let i = 0; i < arr.length; i++) {
    const v = toVod(arr[i])
    if (v) out.push(v)
  }
  return out
}

function flattenCats(cats) {
  const out = []
  const push = (c) => {
    if (!c) return
    const id = c.id != null ? String(c.id) : ''
    if (!id) return
    out.push({ type_id: id, type_name: String(c.label || id) })
    if (Array.isArray(c.children)) for (const ch of c.children) push(ch)
  }
  if (Array.isArray(cats)) for (const c of cats) push(c)
  return out
}

function sectionsToList(page) {
  const secs = page && Array.isArray(page.items) ? page.items : []
  const out = []
  const seen = new Set()
  for (const sec of secs) {
    const items = sec && Array.isArray(sec.items) ? sec.items : []
    for (const it of items) {
      const v = toVod(it)
      if (!v || seen.has(v.vod_id)) continue
      seen.add(v.vod_id)
      out.push(v)
    }
  }
  return out
}

function cursorKey(pluginId, kind, key, page) {
  return pluginId + '|' + kind + '|' + key + '|' + page
}

function rememberCursor(pluginId, kind, key, page, cursor) {
  if (cursors.size > CURSOR_CACHE_MAX) cursors.clear()
  cursors.set(cursorKey(pluginId, kind, key, page), String(cursor))
}

/**
 * 页码 → 游标。
 * page 1 永远不给游标；其它页优先用上一次响应给的 next，没有就退回页码字符串
 * （多数插件的 cursor 就是页码：`parseInt(cursor || '1')`；4kav 这类 `page:last`
 * 格式在 pageOf 里对 last=0 有兜底，也能工作）。
 */
function cursorFor(pluginId, kind, key, page) {
  if (page <= 1) return undefined
  const hit = cursors.get(cursorKey(pluginId, kind, key, page))
  if (hit != null) return hit
  return String(page)
}

function placeholderOf(packId, mediaId, playlistId, episodeId) {
  return 'https://' + PLACEHOLDER_HOST + '/' +
    encodeURIComponent(packId) + '/' + encodeURIComponent(mediaId) + '/' +
    encodeURIComponent(playlistId) + '/' + encodeURIComponent(String(episodeId))
}

function stripEpisodePrefix(raw) {
  const s = String(raw == null ? '' : raw)
  const cut = s.lastIndexOf('$')
  if (cut >= 0 && /^https?:\/\//i.test(s.slice(cut + 1))) return s.slice(cut + 1)
  return s
}

function makeCallCtx() {
  let ac = null
  try { ac = new AbortController() } catch (_) { /* 老环境没有 */ }
  const ctx = {
    requestId: 'hpp-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8),
    deadline: Date.now() + ACTION_TIMEOUT_MS,
    signal: ac ? ac.signal : undefined,
  }
  return ctx
}

// ───────────────────────────────────────────── 五个动作

/**
 * 首页预算：后端 SCRIPT_RUNTIME_TIMEOUT_MS 是 8 秒，引擎要在它之前回话。
 *
 * ★ 踩过（2026-12-17 实测 huangguo）：它的 home.getSections 内部**对每个分类串行
 *   拉一页**（9 分类 = 10 次请求），单跑就要 14.8~15.7 秒，远超 8 秒后端超时。
 *   插件代码改不了，所以引擎给 home 一个**软预算**：预算内拿到的就返回，
 *   拿不到就只回分类 + 空列表（而不是让整次调用超时、首页全白）。
 *   同时 `catalog.list` 通常是一次请求，用它兜一个列表出来。
 */
const HOME_BUDGET_MS = Number(process.env.HPPRT_HOME_BUDGET_MS || 5500)

async function doHome(pack, ctx, api, callCtx) {
  let classes = []
  let list = []
  const started = Date.now()

  /*
   * 分类与列表并行发（串行会把两次网络往返相加）。
   * 分类失败不阻断列表；列表超预算就放弃，交给兜底分支。
   */
  const hasCats = api.catalog && typeof api.catalog.getCategories === 'function'
  const hasSections = api.home && typeof api.home.getSections === 'function'
  const jobs = []
  if (hasCats) {
    jobs.push(
      callMethod(pack, ctx, api, 'catalog.getCategories', {}, callCtx, ACTION_TIMEOUT_MS)
        .then((cats) => { classes = flattenCats(cats) })
        .catch(() => { /* 分类失败不阻断首页列表 */ })
    )
  }
  if (hasSections) {
    jobs.push(
      callMethod(pack, ctx, api, 'home.getSections', { limit: 20 }, callCtx, HOME_BUDGET_MS)
        .then((page) => { list = sectionsToList(page) })
        .catch(() => { /* 超预算/失败都降级：下面用 catalog.list 兜 */ })
    )
  }
  await Promise.all(jobs)

  // getSections 没拿到东西（慢/失败/没实现）→ 用 catalog.list 单请求兜底
  if (!list.length && api.catalog && typeof api.catalog.list === 'function') {
    if (!classes.length) classes = [{ type_id: '', type_name: '全部' }]
    const left = Math.max(1500, HOME_BUDGET_MS - (Date.now() - started))
    try {
      const page = await callMethod(pack, ctx, api, 'catalog.list', {
        categoryId: classes[0].type_id, limit: 20,
      }, callCtx, left)
      list = pageItems(page)
    } catch (e) {
      if (/超时/.test(String(e && e.message)) && !classes.length) throw e
    }
  }
  if (!classes.length) classes = [{ type_id: '', type_name: '全部' }]
  return { class: classes, filters: {}, list }
}

async function doCategory(pack, ctx, api, body, callCtx) {
  const tid = String(body.tid || body.id || body.cate || '')
  const page = Math.max(1, parseInt(String(body.pg || body.page || '1'), 10) || 1)
  const cursor = cursorFor(pack.id, 'cat', tid, page)
  const data = await callMethod(pack, ctx, api, 'catalog.list', {
    categoryId: tid, cursor, limit: 20,
  }, callCtx, ACTION_TIMEOUT_MS)
  const list = pageItems(data)
  const next = data && data.next != null && data.next !== '' ? String(data.next) : ''
  if (next) rememberCursor(pack.id, 'cat', tid, page + 1, next)
  return {
    page,
    pagecount: next ? page + 1 : page,
    limit: 20,
    total: (data && data.total) || 0,
    list,
  }
}

async function doSearch(pack, ctx, api, body, callCtx) {
  const keyword = String(body.wd || body.key || body.q || '').trim()
  const page = Math.max(1, parseInt(String(body.pg || body.page || '1'), 10) || 1)
  if (!keyword) return { list: [], page, pagecount: 0, limit: 0, total: 0 }
  const cursor = cursorFor(pack.id, 'search', keyword, page)
  const data = await callMethod(pack, ctx, api, 'search.search', {
    query: keyword, cursor, limit: 20,
  }, callCtx, ACTION_TIMEOUT_MS)
  const list = pageItems(data)
  const next = data && data.next != null && data.next !== '' ? String(data.next) : ''
  if (next) rememberCursor(pack.id, 'search', keyword, page + 1, next)
  return {
    list,
    page,
    pagecount: next ? page + 1 : page,
    limit: 20,
    total: (data && data.total) || 0,
  }
}

async function doDetail(pack, ctx, api, body, callCtx) {
  let ids = body.ids
  if (!Array.isArray(ids)) ids = [body.id != null ? body.id : ids]
  ids = ids.filter((x) => x != null && String(x) !== '').map(String)
  if (!ids.length) return { list: [] }
  const id = ids[0]
  const d = await callMethod(pack, ctx, api, 'media.getDetail', { id }, callCtx, ACTION_TIMEOUT_MS)
  if (!d) return { list: [] }
  const vod = toVod(d) || { vod_id: id, vod_name: id }
  vod.vod_id = String(d.id != null ? d.id : id)
  const playlists = Array.isArray(d.playlists) ? d.playlists : []
  const froms = []
  const urls = []
  for (let i = 0; i < playlists.length; i++) {
    const pl = playlists[i] || {}
    const plId = pl.id != null ? String(pl.id) : String(i)
    const rawLabel = sanitizeLabel(pl.label || ('线路' + (i + 1)))
    const label = rawLabel || ('线路' + (i + 1))
    froms.push(label)
    const eps = Array.isArray(pl.episodes) ? pl.episodes : []
    const rows = []
    for (let j = 0; j < eps.length; j++) {
      const ep = eps[j] || {}
      const epId = ep.id != null ? String(ep.id) : String(j + 1)
      const rawEpLabel = sanitizeLabel(ep.label || ep.title || ('第' + (j + 1) + '集'))
      const epLabel = rawEpLabel || ('第' + (j + 1) + '集')
      rows.push(epLabel + '$' + placeholderOf(pack.id, vod.vod_id, plId, epId))
    }
    urls.push(rows.join('#'))
  }
  if (!froms.length) {
    froms.push('HPP')
    urls.push('正片$' + placeholderOf(pack.id, vod.vod_id, 'main', '1'))
  }
  vod.vod_play_from = froms.join('$$$')
  vod.vod_play_url = urls.join('$$$')
  return { list: [vod] }
}

async function doPlay(pack, ctx, api, body, callCtx) {
  const raw = String(body.id == null ? '' : body.id)
  const id = stripEpisodePrefix(raw)
  if (!/^https?:\/\//i.test(id)) throw new Error('播放参数不是地址：' + raw)
  let u
  try {
    u = new URL(id)
  } catch (e) {
    throw new Error('播放地址解析失败：' + id)
  }
  // 真实地址（detail 直接给过的情况）原样回，不去猜
  if (u.host !== PLACEHOLDER_HOST) {
    return { parse: 0, url: id, header: {} }
  }
  const parts = u.pathname.split('/').filter(Boolean).map((x) => decodeURIComponent(x))
  if (parts.length < 4) throw new Error('占位地址不完整：' + id)
  const packId = parts[0]
  if (packId !== pack.id) throw new Error('占位地址属于其它包（' + packId + '），本站是 ' + pack.id)
  const mediaId = parts[1]
  const playlistId = parts[2]
  const episodeId = parts[3]
  const key = pack.id + '|' + mediaId + '|' + playlistId + '|' + episodeId
  const hit = playCache.get(key)
  if (hit && Date.now() - hit.at < PLAY_CACHE_TTL) return hit.out

  const info = await callMethod(pack, ctx, api, 'media.resolvePlayback', {
    mediaId, episodeId, playlistId, reason: 'play', codecs: ['h264'],
  }, callCtx, ACTION_TIMEOUT_MS)
  const streams = info && Array.isArray(info.streams) ? info.streams : []
  const stream = streams.find((s) => s && (s.kind === 'media' || !s.kind)) || streams[0]
  if (!stream || !stream.url) throw new Error('resolvePlayback 没有返回可播地址（' + pack.id + '）')
  const url = String(stream.url)
  const header = Object.assign({}, pack.meta && pack.meta.defaultHeaders ? pack.meta.defaultHeaders : {},
    stream.headers && typeof stream.headers === 'object' ? stream.headers : {})
  const parse = stream.kind === 'page' ? 1 : 0
  const out = { parse, url, header }
  playCache.set(key, { at: Date.now(), out })
  if (playCache.size > 512) {
    const now = Date.now()
    for (const [k, v] of playCache) if (now - v.at > PLAY_CACHE_TTL) playCache.delete(k)
  }
  return out
}

/** 初始化阶段：插件声明了 endpoints 就取第一条线路（协议 02 §6） */
async function setupEndpoints(pack, ctx, api, hg, callCtx) {
  if (!api || !api.endpoints || typeof api.endpoints.list !== 'function') return
  try {
    const list = await callMethod(pack, ctx, api, 'endpoints.list', { refresh: false }, callCtx, ACTION_TIMEOUT_MS)
    if (Array.isArray(list) && list.length) {
      const one = list[0] || {}
      if (one.url) {
        hg.__setEndpoint({
          id: String(one.id || 'main'),
          label: one.label != null ? String(one.label) : undefined,
          url: String(one.url),
        })
      }
    }
  } catch (_) { /* 线路列表失败不阻断：插件自己回退到内置地址 */ }
}

/** 对外入口：id = meta.id，action/body 是 CatVod 语义；返回 Promise<CatVod JSON> */
async function handle(id, action, body) {
  const pack = readPlugin(String(id || ''))
  const ctx = createContext(pack)
  const mod = evaluate(pack, ctx)
  const meta = validateMeta(pack.id, mod.meta)
  pack.meta = meta
  /*
   * 动作级 deadline：到了之后 hg.http.fetch 直接抛 CANCELLED（含被放弃的
   * 异步链，见 doHome 的软预算与 hpp-host 的 setImmediate 让出）。
   */
  const guard = { deadlineAt: Date.now() + ACTION_TIMEOUT_MS }
  const hg = createHost(meta, { stateDir: STATE_DIR, guard })
  const callCtx = makeCallCtx()
  const factory = mod.default
  if (typeof factory !== 'function') throw new Error('HPP 插件缺少 default 导出工厂（' + pack.id + '）')
  ctx.sandbox.__hppFactory = factory
  ctx.sandbox.__hppHg = hg
  let api
  try {
    const script = new vm.Script('__hppFactory(__hppHg)', { filename: pack.id + '@factory' })
    api = await withTimeout(Promise.resolve(script.runInContext(ctx.sandbox, { timeout: INIT_TIMEOUT_MS })), INIT_TIMEOUT_MS, 'factory')
  } catch (e) {
    throw new Error('HPP 插件工厂失败（' + pack.id + '）：' + ((e && e.message) || e))
  }
  if (!api || typeof api !== 'object') throw new Error('HPP 插件工厂没有返回对象（' + pack.id + '）')
  await setupEndpoints(pack, ctx, api, hg, callCtx)

  const b = body && typeof body === 'object' ? body : {}
  try {
    switch (action) {
      case 'home': return await doHome(pack, ctx, api, callCtx)
      case 'category': return await doCategory(pack, ctx, api, b, callCtx)
      case 'search': return await doSearch(pack, ctx, api, b, callCtx)
      case 'detail': return await doDetail(pack, ctx, api, b, callCtx)
      case 'play': return await doPlay(pack, ctx, api, b, callCtx)
      default: throw new Error('HPP 不支持的动作：' + action)
    }
  } finally {
    for (const t of ctx.timers) {
      try { clearTimeout(t) } catch (_) { /* ignore */ }
    }
    ctx.timers.clear()
  }
}

/** 已加载的插件 id（/health 用） */
function packages() {
  return Array.from(plugins.keys())
}

exports.handle = handle
exports.packages = packages
exports.PluginError = PluginError
