import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { DanmakuRenderer, type Danmu } from '../src/components/player/danmaku'

/**
 * 弹幕体验优化（2026-12-18）：
 *   · 空态/失败可操作反馈 + 慢加载提示 + 立即重试（绕过负缓存）
 *   · 直取超时缩短 + 失败前并行 hedge 标题回退
 *   · 下集预取提前到 8 秒 + 失败重试一次
 *   · 详情页首集预取先探 play，spider 弹幕直取预热
 *   · 预设档位小屏/矮屏自动补偿（大屏和 custom 不变）
 *   · 屏蔽词支持 /正则/i、播放器面板直接编辑并即时重过滤
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

const mk = (time: number, text: string): Danmu => ({
  time,
  mode: 1,
  size: 25,
  color: '#ffffff',
  text,
})

describe('空态/失败反馈与立即重试', () => {
  const player = read('src/components/player/VideoPlayer.vue')

  it('慢加载 1.5 秒提示、浮层不抢 TV 焦点、顶栏/浮层有重试和搜索入口', () => {
    expect(player).toContain('const dmSlowLoading = ref(false)')
    expect(player).toContain('}, 1500)')
    expect(player).toContain('const dmFloatNotice = computed')
    expect(player).toContain('v-if="dmFloatNotice && !showCtrl && !errorMsg && !locked"')
    expect(player).toContain("isTvEnv() ? 'pointer-events-none' : 'pointer-events-auto'")
    expect(player).toContain('@click.stop="retryDanmakuNow()"')
    expect(player).toContain('@click.stop="openDmSearchFromNotice()"')
    expect(player).toContain("dmEmptyKind === 'failed' ? '弹幕仍加载失败，可手动搜索' : '本集暂无弹幕'")
  })

  it('立即重试走 force 前台路径并绕过失败负缓存；手选则 pick+fresh', () => {
    expect(player).toContain('if (props.danmakuUrl) void loadDanmaku(props.danmakuUrl, { force: true })')
    expect(player).toContain('void loadDanmaku(proxyDanmakuByUrl(dmOverrideUrl.value), { fresh: true, pick: true })')
    expect(player).toContain('const force = opts.force === true')
    expect(player).toContain('const bypassCache = fresh || force')
    expect(player).toContain('const foreground = pick || force || (!fresh && !serverOnly)')
    expect(player).toContain('if (!bypassCache && !serverOnly)')
    expect(player).toContain('const res = await fetch(bypassCache ? freshDanmakuUrl(url) : url, init)')
  })
})

describe('直取失败不串行长等：4 秒超时 + 并行 hedge', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('直取超时缩短为 4 秒，1.5 秒未返回时后台并行标题搜索', () => {
    expect(server).toContain('private static final int DANMAKU_DIRECT_TIMEOUT_MS = 4_000;')
    expect(server).toContain('private static final long DANMAKU_DIRECT_HEDGE_DELAY_MS = 1_500L;')
    expect(server).toContain('private static final long DANMAKU_DIRECT_HEDGE_WAIT_MS = 9_000L;')
    expect(server).toContain('Thread.sleep(DANMAKU_DIRECT_HEDGE_DELAY_MS);')
    expect(server).toContain('if (directDone.get()) return;')
    expect(server).toContain('hedgeStarted.set(true);')
    expect(server).toContain('hedgeDone.await(DANMAKU_DIRECT_HEDGE_WAIT_MS')
    expect(server).toContain('if (hedgeXml[0] != null) xml = hedgeXml[0];')
    expect(server).toContain('String body = fetchText(url, DANMAKU_DIRECT_TIMEOUT_MS')
  })

  it('直取返回数据或合法空 XML 时优先直取，不消费 hedge；快速失败立即走标题链', () => {
    const i = server.indexOf('private static void handleDanmakuDirect')
    const end = server.indexOf('private static String safeDmHeaderParam', i)
    const body = server.slice(i, end > i ? end : i + 8000)
    expect(body).toContain('if (xml.isEmpty() && !clean.isEmpty()) {')
    expect(body).toContain('} else {\n                // 直取快速失败')
    expect(body).toContain('directDone.set(true);')
  })
})

describe('预取更早触发 + 失败重试一次', () => {
  const play = read('src/views/PlayView.vue')
  const detail = read('src/views/DetailView.vue')

  it('下集预取阈值 30s → 8s，空结果/异常允许重试一次且只一次', () => {
    expect(play).toContain('const PLAY_PREFETCH_AFTER_SEC = 8')
    expect(play).toContain('const prefetchedPlayAttempts = new Map<string, number>()')
    expect(play).toContain('function retryPrefetchNextPlayOnce(key: string)')
    expect(play).toContain('if (used >= 1) return')
    expect(play).toContain('prefetchedPlayEp.delete(key)')
    expect(play).toContain('prefetchArmed = false')
    expect(play).toContain("prefetchState.value = ''")
    expect(play).toContain("notePrefetch('fail:empty')")
    expect(play).toContain('retryPrefetchNextPlayOnce(key)')
    expect(play).toContain('retryPrefetchNextPlayOnce(key)\n  }\n}')
  })

  it('详情页首集预取先探 play：spider 弹幕预热直取，否则回退标题；离开页面不再触发', () => {
    const i = detail.indexOf('function maybePrefetchFirstDanmaku')
    const body = detail.slice(i, i + 1700)
    expect(detail).toContain('let detailUnmounted = false')
    expect(detail).toContain('detailUnmounted = true')
    expect(body).toContain('const pr = await fetchPlay(site, line.name, first.url)')
    expect(body).toContain("const spiderDm = typeof pr?.danmaku === 'string' ? pr.danmaku.trim() : ''")
    expect(body).toContain("via: 'spider'")
    expect(body).toContain('if (detailUnmounted || mySeq !== prefetchFirstSeq) return')
    expect(body).toContain('prefetchDanmaku(name, first.name, year)')
  })
})

describe('默认预设的矮屏自适应（autoFit）', () => {
  afterEach(() => {
    document.body.innerHTML = ''
  })

  function makeHost(w: number, h: number): HTMLDivElement {
    const host = document.createElement('div')
    Object.defineProperty(host, 'clientWidth', { value: w, configurable: true })
    Object.defineProperty(host, 'clientHeight', { value: h, configurable: true })
    document.body.appendChild(host)
    return host
  }

  it('手机横屏（390 高）预设档自动补偿区域和透明度；大屏（720 高）保持原值', () => {
    const short = new DanmakuRenderer(makeHost(844, 390), {
      area: 0.55,
      opacity: 0.65,
      autoFit: true,
    })
    expect(short.debugState().area).toBeGreaterThan(0.55)
    expect(Number(short.debugState().opacity)).toBeGreaterThan(0.65)
    short.destroy()

    const big = new DanmakuRenderer(makeHost(1280, 720), {
      area: 0.55,
      opacity: 0.65,
      autoFit: true,
    })
    expect(big.debugState().area).toBe(0.55)
    expect(big.debugState().opacity).toBe('0.65')
    big.destroy()
  })

  it('autoFit=false（custom 档）严格按用户数值，不补偿', () => {
    const r = new DanmakuRenderer(makeHost(844, 390), {
      area: 0.55,
      opacity: 0.65,
      autoFit: false,
    })
    expect(r.debugState().area).toBe(0.55)
    expect(r.debugState().opacity).toBe('0.65')
    r.destroy()
  })

  it('VideoPlayer 仅预设档位启用 autoFit；面板提示自适应', () => {
    const player = read('src/components/player/VideoPlayer.vue')
    expect(player).toContain("autoFit: p.danmakuDensity !== 'custom'")
    expect(player).toContain("autoFit: prefs.value.danmakuDensity !== 'custom'")
    expect(player).toContain('小屏/矮屏会自动补偿显示区域与透明度')
  })
})

describe('屏蔽词：正则 + 面板编辑 + 即时重过滤', () => {
  const player = read('src/components/player/VideoPlayer.vue')
  const rules = read('src/components/player/dmRules.ts')

  it('支持 /正则/i 规则，非法正则降级为普通词', () => {
    expect(rules).toContain('const m = /^\\/(.+)\\/([a-zA-Z]*)$/.exec(token)')
    expect(rules).toContain("const flags = m[2].replace(/[^imsu]/g, '')")
    expect(rules).toContain('r.re.lastIndex = 0')
    expect(rules).toContain('text.toLowerCase().includes(r.lower)')
  })

  it('播放器面板可直接编辑并即时重过滤当前队列和在场弹幕', () => {
    expect(player).toContain('const dmBlockEdit = ref')
    expect(player).toContain('function applyDmBlockLocal(raw: string)')
    expect(player).toContain('dm.value?.retainActive((d) => !isBlockedDmText(d.text, rules))')
    expect(player).toContain('function commitDmBlockEdit()')
    expect(player).toContain('prefs.value = savePrefs({ danmakuBlock: raw })')
    expect(player).toContain('v-model="dmBlockEdit"')
    expect(player).toContain('@change="commitDmBlockEdit()"')
    expect(player).toContain('修改后立即重过滤当前弹幕')
    expect(player).toContain('if (next !== dmBlockWordsLocal.value) applyDmBlockLocal(next)')
  })

  it('retainActive 立即从渲染器移除命中弹幕', () => {
    const host = document.createElement('div')
    Object.defineProperty(host, 'clientWidth', { value: 800, configurable: true })
    Object.defineProperty(host, 'clientHeight', { value: 450, configurable: true })
    document.body.appendChild(host)
    const r = new DanmakuRenderer(host)
    r.load([mk(0.1, '保留'), mk(0.2, '剧透滚'), mk(0.3, '保留2')])
    r.sync(0.5)
    expect(r.debugActive()).toHaveLength(3)
    r.retainActive((d) => !d.text.includes('剧透'))
    expect(r.debugActive().map((d) => d.text)).toEqual(['保留', '保留2'])
    r.destroy()
  })
})