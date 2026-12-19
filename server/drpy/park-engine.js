// Park 引擎 · drpy 内置形态（2026-12-04）
//
// Hentai-Park 的源是 `Park.register({...})` 插件（标准 DOM + Park 宿主 API），
// 跟 drpy 规则（pdfh/pdfa + rule 对象）是两种协议 —— 不能进 drpy 的 worker，
// 所以在 drpy 进程里挂一个独立引擎模块：server.js 见到 `park:` 前缀的
// X-DRPY-Api 就转到这里，用户不需要多部署一个容器。
//
// 源脚本跟源链走：PARKRT_SOURCE_BASE（源镜像 /packs/18no/park-sources/）
// 拉取落缓存，引擎镜像里不带源。独立部署形态见 server/parkrt/。

const path = require('path')
const fs = require('fs')
const { createPark, loadSource, makeInstance } = require('./park-host')

const SOURCES_DIR = process.env.PARKRT_SOURCES || ''
const CACHE_DIR = process.env.PARKRT_CACHE || '/data/park-cache'
const SOURCE_BASE = (process.env.PARKRT_SOURCE_BASE || '').replace(/\/$/, '')
const REQ_TIMEOUT_MS = Number(process.env.PARKRT_TIMEOUT_MS || 15000)
/** key → { def, inst, at }；源实例带内存缓存（store），不要每请求重建 */
const instances = new Map()

/**
 * fetch 实现：优先 globalThis.fetch；没有（或强制）时用 sync-fetch。
 *
 * iOS / TV 是 nodejs-mobile：V8 没编 WASM，undici 被桩掉（见
 * client/apps/ios/scripts/prepare-drpy-payload.sh 的 undici stub），
 * globalThis.fetch 直接不可用。sync-fetch 是 drpy 自带的同步 HTTP
 * （SharedArrayBuffer + Atomics），包装成 Promise 即可复用 park-host。
 * 用 PARKRT_FORCE_SYNC_FETCH=1 可在 PC 上模拟这条路径做回归。
 */
let _syncFetch = null
function makeFetch() {
  const force = process.env.PARKRT_FORCE_SYNC_FETCH === '1'
  if (!force && typeof globalThis.fetch === 'function') return globalThis.fetch
  if (!_syncFetch) _syncFetch = require('sync-fetch')
  return (url, opts = {}) => {
    const headers = opts.headers || {}
    const body = opts.body
    const r = _syncFetch(String(url), {
      method: opts.method || (body !== undefined ? 'POST' : 'GET'),
      headers,
      body,
    })
    const text = r.text()
    const hdrs = {}
    try {
      r.headers.forEach((v, k) => {
        hdrs[k] = v
      })
    } catch (_) {
      /* headers 不可枚举时留空 */
    }
    return Promise.resolve({
      ok: r.ok,
      status: r.status,
      url: r.url,
      headers: hdrs,
      text: () => Promise.resolve(text),
      json: () => Promise.resolve(JSON.parse(text)),
    })
  }
}

/** 源级配置（默认请求头等），sources.json 可选 */
function loadSourceConfig() {
  let f = SOURCES_DIR ? path.join(SOURCES_DIR, 'sources.json') : ''
  if (!f || !fs.existsSync(f)) {
    // sources.json 也跟源链走：源镜像上与源脚本同目录
    const c = path.join(ensureCacheDir(), 'sources.json')
    if (fs.existsSync(c)) {
      f = c
    } else if (SOURCE_BASE) {
      try {
        const url = SOURCE_BASE + '/sources.json'
        // 走 sync-http：iOS 上 execFileSync(process.execPath) 不可用（libnode.so 不可执行）
        const res = require('./sync-http').syncRequest(url, { timeout: 15000 })
        const text = res.ok ? res.text() : ''
        if (text && text.trim().startsWith('{')) {
          fs.writeFileSync(c, text, 'utf8')
          console.log('[parkrt] fetched sources.json ← ' + url)
          f = c
        }
      } catch (e) {
        console.warn('[parkrt] sources.json 拉取失败：' + (e.message || e))
      }
    }
  }
  if (!f || !fs.existsSync(f)) return {}
  try {
    return JSON.parse(fs.readFileSync(f, 'utf8'))
  } catch (e) {
    console.warn('[parkrt] sources.json 解析失败：' + e.message)
    return {}
  }
}
const SOURCE_CONFIG = loadSourceConfig()

/** feed/search 出来的条目缓存：没有 detail() 的源靠它退化出详情 */
const itemCache = new Map()

function ensureCacheDir() {
  /*
   * Android/TV 没有可写的 /data 和 /tmp：默认 CACHE_DIR 失败后原来的
   * mkdtempSync(os.tmpdir()) 也必然 ENOENT，并且是在 require 时同步抛错，
   * 会把 park-server 和 drpy server 一起拖到无法监听（红果整站空）。
   * 这里逐个试可写目录；移动端由 meow-entry.cjs 显式传 PARKRT_CACHE。
   */
  const candidates = [
    CACHE_DIR,
    path.join(__dirname, '.cache', 'park'),
    path.join(require('os').tmpdir(), 'meow-park-cache'),
  ]
  for (const dir of candidates) {
    try {
      fs.mkdirSync(dir, { recursive: true })
      return dir
    } catch (_) {
      /* 换下一个 */
    }
  }
  return candidates[candidates.length - 1]
}

/** 从源镜像拉一个源脚本落缓存（跟 pyrt 拉远程 .py 落副本同一套路） */
function fetchRemoteSource(key, dest) {
  if (!SOURCE_BASE) return null
  try {
    const url = SOURCE_BASE + '/' + encodeURIComponent(key) + '.js'
    // 同步拉：getInstance 在请求线程里，首次成本可接受（脚本 ~10-30KB）
    // 统一走 sync-http：桌面 sync-fetch，iOS 走 worker（execFileSync 在
    // nodejs-mobile 上必然失败，execPath 是 libnode.so）。
    const r = require('./sync-http').syncRequest(url, { timeout: 15000 })
    const res = r.ok ? r.text() : ''
    if (!res || res.length < 40 || !res.includes('Park.register')) return null
    fs.writeFileSync(dest, res, 'utf8')
    console.log('[parkrt] fetched source ' + key + ' ← ' + url + ' (' + res.length + 'B)')
    return dest
  } catch (e) {
    console.warn('[parkrt] 拉源失败 ' + key + ': ' + (e.message || e))
    return null
  }
}

function sourceFile(key) {
  // key 只允许 [a-z0-9_-]，防止 ../ 穿越
  if (!/^[a-z0-9_-]+$/i.test(key)) return null
  // 1) 本地源目录（开发机 git 兜底副本）
  if (SOURCES_DIR) {
    const f = path.join(SOURCES_DIR, key + '.js')
    if (fs.existsSync(f)) return f
  }
  // 2) 缓存（之前从源镜像拉下来的）
  const dir = ensureCacheDir()
  const cached = path.join(dir, key + '.js')
  if (fs.existsSync(cached)) return cached
  // 3) 远程拉取（源镜像 /packs/18no/park-sources/）
  return fetchRemoteSource(key, cached)
}

function getInstance(key) {
  const hit = instances.get(key)
  if (hit) return hit.inst
  const file = sourceFile(key)
  if (!file) throw new Error('源不存在: ' + key)
  const { Park } = createPark()
  const def = loadSource(Park, file)
  const cfg = SOURCE_CONFIG[key] || {}
  const inst = makeInstance(def, { headers: cfg.headers, config: cfg.config, fetch: makeFetch() })
  /*
   * 源脚本定义了 init() 时必须调用：wnacg 的 this.origins 在 init 里初始化，
   * 不调就报 "this.origins is not iterable"，整站不可用。
   * getInstance 是同步的，init 可能是异步 → 挂 promise，handle 首次等待。
   */
  if (typeof inst.init === 'function') {
    try {
      const r = inst.init()
      if (r && typeof r.then === 'function') {
        inst.__initPromise = r.catch(function () {})
      }
    } catch (_) { /* init 失败不阻断，首次 action 会暴露真实错误 */ }
  }
  instances.set(key, { def, inst, at: Date.now() })
  return inst
}


// ───────────────────────────────────────────── CatVod 映射

function toVod(item) {
  return {
    vod_id: String(item.id),
    vod_name: String(item.title || item.id),
    vod_pic: String(item.cover || ''),
    vod_remarks: item.views ? String(item.views) : '',
    vod_content: String(item.description || ''),
    vod_actor: (item.authors || []).join(','),
    vod_director: '',
    vod_year: '',
    vod_area: '',
    vod_lang: '',
    type_name: '',
  }
}

function feedList(items) {
  const out = []
  for (const it of items || []) {
    if (it && it.id != null) itemCache.set(String(it.id), it)
    out.push(toVod(it))
  }
  return out
}

/**
 * 有的 Park 源只有 feed/search（目录类），没有 detail()/videos()。
 * 这里按能力退化：详情用列表缓存里的条目，播放地址看条目自带的 url。
 */
async function callVideos(inst, id) {
  if (typeof inst.videos === 'function') return inst.videos(id)
  const it = itemCache.get(String(id)) || {}
  const u = String(it.url || '')
  if (/^https?:\/\/.+\.(m3u8|mp4)(\?|$)/i.test(u)) return [{ url: u, preferred: true, format: 'hls' }]
  return []
}

/** Park 的 videos() → CatVod 的 play 返回 */
function toPlay(vids) {
  const list = Array.isArray(vids) ? vids.filter((v) => v && v.url) : []
  const pick = list.find((v) => v.preferred) || list[0]
  if (!pick) return { parse: 0, playUrl: '', url: '' }
  return {
    parse: 0,
    playUrl: '',
    url: pick.url,
    header: pick.headers || {},
  }
}

async function dispatch(inst, action, body) {
  const b = body && typeof body === 'object' ? body : {}

  if (action === 'home') {
    const feeds = inst.feeds || []
    const classes = feeds.map((f) => ({ type_id: String(f.key), type_name: String(f.label || f.key) }))
    // 首页顺带取第一个 feed 的内容（猫窝首页需要 list，空 list 也能渲染分类）
    let list = []
    try {
      const key = inst.defaultFeed || (feeds[0] && feeds[0].key)
      if (key) {
        const res = await inst.feed(key, { page: 1, options: defaultOptions(inst) })
        list = feedList(res.items)
      }
    } catch (_) {
      /* 首页列表失败不影响分类返回 */
    }
    return { class: classes, filters: {}, list }
  }

  if (action === 'category') {
    const tid = String(b.tid || b.id || '')
    const pg = Math.max(1, parseInt(String(b.pg || b.page || '1'), 10) || 1)
    const options = Object.assign(defaultOptions(inst), b.extend || {})
    const res = await inst.feed(tid, { page: pg, options })
    return {
      page: pg,
      pagecount: res.hasNext ? pg + 1 : pg,
      limit: (res.items || []).length,
      total: res.hasNext ? (pg + 1) * 20 : (pg - 1) * 20 + (res.items || []).length,
      list: feedList(res.items),
    }
  }

  if (action === 'search') {
    const keyword = String(b.wd || b.key || '')
    const pg = Math.max(1, parseInt(String(b.pg || b.page || '1'), 10) || 1)
    const res = await inst.search({ keyword, page: pg, filters: b.filters || {} })
    return { list: feedList(res.items) }
  }

  if (action === 'detail') {
    let ids = b.ids
    if (!Array.isArray(ids)) ids = [b.id != null ? b.id : ids]
    ids = ids.filter((x) => x != null && String(x) !== '').map(String)
    if (!ids.length) return { list: [] }
    const id = ids[0]
    const d =
      typeof inst.detail === 'function' ? await inst.detail(id) : itemCache.get(id) || { id }
    const vod = toVod(d)
    // 播放地址在 videos() 里；detail 阶段先取一次，play 时优先用缓存
    let playUrl = ''
    try {
      const vids = await callVideos(inst, id)
      const pick = (vids || []).find((v) => v.preferred) || (vids || [])[0]
      if (pick && pick.url) playUrl = pick.url
      playCache.set(id, { at: Date.now(), vids })
    } catch (_) {
      /* 没有播放地址也给详情，用户点播放时再试 */
    }
    if (playUrl) {
      vod.vod_play_from = '默认'
      vod.vod_play_url = '正片$' + playUrl
    }
    return { list: [vod] }
  }

  if (action === 'play') {
    const id = String(b.id || '')
    const flag = String(b.flag || '')
    // detail 已经给过完整地址时，猫窝会把地址当 id 传回来
    if (/^https?:\/\//i.test(id)) return { parse: 0, playUrl: '', url: id, header: {} }
    const cached = playCache.get(id)
    if (cached && Date.now() - cached.at < 120000) {
      return toPlay(cached.vids)
    }
    const vids = await callVideos(inst, id)
    playCache.set(id, { at: Date.now(), vids })
    return toPlay(vids)
  }

  throw new Error('不支持的动作: ' + action)
}

/** detail → play 之间的播放地址缓存（2 分钟，HLS 地址有时效） */
const playCache = new Map()

function defaultOptions(inst) {
  const opts = {}
  for (const f of inst.feeds || []) {
    for (const o of f.options || []) if (o.default) opts[o.key] = o.default
  }
  return opts
}


// ───────────────────────────────────────────── 直播 m3u（动态生成）

/**
 * 直播源清单：category=live 的 Park 源。列表接口全部纯 HTTP，
 * 播放地址在 videos(id) 里（HLS）。CAM4 的 item() 硬性要求封面而
 * 匿名 GraphQL 返回 preview:null，列表会被全过滤 —— 走 GraphQL 直取兜底。
 */
const LIVE_SOURCES = [
  { file: 'stripchat_asia', label: 'Stripchat 亚洲' },
  { file: 'xlovecam', label: 'XloveCam' },
  { file: 'cam4', label: 'CAM4' },
  { file: 'sinparty', label: 'SinParty' },
]

/** CAM4 兜底：跳过 item() 的封面过滤，直取公开直播间的 username */
async function cam4List(inst, limit) {
  const query =
    'query getTrendingCamsData($input: BroadcastsInput) { broadcasts(input: $input) {total items {id username showType viewers preview {src poster}}} }'
  const r = await inst.http.post('https://www.cam4.com/graph', {
    readOnly: true,
    json: {
      query,
      variables: { input: { cursor: { first: 20, offset: 0 }, filters: [], gender: 'female', orderBy: 'trending' } },
    },
    timeout: 30000,
  })
  const rows = r.json()?.data?.broadcasts?.items || []
  return rows
    .filter((x) => x && x.showType === 'PUBLIC_SHOW' && /^[A-Za-z0-9_]{1,80}$/.test(String(x.username || '')))
    .slice(0, limit)
    .map((x) => ({ id: x.username, title: x.username, cover: '' }))
}

function escXml(s) {
  return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

/**
 * 实时生成直播 m3u。并发拉各源 → videos() 拿 HLS → 拼标准 m3u。
 * 结果缓存 LIVE_CACHE_TTL（直播台上下线频繁，太长会拿到已下线的流）。
 */
const LIVE_CACHE_TTL = 10 * 60 * 1000
let liveCache = { at: 0, body: null }
let liveInflight = null

async function liveM3u(limitPerSrc) {
  const limit = Math.max(1, Number(limitPerSrc) || 40)
  const now = Date.now()
  if (liveCache.body && now - liveCache.at < LIVE_CACHE_TTL) return liveCache.body
  if (liveInflight) return liveInflight

  liveInflight = (async () => {
    // ★ 串行 + 源间 2 秒：并发打 4 个直播站必被限流（实测除 CAM4 外整段归零，
    //   静态生成时同样踩过）。首次生成 40–80 秒，之后 10 分钟缓存兜底。
    const chunks = []
    for (const src of LIVE_SOURCES) {
      if (chunks.length) await new Promise((r) => setTimeout(r, 2000))
      try {
          const inst = getInstance(src.file)
          const feedKey = inst.defaultFeed || (inst.feeds && inst.feeds[0] && inst.feeds[0].key)
          if (!feedKey) return { src, rows: [] }
          const feedOpts = {}
          for (const f of inst.feeds || []) {
            for (const o of f.options || []) if (o.default) feedOpts[o.key] = o.default
          }
          const items = []
          const seen = new Set()
          for (let pg = 1; pg <= 2; pg++) {
            let res
            try {
              res = await inst.feed(feedKey, { page: pg, options: feedOpts })
            } catch (_) {
              break
            }
            for (const it of res.items || []) {
              const k = String(it.id)
              if (seen.has(k)) continue
              seen.add(k)
              items.push(it)
            }
            if (!res.hasNext) break
          }
          let picked = items.slice(0, limit)
          if (!picked.length && src.file === 'cam4') picked = await cam4List(inst, limit)
          const rows = []
          for (const it of picked) {
            try {
              const vids = await inst.videos(it.id)
              const pick = (vids || []).find((v) => v.preferred) || (vids || [])[0]
              if (!pick || !pick.url) continue
              rows.push({
                title: it.title || it.id,
                url: pick.url,
                referer: (pick.headers && (pick.headers.Referer || pick.headers.referer)) || '',
              })
            } catch (_) {
              /* 单间失败跳过 */
            }
          }
          chunks.push({ src, rows })
        } catch (e) {
          chunks.push({ src, rows: [], err: (e && e.message) || String(e) })
        }
      }
    const lines = ['#EXTM3U']
    for (const { src, rows } of chunks) {
      for (const row of rows) {
        lines.push(`#EXTINF:-1 group-title="${escXml(src.label)}",${escXml(row.title)}`)
        if (row.referer) lines.push(`#EXTVLCOPT:http-referrer=${row.referer}`)
        lines.push(row.url)
      }
    }
    const body = lines.join('\n') + '\n'
    liveCache = { at: Date.now(), body }
    return body
  })()

  try {
    return await liveInflight
  } finally {
    liveInflight = null
  }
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

/** 对外入口：key = sources 里的文件名，action/body 为 CatVod 语义 */
async function handle(key, action, body) {
  const inst = getInstance(key)
  if (inst.__initPromise) {
    try { await inst.__initPromise } catch (_) { /* 同上 */ }
  }
  return withTimeout(dispatch(inst, action, body || {}), REQ_TIMEOUT_MS, action)
}

exports.handle = handle
exports.liveM3u = liveM3u
