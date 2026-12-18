import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-11-30 性能批：返回体感 / 海报管道 / 缓存失效点。
 *
 * 这些是**行为契约**（源码级），不是实现细节的复述：
 *  - 页面返回时先渲染旧数据，不清空、不闪骨架
 *  - 片库海报映射跨挂载持久化，卡片用 m_ 大图只在详情用 l_
 *  - 后端分类页/海报存储不再每次直连/整索引落盘
 *  - 搜索轮询降频、首屏海报 eager、hls 动态加载、页签列表渐进渲染
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8').replace(/\r\n/g, '\n')
}

const WEB = join('client', 'apps', 'web', 'src')
const home = read(WEB, 'views', 'HomeView.vue')
const search = read(WEB, 'views', 'SearchView.vue')
const category = read(WEB, 'views', 'CategoryView.vue')
const detail = read(WEB, 'views', 'DetailView.vue')
const library = read(WEB, 'views', 'LibraryView.vue')
const live = read(WEB, 'views', 'LiveView.vue')
const settings = read(WEB, 'views', 'SettingsView.vue')
const player = read(WEB, 'components', 'player', 'VideoPlayer.vue')
const posterImage = read(WEB, 'components', 'common', 'PosterImage.vue')
const cache = read(WEB, 'utils', 'resourceCache.ts')
const libApi = read(WEB, 'api', 'library.ts')

const api = read('server', 'host', 'src', 'shared', 'ApiServer.java')
const cms = read('server', 'host', 'src', 'shared', 'sources', 'CmsSource.java')
const posterStore = read('server', 'host', 'src', 'shared', 'core', 'PosterStore.java')

describe('通用资源缓存（SWR 基础件）', () => {
  it('模块级缓存 + 新鲜期 + 并发合并 + 失败回退旧值', () => {
    expect(cache).toContain('const mem = new Map<string, Entry>()')
    expect(cache).toContain('const inflight = new Map<string, Promise<unknown>>()')
    expect(cache).toContain('export function cacheGet<T>')
    expect(cache).toContain('export function cacheSet<T>')
    expect(cache).toContain('export async function cachedLoad<T>')
    // 源抖了但手上还有旧数据：返回旧值，不把页面打成错误态
    expect(cache).toContain('return { data: hit.data, hit: true, stale: true }')
  })
})

describe('返回体感：页面先渲染旧数据，再静默刷新', () => {
  it('首页：缓存恢复 + 静默刷新，不清空不闪骨架', () => {
    expect(home).toContain('function restoreHomeSnap()')
    expect(home).toContain('async function loadHome(retry = 0, silent = false)')
    expect(home).toContain('if (!silent) {\n    loading.value = true')
    // 静默刷新失败不报错（旧内容还在屏幕上）
    expect(home).toContain('if (silent) return')
    // 当前分类按站点记住
    expect(home).toContain('function savedTid(')
    expect(home).toContain('localStorage.setItem(tidStoreKey(s), tid)')
  })

  it('首页：首屏列表攒齐后一次性替换（不边拉边闪）', () => {
    expect(home).toContain('const acc: VodItem[] = []')
    expect(home).toContain('list.value = acc')
  })

  it('搜索：同一关键词返回先渲染缓存，保留源筛选/范围', () => {
    expect(search).toContain('function restoreSearchSnap(')
    expect(search).toContain('siteFilter.value = hit.siteFilter')
    expect(search).toContain('scope.value = hit.scope')
    // watch 里先 restore 再静默 run/接续任务
    expect(search).toContain('function restoreSearchSnap(')
    expect(search).toMatch(
      /const restored = restoreSearchSnap\(k\)\s*\n\s*void run\(false, 0, restored\.had, restored\.taskId\)/,
    )
    // 静默模式不清空
    expect(search).toContain('if (!silent) {\n    error.value = \'\'')
  })

  it('搜索：轮询自适应（首批 250ms 尽快上屏，长尾退回 800ms 省请求）', () => {
    expect(search).toContain('const SEARCH_POLL_FAST_MS = 250')
    expect(search).toContain('const SEARCH_POLL_SLOW_MS = 800')
    expect(search).toContain('searchPollDelay(')
  })

  it('分类页：缓存恢复 + 静默刷新 + 滚动恢复', () => {
    expect(category).toContain('function catRestore()')
    expect(category).toContain('async function loadFirst(silent = false)')
    expect(category).toContain("useReturnRestore('category')")
    expect(category).toContain('const had = catRestore()')
  })

  it('详情页：5 分钟缓存，播放页返回先渲染再刷新', () => {
    expect(detail).toContain('const DETAIL_TTL = 5 * 60_000')
    expect(detail).toContain('function restoreDetail()')
    expect(detail).toContain('async function load(silent = false)')
    expect(detail).toContain('const had = restoreDetail()')
  })
})

describe('片库：海报映射持久化 + 尺寸分档', () => {
  it('posters 映射落 localStorage（按 apiBase 回拼端口）', () => {
    expect(library).toContain("const POSTER_STORE_KEY = 'meow.library.posters.v1'")
    expect(library).toContain('function hydratePosters()')
    expect(library).toContain('function savePostersNow()')
    expect(library).toContain('return apiBase() + u.slice(i)')
    // 卸载前把最后一批刮削结果落盘
    expect(library).toContain('savePostersNow()\n  }')
  })

  it('卡片墙用 m_，详情头图才抬 l_', () => {
    expect(libApi).toContain("export function posterUrl(src: string, size: 'l' | 'm' | 's' = 'l')")
    expect(libApi).toContain('export function posterBig(')
    expect(library).toContain("posterUrl(m.poster, 'm')")
    expect(library).toContain('function bigGroupPosterOf(')
    expect(library).toContain(':src="bigGroupPosterOf(activeGroup)"')
  })

  it('大目录渐进渲染（120 一批）', () => {
    expect(library).toContain('const CARD_STEP = 120')
    expect(library).toContain('dirsShown')
    expect(library).toContain('groupsShown')
    expect(library).toContain('显示更多影片（还有 {{ groupsLeft }} 部）')
  })
})

describe('列表渐进渲染 / 首屏图 / 包体', () => {
  it('直播台列表面板滚到底自动加载下一段（面板内不放原生按钮）', () => {
    expect(live).toContain('const GUIDE_STEP = 120')
    expect(live).toContain('const guideShown = computed(')
    expect(live).toContain('function onGuideScroll(')
    expect(live).toContain('@scroll.passive="onGuideScroll"')
  })

  it('首屏海报 eager + 高优先级 + async 解码', () => {
    expect(posterImage).toContain(':loading="priority ? \'eager\' : \'lazy\'"')
    expect(posterImage).toContain(':fetchpriority="priority ? \'high\' : \'auto\'"')
    expect(posterImage).toContain('decoding="async"')
    // 首页/搜索前 12 张标 priority
    expect(home).toContain(':priority="i < 12"')
    expect(search).toContain(':priority="i < 12"')
  })

  it('hls.js 动态加载（非 HLS 不再白载 594KB）', () => {
    expect(player).not.toMatch(/^import Hls from 'hls\.js'$/m)
    expect(player).toContain('async function loadHls()')
    expect(player).toContain("await import('hls.js')")
    expect(player).toContain('const Hls = await loadHls()')
  })

  it('设置页插件轮询在页面不可见时暂停', () => {
    expect(settings).toContain(
      "pluginTimer = window.setInterval(() => {\n      if (document.visibilityState === 'visible') void refreshPlugins()\n    }, 3000)",
    )
  })
})

describe('后端：分类缓存 / 海报存储 / 图片管道 / gzip', () => {
  it('分类页 2 分钟短缓存（返回/翻页不再直连源站）', () => {
    expect(cms).toContain('CAT_TTL_MS = 2 * 60_000L')
    expect(cms).toContain('CAT_CACHE.get(ck)')
    expect(cms).toContain('CAT_CACHE.put(ck, new CatCache(json))')
  })

  it('海报存储：内存 LRU + 合并落盘 + 淘汰降频 + 异步写盘', () => {
    expect(posterStore).toContain('private static final LinkedHashMap<String, byte[]> MEM')
    // 64MB 是 64 位/容器默认；32 位 Android 收紧到 16MB（2026-12-01 稳定性）
    expect(posterStore).toContain('is32BitAndroid() ? 16L * 1024 * 1024 : 64L * 1024 * 1024')
    expect(posterStore).toContain('private static void schedulePersist()')
    expect(posterStore).toContain('EVICT_EVERY = 64')
    expect(posterStore).toContain('public static void putAsync(')
    // put 不再每张图都同步写整索引
    expect(posterStore).not.toContain('index().put(url, new JSONObject().put("f", name).put("at", System.currentTimeMillis()));\n                persistIndex();')
  })

  it('图片：上游并发闸 + 同 URL single-flight + 响应后落盘', () => {
    expect(api).toContain('new java.util.concurrent.Semaphore(16)')
    expect(api).toContain('IMAGE_INFLIGHT.putIfAbsent(realUrl, flight)')
    expect(api).toContain('writeImageResponse(ex, realUrl, data, real, ct)')
    expect(api).toContain('core.PosterStore.putAsync(realUrl, data, real)')
  })

  it('API 文本响应 gzip（>1KB 且客户端声明）', () => {
    expect(api).toContain('GZIPOutputStream')
    expect(api).toContain('data.length > 1024')
    expect(api).toContain('Content-Encoding", "gzip"')
    expect(api).toContain('Vary", "Accept-Encoding"')
  })
})
