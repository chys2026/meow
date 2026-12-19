/**
 * 红果短剧：drpy（Node）运行时里的门面。
 *
 * 内核是 vendored 的 sunnysky123/hongguo-web（见 ./hongguo/UPSTREAM.md），
 * 这里只做三件事：
 *
 *   1. `/hongguo/cms`    —— 苹果 CMS 门面，给 Java 侧 CmsSource 用
 *        `?ac=list`            → class（静态分类表，不碰上游）
 *        `?ac=detail&t=&pg=`   → 分类列表（榜单 / 最新）
 *        `?ac=detail&ids=`     → 详情 + 剧集表（vod_play_url）
 *        `?ac=detail&wd=&pg=`  → 搜索
 *      这样后端不用为红果写专用代码：`CmsSource.invoke` 的
 *      home/category/detail/search/play 分支直接吃得下。
 *
 *   2. `/hongguo/stream?vid=&quality=` —— 取解密后的单集 mp4（Range 串流）
 *        由 hongguo-web 的 Stream.ensureDecrypted + Res.streamFile 完成。
 *
 *   3. `/hongguo/health` —— 内核状态（数据目录 / device_id 是否就绪）。
 *
 * 为什么直接 require 内核模块、不另起 HTTP 服务：
 *   · nodejs-mobile（TV/iOS）一进程只能一个 node，但多一个监听本身没问题；
 *     真正的问题是 hongguo-web 自带的 Server 带 API Key / 管理口令 / cwd 相对
 *     路径（keystore），在宿主里全是噪声。直接调 service/client 与
 *     service/stream 最薄。
 *   · 只 require Node 内置模块，没有 child_process，iOS/TV 的 nodejs-mobile
 *     18.20.4 可跑（无 JIT/WASM，签名纯 JS 会慢一点）。
 *
 * 挂载：server/drpy/server.js 在 POST 分发之前调 `handle(req, res, url)`。
 * 不要求 X-DRPY-Api 头；这几个端点只读（不能执行任意脚本、只接受 vid 不接受
 * 任意 URL），与 /health 同级的公开面。
 */
'use strict'

const fs = require('fs')
const path = require('path')

/** 分类表（前端首页 tab）。type_id 用 `kind:arg` 编码，后面解析。 */
const CATEGORIES = [
  { type_id: 'latest:short_play', type_name: '短剧最新' },
  { type_id: 'latest:comic_series', type_name: '漫剧最新' },
  { type_id: 'latest:ai_series', type_name: 'AI短剧' },
  { type_id: 'rank:recommend', type_name: '推荐榜' },
  { type_id: 'rank:hot', type_name: '热播榜' },
  { type_id: 'rank:new', type_name: '新剧榜' },
]

const PAGE_LIMIT = 24
const SEARCH_LIMIT = 20
const PLAY_FROM = '红果'

/**
 * 串流任务限流（P0：避免红果整集下载/解密把 drpy 主进程拖垮）。
 *
 * - 同一 vid|quality 的并发请求共享同一个任务（单飞，落盘后都走 Range 读文件）；
 * - 真正缺缓存、需要下载解密的「新任务」按 STREAM_CONCURRENCY 限流，默认 1；
 * - 排队超过 STREAM_QUEUE_MAX 直接 503，不无限堆积；
 * - 所有等待者都断开（TV 换集/退出播放）时 Abort 掉上游下载与解密，不留幽灵任务。
 *
 * 注意：这里限的是红果自己的任务，不占 drpy 的脚本池；任务之间只在分块让出点
 * 调度（见 hongguo/server/src/service/stream.js 与 core/mp4.js 的 Coop 实现）。
 */
function envInt(name, def, min, max) {
  const n = parseInt(String(process.env[name] || ''), 10)
  if (!Number.isFinite(n)) return def
  return Math.min(max, Math.max(min, n))
}
const STREAM_CONCURRENCY = envInt('HONGGUO_STREAM_CONCURRENCY', 1, 1, 4)
const STREAM_QUEUE_MAX = envInt('HONGGUO_STREAM_QUEUE_MAX', 4, 0, 32)
let streamActive = 0
const streamQueue = []
const streamJobs = new Map()

function abortError() {
  const e = new Error('已取消')
  e.code = 'ABORT_ERR'
  return e
}

function isAbortError(e) {
  if (!e) return false
  if (e.code === 'ABORT_ERR' || e.name === 'AbortError') return true
  const msg = String(e.message || e)
  return /已取消|aborted|abort/i.test(msg)
}

function acquireStreamSlot(signal) {
  if (signal && signal.aborted) return Promise.reject(abortError())
  if (streamActive < STREAM_CONCURRENCY) {
    streamActive++
    return Promise.resolve()
  }
  if (streamQueue.length >= STREAM_QUEUE_MAX) {
    const e = new Error('红果当前取流任务已满，请稍后再试')
    e.code = 'HONGGUO_BUSY'
    return Promise.reject(e)
  }
  return new Promise((resolve, reject) => {
    const entry = { signal, resolve0: null }
    const cleanup = () => {
      if (signal && entry.onAbort) signal.removeEventListener('abort', entry.onAbort)
    }
    entry.onAbort = () => {
      const i = streamQueue.indexOf(entry)
      if (i >= 0) streamQueue.splice(i, 1)
      cleanup()
      reject(abortError())
    }
    if (signal) signal.addEventListener('abort', entry.onAbort, { once: true })
    entry.resolve0 = () => {
      cleanup()
      resolve()
    }
    streamQueue.push(entry)
  })
}

function releaseStreamSlot() {
  const next = streamQueue.shift()
  if (next) {
    next.resolve0()
  } else {
    streamActive = Math.max(0, streamActive - 1)
  }
}

function startStreamJob(vid, quality) {
  const key = vid + '\u0000' + quality
  const existing = streamJobs.get(key)
  if (existing) return existing
  const controller = new AbortController()
  const job = { key, controller, waiters: 0, done: false, settled: false, promise: null }
  job.promise = (async () => {
    let held = false
    try {
      await acquireStreamSlot(controller.signal)
      held = true
      if (controller.signal.aborted) throw abortError()
      const { Stream } = ensureCore()
      // 解密整集落盘（含下载/减壳）；并发由上面的 job 单飞 + 槽位保证
      return await Stream.ensureDecrypted(vid, quality, { signal: controller.signal })
    } finally {
      if (held) releaseStreamSlot()
      job.settled = true
      if (streamJobs.get(key) === job) streamJobs.delete(key)
    }
  })()
  // 所有等待者都断开时这里可能没人 await；挂一个空 catch 防止 unhandledRejection
  job.promise.catch(() => {})
  streamJobs.set(key, job)
  return job
}

let core = null
let loadError = ''
let dataDir = ''

/**
 * 数据目录（device_id / stream-cache 的落点）。
 *
 * 各端 drpy 进程的 cwd 不一样且常常不属于本插件（iOS/TV 在弹幕载荷目录，
 * 每次升级会整包重解），绝不能沿用上游相对 cwd 的 `server/config/apikeys.json`。
 * 优先级：显式 HONGGUO_DATA_DIR → 状态/源目录的同级 hongguo/ → 插件目录下兜底。
 */
function resolveDataDir() {
  const pick = (v) => (v && String(v).trim()) || ''
  const env = process.env
  if (pick(env.HONGGUO_DATA_DIR)) return path.resolve(String(env.HONGGUO_DATA_DIR).trim())
  for (const key of ['MEOW_DRPY_STATE', 'PARKRT_SOURCES', 'HGXRT_STATE', 'HPPRT_STATE']) {
    if (pick(env[key])) return path.join(path.dirname(path.resolve(String(env[key]).trim())), 'hongguo')
  }
  return path.join(__dirname, 'hongguo-data')
}

function ensureCore() {
  if (core) return core
  if (loadError) throw new Error(loadError)
  try {
    dataDir = resolveDataDir()
    process.env.HONGGUO_DATA_DIR = dataDir
    try {
      fs.mkdirSync(dataDir, { recursive: true })
    } catch (e) {
      /* 目录建不了时内核自己也会报错，别在这里吞掉真正的异常 */
    }
    // 缓存上限留小一点：TV/手机磁盘没 PC 宽裕，一集几十 MB，30 个可能吃 1~2GB。
    if (!process.env.HONGGUO_CACHE_MAX_FILES) process.env.HONGGUO_CACHE_MAX_FILES = '8'
    const base = path.join(__dirname, 'hongguo', 'server', 'src')
    /* eslint-disable global-require */
    const Client = require(path.join(base, 'service', 'client'))
    const Stream = require(path.join(base, 'service', 'stream'))
    const Res = require(path.join(base, 'service', 'res'))
    const Device = require(path.join(base, 'core', 'device'))
    const Log = require(path.join(base, 'util', 'log'))
    /* eslint-enable global-require */
    core = { Client, Stream, Res, Device, Log }
    return core
  } catch (e) {
    loadError = 'hongguo 内核加载失败: ' + String((e && e.stack) || e)
    console.error('[hongguo] ' + loadError)
    throw new Error(String((e && e.message) || e))
  }
}

// ---------------------------------------------------------------- HTTP 工具

function sendJson(res, code, obj) {
  const data = Buffer.from(JSON.stringify(obj), 'utf8')
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': data.length,
    'Access-Control-Allow-Origin': '*',
    'Cache-Control': 'no-store',
  })
  res.end(data)
}

/** 请求的 Host（Java 侧 CmsSource 就是按它访问到的我们，回给它的流地址也得同源）。 */
function reqHost(req) {
  const h = String((req.headers && req.headers.host) || '').trim()
  if (/^[A-Za-z0-9.\-:\[\]]+$/.test(h)) return h
  return '127.0.0.1:' + (Number(process.env.DRPY_PORT || 9330) || 9330)
}

/** 单集的播放地址（指向本门面 /hongguo/stream）。 */
function streamUrl(req, vid, meta) {
  const params = new URLSearchParams({ vid: String(vid), quality: 'best' })
  const m = meta || {}
  if (m.sid) params.set('sid', String(m.sid))
  if (m.durationMs) params.set('duration', String(m.durationMs))
  return `http://${reqHost(req)}/hongguo/stream?${params.toString()}`
}

function episodeDurationMs(ep) {
  const seconds = Number(ep && ep.duration) || 0
  if (seconds <= 0) return 0
  // 上游 video_list.duration 为秒；兼容个别来源直接给毫秒。
  return Math.round(seconds > 86400 ? seconds : seconds * 1000)
}

function xmlEscape(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

/** B 站式弹幕 XML，前端 /api/proxy/danmaku 与播放器均按该格式解析。 */
function danmakuXml(result) {
  const rows = (result && Array.isArray(result.items)) ? result.items : []
  const body = rows.map((item) => {
    const t = (Math.max(0, Number(item.timeMs) || 0) / 1000).toFixed(3)
    const id = xmlEscape(item.id || '')
    const text = xmlEscape(item.text || '')
    // p: 时间秒, 1=滚动, 字号, 白色十进制, 发送时间戳, 弹幕池, 用户 hash, 弹幕 ID
    return `<d p="${t},1,25,16777215,0,0,0,${id}">${text}</d>`
  }).join('')
  return `<?xml version="1.0" encoding="UTF-8"?><i>${body}</i>`
}

function sendXml(res, xml) {
  const data = Buffer.from(xml, 'utf8')
  res.writeHead(200, {
    'Content-Type': 'application/xml; charset=utf-8',
    'Content-Length': data.length,
    'Access-Control-Allow-Origin': '*',
    'Cache-Control': 'private, max-age=300',
  })
  res.end(data)
}

// ---------------------------------------------------------------- CMS 映射

function tagsText(row) {
  const tags = row && Array.isArray(row.tags) ? row.tags : []
  return tags.filter((t) => t !== null && t !== undefined && String(t).trim() !== '')
    .slice(0, 2).map(String).join(' ')
}

function remarksOf(row) {
  const n = Number(row && row.episode_cnt) || 0
  if (n > 0) return `共${n}集`
  const hot = row && row.hot ? String(row.hot).trim() : ''
  return hot
}

/** 列表行（榜单/最新/搜索同形）→ CMS list 条目。 */
function toListItem(row, tid, catName) {
  if (!row) return null
  const sid = String(row.series_id || row.vid || '').trim()
  const title = String(row.title || '').trim()
  if (!sid || !title) return null
  const out = {
    vod_id: sid,
    vod_name: title,
    vod_pic: String(row.cover || ''),
    vod_remarks: remarksOf(row),
    type_name: (catName || tagsText(row) || '红果短剧'),
    vod_play_from: PLAY_FROM,
    vod_score: row.score !== undefined && row.score !== null ? String(row.score) : '',
  }
  // CmsSource.probe 靠 type_id 是否被原样回传判断分类参数生效与否
  if (tid !== undefined && tid !== null && tid !== '') out.type_id = tid
  return out
}

function pageEnvelope(list, page, hasMore, limit) {
  const pg = Math.max(1, Number(page) || 1)
  return {
    page: pg,
    pagecount: hasMore ? pg + 1 : pg,
    limit: limit || PAGE_LIMIT,
    total: 0,
    list,
  }
}

function splitTid(tid) {
  const i = String(tid || '').indexOf(':')
  if (i < 0) return ['', '']
  return [tid.slice(0, i), tid.slice(i + 1)]
}

/**
 * 分类一页。
 * - `latest:<genre>` → 最新上架（短剧/漫剧/AI短剧）
 * - `rank:<board>`   → 漫剧榜（推荐/热播/新剧）
 * - 空 / 未知        → 默认给「短剧最新」
 */
async function categoryPage(tid, page) {
  const { Client } = ensureCore()
  const pg = Math.max(1, Number(page) || 1)
  const skip = (pg - 1) * PAGE_LIMIT
  const [kind, arg] = splitTid(tid)
  let p
  let catName = ''
  if (kind === 'rank' && Client.RANK_BOARDS && Client.RANK_BOARDS[arg] !== undefined) {
    p = await Client.rankPage(arg, PAGE_LIMIT, skip)
    catName = (Client.RANK_NAMES && Client.RANK_NAMES[arg]) || '榜单'
  } else {
    const genre = kind === 'latest' && Client.GENRES && Client.GENRES[arg] !== undefined
      ? arg
      : 'short_play'
    // onlyToday=false：要的是「最新上架」，today=true 在冷门时段会几乎为空
    p = await Client.latestPage(genre, false, PAGE_LIMIT, false, null, skip)
    catName = ((Client.GENRE_NAMES && Client.GENRE_NAMES[genre]) || '短剧') + '最新'
  }
  const rows = (p && p.items) || []
  const list = []
  for (const r of rows) {
    const it = toListItem(r, tid, catName)
    if (it) list.push(it)
  }
  return pageEnvelope(list, pg, !!(p && p.hasMore), PAGE_LIMIT)
}

async function searchPage(wd, page) {
  const { Client } = ensureCore()
  const pg = Math.max(1, Number(page) || 1)
  const skip = (pg - 1) * SEARCH_LIMIT
  const p = await Client.searchPage(String(wd).trim(), SEARCH_LIMIT, skip)
  const rows = (p && p.items) || []
  const list = []
  for (const r of rows) {
    const it = toListItem(r, '', '')
    if (it) list.push(it)
  }
  return pageEnvelope(list, pg, !!(p && p.hasMore), SEARCH_LIMIT)
}

async function detailOne(req, sid) {
  const { Client } = ensureCore()
  const d = await Client.getEpisodes(String(sid))
  if (!d || !d.meta) return null
  const meta = d.meta
  const eps = Array.isArray(d.episodes) ? d.episodes : []
  // 每集形如 { index, vid, title }；上游 title 常是简介的副本，内核已清洗
  const parts = []
  let n = 0
  for (const e of eps) {
    const vid = e && e.vid ? String(e.vid).trim() : ''
    if (!vid) continue
    n++
    const idx = Number(e.index) || n
    const name = e.title ? `第${idx}集 ${String(e.title).trim()}`.trim() : `第${idx}集`
    parts.push(`${name}$${streamUrl(req, vid, { sid, durationMs: episodeDurationMs(e) })}`)
  }
  if (parts.length === 0) return null
  const out = {
    vod_id: String(sid),
    vod_name: String(meta.title || sid),
    vod_pic: String(meta.cover || ''),
    vod_content: String(meta.abstract || ''),
    vod_remarks: String(meta.status || '') || (n > 0 ? `共${n}集` : ''),
    vod_score: meta.score !== undefined && meta.score !== null ? String(meta.score) : '',
    type_name: tagsText(meta) || '红果短剧',
    vod_play_from: PLAY_FROM,
    vod_play_url: parts.join('#'),
  }
  return out
}

async function handleCms(req, res, url) {
  const q = url.searchParams
  const ac = String(q.get('ac') || '').toLowerCase()
  if (ac === 'list') {
    return sendJson(res, 200, {
      code: 1,
      page: 1,
      pagecount: 0,
      limit: PAGE_LIMIT,
      total: 0,
      class: CATEGORIES,
      list: [],
    })
  }
  let payload
  try {
    ensureCore()
    const ids = q.get('ids')
    const wd = q.get('wd')
    if (ids) {
      const sid = String(ids).split(',')[0].trim()
      const v = sid ? await detailOne(req, sid) : null
      payload = { list: v ? [v] : [] }
    } else if (wd && String(wd).trim() !== '') {
      payload = await searchPage(wd, q.get('pg') || q.get('page') || 1)
    } else {
      const tid = q.get('t') || q.get('type_id') || q.get('tid') || ''
      payload = await categoryPage(tid, q.get('pg') || q.get('page') || 1)
    }
  } catch (e) {
    console.warn('[hongguo] cms 失败 ac=' + ac + ': ' + String((e && e.message) || e))
    // 200 + 空列表：CmsSource 对非 200 会按网络失败处理，但对空列表只是"这页没内容"
    payload = ac === 'list' ? { class: CATEGORIES, list: [] } : { list: [] }
  }
  sendJson(res, 200, payload)
}

// ---------------------------------------------------------------- 串流

async function handleStream(req, res, url) {
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    return sendJson(res, 405, { code: -1, msg: 'GET only' })
  }
  const vid = String(url.searchParams.get('vid') || '').trim()
  const quality = String(url.searchParams.get('quality') || 'best').trim() || 'best'
  if (!vid) return sendJson(res, 400, { code: -1, msg: 'missing vid' })

  const job = startStreamJob(vid, quality)
  job.waiters++
  let detached = false
  const leaveJob = (abortIfIdle) => {
    if (detached) return
    detached = true
    job.waiters = Math.max(0, job.waiters - 1)
    if (abortIfIdle && job.waiters === 0 && !job.done && !job.settled) {
      try { job.controller.abort() } catch (ignore) { /* 已结束 */ }
    }
  }
  const onClose = () => {
    if (!job.done) leaveJob(true)
  }
  res.on('close', onClose)

  let file
  try {
    file = await job.promise
    job.done = true
  } catch (e) {
    res.removeListener('close', onClose)
    leaveJob(false)
    const msg = String((e && e.message) || e)
    if (res.destroyed || res.writableEnded) return
    if (e && e.code === 'HONGGUO_BUSY') {
      res.setHeader('Retry-After', '2')
      return sendJson(res, 503, { code: -1, msg, vid })
    }
    if (isAbortError(e)) return
    const bvc2 = /BVC2|bytevc2/i.test(msg)
    console.warn('[hongguo] stream 失败 vid=' + vid + ': ' + msg)
    return sendJson(res, bvc2 ? 415 : 502, {
      code: -1,
      msg: bvc2 ? '该集只有 BVC2(VVC) 片源，当前播放器解不了' : ('红果取流失败: ' + msg),
      vid,
    })
  }
  res.removeListener('close', onClose)
  job.done = true
  if (res.destroyed || res.writableEnded) return
  if (!file) return sendJson(res, 502, { code: -1, msg: '红果取流失败: 空结果', vid })
  try {
    const { Res } = ensureCore()
    // 内核自带 Range/206/416 处理；req/res 就是 Node 原生对象，可直接喂。
    // 此时文件已落盘，Range 请求只读盘，不再下载/解密。
    await Res.streamFile(req, res, file, vid, String(vid) + '.mp4')
  } catch (e) {
    console.warn('[hongguo] streamFile 失败 vid=' + vid + ': ' + String((e && e.message) || e))
    try { res.destroy() } catch (ignore) { /* 已结束 */ }
  }
}

// ---------------------------------------------------------------- 弹幕

async function resolveDanmakuDuration(Client, sid, vid, durationParam) {
  const direct = Number(durationParam)
  if (Number.isSafeInteger(direct) && direct > 0 && direct <= 24 * 60 * 60 * 1000) {
    return direct
  }
  if (!sid) return 0
  const detail = await Client.getEpisodes(sid)
  const eps = detail && Array.isArray(detail.episodes) ? detail.episodes : []
  const ep = eps.find((row) => row && String(row.vid || '') === String(vid))
  return episodeDurationMs(ep)
}

async function handleDanmaku(req, res, url) {
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    return sendJson(res, 405, { code: -1, msg: 'GET only' })
  }

  const sid = String(url.searchParams.get('sid') || '').trim()
  const vid = String(url.searchParams.get('vid') || '').trim()
  if (!/^\d{10,30}$/.test(sid) || !/^\d{10,30}$/.test(vid)) {
    return sendJson(res, 400, { code: -1, msg: 'missing valid sid/vid' })
  }

  try {
    const { Client } = ensureCore()
    const durationMs = await resolveDanmakuDuration(
      Client, sid, vid, url.searchParams.get('duration'),
    )
    if (!durationMs) {
      return sendJson(res, 404, { code: -1, msg: '未取得本集时长，无法拉取红果弹幕' })
    }

    const result = await Client.fetchAllDanmaku(sid, vid, durationMs)
    if (res.destroyed || res.writableEnded) return
    // 上游 danmaku_count 是全集累计量，但每个时间窗只返回采样页；
    // 这里不能把它当作本次 XML 截断前条数，否则前端会误显示 “N+”。
    res.setHeader('X-Danmaku-Total', String(result.items.length))
    return sendXml(res, danmakuXml(result))
  } catch (e) {
    const msg = String((e && e.message) || e)
    console.warn('[hongguo] danmaku 失败 sid=' + sid + ' vid=' + vid + ': ' + msg)
    if (res.destroyed || res.writableEnded) return
    return sendJson(res, 502, { code: -1, msg: '红果弹幕获取失败: ' + msg, sid, vid })
  }
}

// ---------------------------------------------------------------- 健康

function handleHealth(req, res) {
  /*
   * 健康检查必须轻量：不 ensureCore、不读 keystore、不触发设备注册/网络请求。
   * TV 上 /health 会被 watchdog 轮询；之前在这里 Device.ensureDeviceId
   * 会在首次启动时把整份内核拉进主进程，还可能走注册接口。
   */
  const out = {
    ok: !loadError,
    dataDir: dataDir || resolveDataDir(),
    engine: 'hongguo-web',
    version: '',
    coreLoaded: !!core,
    busy: {
      active: streamActive,
      queued: streamQueue.length,
      limit: STREAM_CONCURRENCY,
      queueMax: STREAM_QUEUE_MAX,
    },
  }
  if (loadError) out.error = loadError
  try {
    const pkg = require(path.join(__dirname, 'hongguo', 'package.json'))
    out.version = pkg && pkg.version ? String(pkg.version) : ''
  } catch (e) { /* 版本读不到不影响可用 */ }
  sendJson(res, out.ok ? 200 : 503, out)
}

// ---------------------------------------------------------------- 入口

/**
 * server.js 的路由钩子。命中红果门面路径时自行写响应并返回 true；
 * 未命中返回 false，调用方继续原有分发。
 */
function handle(req, res, url) {
  const p = url.pathname
  if (p === '/hongguo/cms' || p === '/hongguo/cms/') {
    handleCms(req, res, url).catch((e) => {
      try { sendJson(res, 500, { code: -1, msg: String((e && e.message) || e) }) } catch (ignore) { /* 已结束 */ }
    })
    return true
  }
  if (p === '/hongguo/stream') {
    handleStream(req, res, url).catch((e) => {
      try { sendJson(res, 500, { code: -1, msg: String((e && e.message) || e) }) } catch (ignore) { /* 已结束 */ }
    })
    return true
  }
  if (p === '/hongguo/danmaku') {
    handleDanmaku(req, res, url).catch((e) => {
      try { sendJson(res, 500, { code: -1, msg: String((e && e.message) || e) }) } catch (ignore) { /* 已结束 */ }
    })
    return true
  }
  if (p === '/hongguo/health') {
    handleHealth(req, res)
    return true
  }
  return false
}

module.exports = { handle, CATEGORIES, resolveDataDir }