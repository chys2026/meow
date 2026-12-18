import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 弹幕源优先级 / 直取缓存 / 防抖限流（2026-12-18）。
 *
 * 背景：BiliGuard 播放结果里本来带精确 B 站弹幕地址（?oid=...），
 * 但 PlayView 的 danmakuUrl 只按片名重建，导致精确地址被忽略、课堂/冷门片
 * 很容易落到「弹幕加载失败」。这里锁住修复链路，防止再退化。
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('spider 自带弹幕优先', () => {
  const play = read('src/views/PlayView.vue')
  const api = read('src/api/index.ts')

  it('PlayView 优先读取 play.danmaku，再回退 title 搜索', () => {
    const i = play.indexOf('const danmakuUrl = computed')
    expect(i).toBeGreaterThan(-1)
    const body = play.slice(i, i + 900)
    expect(body).toContain('play.value?.danmaku')
    expect(body).toContain('proxyDanmakuByUrl(spiderDm')
    expect(body).toContain("via: 'spider'")
    expect(body).toContain('fallback:')
    expect(body).toContain('proxyDanmaku(title')
  })

  it('proxyDanmakuByUrl 支持 via/header/fallback 参数', () => {
    const i = api.indexOf('export function proxyDanmakuByUrl')
    const body = api.slice(i, i + 1400)
    expect(body).toContain("params.set('via', opts.via)")
    expect(body).toContain("params.set('referer', h.referer)")
    expect(body).toContain("params.set('ua', h.ua)")
    expect(body).toContain("params.set('name', fb.name)")
    expect(body).toContain("params.set('episode', fb.episode)")
    expect(body).toContain("params.set('year', String(fb.year))")
  })
})

describe('后端直取分支：缓存 + 响应头 + 回退', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('handleDanmakuDirect 补齐缓存/响应头/空态和标题回退', () => {
    const i = server.indexOf('private static void handleDanmakuDirect')
    expect(i).toBeGreaterThan(-1)
    const body = server.slice(i, i + 2600)
    expect(body).toContain('fetchDanmakuDirectCached')
    expect(body).toContain('sendDanmakuXml')
    expect(body).toContain('fallback=1')
    expect(body).toContain('fetchDanmakuAuto(clean, epNo, src')
  })

  it('直取缓存 key 独立，命中后不回源', () => {
    const i = server.indexOf('private static String fetchDanmakuDirectCached')
    const body = server.slice(i, i + 2200)
    expect(body).toContain('String cacheKey = "dmu|" + md5Hex(url);')
    expect(body).toContain('danmakuDiskGet(cacheKey)')
    expect(body).toContain('DANMAKU_INFLIGHT.add(cacheKey)')
  })

  it('B 站直取补齐 UA/Referer，且合法空 XML 不误触发标题回退', () => {
    const i = server.indexOf('private static String fetchSpiderDanmakuXml')
    const body = server.slice(i, i + 1100)
    expect(body).toContain('BILI_DANMAKU_UA')
    expect(body).toContain('https://www.bilibili.com')
    expect(body).toContain('合法 XML 但 0 条弹幕也要原样返回')
    expect(body).not.toContain('return countTags(t) > 0 ? t : "";')
  })

  it('sendDanmakuXml 统一下发 X-Danmaku-* 头', () => {
    const i = server.indexOf('private static void sendDanmakuXml')
    const body = server.slice(i, i + 900)
    expect(body).toContain('X-Danmaku-Source')
    expect(body).toContain('X-Danmaku-Count')
    expect(body).toContain('X-Danmaku-Params')
    expect(body).toContain('X-Danmaku-Empty')
  })
})

describe('快速切换/预取限流保护', () => {
  const player = read('src/components/player/VideoPlayer.vue')
  const detail = read('src/views/DetailView.vue')
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('VideoPlayer 换集弹幕请求防抖 220ms，并在卸载时清定时器', () => {
    expect(player).toContain('let dmLoadDebounceTimer: number | undefined')
    expect(player).toContain('}, 220)')
    expect(player).toContain("window.clearTimeout(dmLoadDebounceTimer)\n    dmLoadDebounceTimer = undefined")
  })

  it('手选源返回空时显示暂无数据，不再挂假的重试文案', () => {
    expect(player).toContain('dmEmpty.value = false\n      dmNoData.value = list.length === 0 || empty')
  })

  it('详情页首集预取延迟 1.5s，离开页面取消', () => {
    expect(detail).toContain('let prefetchFirstTimer: number | undefined')
    expect(detail).toContain('}, 1500)')
    expect(detail).toContain('window.clearTimeout(prefetchFirstTimer)')
  })

  it('预取并发上限 + 自建聚合 host 本地 3 次/分钟软限流', () => {
    expect(server).toContain('new java.util.concurrent.Semaphore(2, true)')
    expect(server).toContain('DANMAKU_PREFETCH_SLOTS.tryAcquire()')
    expect(server).toContain('DANMAKU_CUSTOM_RATE_MAX = 3')
    expect(server).toContain('fetchDanmakuAggText(host, u, 12_000)')
    expect(server).toContain('if (!locallySkipped) markDanmakuHost(h, ok);')
  })

  it('诊断面板能识别 spider/direct/host/fallback', () => {
    expect(player).toContain("spider: '源自带'")
    expect(player).toContain("via === 'spider' ? '源自带弹幕'")
    expect(player).toContain("if (kv.get('fallback') === '1') out.push('直取失败已回退标题搜索')")
  })
})