// 红果短剧门面（hongguo-cms.js）离线金标
//
// 覆盖：CMS 门面五个动作（list/分类/详情/搜索/播放链路）、Range 串流、
// BVC2 错误分类、健康检查、以及 HONGGUO_DATA_DIR 落 keystore（device_id）
// 而不是进程 cwd 下的 server/config/apikeys.json。
//
// 零网络：client / stream 两个内核模块用假实现塞进 require.cache，
// Res / Device / keystore 用真模块（验证与内核的接线本身）。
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

// ---- 假 stream：把明文小文件当"已解密成品"
const fakeFile = path.join(tmp, 'fake.mp4')
fs.writeFileSync(fakeFile, Buffer.from('0123456789ABCDEF'))
const streamCalls = []
const fakeStream = {
  async ensureDecrypted(vid, quality) {
    streamCalls.push([vid, quality])
    if (vid === 'bvc2') throw new Error('该集仅提供 BVC2(bytevc2) 片源')
    if (vid === 'bad') throw new Error('无直链 / video_model')
    return fakeFile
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

try {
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
  check('detail：播放地址 = http://<Host>/hongguo/stream?vid=9001&quality=best',
    url0 === `http://127.0.0.1:${port}/hongguo/stream?vid=9001&quality=best`, url0)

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

  // 7) 健康检查 + keystore 落到 HONGGUO_DATA_DIR
  const hl = await get('/hongguo/health')
  check('health：ok + 数据目录为 HONGGUO_DATA_DIR + deviceIdSource 存在',
    hl.status === 200 && hl.json && hl.json.ok === true && hl.json.dataDir === path.join(tmp, 'data') && !!hl.json.deviceIdSource, hl.text)
  const keyFile = path.join(tmp, 'data', 'apikeys.json')
  check('keystore：device_id 落在 HONGGUO_DATA_DIR/apikeys.json（不是 cwd）', fs.existsSync(keyFile)
    && /device_id/.test(fs.readFileSync(keyFile, 'utf8')), keyFile)
  check('keystore：没有在进程 cwd 下新建 server/config/apikeys.json',
    !fs.existsSync(path.join(process.cwd(), 'server', 'config', 'apikeys.json')))

  // 8) 未命中路径交还原分发
  const other = await get('/hongguo/nope')
  check('其他路径不被门面吞掉（404 透传）', other.status === 404, other.status)
} finally {
  server.close()
  try { fs.rmSync(tmp, { recursive: true, force: true }) } catch (e) { /* ignore */ }
}

console.log(`\n${pass} passed, ${fail} failed`)
if (fail > 0) process.exit(1)