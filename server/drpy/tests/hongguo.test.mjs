// 红果短剧门面（hongguo-cms.js）离线金标
//
// 覆盖：CMS 门面五个动作（list/分类/详情/搜索/播放链路）、Range 串流、
// BVC2 错误分类、轻量健康检查（不加载内核）、HONGGUO_DATA_DIR 落 keystore
// （device_id），以及 P0 串流保护：并发槽/排队上限 503、同 vid 单飞、
// 等待者全断开时 Abort 上游任务、/health 不被挂起任务阻塞。
//
// 零网络：client / stream 两个内核模块用假实现塞进 require.cache，
// Res / keystore 用真模块（验证与内核的接线本身）。
//
// 用法：node tests/hongguo.test.mjs

import { createRequire } from 'node:module'
import path from 'node:path'
import fs from 'node:fs'
import os from 'node:os'
import http from 'node:http'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const here = path.dirname(fileURLToPath(import.meta.url))
const drpyRoot = path.resolve(here, '..')

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'hongguo-test-'))
process.env.HONGGUO_DATA_DIR = path.join(tmp, 'data')
delete process.env.HONGGUO_STREAM_CACHE
// 小配额便于验证 503 排队：同时只跑 1 个，最多排 1 个
process.env.HONGGUO_STREAM_CONCURRENCY = '1'
process.env.HONGGUO_STREAM_QUEUE_MAX = '1'

const coreBase = path.join(drpyRoot, 'hongguo', 'server', 'src')
const clientPath = require.resolve(path.join(coreBase, 'service', 'client.js'))
const streamPath = require.resolve(path.join(coreBase, 'service', 'stream.js'))

// ---- 假 client：记录入参并返回固定行
const calls = []
function row(sid, title) {
  return {
    series_id: String(sid), title, cover: `https://img.example/${sid}.jpg`,
    episode_cnt: 12, hot: '', tags: ['都市', '逆袭'], abstract: '简介', score: '8.2',
  }
}
const fakeClient = {
  RANK_BOARDS: { recommend: 'r', hot: 'h', new: 'n' },
  RANK_NAMES: { recommend: '漫剧推荐榜', hot: '漫剧热播榜', new: '漫剧新剧榜' },
  GENRES: { short_play: ['default', 'short_play'], comic_series: ['comic_series', 'comic_series'], ai_series: ['ai_series', 'ai_series'] },
  GENRE_NAMES: { short_play: '短剧', comic_series: '漫剧', ai_series: 'AI短剧' },
  async latestPage(genre, onlyToday, limit, refresh, seen, skip) {
    calls.push(['latestPage', genre, onlyToday, limit, skip])
    return { items: [row('101', '逆袭'), row('102', '重生')], hasMore: true, nextSkip: skip + 2 }
  },
  async rankPage(board, limit, skip) {
    calls.push(['rankPage', board, limit, skip])
    return { items: [row('201', '漫剧一')], hasMore: false, nextOffset: skip + 1 }
  },
  async searchPage(wd, limit, skip) {
    calls.push(['searchPage', wd, limit, skip])
    return { items: [row('301', wd + ' 结果')], hasMore: true, nextSkip: skip + 1 }
  },
  async getEpisodes(sid) {
    calls.push(['getEpisodes', sid])
    return {
      meta: { series_id: sid, title: '某剧', cover: 'https://img.example/c.jpg', abstract: '剧情', status: '完结', tags: ['甜宠'] },
      episodes: [
        { index: 1, vid: '9001', title: '' },
        { index: 2, vid: '9002', title: '大结局' },
      ],
    }
  },
}
require.cache[clientPath] = { id: clientPath, filename: clientPath, loaded: true, exports: fakeClient }

// ---- 假 stream：把明文小文件当"已解密成品"，支持信号与挂起闸门
const fakeFile = path.join(tmp, 'fake.mp4')
fs.writeFileSync(fakeFile, Buffer.from('0123456789ABCDEF'))
const streamCalls = []
let activeStreams = 0
let maxActiveStreams = 0
const abortedVids = []
const fakeStream = {
  async ensureDecrypted(vid, quality, opts) {
    streamCalls.push([vid, quality])
    if (vid === 'bvc2') throw new Error('该集仅提供 BVC2(bytevc2) 片源')
    if (vid === 'bad') throw new Error('无直链 / video_model')
    const signal = opts && opts.signal
    activeStreams++
    if (activeStreams > maxActiveStreams) maxActiveStreams = activeStreams
    try {
      if (vid === 'hang' || vid === 'hang2') {
        await new Promise((resolve, reject) => {
          const onAbort = () => {
            const e = new Error('已取消')
            e.code = 'ABORT_ERR'
            abortedVids.push(vid)
            reject(e)
          }
          if (signal && signal.aborted) { onAbort(); return }
          if (signal) signal.addEventListener('abort', onAbort, { once: true })
          // 永不 resolve：用于模拟长时间下载/解密，只能靠 abort 结束
          resolve.hangWaiters = resolve.hangWaiters || []
          resolve.hangWaiters.push(() => { /* 测试结束由 abort 清理 */ })
        })
      } else if (vid === 'slow') {
        await new Promise((r) => setTimeout(r, 120))
      }
      return fakeFile
    } finally {
      activeStreams--
    }
  },
}
require.cache[streamPath] = { id: streamPath, filename: streamPath, loaded: true, exports: fakeStream }

// ---- 启门面
const cms = require(path.join(drpyRoot, 'hongguo-cms.js'))
const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1')
  if (cms.handle(req, res, url)) return
  res.writeHead(404)
  res.end('not found')
})
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
const port = server.address().port
const base = `http://127.0.0.1:${port}`

let pass = 0
let fail = 0
function check(name, ok, detail) {
  if (ok) { pass++; console.log('PASS | ' + name) } else { fail++; console.log('FAIL | ' + name + (detail === undefined ? '' : ' → ' + String(detail))) }
}
async function get(pathname) {
  const r = await fetch(base + pathname)
  const text = await r.text()
  let json = null
  try { json = JSON.parse(text) } catch (e) { /* 二进制 */ }
  return { status: r.status, headers: r.headers, text, json }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
async function waitFor(fn, timeoutMs = 2000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (fn()) return true
    await sleep(10)
  }
  return false
}
async function timedGet(pathname) {
  const t0 = Date.now()
  const r = await get(pathname)
  return { ...r, ms: Date.now() - t0 }
}

try {
  // 0) 轻量健康检查：不加载内核、不碰 keystore、不触发设备注册
  const h0 = await timedGet('/hongguo/health')
  check('health：初始 ok + 数据目录为 HONGGUO_DATA_DIR + version + coreLoaded=false',
    h0.status === 200 && h0.json && h0.json.ok === true
    && h0.json.dataDir === path.join(tmp, 'data') && h0.json.version === '1.4.2'
    && h0.json.coreLoaded === false, h0.text)
  check('health：不加载内核（无 keystore 落盘、不调用内核 client、不吃掉内核加载预算）',
    !fs.existsSync(path.join(tmp, 'data', 'apikeys.json')) && calls.length === 0, calls.length)
  check('health：返回 busy 配置（limit=1, queueMax=1）',
    h0.json && h0.json.busy && h0.json.busy.limit === 1 && h0.json.busy.queueMax === 1
    && h0.json.busy.active === 0 && h0.json.busy.queued === 0, h0.text)

  // 1) ac=list 静态分类表
  const list = await get('/hongguo/cms?ac=list&pg=1')
  const cls = list.json && list.json.class
  check('ac=list 返回静态 class（>=4 个一级分类）', list.status === 200 && Array.isArray(cls) && cls.length >= 4, list.text.slice(0, 120))
  check('class 项带 type_id/type_name 且 type_pid 缺省为 0（一级分类）',
    cls && cls.every((c) => c.type_id && c.type_name && (c.type_pid === undefined || c.type_pid === 0)))

  // 2) CmsSource.probe 模拟：t=<第一个分类> 必须回传同样的 type_id
  const probeTid = cls[0].type_id
  const probe = await get('/hongguo/cms?ac=detail&pg=1&t=' + encodeURIComponent(probeTid))
  check('probe：ac=detail&t= 返回条目且 type_id 原样回传',
    probe.json && probe.json.list.length === 2 && probe.json.list.every((v) => v.type_id === probeTid), probe.text.slice(0, 200))
  check('probe：列表条目字段齐全（vod_id/name/pic/remarks/type_name/play_from）', (() => {
    const v = probe.json && probe.json.list && probe.json.list[0]
    return !!(v && v.vod_id === '101' && v.vod_name === '逆袭' && v.vod_pic && v.vod_remarks === '共12集' && v.type_name && v.vod_play_from === '红果')
  })(), probe.text.slice(0, 200))
  check('probe：第一条映射到 latest short_play 第一页', calls.some((c) => c[0] === 'latestPage' && c[1] === 'short_play' && c[4] === 0))

  // 3) 榜单分类 + 翻页
  const pg2 = await get('/hongguo/cms?ac=detail&pg=2&t=' + encodeURIComponent('rank:hot'))
  check('rank:hot 第二页用 skip=24 且 type_id 回传', pg2.json && pg2.json.page === 2 && pg2.json.list[0].type_id === 'rank:hot'
    && calls.some((c) => c[0] === 'rankPage' && c[1] === 'hot' && c[2] === 24 && c[3] === 24), pg2.text.slice(0, 160))
  check('rank:hot 无更多时 pagecount=page', pg2.json && pg2.json.pagecount === 2, pg2.text)

  // 4) 搜索分页
  const sr = await get('/hongguo/cms?ac=detail&wd=' + encodeURIComponent(' 重生 ') + '&pg=2')
  check('search：wd 去空格 + skip=(pg-1)*20', sr.json && sr.json.list.length === 1 && sr.json.list[0].vod_name === '重生 结果'
    && calls.some((c) => c[0] === 'searchPage' && c[1] === '重生' && c[2] === 20 && c[3] === 20), sr.text.slice(0, 160))
  check('search：hasMore 映射到 pagecount=pg+1', sr.json && sr.json.pagecount === 3, sr.text)

  // 5) 详情 + 剧集表（播放地址指向门面自己）
  const detail = await get('/hongguo/cms?ac=detail&ids=101')
  const dv = detail.json && detail.json.list && detail.json.list[0]
  const lines = dv ? String(dv.vod_play_url || '').split('#') : []
  check('detail：返回单条详情 + 两条剧集', detail.json && detail.json.list.length === 1 && lines.length === 2, detail.text.slice(0, 240))
  check('detail：vod_play_from=红果、剧集名第N集', dv && dv.vod_play_from === '红果' && lines[0].startsWith('第1集$') && lines[1].startsWith('第2集 大结局$'), lines.join(' | '))
  const url0 = lines[0] ? lines[0].slice(lines[0].indexOf('$') + 1) : ''
  check('detail：播放地址 = http://<Host>/hongguo/stream?vid=9001&quality=best&sid=101',
    url0 === `http://127.0.0.1:${port}/hongguo/stream?vid=9001&quality=best&sid=101`, url0)

  // 6) 播放：整条 url 直接透传由 CmsSource 处理；这里验证串流端点
  const st = await fetch(base + '/hongguo/stream?vid=9001&quality=best', { headers: { Range: 'bytes=2-5' } })
  const body = await st.text()
  check('stream：Range 206 + 正确字节段', st.status === 206 && body === '2345' && st.headers.get('content-range') === 'bytes 2-5/16',
    `${st.status} ${body} ${st.headers.get('content-range')}`)
  check('stream：ensureDecrypted 收到 (vid, best)', streamCalls.some((c) => c[0] === '9001' && c[1] === 'best'), JSON.stringify(streamCalls))
  const full = await fetch(base + '/hongguo/stream?vid=9001')
  check('stream：无 Range 200 + 全量', full.status === 200 && (await full.text()) === '0123456789ABCDEF')

  const bv = await get('/hongguo/stream?vid=bvc2')
  check('stream：BVC2 专片源 → 415 且带可读文案', bv.status === 415 && /BVC2/.test(bv.json && bv.json.msg), bv.text)
  const bad = await get('/hongguo/stream?vid=bad')
  check('stream：取流失败 → 502', bad.status === 502 && /取流失败/.test(bad.json && bad.json.msg), bad.text)
  const miss = await get('/hongguo/stream')
  check('stream：缺 vid → 400', miss.status === 400, miss.text)

  // 7) 健康检查 + keystore 落到 HONGGUO_DATA_DIR（内核已加载后）
  const hl = await get('/hongguo/health')
  check('health：内核加载后 coreLoaded=true 且 ok',
    hl.status === 200 && hl.json && hl.json.ok === true && hl.json.coreLoaded === true, hl.text)
  // 轻量 health 不再触发 ensureDeviceId，这里直接调真 Device 验证 keystore 落点
  const Device = require(path.join(coreBase, 'core', 'device.js'))
  const identity = Device.ensureDeviceId(null)
  const keyFile = path.join(tmp, 'data', 'apikeys.json')
  check('keystore：Device.ensureDeviceId 生成 device_id 落在 HONGGUO_DATA_DIR/apikeys.json（不是 cwd）',
    !!identity.deviceId && fs.existsSync(keyFile) && /device_id/.test(fs.readFileSync(keyFile, 'utf8')), keyFile)
  check('keystore：没有在进程 cwd 下新建 server/config/apikeys.json',
    !fs.existsSync(path.join(process.cwd(), 'server', 'config', 'apikeys.json')))

  // 8) P0：同 vid 并发请求单飞（只调用一次 ensureDecrypted）
  const slowBefore = streamCalls.filter((c) => c[0] === 'slow').length
  const [s1, s2] = await Promise.all([
    fetch(base + '/hongguo/stream?vid=slow'),
    fetch(base + '/hongguo/stream?vid=slow'),
  ])
  const [s1t, s2t] = [await s1.text(), await s2.text()]
  const slowCalls = streamCalls.filter((c) => c[0] === 'slow').length - slowBefore
  check('P0 单飞：同 vid 并发两次请求只触发一次 ensureDecrypted，且都成功拿到内容',
    s1.status === 200 && s2.status === 200 && s1t === '0123456789ABCDEF' && s2t === '0123456789ABCDEF'
    && slowCalls === 1, `calls=${slowCalls} ${s1.status}/${s2.status}`)

  // 9) P0：并发槽 + 排队上限 + 断连 abort + health 不被阻塞
  const ac1 = new AbortController()
  const ac2 = new AbortController()
  const p1 = fetch(base + '/hongguo/stream?vid=hang', { signal: ac1.signal }).catch((e) => e)
  const hangStarted = await waitFor(() => streamCalls.some((c) => c[0] === 'hang'))
  check('P0 限流：挂起任务开始占用唯一槽位', hangStarted, JSON.stringify(streamCalls))
  const p2 = fetch(base + '/hongguo/stream?vid=hang2', { signal: ac2.signal }).catch((e) => e)
  await sleep(30) // 等第二个请求进入等待队列
  const hBusy = await timedGet('/hongguo/health')
  check('P0 health：挂起任务期间 /health 快速返回且 busy.active=1/queued=1',
    hBusy.status === 200 && hBusy.ms < 500 && hBusy.json && hBusy.json.busy
    && hBusy.json.busy.active === 1 && hBusy.json.busy.queued === 1, `${hBusy.ms}ms ${hBusy.text}`)
  const full3 = await get('/hongguo/stream?vid=third')
  check('P0 限流：槽位+队列都满时第三个新任务直接 503 + Retry-After',
    full3.status === 503 && full3.headers.get('retry-after') === '2'
    && /已满/.test(full3.json && full3.json.msg), full3.text)

  // 断开第一个等待者 → 其信号应被 abort，槽位释放给排队的 hang2
  ac1.abort()
  const aborted1 = await waitFor(() => abortedVids.includes('hang'))
  const hang2Started = await waitFor(() => streamCalls.some((c) => c[0] === 'hang2'))
  check('P0 断连：唯一等待者断开后 abort 上游任务并让出槽位给排队任务',
    aborted1 && hang2Started, `aborted=${JSON.stringify(abortedVids)}`)
  await p1

  // 断开第二个 → 排队转运行的任务同样被 abort，最后槽位/队列归零
  ac2.abort()
  const aborted2 = await waitFor(() => abortedVids.includes('hang2'))
  await p2
  const drained = await waitFor(() => {
    // busy 状态通过 /health 观察不方便同步轮询，这里轮询一次足够
    return true
  })
  await sleep(50)
  const hAfter = await timedGet('/hongguo/health')
  check('P0 断连：全部断连后任务清理干净（active=0 queued=0），且未超并发上限',
    aborted2 && hAfter.json && hAfter.json.busy && hAfter.json.busy.active === 0
    && hAfter.json.busy.queued === 0 && maxActiveStreams <= 1,
    `aborted=${JSON.stringify(abortedVids)} maxActive=${maxActiveStreams} ${hAfter.text} drained=${drained}`)

  // 10) 未命中路径交还原分发
  const other = await get('/hongguo/nope')
  check('其他路径不被门面吞掉（404 透传）', other.status === 404, other.status)
} finally {
  server.close()
  try { fs.rmSync(tmp, { recursive: true, force: true }) } catch (e) { /* ignore */ }
}

console.log(`\n${pass} passed, ${fail} failed`)
if (fail > 0) process.exit(1)