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
    const i = play.indexOf('function buildPlayDanmakuUrl')
    expect(i).toBeGreaterThan(-1)
    const body = play.slice(i, i + 1100)
    expect(body).toContain('resolveDirectDanmakuTarget(pr, window.location.href)')
    expect(body).toContain('proxyDanmakuByUrl(directDm.url')
    expect(body).toContain("via: 'spider'")
    expect(body).toContain('fallback:')
    expect(body).toContain('return proxyDanmaku(name, episode')
    const j = play.indexOf('const danmakuUrl = computed')
    expect(j).toBeGreaterThan(-1)
    expect(play.slice(j, j + 420)).toContain('buildPlayDanmakuUrl(play.value, title, epName.value')
    // 2026-12-18：新一集 play 未归属当前时返回空，防旧 play.danmaku 串集
    expect(play.slice(j, j + 420)).toContain('if (!playBelongsToCurrent.value) return')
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
    const end = server.indexOf('private static String safeDmHeaderParam', i)
    const body = server.slice(i, end > i ? end : i + 8000)
    expect(body).toContain('fetchDanmakuDirectCached')
    expect(body).toContain('sendDanmakuXml')
    expect(body).toContain('fallback=1')
    expect(body).toContain('fetchDanmakuAuto(clean, epNo, src')
    expect(body).toContain('DANMAKU_DIRECT_HEDGE_DELAY_MS')
    expect(body).toContain('hedgeDone.await')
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
    const body = server.slice(i, i + 1800)
    expect(body).toContain('X-Danmaku-Source')
    expect(body).toContain('X-Danmaku-Count')
    expect(body).toContain('X-Danmaku-Params')
    expect(body).toContain('X-Danmaku-Empty')
    expect(body).toContain('X-Danmaku-Empty-Kind')
    expect(body).toContain('X-Danmaku-Reason')
  })

  it('自动链全部为空标记 failed，直取合法空 XML 标记 no-data', () => {
    expect(server).toContain('ex.getResponseHeaders().set("X-Danmaku-Empty-Kind", "failed")')
    expect(server).toContain('ex.getResponseHeaders().set("X-Danmaku-Reason", "all-sources-empty")')
    const i = server.indexOf('private static void handleDanmakuDirect')
    const end = server.indexOf('private static String safeDmHeaderParam', i)
    const body = server.slice(i, end > i ? end : i + 8000)
    expect(body).toContain('validEmpty ? "no-data" : "failed"')
    expect(body).toContain('"source-empty"')
    expect(body).toContain('"fallback-no-match"')
    expect(body).toContain('"direct-failed"')
  })
})

describe('合法空 XML 与失败彻底区分', () => {
  const player = read('src/components/player/VideoPlayer.vue')
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('前端读取 X-Danmaku-Empty-Kind/no-data 不进入重试', () => {
    expect(player).toContain("res.headers.get('X-Danmaku-Empty-Kind')")
    expect(player).toContain("res.headers.get('X-Danmaku-Reason')")
    expect(player).toContain("const validEmpty = empty && emptyKind === 'no-data'")
    expect(player).toContain('} else if (validEmpty) {')
    expect(player).toContain("emptyKind === 'no-data' ? 'no-data' : 'failed'")
  })

  it('失败重试只重试一次（retry 保留 dmRetried，不被 clearDmRetry 复位）', () => {
    expect(player).toContain('retry?: boolean')
    expect(player).toContain('const retry = opts.retry === true')
    expect(player).toContain('loadDanmaku(url, { retry: true })')
  })

  it('CORS 暴露新头，前端能读到', () => {
    expect(server).toContain('X-Danmaku-Empty-Kind,X-Danmaku-Reason')
  })
})

describe('投屏/下一集统一接入 spider 弹幕', () => {
  const play = read('src/views/PlayView.vue')
  const api = read('src/api/index.ts')
  const prefetch = read('src/utils/playPrefetch.ts')

  it('buildCastEpisodes / pushCast 构造弹幕 URL 时优先 spider', () => {
    expect(play).toContain('buildPlayDanmakuUrl(nr, title, next.name')
    // 2026-12-18：当前集投屏优先手选弹幕源，其次自动 URL；下一集追加平台偏好
    expect(play).toContain('const castDanmakuUrl = buildCastCurrentDanmakuUrl(cb)')
    expect(play).toContain('function buildCastCurrentDanmakuUrl')
    expect(play).toContain('nextDm = appendDmPrefer(nextDm, castDmState.value.prefer)')
    expect(play).toContain('danmakuUrl: castDanmakuUrl')
  })

  it('下一集地址预取保存 danmaku 并触发直取预取', () => {
    expect(prefetch).toContain('danmaku?: string')
    expect(play).toContain('danmaku: hit.danmaku')
    expect(play).toContain("danmaku: typeof r.danmaku === 'string' ? r.danmaku : undefined")
    expect(play).toContain('prefetchedSpiderDmEp.add(next.name)')
    expect(play).toContain('prefetchDanmaku(displayTitle(), next.name, titleYear, {')
    expect(play).toContain('url: directDm.url')
  })

  it('prefetchDanmaku 支持直取 url；后端 prefetch 走 dmu 缓存', () => {
    expect(api).toContain("params.set('url', direct)")
    expect(api).toContain("params.set('via', opts.via)")
    expect(api).toContain('proxyDanmakuByUrl')
    expect(api).toContain('opts?.base || base()')
    const server = readRepo('server/host/src/shared/ApiServer.java')
    const i = server.indexOf('private static void handleDanmakuPrefetch')
    const body = server.slice(i, i + 4200)
    expect(body).toContain('final String directKey = direct.isEmpty() ? "" : "dmu|" + md5Hex(direct);')
    expect(body).toContain('fetchDanmakuDirectCached(')
    expect(body).toContain('DANMAKU_PREFETCHING.add(directKey)')
  })
})

describe('播放诊断面板弹幕指标', () => {
  const player = read('src/components/player/VideoPlayer.vue')

  it('collectDebug 输出状态/原因/请求耗时/缓存等指标', () => {
    expect(player).toContain('state,')
    expect(player).toContain('sourceKey: dmSource.value')
    expect(player).toContain('emptyKind: emptyKind || null')
    expect(player).toContain('retryInMs:')
    expect(player).toContain('requests: dmReqCount.value')
    expect(player).toContain('lastHttp: dmLastHttp.value')
    expect(player).toContain('lastMs: dmLastMs.value')
    expect(player).toContain('localCount: dmLocalCount.value')
    expect(player).toContain('diag: dmDiag.value')
  })

  it('播放信息面板保留上一版弹幕指标并只补充关键诊断项', () => {
    expect(player).toContain('弹幕 {{ debugSnapshot.biz.danmaku.count }}')
    expect(player).toContain('来源 {{ debugSnapshot.biz.danmaku.source }}')
    expect(player).toContain('覆盖 {{ pct(debugSnapshot.biz.danmaku.cover) }}')
    expect(player).toContain('dmStateLabel(debugSnapshot.biz.danmaku.state)')
    expect(player).toContain('重试倒计时')
    expect(player).toContain('dmReasonLabel(debugSnapshot.biz.danmaku.reason)')
    expect(player).toContain('洪峰采样')
    expect(player).not.toContain('debugSnapshot.biz.nativeDanmaku')
    expect(player).not.toContain('参数 {{ debugSnapshot.biz.danmaku.diag }}')
    expect(player).not.toContain('预取 {{ debugSnapshot.biz.prefetch }}')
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