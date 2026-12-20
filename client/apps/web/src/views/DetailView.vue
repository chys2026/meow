<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  apiBase,
  cancelSearch,
  fetchDetail,
  fetchDoubanCredits,
  fetchPlay,
  fetchSearchSnapshot,
  parsePlayLines,
  prefetchDanmaku,
  proxyImage,
  startSearch,
} from '@/api'
import { getReusableSearchSession } from '@/api/searchSession'
import { startBatchCache } from '@/api/library'
import { embedExpand, embedMinimize, embedPlay, hasEmbedPlayer, platformName } from '@/api/nativeBridge'
import type { Candidate, SearchGroup, VodItem } from '@/api/types'
import { isFavorite, toggleFavorite } from '@/stores/favorites'
import {
  consumeNewEpisodes,
  recordUpdateHit,
  sessionNewEpisodes,
  type NewEpisodesRange,
} from '@/stores/favUpdates'
import { episodeNumber, findHistoryByTitle, getProgress, listHistory, pushHistory } from '@/stores/history'
import { getLinePref } from '@/stores/linePref'
import { useAppStore } from '@/stores/app'
import { getPrefs } from '@/stores/prefs'
import PosterImage from '@/components/common/PosterImage.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import { cleanIntro, cleanLine, pickVodName } from '@/utils/introText'
import { haptic } from '@/utils/haptic'
import { cacheGet, cacheSet } from '@/utils/resourceCache'
import { isFnosAppWebView } from '@/compat/shell'
import { resolveDirectDanmakuTarget } from '@/utils/hongguoDanmaku'
import { useAmbient } from '@/composables/useAmbient'
import { useSiteName } from '@/composables/useSiteName'

const route = useRoute()
const router = useRouter()
const store = useAppStore()
/**
 * 站点 key → 当前站点表里的中文名。
 *
 * ★ 写历史必须按「这次打开的 site」取名，不能用 `store.currentSite`：
 *   那个是首页当前选中的源（比如豆瓣索引），从搜索/换源进来时会把
 *   「干饭」的记录写成「豆瓣」；一旦该源以后从配置里消失，历史页查不到 key，
 *   就会 fallback 显示成错误的「豆瓣」（2026-12-10 用户实报）。
 */
const siteNameOf = useSiteName()
const site = route.params.site as string
const id = route.params.id as string

const item = ref<VodItem | null>(null)
const lines = ref<Array<{ name: string; episodes: Array<{ name: string; url: string }> }>>([])
const activeLine = ref(0)
const loading = ref(true)
const error = ref('')
/** 拿不到详情时，用入口带来的片名转去搜索页（见 load()） */
const fallbackTitle = ref('')

// 氛围色：海报平均色 → 顶部径向渐变（采样/缓存/降级都在组合式里，
// 片库影片层共用同一套 —— 见 composables/useAmbient.ts）
const ambientStyle = useAmbient(() => item.value?.vod_pic)

/*
 * 大标题收缩（iOS large title，2026-12-02）：片名滚过顶栏后，在顶栏下沿
 * 渐显一条窄条片名；点击滚回顶部（iOS 同款行为）。
 * 判据用 h1 的几何位置而不是写死滚动值 —— 横竖屏 hero 高度不同。
 * rAF 节流；TV 上焦点滚动同样驱动 window.scroll，行为一致。
 */
const titleEl = ref<HTMLElement | null>(null)
const showCompact = ref(false)
let compactRaf = 0
function evalCompact() {
  if (compactRaf) return
  compactRaf = requestAnimationFrame(() => {
    compactRaf = 0
    const el = titleEl.value
    showCompact.value = !!el && el.getBoundingClientRect().bottom < 72
  })
}
function scrollTop() {
  window.scrollTo({ top: 0, behavior: 'smooth' })
}
let prefetchFirstTimer: number | undefined
/** 线路/集数切换代数：旧线路的在途 fetchPlay 晚到不能把旧线弹幕写进预热 */
let prefetchFirstSeq = 0
let detailUnmounted = false
onMounted(() => window.addEventListener('scroll', evalCompact, { passive: true }))
onBeforeUnmount(() => {
  detailUnmounted = true
  prefetchFirstSeq++
  window.removeEventListener('scroll', evalCompact)
  if (compactRaf) cancelAnimationFrame(compactRaf)
  if (prefetchFirstTimer) {
    window.clearTimeout(prefetchFirstTimer)
    prefetchFirstTimer = undefined
  }
})

/**
 * 这个条目来自哪个源（显示名，如「金牌」）。
 *
 * <p>为什么要显示：搜索是聚合的，同一部片可能有十几个源；点进详情后
 * 「播放源」列的是**这个源自己的线路名**（4K / 腾音-4K-限 / CO-4K-限…），
 * 看不出是哪家。用户在两部同名片之间对比时，没有源名就分不清自己在哪。
 *
 * <p>取不到显示名时返回空串（不显示）——宁可没有，也不要甩一个内部 key
 * （Jpys）给用户看。
 */
const siteLabel = computed(() => {
  const s = store.sites.find((x) => x.key === site)
  return s?.name || ''
})

/**
 * 详情 500 时一键看日志（issue #18）。
 *
 * <p>错误页只显示一句中文原因；真实堆栈在日志页。带上站点名预筛，
 * 用户/客服不必自己猜关键词。
 */
function openLogs() {
  void router.push({ path: '/logs', query: { kw: siteLabel.value || site } })
}

// ---------------------------------------------------------------- 简介展开

/** 简介默认折叠 4 行；真的放不下时才给「展开简介」 */
const descExpanded = ref(false)
const descEl = ref<HTMLElement | null>(null)
/** 这段简介是否**真的**被折叠了（短简介不该出现按钮） */
const descClamped = ref(false)
// 源站简介里混着标签/BBcode/JSON（实测 B 站源首行就是 {"id":…}），渲染前统一净化
const descText = computed(() => cleanIntro(item.value?.vod_content))

/**
 * 判断简介有没有被 4 行截断。
 *
 * <p>`scrollHeight > clientHeight` 在 `-webkit-line-clamp` 下是可靠的
 * （MuMu 实测：110 字 → 137 > 91）。老内核万一量不出来，用字数兜底：
 * 左栏固定 30rem、4 行约 120 个汉字，超过 150 字一定放不下——
 * 宁可多给一个点了没变化的按钮，也不要让长简介在投影仪上永远被截断。
 */
function measureDesc() {
  if (descExpanded.value) return
  const el = descEl.value
  if (!el) return
  descClamped.value = el.scrollHeight > el.clientHeight + 2 || descText.value.length > 150
}

function onDescResize() {
  onEpViewportResize()
  void nextTick(measureDesc)
}

watch(descText, () => {
  descExpanded.value = false
  void nextTick(measureDesc)
})

/** 收藏状态：以 localStorage 为准，详情页加载完才知道 site/vod_id */
const favorited = ref(false)

function syncFavorite() {
  favorited.value = isFavorite(site, id)
}

function onToggleFavorite() {
  const v = item.value
  if (!v) return
  favorited.value = toggleFavorite({
    site,
    vod_id: v.vod_id || id,
    vod_name: v.vod_name || '',
    vod_pic: v.vod_pic || '',
    vod_remarks: v.vod_remarks || '',
  })
  // 收藏是用户主动落锤的动作，给一下短震动（安卓；iOS 静默跳过）
  haptic(12)
}

/**
 * 详情会话缓存（2026-11-30 性能批）。
 *
 * <p>播放页 → 返回详情会重新挂载并再打一次 `/detail`（宿主 CmsSource 没有
 * 详情缓存，一次 0.2~2 秒）。详情在几分钟内不会变，这里记住"影片 + 线路表"，
 * 返回先渲染，再静默刷新。
 */
type DetailLines = Array<{ name: string; episodes: Array<{ name: string; url: string }> }>
const DETAIL_TTL = 5 * 60_000

function detailKey(s: string, i: string): string {
  return `detail:${s}:${i}`
}

function restoreDetail(): boolean {
  const hit = cacheGet<{ v: VodItem; lines: DetailLines }>(detailKey(site, id), DETAIL_TTL)
  const d = hit?.data
  if (!d?.v) return false
  item.value = d.v
  lines.value = d.lines || []
  loading.value = false
  if (lines.value.length > 1) {
    const want = getLinePref(site, d.v.vod_id || id)
    const i = lines.value.findIndex((l) => l.name === want)
    if (i >= 0) activeLine.value = i
  }
  // 本地状态（收藏/新集数）在恢复时立刻对齐，不等后台刷新
  syncFavorite()
  computeNewEpisodes(d.v)
  return true
}

async function load(silent = false) {
  if (!silent) {
    loading.value = true
    error.value = ''
    fallbackTitle.value = ''
  }
  try {
    const r = await fetchDetail(site, id)
    const v = r.list?.[0]
    if (!v) {
      // 静默刷新拿到空（源抖动）：保留屏幕上的旧详情，不报错也不跳搜索
      if (silent) return
      /*
       * 该源拿不到详情 → 直接转去搜索页搜片名（2026-11-03 用户要求）。
       *
       * <p><b>为什么是"转走"而不是"停在空页面"</b>：实测这类情况集中在豆瓣源——
       * 它的 `/detail` 返回空 list（列表页有海报和片名，但详情接口不给数据）。
       * 用户在首页/榜单点进海报，看到的是一整屏空白 +「未获取到详情」，
       * 唯一的出路是手动按返回再去搜。而"这个片名"恰好在进页面前就有了。
       *
       * <p>片名来源依次退：路由 query 的 `name`（入口带上来的）→ 上一次
       * 列表里记住的 → 没有就不跳（空关键词搜索页毫无意义）。
       * 跳转用 replace：详情页本身已经是死路，留在返回栈里只会让用户
       * 按返回时又回到空白页。
       */
      /*
       * 后端明确给了原因（code=-1 + msg）时**先显示它**：
       * 「加密接口，本构建不支持」「该源缺少依赖类」比"未获取到详情"有用得多，
       * 也是 issue #18 的验收口径。只有真的空 list（豆瓣这类）才走搜索兜底。
       */
      if (r.msg) {
        error.value = r.msg
        return
      }
      const t = String(route.query.name || '').trim()
      if (t) {
        fallbackTitle.value = t
        void router.replace({ name: 'search', query: { wd: t } })
        return
      }
      error.value = '未获取到详情'
      return
    }
    // 上游 vod_name 可能是 `id$$$片名$$$海报$$$备注` 的打包串（实测「荐片」）。
    // 在入口洗一次，标题/收藏/历史/play query（→弹幕 name）就全干净了；
    // 后端 cleanName() 仍是第二道防线（旧历史数据）。
    if (v.vod_name) v.vod_name = pickVodName(v.vod_name)
    item.value = v
    lines.value = parsePlayLines(v.vod_play_from || '', v.vod_play_url || '')
    // 记住这次详情：返回详情页先渲染，再静默刷新（见 restoreDetail）
    cacheSet(detailKey(site, id), { v, lines: lines.value })
    if (!lines.value.length) {
      error.value = '该片暂无播放源'
      // 没有播放源 → 主动找「其他源」，空态直接给能播的清单（2026-11-30）
      void loadOtherSources()
    }
    computeNewEpisodes(v)
    // 优先落到用户上次在这部片上选的线路（源站改过名字就退回第一条）
    if (lines.value.length > 1) {
      const want = getLinePref(site, v.vod_id || id)
      const i = lines.value.findIndex((l) => l.name === want)
      if (i >= 0) activeLine.value = i
    }
    // 点开详情页就记一笔历史：用户可能只是想看看简介，
    // 但它确实是"最近关注过的片"，历史页该能找回。不带进度字段，
    // mergeInto 会沿用已有进度，不会把之前的续播点抹掉。
    pushHistory(
      {
        site,
        siteName: siteNameOf(site),
        vod_id: v.vod_id || id,
        vod_name: v.vod_name || '',
        vod_pic: v.vod_pic || '',
        vod_remarks: v.vod_remarks || '',
        at: Date.now(),
      },
      { notify: false },
    )
    syncFavorite()
    void loadCredits()
    maybePrefetchFirstDanmaku(v.vod_name || '')
  } catch (e: any) {
    if (!silent) error.value = e?.message || String(e)
  } finally {
    if (!silent) loading.value = false
  }
}

// ---------------------------------------------------------------- 自上次看的新集数
//
// 追剧用户的回访路径是"详情页 → 播放页"，不是收藏页。所以"有没有更新"
// 在这里判：本次 detail 响应里 remarks / 剧集表都是现成的，对比是纯本地
// 操作（读一次快照 + 写回），**零额外请求**。
//
// 基线 = favUpdates 的 seen（上次打开详情页/收藏那一刻的 remarks）。

/** 自上次看新增的集数范围（null = 没有可比基准或没有新增） */
const newEps = ref<NewEpisodesRange | null>(null)

function computeNewEpisodes(v: VodItem) {
  const vid = v.vod_id || id
  // 各线路集数可能不同（有的源线路二少几集），按最长的算 —— 标新时
  // 每条线路按自己的格子数截断，短线路自动少标
  const total = lines.value.reduce((m, l) => Math.max(m, l.episodes.length), 0)
  // 会话内已经算过（详情 → 播放 → 返回详情）就直接用，别把基线再推一遍
  newEps.value = sessionNewEpisodes(site, vid) || consumeNewEpisodes(site, vid, v.vod_remarks || '', total)
  if (newEps.value && isFavorite(site, vid)) {
    // 只给收藏中的剧挂未读提醒：顶栏红点数的是 hits 总数，
    // 非收藏的剧挂进去会让红点数字和收藏页对不上
    recordUpdateHit(site, vid, v.vod_remarks || '')
  }
}

/** 集数序号（0 起）是不是"上次看之后新出的" */
function isNewEp(index: number): boolean {
  const r = newEps.value
  return !!r && index >= r.from - 1
}

/**
 * 详情页预取第一集弹幕。
 *
 * <p><b>为什么是详情页</b>：播放页的「下集预取」只覆盖第 2 集往后，
 * **第 1 集永远是冷启动** —— 而这恰恰最常被点（新剧、试看）。
 * 用户在详情页挑线路、看简介通常停留 3–10 秒，正好够 danmu_api 跑完
 * （实测 5–14 秒，多数落在 8 秒内）；等他点播放时缓存已经热了。
 *
 * <p><b>只对「没看过」的片预取</b>（2026-11-02 用户口径：历史页进详情页没必要，
 * 正常搜索/首页进详情页才该预取）：
 * 有观看进度的片，用户要么点「继续观看」（直接跳播放页，跳过本页逻辑），
 * 要么进详情页后自己挑已看过的那一集 —— 两种都不会点第 1 集。
 * 给这样的片预取第 1 集纯属浪费一次聚合请求（还可能占上游限流额度）。
 *
 * <p>失败一律沉默：预取是纯优化，不该在详情页弹任何错误。
 * 后端自己判定（开关关闭回 disabled，已缓存回 cached）。
 */
function maybePrefetchFirstDanmaku(name: string) {
  if (!name) return
  // 看过这部片（哪怕只看到 1 分钟）→ 不预取第 1 集
  if (getProgress({ site, vod_id: item.value?.vod_id || id })) return
  const line = lines.value[activeLine.value]
  const first = line?.episodes?.[0]
  if (!first?.name) return
  /*
   * 延迟 1.5s 再预取：快速浏览多部剧时只有停留的那部真正消耗上游额度；
   * 离开页面时 onBeforeUnmount 会清掉定时器，避免后台积压预取。
   */
  if (prefetchFirstTimer) window.clearTimeout(prefetchFirstTimer)
  const seq = ++prefetchFirstSeq
  prefetchFirstTimer = window.setTimeout(() => {
    prefetchFirstTimer = undefined
    const mySeq = seq
    void (async () => {
      const year = item.value?.vod_year || ''
      /*
       * 2026-12-18：详情页首集预取不再只按标题。
       * 先轻量探一次 play：如果线路自带 spider 精确弹幕地址，直接预热
       * `dmu|url` 直取缓存（与播放页命中同一个 key）；没有 spider 或探取
       * 失败才回退按标题预热，保持旧行为不丢。
       */
      try {
        const pr = await fetchPlay(site, line.name, first.url)
        if (detailUnmounted || mySeq !== prefetchFirstSeq) return
        const directDm = resolveDirectDanmakuTarget(pr, window.location.href)
        if (directDm) {
          prefetchDanmaku(name, first.name, year, {
            url: directDm.url,
            via: 'spider',
            header: directDm.header,
          })
          return
        }
      } catch {
        if (detailUnmounted || mySeq !== prefetchFirstSeq) return
      }
      if (detailUnmounted || mySeq !== prefetchFirstSeq) return
      prefetchDanmaku(name, first.name, year)
    })()
  }, 1500)
}

const inlineEpisode = ref('')
const inlineLoading = ref(false)

function play(ep: { name: string; url: string }) {
  const line = lines.value[activeLine.value]
  if (platformName() === 'tv' && hasEmbedPlayer()) {
    void playInline(ep, line?.name || '')
    return
  }
  /*
   * 飞牛 App：点播放就顺手进全屏，进播放页后 App 自绘的标题栏/状态栏已经没了
   * （对齐影视"点开即全屏"的观感）。
   *
   * 为什么必须在**这里**：`requestFullscreen()` 要求 user activation，等播放页
   * 挂载时手势早用完了，那时调必然 NotAllowedError。点击 → 全屏 → router.push
   * 都在同一次手势链里，全屏状态挂在 document 上，跨路由不会丢。
   * 判据与实测见 `compat/shell.ts` 的 `isFnosAppWebView()`。
   * 失败一律沉默：拿不到全屏还有播放页自己的伪全屏兜底。
   */
  if (isFnosAppWebView() && !document.fullscreenElement) {
    void document.documentElement.requestFullscreen().catch(() => {})
  }
  router.push({
    name: 'play',
    params: { site },
    query: {
      flag: line?.name || '',
      // vue-router 会自己做一次编码，这里不要再手动 encode
      id: ep.url,
      name: item.value?.vod_name || '',
      ep: ep.name,
      // 影片 id：播放页用它补剧集表、记录续播进度
      vod: item.value?.vod_id || '',
      // 年份：同名不同年的剧（三体 2022 动画 / 2023 剧版）靠它选对弹幕候选。
      // 只喂弹幕打分，不参与别的判断；源站没给就传空串。
      year: item.value?.vod_year || '',
      // 把整条线路的剧集带过去，播放页据此自动连播
      list: JSON.stringify(line?.episodes || []),
    },
  })
}

function closeInline() {
  inlineEpisode.value = ''
  inlineLoading.value = false
  ;(window as unknown as { meowTv?: { embedClose?: () => boolean } }).meowTv?.embedClose?.()
}

async function playInline(ep: { name: string; url: string }, lineName: string) {
  inlineEpisode.value = ep.name
  inlineLoading.value = true
  try {
    const result = await fetchPlay(site, lineName, ep.url)
    const url = Array.isArray(result.url) ? result.url[0] : result.url
    if (result.parse || !url || !/^https?:|^\/api\//i.test(url)) {
      inlineEpisode.value = ''
      router.push({
        name: 'play',
        params: { site },
        query: { flag: lineName, id: ep.url, name: item.value?.vod_name || '', ep: ep.name, vod: item.value?.vod_id || id },
      })
      return
    }
    const absolute = url.startsWith('/api/') ? `${apiBase()}${url}` : url
    const meta = JSON.stringify({
      site,
      vod: item.value?.vod_id || id,
      ep: ep.name,
      flag: lineName,
      epUrl: ep.url,
      apiBase: apiBase(),
    })
    const started = embedPlay(absolute, typeof result.header === 'string' ? result.header : JSON.stringify(result.header || {}), 0, meta)
    if (started) {
      embedMinimize()
      return
    }
    if (!started) {
      inlineEpisode.value = ''
      router.push({
        name: 'play',
        params: { site },
        query: { flag: lineName, id: ep.url, name: item.value?.vod_name || '', ep: ep.name, vod: item.value?.vod_id || id },
      })
    }
  } catch {
    inlineEpisode.value = ''
    router.push({
      name: 'play',
      params: { site },
      query: { flag: lineName, id: ep.url, name: item.value?.vod_name || '', ep: ep.name, vod: item.value?.vod_id || id },
    })
  } finally {
    inlineLoading.value = false
  }
}

/** 找到第一集，用于"立即播放" */
function playFirst() {
  const line = lines.value[activeLine.value]
  const ep = line?.episodes?.[0]
  if (ep) play(ep)
}

/**
 * 详情有、线路为空时，"去其它源搜索"用的片名。
 *
 * <p><b>为什么现在必须有这个出口</b>（2026-11-05 用户报）：豆瓣原生源的
 * `vod_play_from` **恒空** —— 它的详情页只有简介/演员/评分，本来就不提供
 * 播放地址。于是"有详情、无线路"从边缘情况变成了豆瓣的**主路径**：
 * 每张豆瓣海报点进来都是死路，「立即播放」灰着，只能自己返回再手打片名。
 *
 * <p>片名取值：详情里的 `vod_name` 优先（最准），其次路由 query 的 `name`
 * （列表入口带上来的）。
 */
/** 集名 → 集号（"第03集" → 3；解析不到返回 0，进度条那里就只显示总数） */
function epNoOf(name: string): number {
  const m = /(\d{1,4})/.exec(name || '')
  if (!m) return 0
  const n = Number(m[1])
  return Number.isFinite(n) ? n : 0
}

const searchTitle = computed(() =>
  String(item.value?.vod_name || route.query.name || '').trim(),
)

/**
 * 去聚合搜索页搜同名片。
 *
 * <p>用 `push` 而不是 `replace`：详情页本身是有内容的（简介/演员），
 * 用户可能只是想先看看资料，再决定去哪个源 —— 返回键该能回到这一页。
 * 只有"详情都拿不到"（整页空白）那条路径才用 replace。
 */
/**
 * 豆瓣演职员头卡（2026-11-30）。
 *
 * <p>CatVod 契约的 `vod_actor` 只有名字串，没有头像 —— 只有豆瓣上游
 * （frodo /movie/{id}）才有。宿主代理一次，前端只对豆瓣源显示头像条，
 * 其他源仍用「主演：…」文本（拿不到头像，硬做只会是一排灰圈）。
 */
/** 豆瓣顺带给的类型/片长/语言（只有豆瓣源有，其他源留空） */
const creditMeta = ref<{ genre: string; duration: string; language: string }>({
  genre: '',
  duration: '',
  language: '',
})

async function loadCredits() {
  if (site !== 'Douban') return
  const vid = item.value?.vod_id || id
  if (!/^\d{4,12}$/.test(String(vid))) return
  try {
    const r = await fetchDoubanCredits(String(vid))
    if (r) {
      creditMeta.value = {
        genre: String(r.genre || ''),
        duration: String(r.duration || ''),
        language: String(r.language || ''),
      }
    }
  } catch {
    /* 拉不到就保持文本形态，不影响详情页 */
  }
}
/** 从搜索页点进来的详情，返回时直接退回原搜索页（不新建一层搜索路由） */
function cameFromSearch(): boolean {
  try {
    const back = (window.history.state as { back?: string } | null)?.back || ''
    return back === '/search' || back.startsWith('/search?') || back.startsWith('/search/')
  } catch {
    return false
  }
}
function searchOtherSources() {
  const t = searchTitle.value
  if (!t) return
  if (cameFromSearch()) {
    router.back()
    return
  }
  void router.push({ name: 'search', query: { wd: t } })
}

/**
 * 「其他源」清单：无播放源时直接列出**能播的同名片**，不再把用户踢到搜索页
 * 自己翻（2026-11-30）。
 *
 * <p><b>数据从哪来</b>：聚合搜索后端已经按片名分组（`SearchGroup.sources[]`，
 * 每条带 site / vod_id / remarks），所以这里不需要新接口 —— 跑一次聚合搜索，
 * 取「片名归一化后相等」那一组，按源去重即可。
 *
 * <p><b>为什么拿到就停</b>：用户要的是"哪些源能看"，不是完整结果集。第一个
 * 快照里有匹配组就渲染，不必等 56 个源全跑完（实测首屏 0.3~1.0 秒）。
 * 最多等 9 秒，超时用已拿到的部分。
 */
const otherSources = ref<Candidate[]>([])
const otherState = ref<'idle' | 'loading' | 'done'>('idle')
/** 聚合仍在后台补充其他源（列表已先显示时给一句「仍在查找」） */
const otherScanning = ref(false)
let otherSeq = 0
/** 详情页自己起的聚合任务（卸载时要取消；复用的搜索页任务不能取消） */
let otherTaskId = ''
let otherOwnsTask = false

function normTitle(s: string): string {
  return (s || '').replace(/[\s·:：,，.。\-—_()（）\[\]【】]/g, '').toLowerCase()
}

/** 优先完全同名，其次互相包含（源站常带「2026」「全26集」后缀） */
function pickGroup(groups: SearchGroup[], wd: string): SearchGroup | null {
  const n = normTitle(wd)
  if (!n) return null
  return (
    groups.find((g) => normTitle(g.vod_name) === n) ||
    groups.find((g) => normTitle(g.vod_name).includes(n)) ||
    groups.find((g) => n.includes(normTitle(g.vod_name))) ||
    null
  )
}

/** 同一个源只留一条（多线路/多清晰度会在 sources 里重复出现同一个 site） */
function dedupeBySite(list: Candidate[]): Candidate[] {
  const seen = new Set<string>()
  const out: Candidate[] = []
  for (const c of list) {
    if (!c.site || seen.has(c.site)) continue
    seen.add(c.site)
    out.push(c)
  }
  // 有备注（集数/状态）的排前面，用户判断"全不全"就看这个
  return out.sort((a, b) => Number(!!b.remarks) - Number(!!a.remarks))
}

function applyOtherSnap(snap: any, wd: string): boolean {
  const groups = (snap.groups || []) as SearchGroup[]
  const hit = pickGroup(groups, wd)
  if (hit && hit.sources?.length) {
    const have = new Set(otherSources.value.map((c) => c.site))
    const add = dedupeBySite(hit.sources).filter((c) => !have.has(c.site))
    if (add.length) otherSources.value = [...otherSources.value, ...add]
    // 先有就先显示；后台继续补，otherScanning 控制「仍在查找」提示
    if (otherSources.value.length) otherState.value = 'done'
  }
  return !!snap.done
}

async function loadOtherSources() {
  const wd = searchTitle.value
  if (!wd || otherState.value !== 'idle') return
  otherState.value = 'loading'
  otherScanning.value = true
  const seq = ++otherSeq
  otherTaskId = ''
  otherOwnsTask = false
  /*
   * 2026-12-06：改成**边搜边补**。
   *
   * 原实现第一次命中「某个源有结果」就 return，聚合还在后台跑剩下的源 ——
   * 用户看到的结果永远只有最先返回的那一个（用户实报「只显示一个」）。
   * 现在：命中先渲染，with 继续轮询快照，新站逐个追加；顺序保持稳定
   * （先到的在前，后到的追加），避免 TV 上焦点框跟着重排跳。
   *
   * 截止时间 20s：聚合本身慢，9s 常把后半程源砍掉；快照是本地读，
   * 400ms 一次的成本可以忽略。snap.done 会提前退出。
   */
  const deadline = Date.now() + 20_000
  let taskDone = false
  try {
    let taskId = ''
    let snap: any = null
    /*
     * 从搜索页点进来时，搜索页的聚合任务可能还在跑或刚收尾：
     * 直接接上同一个 taskId 的快照，不再 startSearch 抢走/作废旧任务。
     */
    const reusable = getReusableSearchSession()
    if (reusable) {
      try {
        const first = await fetchSearchSnapshot(reusable.taskId)
        if (seq !== otherSeq) return
        const groups = (first as { groups?: SearchGroup[] }).groups || []
        const hit = pickGroup(groups, wd)
        if (hit && hit.sources?.length) {
          taskId = reusable.taskId
          snap = first
        }
      } catch {
        /* 会话已过期（后端 prune/重启）：退回自己起搜索 */
      }
    }
    if (!taskId) {
      const task = await startSearch(wd, getPrefs().searchThreads)
      if (seq !== otherSeq) return
      taskId = task.taskId
      otherTaskId = taskId
      otherOwnsTask = true
      snap = await fetchSearchSnapshot(taskId)
      if (seq !== otherSeq) return
    } else {
      otherTaskId = taskId
      otherOwnsTask = false
    }
    while (Date.now() < deadline) {
      if (seq !== otherSeq) return
      if (!snap) {
        snap = await fetchSearchSnapshot(taskId)
        if (seq !== otherSeq) return
      }
      if (applyOtherSnap(snap, wd)) {
        taskDone = true
        break
      }
      /*
       * 有结果后把轮询降频（400ms → 800ms）：列表已经在屏上了，没必要
       * 每秒 2.5 次读快照；20s 窗口里请求数从约 50 降到约 30。
       * 快照是读后端内存（本地 HTTP，不重新打源站），低端设备也几乎无感。
       */
      await new Promise((r) => setTimeout(r, otherState.value === 'done' ? 800 : 400))
      if (seq !== otherSeq) return
      try {
        snap = await fetchSearchSnapshot(taskId)
      } catch {
        break
      }
    }
  } catch {
    /* 搜索失败就退回「去搜索」按钮，不影响详情本身 */
  } finally {
    if (seq === otherSeq) {
      // 详情自己起、但到截止时间还没跑完的任务：卸载/收尾时取消，不再后台空转
      if (otherOwnsTask && otherTaskId && !taskDone) void cancelSearch(otherTaskId)
      otherState.value = 'done'
      otherScanning.value = false
      otherOwnsTask = false
      otherTaskId = ''
    }
  }
}

/** 跳到某个源的详情页（同片、可播） */
function goOtherSource(c: Candidate) {
  void router.push({
    name: 'detail',
    params: { site: c.site, id: c.vod_id },
    query: { name: searchTitle.value },
  })
}

/**
 * 上次看到哪一集。
 *
 * 直接读历史条目而不是 `getProgress()`：后者只返回秒数，
 * 续播还需要知道"是哪一集"，而这信息在条目上是 `ep` / `ep_url`。
 *
 * 按集名在当前线路里找而不是按 url——用户可能换过线路，
 * url 必然变了，但集名（「第03集」）在各线路间通常一致。
 * 名字对不上就放弃续播：宁可从第一集开始，也不要跳到一个不存在的集。
 *
 * <h3>跨源兜底（2026-11-16）</h3>
 *
 * A 源失效换 B 源时 `site` / `vod_id` 全变，上面的同源查找必然落空。
 * 此时按**归一化片名完全相等**找同剧在其他源上的记录，再用**集号**定位
 * 同一集——三个真实源实测集名是 `第01集`(AppYQK) / `01 [1080P]`(Gz360) /
 * `1`(Gulu)，集名比较在这里必然失败，只有数字能对上。
 *
 * 已知取舍：同名不同物（解说版/粤语版/深度解读）靠"归一化后完全相等"挡掉；
 * 片长不同的剪辑版会把 pos 带过去，交给播放页用**真实时长**再校验一次。
 */
const lastWatched = computed(() => {
  const v = item.value
  if (!v) return null
  const myVod = v.vod_id || id
  const eps = lines.value[activeLine.value]?.episodes || []
  if (!eps.length) return null

  // ① 本片自己的历史（同 site + vod_id）
  const own = listHistory().find((x) => x.site === site && x.vod_id === myVod)
  if (own && typeof own.pos === 'number' && own.pos >= 1 && own.ep_at) {
    const ep =
      (own.ep ? eps.find((e) => e.name === own.ep) : undefined) ||
      eps.find((e) => e.url === own.ep_url)
    if (ep) return { ep, pos: own.pos, label: own.ep || ep.name, flag: own.flag || '', from: '' }
  }

  // ② 跨源兜底：片名归一化相等 + 集号对得上
  for (const it of findHistoryByTitle(v.vod_name || '')) {
    if (it.site === site && it.vod_id === myVod) continue
    if (typeof it.pos !== 'number' || it.pos < 1) continue
    const want = episodeNumber(it.ep || '')
    if (!want) continue
    const ep = eps.find((e) => episodeNumber(e.name) === want)
    if (!ep) continue
    // flag 留空：B 源用自己的线路，套 A 源的线路名没有意义
    return { ep, pos: it.pos, label: ep.name, flag: '', from: it.siteName || it.site }
  }
  return null
})

/** 继续上次那一集 */
function playResume() {
  const r = lastWatched.value
  if (r) play(r.ep)
}

// ---------------------------------------------------------------- 缓存整季

/**
 * 整季缓存的进行态。
 *
 * <p>必须先逐集走一次 `play` 拿真实媒体地址：详情页给的是**播放页地址**，
 * 而缓存是按 URL 抓分片的。拿当前集地址套到每一集会下出同一个文件
 * （源站给的是带签名的独立地址）。
 *
 * <p>需要解析器的集跳过而不是硬塞：解析出的地址通常带时效，
 * 存下来的分片过几小时就播不了。这条与 PlayView 的 downloadAll 口径一致。
 */
const cacheBusy = ref(false)
const cacheMsg = ref('')
const cacheBatchId = ref('')

const epCount = computed(() => lines.value[activeLine.value]?.episodes?.length || 0)

/**
 * 视口宽度（响应式）：长集名网格要按"横屏最少两列"重算。
 *
 * <p>不用 CSS 断点单独解决：列宽是 JS 按集名长度算出来的 inline style，
 * 纯 CSS 断点改不了它。只用 `isWideLayout()` 读一次也不行 —— 转屏/分屏
 * 时 width 变了但 computed 没有依赖，会一直停在转屏前的列数。
 */
const viewportW = ref(typeof window === 'undefined' ? 0 : window.innerWidth)
function onEpViewportResize() {
  viewportW.value = window.innerWidth
}

/**
 * 选集分段（2026-11-04 用户要求：集数过多时按 100 集分段）。
 *
 * <p>为什么必须分段 + 内部滚动：短剧/长剧动辄 100~300 集，整季一次性铺开
 * 会把整页撑到几千像素高 —— 用户想点第 200 集得先滚过 199 个按钮，
 * 而 TV 上遥控器还要一格一格移焦点。
 *
 * <p>分段后每屏最多 100 格（约 10 行），选集区自己滚，页面不动。
 */
const EP_PAGE_SIZE = 100
/** 当前选集分段下标（0 = 第 1-100 集） */
const epPage = ref(0)
/** 选集滚动容器：切换分段后要滚回顶部、TV 上还要把焦点交给首集 */
const epScrollEl = ref<HTMLElement | null>(null)
const epPages = computed(() => Math.max(1, Math.ceil(epCount.value / EP_PAGE_SIZE)))
/** 当前分段的集数区间（下标） */
const epRange = computed(() => {
  const start = epPage.value * EP_PAGE_SIZE
  return { start, end: Math.min(start + EP_PAGE_SIZE, epCount.value) }
})
/** 当前分段里的剧集 */
const epSlice = computed(() => {
  const all = lines.value[activeLine.value]?.episodes || []
  return all.slice(epRange.value.start, epRange.value.end)
})

/**
 * 集名长度 → 网格列宽（所有端共用，2026-12-01 用户口径）。
 *
 * <p>要求：「长内容集数怎么显示合适，所有端都要处理，尤其横屏端」。
 * 设计成**按最长那条集名自适应列宽**，而不是给一个固定值：
 *   · 先按 em 估算最长集名（CJK≈1em、ASCII≈0.55em）；
 *   · 列宽 = 最长名 px + padding + 余量，夹在 [64, 360]（22.5rem）；
 *   · 用 `minmax(min(100%, Npx), 1fr)`：竖屏再长也只占满一行，不会横向溢出；
 *     横屏（TV/PC）按宽度自动排 2~6 列，长名也有足够格子完整显示。
 *   · 超过 22.5rem 的极端集名（简介式命名）仍可在格子里横滚，聚焦自动居中。
 * 短名（≤4.5em，如「第01集」）不走这套，保持原来的密集网格（3/4/6/8 列）。
 * 阈值取 4.5 而不是 8：横屏 8 列时单格只有 ~60px，「第107集」/「01 [1080P]」
 * 这种 5em 左右的名字在密集网格里仍会被挤到横滚（2026-12-01 实测）。
 */
const epLabelMetrics = computed(() => {
  let maxEm = 0
  for (const e of epSlice.value) {
    const s = String(e.name || '')
    let em = 0
    for (const ch of s) em += ch.charCodeAt(0) > 0x2e80 ? 1 : 0.55
    if (em > maxEm) maxEm = em
  }
  // 13px 字号；+24 = 左右 padding（16）与两字余量
  const px = Math.min(360, Math.max(64, Math.round(maxEm * 13) + 24))
  return { long: maxEm > 4.5, px }
})
const epLongNames = computed(() => epLabelMetrics.value.long)
const epGridStyle = computed(() => {
  if (!epLongNames.value) return undefined
  const px = epLabelMetrics.value.px
  /*
   * 横屏最少两列（2026-12-05 用户要求）：
   * 原来 `minmax(min(100%, px), 1fr)` 在容器放不下 2×px 时直接掉成一列 ——
   * 长集名（简介式命名）横屏也只看得到一列，整页往下堆。
   * 横屏把每格上限改成 `(100% - 8px) / 2`（gap-2 = 0.5rem），
   * 这样两列必然放得下，px 较小时仍会自动排到 3~6 列。
   * 竖屏保持原样（一列铺满，不横向溢出）。
   */
  const wide = viewportW.value >= 768
  const track = wide ? `min(calc((100% - 0.5rem) / 2), ${px}px)` : `min(100%, ${px}px)`
  return { gridTemplateColumns: `repeat(auto-fill, minmax(${track}, 1fr))` }
})

/** 聚焦长集名时把文字横滚到中间（TV 上首尾都能看到） */
function revealEpLabel(ev: FocusEvent) {
  const btn = ev.currentTarget as HTMLElement | null
  const label = btn?.querySelector<HTMLElement>('.ep-label')
  if (!label) return
  label.scrollLeft = Math.max(0, (label.scrollWidth - label.clientWidth) / 2)
}

/** 换线路后回到第一段（否则会停在"第 3 段"但新线路只有 20 集，列表空着） */
function selectLine(i: number) {
  activeLine.value = i
  epPage.value = 0
  // 换线路后首集弹幕地址/解析都变了：重新评估首集预取（旧线路在途请求用 seq 作废）
  const n = item.value?.vod_name || ''
  if (n) maybePrefetchFirstDanmaku(n)
}

/**
 * 切换选集分段。
 *
 * 两个动作缺一不可（2026-11-04 用户报）：
 *   ① 滚回顶部 —— 否则从第 2 段切回第 1 段，看到的是第 90 多集附近
 *   ② TV 上把焦点交给该段第一集 —— 用户确认胶囊后本来就想选片，
 *      停在胶囊上还得再按一次下键才进列表
 */
async function selectEpPage(p: number) {
  epPage.value = p
  await nextTick()
  const box = epScrollEl.value
  if (box) box.scrollTop = 0
  const first = box?.querySelector('button')
  const focus = (window as unknown as {
    __meowTvFocus?: (el: Element, pin?: boolean) => void
  }).__meowTvFocus
  // 只在 TV 壳里移动焦点（web/PC 没有这个全局函数，鼠标点击不该被抢焦点）
  if (first && typeof focus === 'function') focus(first, true)
}

async function cacheSeason() {
  const v = item.value
  const line = lines.value[activeLine.value]
  if (!v || !line || !line.episodes.length || cacheBusy.value) return
  cacheBusy.value = true
  cacheMsg.value = ''
  cacheBatchId.value = ''
  let needParse = 0
  try {
    const items: Array<{ ep: string; name: string; url: string }> = []
    const total = line.episodes.length
    let done = 0
    for (const ep of line.episodes) {
      try {
        const r = await fetchPlay(site, line.name, ep.url)
        const u = typeof r.url === 'string' ? r.url : ''
        // 要解析器（parse=1）的集也跳过：它给的是播放页地址而不是媒体清单，
        // 缓存下来后端会在「这不是 m3u8 清单」处失败，而解析出的真实地址带时效，
        // 存几小时后就播不了。宁可少下几集，也不要塞一批注定失败的任务。
        if (r.parse === 1 || !u || !/^https?:/i.test(u)) {
          needParse++
          continue
        }
        items.push({ ep: ep.name, name: v.vod_name || '', url: u })
      } catch {
        /* 单集取不到就跳过，不要把整季拖死 */
      } finally {
        done++
        cacheMsg.value = `正在获取地址 ${done}/${total}…`
      }
    }
    if (!items.length) {
      cacheMsg.value = '没有可直接下载的集（该线路需要解析器，解析出的地址带时效，存下来很快失效）'
      return
    }
    const r = await startBatchCache({ site, vodId: v.vod_id || id, items })
    if (!r.ok) {
      cacheMsg.value = r.msg || '后端没有接受任何一集'
      return
    }
    cacheBatchId.value = r.batch
    const parts = [`已加入 ${r.count} 集到下载队列`]
    if (r.skipped.length) parts.push(`后端跳过 ${r.skipped.length} 集（${r.skipped[0].reason}）`)
    if (needParse) parts.push(`${needParse} 集需解析器未加入`)
    cacheMsg.value = parts.join('，')
  } catch (e: any) {
    cacheMsg.value = `加入下载队列失败：${e?.message || String(e)}`
  } finally {
    cacheBusy.value = false
  }
}

function gotoOffline() {
  // 缓存列表已并入片库页（原「离线」页签取消），跳片库即可看到「我的缓存」分区
  void router.push({ name: 'library' })
}

function clock(s: number): string {
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = Math.floor(s % 60)
  const p = (n: number) => String(n).padStart(2, '0')
  return h > 0 ? `${h}:${p(m)}:${p(sec)}` : `${m}:${p(sec)}`
}

function onInlineClosed() {
  inlineEpisode.value = ''
  inlineLoading.value = false
}

onMounted(() => {
  window.addEventListener('meow-embed-closed', onInlineClosed)
  // 窗口/字体变化（TV 根字号随视口阶梯）会改变行宽，折叠判定要重量
  window.addEventListener('resize', onDescResize)
  // 有缓存先渲染（播放页返回时不再闪骨架），再静默刷新
  const had = restoreDetail()
  void load(had)
})

onBeforeUnmount(() => {
  window.removeEventListener('meow-embed-closed', onInlineClosed)
  window.removeEventListener('resize', onDescResize)
  // 停止「其他源」轮询；只有详情自己起的任务才取消，复用的搜索页任务留给返回后继续
  const taskId = otherTaskId
  const owns = otherOwnsTask
  otherSeq++
  otherScanning.value = false
  otherTaskId = ''
  otherOwnsTask = false
  if (owns && taskId) void cancelSearch(taskId)
})
</script>

<template>
  <div class="mx-auto max-w-6xl px-6 py-6 max-sm:px-3 max-sm:py-4">
    <!--
      海报氛围层：只在 PC/Web 生效（TV 与老内核由 useAmbient 内部挡掉）。
      ★ 高度跟简介展开走（2026-11-30 用户反馈）：固定 46vh 时，简介一展开
        「收起简介」按钮就掉到填色区外，视觉上像是漏了一块。
      ★ 底部渐隐（ambient-fade）+ min-h 26rem：横屏海报 336px 高会超出
        46vh(~331px)，被填色区的硬边拦腰切断（2026-12-02 用户截图）。
    -->
    <div
      v-if="ambientStyle"
      class="ambient-fade pointer-events-none fixed inset-x-0 top-0 -z-10 min-h-[26rem] overflow-hidden"
      :class="descExpanded ? 'h-[88vh]' : 'h-[46vh]'"
      aria-hidden="true"
    >
      <!-- 模糊海报铺顶（2026-11-30，对齐大厂详情页）：比纯色氛围更有"这部剧"的辨识度。
           TV 与老内核不启用 —— ambientStyle 本身在这些形态下就是 null。 -->
      <img
        v-if="item?.vod_pic"
        :src="proxyImage(item.vod_pic)"
        alt=""
        class="h-full w-full scale-125 object-cover opacity-25 blur-3xl"
      />
      <div class="absolute inset-0" :style="ambientStyle" />
    </div>

    <!--
      大标题收缩条（iOS large title，2026-12-02）：片名滚过顶栏才渐显。
      贴在顶栏正下方，同层纱同档模糊，读起来是顶栏的一部分；点击滚回顶部。
      隐藏态把 pointer-events 一并关掉，别挡住下面内容的点击。
    -->
    <div
      class="pointer-events-none fixed inset-x-0 top-[var(--header-h)] z-20 h-10 transition duration-200"
      :class="showCompact ? 'translate-y-0 opacity-100' : '-translate-y-2 opacity-0'"
      style="transition-property: opacity, transform"
    >
      <div
        class="mx-auto flex h-full max-w-[1500px] items-center px-6 max-sm:px-3"
        :class="showCompact ? 'pointer-events-auto' : 'pointer-events-none'"
        :style="{
          background: 'var(--color-header-veil)',
          backdropFilter: 'var(--mat-regular)',
          WebkitBackdropFilter: 'var(--mat-regular)',
        }"
        :title="showCompact ? '回到顶部' : undefined"
        @click="scrollTop"
      >
        <span class="truncate text-[15px] font-semibold text-ink">{{ item?.vod_name }}</span>
      </div>
    </div>
    <div
      v-if="inlineEpisode || inlineLoading"
      class="fixed bottom-4 right-4 z-50 flex w-[min(92vw,360px)] flex-col gap-2 rounded-xl border border-white/20 bg-black/90 p-3 text-white shadow-2xl"
    >
      <div class="flex items-center justify-between gap-2">
        <span class="min-w-0 truncate text-sm">{{ inlineLoading ? `正在解析 ${inlineEpisode}` : `正在播放 ${inlineEpisode}` }}</span>
        <div class="flex shrink-0 gap-2">
          <button class="rounded bg-white/15 px-3 py-1.5 text-xs" @click="embedExpand()">展开</button>
          <button class="rounded bg-white/15 px-3 py-1.5 text-xs" @click="closeInline">关闭</button>
        </div>
      </div>
    </div>

    <button
      class="mb-5 flex items-center gap-1.5 text-sm text-ink-2 transition hover:text-accent max-sm:mb-3 max-sm:text-[13px]"
      @click="router.back()"
    >
      <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
        <path d="m15 18-6-6 6-6" />
      </svg>
      返回
    </button>

    <div v-if="loading" class="flex gap-8 max-sm:gap-4">
      <div class="skeleton aspect-[2/3] w-56 shrink-0 rounded-xl max-sm:w-24" />
      <div class="flex-1 space-y-3">
        <div class="skeleton h-8 w-2/3 rounded" />
        <div class="skeleton h-4 w-1/3 rounded" />
        <div class="skeleton h-20 w-full rounded" />
      </div>
    </div>

    <div v-else-if="error && !item" class="flex flex-col items-center gap-4">
      <EmptyState icon="🎬" :title="error" hint="可以返回重试，或换个站点再搜" />
      <div class="flex flex-wrap items-center justify-center gap-2">
        <button
          class="rounded-md bg-white/10 px-4 py-2 text-sm transition hover:bg-white/16"
          @click="router.back()"
        >
          返回
        </button>
        <button
          class="rounded-md bg-accent/15 px-4 py-2 text-sm text-accent transition hover:bg-accent/25"
          @click="openLogs"
        >
          查看日志
        </button>
      </div>
    </div>

    <template v-else-if="item">
      <!--
        大屏两栏：左海报+信息，右播放源+剧集。
        ★ 为什么这样分：大屏上"选片"和"选集"是两个连续动作，
          原来上下堆叠时选集要滚一屏才看到，用户以为没有选集入口。
          左栏回答"这是什么"，右栏回答"怎么看"，视线不用上下跑。
        窄屏（<lg）保持单列：手机一屏只放得下一栏。
      -->
      <div class="detail-cols flex flex-col gap-8 max-sm:gap-6 lg:flex-row lg:items-start lg:gap-10">
      <!-- 左栏：海报 + 信息 + 主操作 -->
      <!--
        data-tv-col：TV 上下键**只在同一列里**找目标。
        踩过（2026-11-04 用户报）：简介展开后「收起简介」的 y 恰好落在
        集数第 3 行的水平带上，从 14 按上键会因为它的纵向距离更小（1px）
        而跳到左栏。列隔离后左侧上下不到右侧、右侧上下不到左侧，
        只在左/右键时才跨列。
      -->
      <div
        data-tv-col="left"
        class="block sm:flex sm:flex-row sm:gap-8 lg:w-[30rem] lg:shrink-0 lg:gap-5"
      >
        <!--
          ★ 大屏不能给海报整栏宽：2:3 比例下 368px 宽 = 552px 高，
            叠在 640 高的电视视口里会把片名/简介/按钮全推到屏幕外
            （实测 MuMu：h1 在 y=720，完全看不见）。
            所以 lg 起改成"海报固定 11rem + 信息在右"，左栏整体也就 300px 出头。
        -->
        <div class="w-full shrink-0 max-sm:float-left max-sm:mb-1 max-sm:mr-3.5 max-sm:w-24 sm:w-56 lg:w-44">
          <div class="aspect-[2/3] overflow-hidden rounded-xl bg-elevated shadow-2xl max-sm:rounded-lg">
            <PosterImage :src="item.vod_pic" :alt="item.vod_name" />
          </div>
        </div>

        <div class="min-w-0 flex-1">
          <h1 ref="titleEl" class="detail-title font-semibold">{{ item.vod_name }}</h1>

          <!--
            自上次看的新增集数（2026-11-06 用户点单"详情页标新"）。
            只在真的算出新增时出现；基线是上次打开详情页/收藏那一刻的
            remarks，对比在本地完成，不花任何请求。
          -->
          <div
            v-if="newEps"
            class="mt-2 inline-flex items-center gap-1.5 rounded-full bg-accent/12 px-2.5 py-1 text-xs font-medium text-accent max-sm:text-[11px]"
          >
            <span class="h-1.5 w-1.5 rounded-full bg-accent" />
            自上次看新增 {{ newEps.count }} 集
          </div>

          <div class="surface-1 mt-3 flex flex-wrap items-center gap-x-3 gap-y-1.5 rounded-panel px-3 py-2 text-sm text-ink-3 max-sm:mt-2 max-sm:gap-x-2 max-sm:gap-y-1 max-sm:text-[13px]">
            <!-- 评分（2026-11-30）：豆瓣原生源单独下发 vod_score，CMS 源配置里带就显示 -->
            <span
              v-if="item.vod_score"
              class="flex items-center gap-0.5 rounded bg-warn/15 px-1.5 py-0.5 font-semibold tabular-nums text-warn"
            >
              <svg class="h-3 w-3" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                <path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z" />
              </svg>
              {{ item.vod_score }}
            </span>
            <span v-if="item.vod_year">{{ item.vod_year }}</span>
            <span v-if="item.vod_area">{{ item.vod_area }}</span>
            <!-- 类型/片长/语言（2026-11-30）：只有豆瓣源能拿到；
                 其他源没有这些字段，整行自动少几项，不会出现空占位 -->
            <span v-if="creditMeta.genre">{{ creditMeta.genre }}</span>
            <span v-if="creditMeta.duration">{{ creditMeta.duration }}</span>
            <span v-if="creditMeta.language">{{ creditMeta.language }}</span>
            <span v-if="item.vod_remarks" class="rounded bg-accent/15 px-1.5 py-0.5 text-accent">
              {{ item.vod_remarks }}
            </span>
            <!--
              来源：搜索是聚合的，同一部片可能来自十几个源；点进来后「播放源」
              列的是这个源自己的线路名（4K / 腾音-4K-限…），看不出是哪家。
              放在年份/地区这一排，不占新行、不参与焦点。
            -->
            <span v-if="siteLabel" class="rounded bg-white/8 px-1.5 py-0.5 text-ink-2">
              来源 {{ siteLabel }}
            </span>
          </div>

          <div v-if="item.vod_director" class="mt-2 text-sm text-ink-3 max-sm:mt-1.5 max-sm:text-[13px]">
            导演：<span class="text-ink-2">{{ cleanLine(item.vod_director) }}</span>
          </div>
          <!-- 演职员：保持文本（frodo 的 movie 接口不回 actor.avatar，
               头卡会是一排空圈；等有头像来源再改回卡片形态） -->
          <div
            v-if="item.vod_actor"
            class="mt-1 line-clamp-2 text-sm text-ink-3 max-sm:text-[13px]"
          >
            主演：<span class="text-ink-2">{{ cleanLine(item.vod_actor) }}</span>
          </div>

          <template v-if="descText">
            <p
              ref="descEl"
              class="mt-4 text-sm leading-relaxed text-ink-2 max-sm:mt-3 max-sm:text-[13px] max-sm:leading-6"
              :class="descExpanded ? '' : 'line-clamp-4'"
            >
              {{ descText }}
            </p>
            <!--
              只有真的被截断才出现（短简介不该多一个按钮）。
              按钮本身可聚焦：TV 上它是"看完整简介"的唯一入口，
              所以不能做成纯装饰的 span。
            -->
            <button
              v-if="descClamped || descExpanded"
              class="hit-44 mt-1.5 rounded px-2 py-1.5 text-xs text-accent transition hover:underline"
              @click="descExpanded = !descExpanded"
            >
              {{ descExpanded ? '收起简介' : '展开简介' }}
            </button>
          </template>

          <div class="mt-6 flex flex-wrap gap-3 max-sm:mt-4 max-sm:clear-both max-sm:gap-2">
            <!--
              有进度时主按钮变成"继续看第N集"，比"立即播放"更符合回来的意图。
              data-tv-first：遥控器进来就落在这儿。默认落点是 DOM 第一个可聚焦
              元素——也就是左上角的「返回」，用户要往下按两次才能播片。
            -->
            <button
              v-if="lastWatched && lines.length"
              data-tv-first
              class="flex items-center gap-2 rounded-lg bg-accent px-6 py-2.5 text-sm font-semibold text-on-accent transition hover:bg-accent-dim disabled:opacity-40 max-sm:w-full max-sm:justify-center max-sm:py-3"
              :title="lastWatched.from
                ? `从 ${clock(lastWatched.pos)} 继续（上次在 ${lastWatched.from} 看的）`
                : `从 ${clock(lastWatched.pos)} 继续`"
              @click="playResume"
            >
              <svg class="h-4 w-4" viewBox="0 0 24 24" fill="currentColor">
                <path d="M8 5v14l11-7z" />
              </svg>
              继续看 {{ lastWatched.label }}
              <!-- 集数进度（2026-11-30 对齐大厂）：只给标签不给总数，用户不知道还剩多少 -->
              <span v-if="epCount > 1" class="text-xs font-normal opacity-75">
                {{ epNoOf(lastWatched.label) || '' }}<template v-if="epNoOf(lastWatched.label)">/</template>{{ epCount }}
              </span>
              <!-- 跨源兜底时标明来处，否则用户会以为"在 A 源看过的进度"凭空出现 -->
              <span
                v-if="lastWatched.from"
                class="rounded bg-black/15 px-1.5 py-0.5 text-xs font-normal opacity-90"
              >来自 {{ lastWatched.from }}</span>
            </button>
            <button
              v-else-if="lines.length"
              data-tv-first
              class="flex items-center gap-2 rounded-lg bg-accent px-6 py-2.5 text-sm font-semibold text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
              @click="playFirst"
            >
              <svg class="h-4 w-4" viewBox="0 0 24 24" fill="currentColor">
                <path d="M8 5v14l11-7z" />
              </svg>
              立即播放
            </button>
            <!--
              无播放源（豆瓣原生源的常态）：绿色主按钮不能是"立即播放"——
              点了没反应是最差的空态。这里直接把主按钮变成"去其他源"，
              与右侧空态卡里的入口是同一个动作（2026-11-30）。
            -->
            <button
              v-else-if="searchTitle"
              data-tv-first
              class="flex items-center gap-2 rounded-lg bg-accent px-6 py-2.5 text-sm font-semibold text-on-accent transition hover:bg-accent-dim"
              @click="searchOtherSources"
            >
              <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
                <circle cx="11" cy="11" r="7" />
                <path d="m20 20-3.8-3.8" />
              </svg>
              去其他源
            </button>
            <!-- 有进度时保留"从头看"的出口，否则用户只能删历史才能重看 -->
            <button
              v-if="lastWatched && lines.length"
              class="flex items-center gap-2 rounded-lg bg-card px-5 py-2.5 text-sm font-medium text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
              @click="playFirst"
            >
              从第 1 集看
            </button>

            <button
              class="flex items-center gap-2 rounded-lg px-5 py-2.5 text-sm font-medium transition"
              :class="
                favorited
                  ? 'bg-accent/15 text-accent hover:bg-accent/25'
                  : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
              "
              :aria-pressed="favorited"
              :title="favorited ? '取消收藏' : '加入收藏'"
              @click="onToggleFavorite"
            >
              <svg
                class="h-4 w-4"
                viewBox="0 0 24 24"
                :fill="favorited ? 'currentColor' : 'none'"
                stroke="currentColor"
                stroke-width="2"
              >
                <path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z" />
              </svg>
              {{ favorited ? '已收藏' : '收藏' }}
            </button>

            <!--
              去搜索（2026-11-15 修4）：当前源失效/不齐时，用剧名跳搜索页
              找其他源。片名来自详情数据；空名（部分源详情字段缺失）不显示。
            -->
            <button
              v-if="item?.vod_name && lines.length"
              class="flex items-center gap-2 rounded-lg bg-card px-5 py-2.5 text-sm font-medium text-ink-2 transition hover:bg-card-hover hover:text-ink"
              title="用剧名去搜索其他源"
              @click="router.push({ name: 'search', query: { wd: item.vod_name } })"
            >
              <svg class="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
                <circle cx="11" cy="11" r="7" />
                <path d="m20 20-3.8-3.8" />
              </svg>
              去搜索
            </button>
          </div>
        </div>
      </div>

      <!-- 右栏：播放源 + 剧集 -->
      <div data-tv-col="right" class="min-w-0 flex-1 max-sm:mt-0.5">
        <!-- 播放源 -->
        <section v-if="lines.length" class="surface-1 rounded-panel p-4 max-sm:p-3">
          <h2 class="text-sm font-medium text-ink-2">播放源</h2>
          <div class="mt-3 flex flex-wrap gap-2">
            <button
              v-for="(l, i) in lines"
              :key="l.name + i"
              class="rounded-full px-4 py-1.5 text-sm transition max-sm:px-3 max-sm:py-1 max-sm:text-[13px]"
              :class="
                i === activeLine
                  ? 'bg-accent font-medium text-on-accent'
                  : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
              "
              @click="selectLine(i)"
            >
              {{ l.name }}
              <span class="ml-1 text-[11px] opacity-60">{{ l.episodes.length }}</span>
            </button>
          </div>

          <div class="mt-8 flex flex-wrap items-center gap-3 max-sm:mt-6">
            <h2 class="text-sm font-medium text-ink-2">剧集</h2>
            <span class="text-[11px] text-ink-3">当前线路 {{ epCount }} 集</span>
            <button
              class="ml-auto rounded-md bg-card px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover hover:text-ink disabled:opacity-40"
              :disabled="cacheBusy || !epCount"
              :title="`把「${lines[activeLine]?.name || ''}」这条线路的全部 ${epCount} 集加入离线缓存队列`"
              @click="cacheSeason"
            >
              {{ cacheBusy ? '准备中…' : '缓存整季' }}
            </button>
          </div>

          <!-- 成功了要给"去哪看"的出口：缓存是后台任务，光说"已加入"用户不知道下一步 -->
          <div
            v-if="cacheMsg"
            class="mt-2 flex flex-wrap items-center gap-2 rounded-md bg-field px-2.5 py-1.5 text-[11px] leading-relaxed text-ink-2"
          >
            <span class="min-w-0 flex-1">{{ cacheMsg }}</span>
            <button
              v-if="cacheBatchId"
              class="shrink-0 rounded bg-accent/15 px-2 py-0.5 text-accent transition hover:bg-accent/25"
              @click="gotoOffline"
            >
              去离线页查看进度
            </button>
          </div>
          <!--
            分段胶囊：每 100 集一段（2026-11-04）。
            只在真的超过 100 集时出现 —— 常见 24/40 集的剧不该多出一行按钮。
          -->
          <div v-if="epPages > 1" class="mt-3 flex flex-wrap items-center gap-1.5">
            <button
              v-for="p in epPages"
              :key="p"
              class="rounded-full px-3 py-1 text-xs transition max-sm:py-1.5"
              :class="
                p - 1 === epPage
                  ? 'bg-accent font-medium text-on-accent'
                  : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
              "
              @click="selectEpPage(p - 1)"
            >
              {{ (p - 1) * EP_PAGE_SIZE + 1 }}-{{ Math.min(p * EP_PAGE_SIZE, epCount) }}
            </button>
          </div>

          <!--
            选集区自己滚：max-h 用视口比例，TV 的 CSS 视口比 PC 小得多。
            ★ 不给 tabindex / data-tv-scroll（2026-11-04 修正）。
              加了它会成为**焦点停靠点**，而它的矩形包住所有集数按钮，
              几何上 primary=0+0.6 折扣，于是从第 1 集按下键先落到这个
              空容器上（画一根左竖条），再按才进第 3 行。
              滚动不需要它：tv-nav 的 scrollIntoViewWithin 会滚最近的
              可滚祖先，焦点移到视口外的集数时自然跟着滚。
          -->
          <div ref="epScrollEl" class="mt-3 -mx-2 max-h-[52vh] overflow-y-auto px-2 pb-2 pt-1">
            <div
              class="grid gap-2 max-sm:gap-1.5"
              :class="
                epLongNames
                  ? /* 老内核（Chrome 66）不认 CSS min()/calc() 的网格轨道，inline style 会被丢弃；
                       横屏至少两列靠这个类兜底，新内核的 inline style 再把它细化到 2~6 列 */
                    'landscape:grid-cols-2'
                  : 'grid-cols-3 max-sm:grid-cols-4 sm:grid-cols-5 md:grid-cols-8 lg:grid-cols-6 xl:grid-cols-8'
              "
              :style="epGridStyle"
            >
              <button
                v-for="(ep, epIdx) in epSlice"
                :key="ep.name + ep.url"
                class="relative rounded-md bg-card px-2 py-2 text-center text-[13px] text-ink-2 transition hover:bg-accent/20 hover:text-accent max-sm:px-1 max-sm:py-2 max-sm:text-[12px]"
                :title="isNewEp(epRange.start + epIdx) ? `${ep.name} · 自上次看新增` : ep.name"
                @click="haptic(8); play(ep)"
                @focus="revealEpLabel"
              >
                <!-- 长集名不截断：格子按最宽自适应；仍放不下时可横滚，聚焦自动居中 -->
                <span class="ep-label no-scrollbar block overflow-x-auto whitespace-nowrap">{{ ep.name }}</span>
                <!-- 新集数红点：格子小（一行 8 个），点比角标省地方 -->
                <span
                  v-if="isNewEp(epRange.start + epIdx)"
                  class="absolute right-1 top-1 h-1.5 w-1.5 rounded-full bg-accent"
                />
              </button>
            </div>
          </div>
        </section>

        <!--
          线路为空：给一条真正能走的出路（2026-11-05）。

          豆瓣原生源恒无线路，这不是异常而是它的常态；停在"该片暂无播放源"
          等于让用户自己返回再手打片名。按钮带 data-tv-first：播放按钮此时
          是 disabled，tv-nav 会跳过它，没有这个标记焦点会落到「返回」上。
        -->
        <div
          v-else-if="error"
          class="rounded-lg border border-line bg-surface p-6 text-center text-sm text-ink-2"
        >
          <p>{{ error }}</p>

          <!--
            其他源清单（2026-11-30）：不再让用户"先去搜索页、再自己挑源"。
            聚合搜索按片名分组，这里只取同名那一组的各源，点一下直达该源详情。
          -->
          <p v-if="otherState === 'loading'" class="mt-4 animate-pulse text-xs text-ink-3">
            正在查找其他可播的源…
          </p>
          <template v-else-if="otherSources.length">
            <p class="mt-4 text-xs text-ink-3">
              在其他源找到 {{ otherSources.length }} 个可播，点一下直接看<template
                v-if="otherScanning"
              ><span class="opacity-60"> · 仍在查找…</span></template>
            </p>
            <div class="mt-3 flex flex-wrap justify-center gap-2">
              <button
                v-for="(c, ci) in otherSources"
                :key="c.site + c.vod_id"
                :data-tv-first="ci === 0 ? '' : undefined"
                class="flex max-w-full items-center gap-1.5 rounded-full bg-accent/15 px-3.5 py-2 text-xs text-accent transition hover:bg-accent/25"
                :title="`${c.site_name || c.site}${c.remarks ? ' · ' + c.remarks : ''}`"
                @click="goOtherSource(c)"
              >
                <span class="truncate font-medium">{{ c.site_name || c.site }}</span>
                <span v-if="c.remarks" class="shrink-0 opacity-75">{{ c.remarks }}</span>
              </button>
            </div>
            <button
              class="mt-3 rounded px-2 py-1 text-xs text-ink-3 transition hover:text-ink"
              @click="searchOtherSources"
            >
              查看全部搜索结果
            </button>
          </template>
          <button
            v-else-if="searchTitle"
            data-tv-first
            class="mt-4 inline-flex max-w-full items-center gap-2 rounded-lg bg-accent px-5 py-2.5 text-sm font-semibold text-on-accent transition hover:bg-accent-dim"
            @click="searchOtherSources"
          >
            <span class="truncate">在其它源搜索「{{ searchTitle }}」</span>
          </button>
        </div>
      </div><!-- /右栏 -->
      </div><!-- /两栏容器 -->
    </template>
  </div>
</template>
