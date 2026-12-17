// HPP 1.0 引擎 · 离线金标
//
// 覆盖：ESM 加载、五个动作的字段映射、页码↔游标映射、占位地址懒解析 + playCache、
// hg.storage 跨调用持久、hg.settings 默认值、hg.crypto / hg.codec、错误面。
// 零网络：fixture 插件不发起任何 HTTP。
//
// 用法：node tests/hpp.test.mjs

import { createRequire } from 'node:module'
import path from 'node:path'
import fs from 'node:fs'
import os from 'node:os'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const here = path.dirname(fileURLToPath(import.meta.url))

const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hpp-test-'))
process.env.HPPRT_SOURCES = path.join(here, 'fixtures', 'hpp')
process.env.HPPRT_STATE = stateDir

const engine = require('../hpp-engine.js')

let pass = 0
let fail = 0
function check(name, ok, detail) {
  if (ok) {
    pass++
    console.log('PASS | ' + name)
  } else {
    fail++
    console.log('FAIL | ' + name + (detail === undefined ? '' : ' → ' + String(detail)))
  }
}

// ---------------------------------------------------------------- home
const home = await engine.handle('demo', 'home', {})
check('home 分类来自 catalog.getCategories', home.class.length === 2 && home.class[0].type_id === 'new',
  JSON.stringify(home.class))
const first = home.list[0] || {}
check('home 列表来自 home.getSections 并映射字段', first.vod_id === '101' && first.vod_name === '替身新娘' &&
  first.vod_pic === 'https://img.example/101.jpg' && first.vod_remarks === '已完结 12 集' &&
  first.vod_class === '短剧', JSON.stringify(first))
check('home 第二条：cover 对象取 url + 未完结 remarks',
  (home.list[1] || {}).vod_pic === 'https://img.example/102.jpg' &&
  (home.list[1] || {}).vod_remarks === '更新至 3 集', JSON.stringify(home.list[1] || {}))

// ---------------------------------------------------------------- category（页码 ↔ 游标）
const cat1 = await engine.handle('demo', 'category', { tid: 'new', pg: 1 })
check('category 第 1 页：page=1、有下一页', cat1.page === 1 && cat1.pagecount === 2 && cat1.list.length === 2,
  JSON.stringify({ page: cat1.page, pagecount: cat1.pagecount, n: cat1.list.length }))
check('category 第 1 页透传 categoryId', (cat1.list[0] || {}).vod_name === '分类:new:1', (cat1.list[0] || {}).vod_name)
const cat2 = await engine.handle('demo', 'category', { tid: 'new', pg: 2 })
check('category 第 2 页用上一页 next 游标', (cat2.list[0] || {}).vod_name === '分类:new:2', (cat2.list[0] || {}).vod_name)
const cat3 = await engine.handle('demo', 'category', { tid: 'new', pg: 3 })
check('category 第 3 页无 next → pagecount=page', cat3.page === 3 && cat3.pagecount === 3,
  JSON.stringify({ page: cat3.page, pagecount: cat3.pagecount }))

// ---------------------------------------------------------------- search
const found = await engine.handle('demo', 'search', { wd: '替身', pg: 1 })
check('search 关键词透传', (found.list[0] || {}).vod_name === '搜索:替身', (found.list[0] || {}).vod_name)
check('search 空关键词直接空结果', (await engine.handle('demo', 'search', { wd: '' })).list.length === 0)

// ---------------------------------------------------------------- detail
const det = await engine.handle('demo', 'detail', { ids: ['101'] })
const vod = (det.list || [])[0] || {}
check('detail 基础字段', vod.vod_id === '101' && String(vod.vod_name || '').startsWith('详情:101#'),
  String(vod.vod_name || ''))
check('detail 描述里的 sha256 与 settings 默认值',
  String(vod.vod_content || '').includes('sha=ba7816bf') && String(vod.vod_content || '').includes('greet=hi'),
  vod.vod_content)
const playFrom = String(vod.vod_play_from || '')
const playUrl = String(vod.vod_play_url || '')
check('detail 多线路 vod_play_from', playFrom === '线路一$$$线路二', playFrom)
const groups = playUrl.split('$$$')
const rows = groups[0].split('#')
check('detail 线路一分集是 hpp.invalid 占位地址（http(s) 形态，避开 needsParse）',
  rows.length === 2 && /^第1集\$https:\/\/hpp\.invalid\/demo\/101\/main\/e1$/.test(rows[0]) &&
  /^第2集\$https:\/\/hpp\.invalid\/demo\/101\/main\/e2$/.test(rows[1]), playUrl.slice(0, 200))

// storage 跨调用持久：第二次 detail 的 visits=2
const det2 = await engine.handle('demo', 'detail', { ids: ['101'] })
check('hg.storage 跨调用持久（visits=2）',
  String((det2.list || [])[0] && (det2.list[0].vod_name || '')).endsWith('#2'),
  (det2.list || [])[0] && det2.list[0].vod_name)

// ---------------------------------------------------------------- play
const placeholder = rows[0].slice(rows[0].lastIndexOf('$') + 1)
const play1 = await engine.handle('demo', 'play', { id: placeholder })
check('play 解析占位地址 → 真实地址', /^https:\/\/cdn\.example\/101\/e1\.m3u8\?k=[0-9a-f]{8}$/.test(String(play1.url)),
  play1.url)
check('play 返回 parse=0 且带 header', play1.parse === 0 && play1.header && play1.header.Referer === 'https://demo.example/',
  JSON.stringify(play1.header))
const play2 = await engine.handle('demo', 'play', { id: placeholder })
check('playCache：第二次同集不再调用插件（随机串相同）', play2.url === play1.url, play2.url)
const row2 = rows[1].slice(rows[1].lastIndexOf('$') + 1)
const play3 = await engine.handle('demo', 'play', { id: row2 })
check('playCache 按集区分（第2集是新地址）', play3.url !== play1.url, play3.url)
check('play 也认「第1集$https://…」整串', (await engine.handle('demo', 'play', { id: rows[0] })).url === play1.url)

// ---------------------------------------------------------------- 错误面
async function expectReject(p, needle) {
  try {
    await p
    return false
  } catch (e) {
    return String((e && e.message) || e).includes(needle)
  }
}
check('未知插件 → 可读错误', await expectReject(engine.handle('nope.plugin', 'home', {}), 'HPP 插件不存在'))
check('未知动作 → 可读错误', await expectReject(engine.handle('demo', 'videos', {}), '不支持的动作'))
check('占位地址跨包 → 拒绝', await expectReject(
  engine.handle('demo', 'play', { id: 'https://hpp.invalid/other.pack/101/main/e1' }), '属于其它包'))

// ---------------------------------------------------------------- 坏插件 / 超时（子进程隔离环境变量）
const badDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hpp-bad-'))
fs.writeFileSync(path.join(badDir, 'badmeta.js'),
  "export const meta = { id: 'badmeta', name: 'x', version: '1.0.0', protocol: 2 };\nexport default function () { return {} };\n")
fs.writeFileSync(path.join(badDir, 'loop.js'),
  "export const meta = { id: 'loop', name: 'x', version: '1.0.0', protocol: 1 };\n" +
  "export default function (hg) { return {\n" +
  "  home: { async getSections() { while (true) {} } },\n" +
  "  media: { async getDetail() { while (true) {} }, async resolvePlayback() { return { streams: [] } } },\n" +
  "}; }\n")

const { spawnSync } = require('node:child_process')
const enginePath = path.join(here, '..', 'hpp-engine.js')
const probe = spawnSync(process.execPath, ['-e', `
  process.env.HPPRT_SOURCES = ${JSON.stringify(badDir)};
  const e = require(${JSON.stringify(enginePath)});
  (async () => {
    try { await e.handle('badmeta','home',{}); console.log('NO_ERROR') }
    catch (err) { console.log(String(err.message)) }
  })();
`], { encoding: 'utf8' })
check('protocol!=1 被拒', String(probe.stdout).includes('protocol'), String(probe.stdout).trim())

const tLoop = Date.now()
/*
 * 死循环用例走 detail 而不是 home：home 有软预算降级（慢/挂都会降成空列表 +
 * catalog.list 兜底，这是有意为之，见 doHome 注释），拿不到"被掐断"的信号。
 * detail 没有降级分支，超时必然上抛 —— 用它验证 vm timeout 真的生效。
 */
const probe2 = spawnSync(process.execPath, ['-e', `
  process.env.HPPRT_SOURCES = ${JSON.stringify(badDir)};
  process.env.HPPRT_TIMEOUT_MS = '1200';
  const e = require(${JSON.stringify(enginePath)});
  (async () => {
    try { await e.handle('loop','detail',{ids:['1']}); console.log('NO_ERROR') }
    catch (err) { console.log(String(err.message)) }
  })();
`], { encoding: 'utf8', timeout: 20000 })
const loopMs = Date.now() - tLoop
check('死循环插件被 vm timeout 掐断（不是进程挂死）',
  String(probe2.stdout).includes('超时') && loopMs < 15000, String(probe2.stdout).trim() + ' ' + loopMs + 'ms')

// home 的软预算降级：死循环也不能让 home 卡死后端（要么降级要么快速失败）
const probe2b = spawnSync(process.execPath, ['-e', `
  process.env.HPPRT_SOURCES = ${JSON.stringify(badDir)};
  process.env.HPPRT_TIMEOUT_MS = '1200';
  process.env.HPPRT_HOME_BUDGET_MS = '800';
  const e = require(${JSON.stringify(enginePath)});
  (async () => {
    const t = Date.now();
    try { const r = await e.handle('loop','home',{}); console.log('OK ' + (Date.now()-t) + ' ' + JSON.stringify(r.class)) }
    catch (err) { console.log('ERR ' + String(err.message)) }
  })();
`], { encoding: 'utf8', timeout: 20000 })
check('死循环插件 home 在软预算内降级返回（不把后端拖到超时）',
  /^OK \d+/.test(String(probe2b.stdout).trim()), String(probe2b.stdout).trim())

// ---------------------------------------------------------------- 汇总
try {
  fs.rmSync(stateDir, { recursive: true, force: true })
  fs.rmSync(badDir, { recursive: true, force: true })
} catch (_) {
  /* Windows 上偶发占用，忽略 */
}
console.log('\n===== HPP ' + pass + '/' + (pass + fail) + ' 通过 =====')
if (fail) process.exitCode = 1
