<script lang="ts">
/*
 * ★ 搜索结果会话缓存必须放普通 <script>（模块作用域）：
 *   <script setup> 顶层变量每个组件实例一份，卸载即销毁，返回时永远命不中
 *   （LiveView 顶部的注释踩过同一条）。
 *
 * 只留最近 4 次搜索：结果 JSON 可能有几百 KB，不能像普通资源那样存 80 条。
 */
import type { VodItem } from '@/api/types'

export interface SearchSnap {
  scope: 'current' | 'all'
  siteFilter: string | null
  list: VodItem[]
  groups: Array<{ vod_name: string; vod_pic: string; vod_remarks?: string; sources: any[] }>
  listPage: number
  listPageCount: number
  /** 聚合任务仍在跑时的 taskId：返回搜索页直接接上快照，不重新起任务抢占 */
  taskId?: string
  /** 上次保存时任务是否已经收尾 */
  final?: boolean
  savedAt?: number
  returned?: number
  total?: number
  noiseFiltered?: number
  noiseDowngraded?: number
}
const SNAP_MAX = 8
const snapCache = new Map<string, SearchSnap>()

function snapGet(key: string): SearchSnap | null {
  const hit = snapCache.get(key)
  if (!hit) return null
  // 访问即刷新顺序（Map 插入序当 LRU）
  snapCache.delete(key)
  snapCache.set(key, hit)
  return hit
}

function snapSet(key: string, data: SearchSnap): void {
  snapCache.delete(key)
  snapCache.set(key, data)
  while (snapCache.size > SNAP_MAX) {
    const oldest = snapCache.keys().next().value
    if (oldest === undefined) break
    snapCache.delete(oldest)
  }
}
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  cancelSearch,
  fetchCategory,
  fetchSearch,
  fetchSearchAll,
  fetchSearchSnapshot,
  reportClientLog,
  startSearch,
} from '@/api'
import {
  dropSearchSession,
  finishSearchSession,
  rememberSearchSession,
} from '@/api/searchSession'
import { beginTrace, endTrace } from '@/trace'
import { logEvent } from '@/api/logs'
import { rankGroups } from '@/api/searchRank'
import { siteAffinity } from '@/api/searchAffinity'
import { networkErrorText, nextRetryDelay } from '@/api/networkRetry'
import PosterCard from '@/components/common/PosterCard.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import PosterImage from '@/components/common/PosterImage.vue'
import { colsStyle, useCardCols } from '@/composables/useCardCols'
import { useAppStore } from '@/stores/app'
import { getPrefs } from '@/stores/prefs'
import {
  addSearchHistory,
  listSearchHistory,
  removeSearchHistory,
  clearSearchHistory,
} from '@/stores/searchHistory'
import { hasNativeInput, nativeInputText, shouldUseNativeInput, beginInlineInput } from '@/api/nativeBridge'
import { useReturnRestore } from '@/composables/useReturnRestore'
import { isScoreRemarks } from '@/utils/remarks'
import { isTvEnv, isWideLayout } from '@/compat/shell'

// 返回上一页时恢复滚动位置与焦点（TV 上从详情返回不该跳回顶部）
useReturnRestore('search')

const route = useRoute()
const router = useRouter()
const store = useAppStore()
const layout = getPrefs().searchLayout

const wd = computed(() => (route.query.wd as string) || '')
/**
 * 搜不到时的空状态说明（issue #9）。
 *
 * <p>纯壳环境只剩内置豆瓣时，用户反复换关键词也不会出结果 —— 因为那个站
 * 本身没有 search 实现，而界面上"所有站点都没有找到结果"看起来像关键词问题。
 * 只有 1 个可用站时直接把"站太少"说出来，并给可行动的方向（导入源包）。
 */
const emptyHint = computed(() => {
  const n = store.sites.length
  if (n <= 1) {
    const name = store.sites[0]?.name || '当前站点'
    return `当前只有「${name}」可用，它可能不支持搜索；导入源包后可用站点会变多`
  }
  return '换个关键词，或扩大搜索范围再试'
})
const scope = ref<'current' | 'all'>('all')
const keyword = ref(wd.value)
/** 搜索框（进页面自动聚焦，见 onMounted） */
const inputEl = ref<HTMLInputElement | null>(null)
/** 结果区锚点：手机上提交搜索后把结果滚进视野（键盘收起后不用手再滑一下） */
const resultsAnchor = ref<HTMLElement | null>(null)
/** 只有「用户主动提交」才自动滚；从详情返回不抢 useReturnRestore 的恢复 */
let revealPending = false

const loading = ref(false)
/**
 * 搜索序号：防止旧请求的结果覆盖新搜索。
 *
 * 用户连按两次搜索、或第一批还没回来就改了关键词时，旧请求的 response
 * 仍会到达。没有这个序号的话新结果会被旧结果覆盖（实测表现为
 * "搜索框是新的词，列表是上一个词的结果"）。
 */
let runSeq = 0
/**
 * 搜索轮询采用自适应节奏：
 *  - 前 2.5 秒 250ms：首批结果 0.3~1.0s 回来，尽快上屏，解决“搜索响应慢”；
 *  - 2.5~8 秒 450ms：长尾补齐阶段兼顾请求量；
 *  - 8 秒后 800ms：只等极慢源，避免一直高频拉整包快照（单次 ~61KB）。
 */
const SEARCH_POLL_FAST_MS = 250
const SEARCH_POLL_MID_MS = 450
const SEARCH_POLL_SLOW_MS = 800
/**
 * 首屏尚未出任何结果时的快轮询周期（2026-12-18）。
 *
 * 后端现在会把缓存命中结果在任务启动后立刻发布快照；服务端缓存搜索实测 17ms
 * 就能完成，但首轮 250ms 轮询会让画面空等半秒。前 1.2s 无结果时用 80ms 拉，
 * 新词首源返回也能提前 100~200ms 上屏；一旦有结果就回正常节奏，不会多打请求。
 */
const SEARCH_POLL_BOOT_MS = 80
function searchPollDelay(elapsedMs: number): number {
  if (elapsedMs < 2500) return SEARCH_POLL_FAST_MS
  if (elapsedMs < 8000) return SEARCH_POLL_MID_MS
  return SEARCH_POLL_SLOW_MS
}
/**
 * 本页第一次搜索是否还没跑完。
 *
 * 冷启动深链直接落在搜索页时，第一次搜索常撞上端内网关还在启动（fetch 直接
 * reject，没有状态码）。用它把"重试"限制在这唯一一次上：之后用户自己搜失败
 * 基本是源站/后端真挂了，反复请求没有意义。
 */
let firstRun = true
/** 退避用（仓库里没有公共 sleep 工具，单独加一个比拉依赖划算） */
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms))
/**
 * 搜索进度（已返回源数 / 总源数）。
 *
 * 后端 SearchTask 一直在维护这两个数，但之前前端没读 —— 用户只看到结果数在长，
 * 不知道"还有多少源在跑"。显示出来之后"正在补齐"就有了具体含义。
 */
const searchProgress = ref({ returned: 0, total: 0 })
/**
 * 本轮被噪音词滤掉的条数。
 *
 * <p>必须显示：不显示的话用户看到结果变少会以为源站没有这部片，
 * 而实际上是自己配的词表滤掉了（改完设置忘了自己开过过滤很常见）。
 */
const noiseFiltered = ref(0)
/** 「仅排序降级」模式下被沉底的条数（与 noiseFiltered 互斥：模式决定哪个有值） */
const noiseDowngraded = ref(0)
/**
 * 本轮搜索是否已收尾。
 *
 * <p>为什么需要：命中结果缓存时后端返回的快照是 `returned=0, total=2`、
 * `count=35`（没有源真的被调用，total 是残留值）。按"returned<total"判断
 * 会在结果已经全部出来之后仍显示「（0/2 个源已返回）」，看着像还没搜完。
 * 收尾后直接不显示进度。
 */
const searchFinal = ref(false)
/** 当前聚合搜索的任务 id（「停止搜索」要发给后端）；'' = 没有在跑的任务 */
const searchTaskId = ref('')
/** 用户手动停止了本轮搜索（结果保留，计数行给个说明） */
const searchStopped = ref(false)
const error = ref('')
const list = ref<VodItem[]>([])
/*
 * 单站结果的翻页状态（2026-11-12）。
 *
 * 原来只取第 1 页、`pagecount` 拿到就扔：冷门片/老片在源站排到第 2 页之后
 * 就永远搜不到，用户只会以为「这个源没有」。
 * 后端不给 pagecount 时按「上一页满页就再试一页」推，拿到空页即停。
 */
const listPage = ref(1)
const listPageCount = ref(1)
const loadingMore = ref(false)
const moreError = ref('')
/** 触底哨兵 + 观察器（手机页面整体滚，桌面单站结果是同一层，root 用视口即可） */
const moreEl = ref<HTMLElement | null>(null)
let moreObserver: IntersectionObserver | null = null
const groups = ref<
  Array<{ vod_name: string; vod_pic: string; vod_remarks?: string; sources: any[] }>
>([])

/** 最近搜索过的词 */
const history = ref<string[]>(listSearchHistory())
function refreshHistory() {
  history.value = listSearchHistory()
}
if (typeof window !== 'undefined') {
  window.addEventListener('meow:search-history', refreshHistory)
}

/** 按源筛选：null = 全部显示 */
const siteFilter = ref<string | null>(null)

/* ------------------------------------------------------------------ 会话缓存
 * 从详情返回搜索页时组件会重挂（路由没有 keep-alive），旧实现会在挂载时
 * 立刻清空结果再重新起聚合任务。后端逐源结果有 2 小时缓存，所以"重新搜"
 * 本身不贵，贵的是**清空 + 骨架 + 重新轮询**造成的闪烁，以及丢失源筛选。
 * 这里在有缓存时先渲染旧结果，再静默刷新（不先清空）。
 */
function snapKey(w: string): string {
  return `search|${store.current || ''}|${w}`
}

function restoreSearchSnap(w: string): { had: boolean; taskId: string } {
  const k = w.trim()
  if (!k) return { had: false, taskId: '' }
  const hit = snapGet(snapKey(k))
  if (!hit) return { had: false, taskId: '' }
  scope.value = hit.scope
  siteFilter.value = hit.siteFilter
  list.value = hit.list || []
  groups.value = hit.groups || []
  listPage.value = hit.listPage || 1
  listPageCount.value = hit.listPageCount || 1
  searchProgress.value = { returned: hit.returned || 0, total: hit.total || 0 }
  noiseFiltered.value = hit.noiseFiltered || 0
  noiseDowngraded.value = hit.noiseDowngraded || 0
  const taskId = hit.taskId || ''
  // 还有 taskId 说明上次离开时后端任务仍在跑：先展示已有结果，再直接接上同一任务
  searchFinal.value = !taskId && hit.final !== false
  return { had: !!(hit.list.length || hit.groups.length), taskId }
}

function saveSearchSnap(): void {
  const k = wd.value.trim()
  if (!k) return
  // 还没出结果但任务已在跑也要存：返回时能接上同一个任务，不再 startSearch 抢占
  if (!list.value.length && !groups.value.length && !searchTaskId.value) {
    snapCache.delete(snapKey(k))
    return
  }
  snapSet(snapKey(k), {
    scope: scope.value,
    siteFilter: siteFilter.value,
    list: list.value,
    groups: groups.value,
    listPage: listPage.value,
    listPageCount: listPageCount.value,
    taskId: searchTaskId.value || '',
    final: searchFinal.value,
    savedAt: Date.now(),
    returned: searchProgress.value.returned,
    total: searchProgress.value.total,
    noiseFiltered: noiseFiltered.value,
    noiseDowngraded: noiseDowngraded.value,
  })
}

/**
 * 把「按片名合并的分组」摊平成「每个源一张卡片」。
 *
 * 后端现在已经是每源一条，这里再摊一次是为了兼容旧缓存/旧后端返回的
 * 合并结构（sources 有多条）。摊平后每条只带自己那一个源，
 * 点进去看到的就是那个源的完整线路，不会被第一个源顶掉。
 */
type Hit = {
  key: string
  vod_name: string
  vod_pic: string
  vod_remarks: string
  site: string
  site_name: string
  vod_id: string
  /** CatVod brief 的 vod_play_from（部分源带；用来显示线路数） */
  play_from?: string
}

const hits = computed<Hit[]>(() => {
  const out: Hit[] = []
  for (const g of groups.value) {
    const srcs = g.sources || []
    if (!srcs.length) continue
    for (const s of srcs) {
      out.push({
        key: `${s.site}\u0000${g.vod_name}\u0000${s.vod_id}`,
        vod_name: g.vod_name,
        vod_pic: g.vod_pic,
        vod_remarks: s.remarks || g.vod_remarks || '',
        site: String(s.site),
        site_name: String(s.site_name || s.site),
        vod_id: String(s.vod_id),
        play_from: String(s.play_from || ''),
      })
    }
  }
  return out
})

/**
 * 出现在结果里的所有源（含各自命中数）。
 *
 * 2026-12-18：不再按命中数降序 —— B 站分类源每个固定吐 20 条 UGC，按数量排
 * 会把高中课堂/初中课堂/明星MV 顶到源筛选最前面。直接按当前 hits 中首次出现
 * 的顺序：渐进期跟随后端“主源优先”的调度，收尾后跟随 rankGroups 的排序。
 */
const siteTabs = computed(() => {
  const m = new Map<string, { key: string; name: string; count: number }>()
  for (const h of hits.value) {
    const cur = m.get(h.site)
    if (cur) cur.count++
    else m.set(h.site, { key: h.site, name: h.site_name, count: 1 })
  }
  return [...m.values()]
})

/** 筛选后的结果：只留该源的卡片 */
const visibleHits = computed(() => {
  if (!siteFilter.value) return hits.value
  return hits.value.filter((h) => h.site === siteFilter.value)
})

/*
 * 分批渲染（P2-2）。
 *
 * 聚合搜索一次可能出 200+ 张卡片，实测 DOM 2730 节点；海报图已 lazy，
 * 但卡片本身的 DOM/布局仍然是全量建的，TV 与低端机上首屏明显更慢。
 * 这里只渲染前 60 条，尾部哨兵进视野再追加 60 —— 用户看到的是连续列表，
 * 滚动位置不变（不是"加载更多"那种要手点的分页）。
 *
 * 只在换关键词/换源时重置窗口：搜索是流式的，结果条数会在任务进行中增长，
 * 按条数重置会把已经滚到 120 条的用户瞬间弹回 60 条。
 */
const RENDER_STEP = 60
const renderLimit = ref(RENDER_STEP)
const renderTail = ref<HTMLElement | null>(null)
let renderObserver: IntersectionObserver | null = null
const shownHits = computed(() => visibleHits.value.slice(0, renderLimit.value))
const hasMoreDom = computed(() => visibleHits.value.length > renderLimit.value)

/**
 * 该源返回的线路数（vod_play_from 的分段数）。
 *
 * <p>搜索结果里只有部分源会带 play_from（CatVod 的 brief 不一定含播放串）：
 * 带就显示「· N 线路」，不带就只写源名，不做 0 线路的假提示。
 * 详情页永远能看到真实线路，这里只是个提前量。
 */
function linesOf(h: Hit): number {
  if (!h.play_from) return 0
  return h.play_from.split('$$$').filter(Boolean).length
}

/**
 * 切换源筛选。
 *
 * <p>2026-11-25 用户截图：点「干饭」后计数显示「找到 1 条（仅 干饭）」，
 * 网格里却还是 3 张卡（前两张蔬菜）。本地按同样的 groups 结构（单源/多源都试过）
 * 复现不出来，先做两件事：
 * ① 把 hits/visible 的真实数量写进日志 —— 下次复现能直接分清是数据侧还是渲染侧；
 * ② 网格容器按筛选值换 key，强制重建 DOM（排除 WebView 里 v-for 复用残留）。
 */
function pickSite(key: string | null) {
  siteFilter.value = key
  renderLimit.value = RENDER_STEP
  try {
    reportClientLog(
      'info',
      `search filter site=${key || 'all'} hits=${hits.value.length} visible=${visibleHits.value.length}`,
    )
  } catch {
    /* 日志失败不影响筛选 */
  }
}

watch([() => wd.value, siteFilter], () => {
  renderLimit.value = RENDER_STEP
})

function observeRenderTail() {
  renderObserver?.disconnect()
  renderObserver = null
  const el = renderTail.value
  if (!el || typeof IntersectionObserver === 'undefined') return
  renderObserver = new IntersectionObserver(
    (entries) => {
      if (!entries.some((e) => e.isIntersecting)) return
      renderLimit.value = Math.min(visibleHits.value.length, renderLimit.value + RENDER_STEP)
    },
    // 提前一屏追加，滚到底时下一批已经渲染好，不会看到"卡一下才出来"
    { rootMargin: '800px 0px' },
  )
  renderObserver.observe(el)
}

watch(hasMoreDom, () => void nextTick(observeRenderTail), { immediate: true })

/** 搜索页容器是 max-w-[1500px] px-6，比首页窄 100px */
function contentWidth(): number {
  return Math.min(document.documentElement.clientWidth || window.innerWidth, 1500) - 48
}

/**
 * 聚合结果左侧有 152px 源栏（仅 md 以上横排时占宽度），
 * 列数必须按扣掉源栏后的宽度算，否则手机上会算出"3 列 38px"。
 */
const { cols: groupCols } = useCardCols({
  width: () =>
    contentWidth() - (isWideLayout() && siteTabs.value.length > 1 ? 172 : 0),
})
const { cols: listCols } = useCardCols({ width: contentWidth })

/**
 * @param force 强刷：绕过结果缓存，强制真跑全部源。
 *
 * 没有这个开关时，「重新搜索」和普通搜索完全一样 —— 后端有缓存，
 * 同词第二次是毫秒级返回同一份结果，用户点多少次都看不到新东西。
 * @param retry 内部用：本页第一次搜索已经自动重试过几次（见 catch 里的退避）
 * @param silent 静默刷新：不清空已有结果、不丢源筛选（返回搜索页时用）
 */
async function run(force = false, retry = 0, silent = false, resumeTaskId = '') {
  const k = wd.value.trim()
  if (!k) return
  addSearchHistory(k)
  refreshHistory()
  const hadData = !!(list.value.length || groups.value.length)
  loading.value = !silent || !hadData
  searchFinal.value = false
  searchStopped.value = false
  searchTaskId.value = resumeTaskId || ''
  if (!silent) {
    error.value = ''
    list.value = []
    groups.value = []
    siteFilter.value = null
    searchProgress.value = { returned: 0, total: 0 }
    noiseFiltered.value = 0
    noiseDowngraded.value = 0
  }
  const runId = ++runSeq
  try {
    if (scope.value === 'current' && store.current) {
      searchTaskId.value = ''
      // 单源搜索也建树：失败时至少能看到"请求发了、后端回了什么码"
      beginTrace('search', 'search')
      const r = await fetchSearch(store.current, k, 1)
      if (runId !== runSeq) return
      const got = r.list || []
      // 静默刷新拿到空（源抖动）不要清掉上次的结果
      if (!silent || got.length) list.value = got
      listPage.value = 1
      // 后端不给 pagecount：第 1 页有东西就假定还有下一页，翻到空页自然停
      listPageCount.value =
        typeof r.pagecount === 'number' && r.pagecount > 0
          ? r.pagecount
          : list.value.length
            ? 2
            : 1
      if (!list.value.length && !silent) error.value = '该站点没有找到结果'
      else if (list.value.length) maybeRevealResults()
      endTrace(list.value.length > 0, list.value.length ? undefined : 'SEARCH_EMPTY')
    } else {
      /*
       * 聚合搜索走「启动任务 → 轮询快照」：
       * 每 500ms 取一次已完成的部分结果，用户能边看边等。
       *
       * ★ 为什么不用 fetchSearchAll 等最终结果：后端一次同步搜索要占住
       *   一个请求线程 2~20 秒，而请求池只有 12 个线程 —— 实测 12 个并发
       *   搜索会让 /api/health 涨到 9.1 秒，整个应用像卡死。
       *
       * ★ 轮询周期 500ms 是实测定出来的：首批结果 0.3~1.0 秒就回来，
       *   3 秒轮询会错过"边出边看"的最佳时机；300ms 又多花一半请求量。
       */
      // 聚合搜索的链路：后端会把每个源的 search.site span 追加到这条树上
      beginTrace('search', 'search')
      let activeTaskId = resumeTaskId && !force ? resumeTaskId : ''
      let resumed = false
      let firstSnap: any = null
      if (activeTaskId) {
        /*
         * 返回搜索页：先接上离开时仍在跑的任务。
         * 不能再 startSearch —— 后端每轮新任务都会作废旧轮，用户刚搜到一半
         * 的结果会被清掉重跑，慢源又得重新等。
         */
        try {
          firstSnap = await fetchSearchSnapshot(activeTaskId)
          if (runId !== runSeq) return
          resumed = true
        } catch {
          // 任务已被后端 prune / 后端重启过：退回普通搜索
          activeTaskId = ''
          firstSnap = null
        }
      }
      if (!activeTaskId) {
        const task = await startSearch(k, getPrefs().searchThreads, force)
        if (runId !== runSeq) return
        activeTaskId = task.taskId
        rememberSearchSession(activeTaskId, k)
        firstSnap = await fetchSearchSnapshot(activeTaskId)
        if (runId !== runSeq) return
      } else {
        rememberSearchSession(activeTaskId, k)
      }
      const myTaskId = activeTaskId
      searchTaskId.value = myTaskId
      let snapshot = firstSnap
      /*
       * 静默刷新且已有旧结果、但不是接续任务（例如上次已完成、任务已被 prune）：
       * 新任务跑完前保持旧列表不动，避免被中间的小快照覆盖成更少的条数。
       */
      const keepOldUntilDone = silent && hadData && !resumed
      let lastError = ''
      let pollFailures = 0
      let renderedCount = groups.value.length
      const searchStartedAt = Date.now()
      let stallLogged = false
      while (true) {
        if (runId !== runSeq) return
        const groupsNow = snapshot.groups || []
        searchProgress.value = { returned: snapshot.returned || 0, total: snapshot.total || 0 }
        noiseFiltered.value = snapshot.noiseFiltered || 0
        noiseDowngraded.value = snapshot.noiseDowngraded || 0
        /*
         * 搜索停滞的客户端证据（2026-12-01）。
         *
         * 后端线程池被占满时不会产生 5xx/异常，health 也正常；
         * 不在这里记一条，日志页/AI 面板事后什么都看不到。
         */
        if (!stallLogged && !snapshot.done && Date.now() - searchStartedAt > 30_000
            && (snapshot.returned || 0) === 0) {
          stallLogged = true
          logEvent('warn', 'search', `搜索「${k}」超过 30 秒无任何源返回`
            + `（参与 ${snapshot.total || 0} 个），可能是后端线程池卡住或本机网关异常`)
        }
        /*
         * 快照每拍都是新解析出来的对象；条目数没变就不重新赋值。
         * 否则每 250/450/800ms 都会触发整批卡片重新 patch，TV 上列表滚动和
         * 遥控焦点都会被无意义的重渲染打断（不是后端出新结果，是轮询重复）。
         */
        if (groupsNow.length && (groupsNow.length !== renderedCount || snapshot.done)) {
          if (!keepOldUntilDone) {
            groups.value = groupsNow
            renderedCount = groupsNow.length
          }
          loading.value = false
          maybeRevealResults()
        }
        if (snapshot.done) {
          /*
           * 收尾时按相关性排序（2026-11-02）。
           *
           * 后端只按"源返回顺序"给分组，实测《我不是大师》53 条里正剧排到
           * 第 25 位之后、前 6 条是"我不是酒神"和哔哩解说。
           * 只在 done 这一次重排：渐进过程保持"新条目追加在末尾"，
           * 否则卡片会在用户眼前反复跳（TV 上还会把焦点带跑）。
           */
          if (groupsNow.length || !keepOldUntilDone) {
            groups.value = rankGroups(groupsNow, k, await siteAffinity())
          }
          lastError = snapshot.error || ''
          searchTaskId.value = ''
          finishSearchSession(myTaskId)
          endTrace(!lastError, lastError ? 'SEARCH_FAIL' : undefined)
          break
        }
        // 离页前保留部分结果 + taskId：返回时不用重新起任务
        saveSearchSnap()
        const pollElapsed = Date.now() - searchStartedAt
        await sleep(!groupsNow.length && pollElapsed < 1200
          ? SEARCH_POLL_BOOT_MS
          : searchPollDelay(pollElapsed))
        if (runId !== runSeq) return
        try {
          snapshot = await fetchSearchSnapshot(myTaskId)
          pollFailures = 0
        } catch (e: any) {
          /*
           * 轮询本身失败不该让整次搜索报错——手上的结果还有效，继续重试。
           * 连续 5 次（约 2.5 秒）都拿不到才放弃，避免死循环。
           */
          pollFailures++
          if (pollFailures >= 5) {
            lastError = e?.message || String(e)
            dropSearchSession(myTaskId)
            logEvent('error', 'search', `搜索轮询连续失败 5 次：${lastError.slice(0, 160)}`)
            endTrace(false, 'SEARCH_POLL_FAIL')
            break
          }
        }
      }
      /*
       * 任务失败要给可读提示。
       *
       * 之前这里只判 `groups.length === 0` 就填"所有站点都没有找到结果"——
       * 但后台任务抛异常时（比如 spider 初始化失败），用户看到的也是这句话，
       * 把"后端出错"误报成"没搜到"。
       */
      if (lastError) {
        error.value = groups.value.length
          ? `部分结果已返回，但搜索任务出错：${networkErrorText(lastError, '重新搜索')}`
          : `搜索失败：${networkErrorText(lastError, '重新搜索')}`
      } else if (!groups.value.length && !silent) {
        error.value = '所有站点都没有找到结果'
      }
    }
  } catch (e: any) {
    if (runId !== runSeq) return
    /*
     * 冷启动竞态：本页第一次搜索撞上"后端还没接客" → 退避重试。
     *
     * 踩过（2026-11-16，.77 实测两次）：深链/刷新直接落在 `#/search?wd=` 时，
     * 搜索在页面加载后几百毫秒就发出，而端内网关（127.0.0.1:9978）冷启动
     * 还在起 —— fetch 直接 reject，浏览器只给一句英文 `Failed to fetch`。
     * 一次就放弃会让用户以为"搜索坏了/源挂了"，其实一两秒后自己就好。
     *
     * 这里保持 loading（不把错误抛到界面上），退避后再来一次；给用户的
     * 观感就是"首屏慢了一点"，而不是先弹错再自愈。
     */
    const delay = nextRetryDelay({ firstRun, retry, error: e, sameKeyword: wd.value === k })
    if (delay !== null) {
      await sleep(delay)
      // 等待期间换了关键词/又发起了新搜索：这次重试作废，交给新的那次
      if (runId !== runSeq || wd.value !== k) return
      return run(force, retry + 1, silent)
    }
    error.value = networkErrorText(e, '重新搜索')
  } finally {
    if (runId === runSeq) {
      loading.value = false
      searchFinal.value = true
      searchTaskId.value = ''
      // 结果留一份给"返回搜索页"（下一次挂载先渲染，再静默刷新/接续任务）
      saveSearchSnap()
      // 重试时外层这一次的 finally 会因 runId 变化被跳过，由最后一次收尾
      firstRun = false
    }
  }
}

/**
 * 停止本轮聚合搜索（「停止搜索」按钮）。
 *
 * <p>三步：
 *  1. `runSeq++` 让正在跑的轮询循环在下一拍立刻退出（不再覆盖结果）；
 *  2. 前端立刻把 loading 收掉、保留已返回的结果；
 *  3. 尽力通知后端取消任务（它会在站点间隙收尾，不再等剩余慢源）。
 *
 * <p>为什么不只是前端停：后端还会继续打源站/占并发槽，用户下次搜索会变慢。
 */
function stopSearch() {
  // 用户主动停止：链路按"正常收尾"记，不能算失败
  endTrace(true, undefined)
  const id = searchTaskId.value
  searchTaskId.value = ''
  searchStopped.value = true
  runSeq++
  loading.value = false
  searchFinal.value = true
  dropSearchSession(id)
  saveSearchSnap()
  if (id) void cancelSearch(id)
  try {
    reportClientLog('info', `search stop task=${id} hits=${hits.value.length}`)
  } catch {
    /* 日志失败不影响停止 */
  }
}

/**
 * 手机提交搜索后，把结果区滚到吸顶搜索条下面（2026-11-12）。
 *
 * 触屏上键盘一收、页面还停在原来的滚动位置（可能在热播榜/最近搜索上），
 * 用户会以为"搜了没反应"。只在 <640 做：桌面结果区是内层滚动容器，
 * 滚 window 只会把搜索框推走。
 */
function maybeRevealResults() {
  if (!revealPending) return
  revealPending = false
  if (!window.matchMedia('(max-width: 639px)').matches) return
  void nextTick(() => {
    resultsAnchor.value?.scrollIntoView({ block: 'start', behavior: 'smooth' })
  })
}

/**
 * 单站结果翻页（触底自动加载）。
 *
 * 只在 `scope === 'current'` 有意义：聚合搜索是"每个源第 1 页"的快照任务，
 * 没有翻页概念。
 */
async function loadMore() {
  if (scope.value !== 'current' || !store.current) return
  if (loading.value || loadingMore.value) return
  if (listPage.value >= listPageCount.value) return
  const k = wd.value.trim()
  if (!k) return
  const runId = runSeq
  const next = listPage.value + 1
  loadingMore.value = true
  moreError.value = ''
  try {
    const r = await fetchSearch(store.current, k, next)
    if (runId !== runSeq) return
    const seen = new Set(list.value.map((i) => i.vod_id))
    const add = (r.list || []).filter((i) => !seen.has(i.vod_id))
    if (add.length) list.value = [...list.value, ...add]
    listPage.value = next
    listPageCount.value =
      typeof r.pagecount === 'number' && r.pagecount > 0
        ? r.pagecount
        : add.length
          ? next + 1
          : next
    // 翻过的页记进会话缓存：返回搜索页时停在同一页
    saveSearchSnap()
  } catch (e: any) {
    if (runId === runSeq) moreError.value = e?.message || String(e)
  } finally {
    if (runId === runSeq) loadingMore.value = false
  }
}

/** 哨兵进视野就取下一页；提前 600px 预取，滚到底时结果已就位 */
function observeMore() {
  moreObserver?.disconnect()
  moreObserver = null
  const el = moreEl.value
  if (!el || typeof IntersectionObserver === 'undefined') return
  moreObserver = new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) void loadMore()
    },
    { rootMargin: '600px 0px' },
  )
  moreObserver.observe(el)
}

watch(list, () => void nextTick(observeMore))

/**
 * 空闲态：没有关键词（路由里没有 wd）。
 *
 * <p>用户要求（2026-11-04）：搜索页分两个状态 ——
 *   · 空闲态：左栏热播榜 + 右栏最近搜索；
 *   · 搜索态：左栏站点筛选 + 右栏结果。
 * 进页面 / 清空关键词 / 在搜索态按返回 都回到空闲态。
 */
const idle = computed(() => !wd.value.trim())

/**
 * 热播榜的三个分类（豆瓣固定 id）。
 *
 * ★ 「电影」原来写的是 hot_gaia，豆瓣已下线这个集合（实测 2026-11-04 返回
 *   404 traversal_error）—— 那一栏一直是空的。换 movie_hot（热门电影，30 条）。
 */
const HOT_TABS = [
  { id: 'tv_hot', label: '剧集' },
  { id: 'movie_hot', label: '电影' },
  { id: 'show_hot', label: '综艺' },
] as const
const hotTab = ref<string>(HOT_TABS[0].id)
const hotItems = ref<Array<{ vod_id: string; vod_name: string; vod_remarks?: string }>>([])
const hotLoading = ref(false)
/** 热播榜请求序号：重试与切页签都换号，旧请求不许再收尾（同 runSeq 的用途） */
let hotSeq = 0
/** 热播榜是不是本页第一次拉取（只有这次才为冷启动竞态重试） */
let hotFirstRun = true

/**
 * 拉热播榜。
 *
 * <p>走豆瓣源的 category 接口（后端缓存 10 分钟），失败就静默留空 ——
 * 空闲态没有热播榜也能用（右边还有最近搜索），不该弹错误。
 *
 * <p>但**冷启动**要退避重试：它和搜索一样在首屏就发请求，端内网关还没起来时
 * 会直接 reject，界面于是长期停在"热播榜暂时拿不到"（2026-11-16 在 .77 见过）。
 * 只给本页第一次拉取重试，之后切页签失败不再重试（那时后端早已就绪）。
 */
async function loadHot(retry = 0) {
  const tab = hotTab.value
  // 与搜索的 runSeq 同一个套路：重试/切页签都换序号，旧的那次不许再收尾
  const seq = ++hotSeq
  hotLoading.value = true
  try {
    const r = await fetchCategory('Douban', tab, 1)
    if (seq !== hotSeq) return
    hotItems.value = (r.list || []).slice(0, 20)
  } catch (e) {
    if (seq !== hotSeq) return
    const delay = nextRetryDelay({ firstRun: hotFirstRun, retry, error: e, sameKeyword: true })
    if (delay !== null) {
      await sleep(delay)
      // 等待期间切了页签、或又被拉了一次：这次重试作废
      if (seq !== hotSeq || hotTab.value !== tab) return
      return loadHot(retry + 1)
    }
    hotItems.value = []
  } finally {
    if (seq === hotSeq) {
      hotLoading.value = false
      hotFirstRun = false
    }
  }
}

watch(hotTab, () => void loadHot())

/** 点热播榜条目 = 用这个片名发起搜索（进搜索态，让用户自己挑源） */
function searchByName(name: string) {
  keyword.value = name
  submit()
}

function submit() {
  const k = keyword.value.trim()
  if (!k) return
  /*
   * 提交即收键盘（2026-11-12）：Android 上 IME 不收起就一直盖着下半屏，
   * 结果出来了也只能看到第一行。blur 之后键盘自行落下，不必用户再点一下。
   */
  const el = inputEl.value
  if (el && document.activeElement === el) el.blur()
  // 结果出来后自动滚到结果区（见 maybeRevealResults）
  revealPending = true
  router.push({ name: 'search', query: { wd: k } })
}

/**
 * TV：遥控器 ok 落在搜索框上时的输入处理。
 *
 * 分两种（判据见 nativeBridge.shouldUseNativeInput）：
 *   · 输入框会被输入法遮住（页面下半部）→ 弹原生对话框
 *   · 不会被遮（这个搜索框在页面上方）→ 就地聚焦 + 弹系统输入法，
 *     打完字按搜索/回车直接提交，不多一步确认
 *
 * 为什么要在这里判断而不是交给 tv-nav：标了 `data-tv-input-owner` 的元素
 * 由页面全权处理（tv-nav 只 click）。搜索框需要"打完字立刻提交"，
 * 而提交逻辑在页面里，所以判断也必须在页面里，用同一个公共判据保证一致。
 */
function onSearchClick(ev: MouseEvent) {
  if (!isTvEnv()) return
  if (!hasNativeInput()) return
  const el = ev.currentTarget as HTMLElement | null
  if (!shouldUseNativeInput(el)) {
    beginInlineInput(el)
    return
  }
  const v = nativeInputText('搜索影片', keyword.value, false)
  if (v == null) return
  keyword.value = v
  if (v.trim()) submit()
}

/**
 * 离开搜索页去详情时主动释放页面级返回钩子。
 *
 * <p>踩过（2026-12-17 用户报「搜索页进详情后要按两次返回」）：`__meowTvPageBack`
 * 是全局单例，正常由 onBeforeUnmount 清理；但 Vue 路由切换是异步的，详情页
 * 先挂载、搜索页后卸载时，第一下返回可能仍打到已不可见的搜索页处理器
 * （它只认 `!idle`，会把返回吃掉并改写搜索词）。这里在导航前显式释放，
 * 卸载时的那次清理继续保留（幂等）。
 */
function releaseTvPageBack() {
  const w = window as unknown as { __meowTvPageBack?: () => boolean }
  if (w.__meowTvPageBack === handleTvBackHere) {
    w.__meowTvPageBack = undefined
    window.dispatchEvent(new Event('meow:tv-pageback'))
  }
}

function openHit(h: Hit) {
  releaseTvPageBack()
  router.push({
    name: 'detail',
    params: { site: h.site, id: h.vod_id },
    query: h.vod_name ? { name: h.vod_name } : undefined,
  })
}

/*
 * ★ 必须写成 `() => run()`，不能直接传 `run`。
 * watch 的回调签名是 (newVal, oldVal)，直接传会把**新的搜索词字符串**
 * 当成 force 参数 —— 字符串是 truthy，于是每次输入都走强刷，
 * 缓存完全失效，每次搜索都要 30 秒。
 */
watch(
  wd,
  () => {
    const k = wd.value.trim()
    if (!k) return
    /*
     * 返回搜索页（同一个词）时先渲染上次结果：
     *  - 离开时任务还在跑 → 接上同一个 taskId，不 startSearch 抢占旧任务；
     *  - 上次已收尾/no taskId → 先展示旧结果，再静默刷新（失败不清空）；
     * 新词没有缓存，走正常清空路径。
     */
    const restored = restoreSearchSnap(k)
    void run(false, 0, restored.had, restored.taskId)
  },
  { immediate: true },
)

/**
 * TV 返回键：搜索态 → 回空闲态（清关键词），空闲态 → 放行给壳退出。
 *
 * <p>用户要求（2026-11-04）：「搜索态按返回键只退到空闲态，再按一次才退出
 * 搜索页」。原来一按返回就整页退掉，用户想改个词得重新进来。
 */
function handleTvBackHere(): boolean {
  // 只在搜索页生效：万一有卸载时序残留，也不能在详情页吃掉返回
  if (route.name !== 'search') return false
  if (!idle.value) {
    keyword.value = ''
    void router.replace({ name: 'search' })
    return true
  }
  return false
}

onMounted(() => {
  void loadHot()
  /*
   * 进空闲搜索页自动聚焦搜索框（2026-11-04 用户要求）。
   * 从详情/播放返回时 wd 有值，此时不能抢焦点弹输入法 ——
   * 交给 useReturnRestore 恢复原来的结果卡片焦点。
   */
  if (!wd.value.trim()) {
    void nextTick(() => {
      const el = inputEl.value
      if (!el) return
      try {
        el.focus({ preventScroll: true })
      } catch {
        /* 老内核不支持 focus 选项 */
      }
      if (document.documentElement.dataset.tv === '1') {
        const w = window as unknown as { __meowTvFocus?: (t: Element, pin?: boolean) => boolean }
        if (typeof w.__meowTvFocus === 'function') w.__meowTvFocus(el, true)
      }
    })
  }
  ;(window as unknown as { __meowTvPageBack?: () => boolean }).__meowTvPageBack =
    handleTvBackHere
  // App 的 watch(route.path) 早于本组件 onMounted，必须回头通知它重算接管者
  window.dispatchEvent(new Event('meow:tv-pageback'))
})

onBeforeUnmount(() => {
  // 离开前把当前部分结果和 taskId 留进会话缓存，返回时直接接上/恢复
  saveSearchSnap()
  // 作废本页在途轮询（后端任务继续跑，由共享会话供详情/返回复用）
  runSeq++
  hotSeq++
  const w = window as unknown as { __meowTvPageBack?: () => boolean }
  if (w.__meowTvPageBack === handleTvBackHere) w.__meowTvPageBack = undefined
  window.dispatchEvent(new Event('meow:tv-pageback'))
  moreObserver?.disconnect()
  moreObserver = null
  renderObserver?.disconnect()
  renderObserver = null
})
</script>

<template>
  <!--
    ★ md 以上把页面撑成「视口 − 顶栏」的定高 flex 列（2026-11-04 用户要求：
      左右两栏各自滚动、互不牵连）。

    原来整页跟着 window 滚，右侧结果一长，左侧源栏就被一起推走；
    左栏虽然写了 md:sticky，但 tv-unstick 在 TV 上把它摘掉了（tv-nav 把
    sticky 祖先当钉住层，左右键进不去），于是 TV 上两侧完全同步滚动。

    定高 + flex-1 + min-h-0 之后：结果区吃掉剩余高度，两栏各滚各的，
    页面本身不再滚（body 高度 = 视口）。移动端保持原来的自然滚动。
  -->
  <div class="mx-auto max-w-[1500px] px-6 py-6 max-sm:px-3 max-sm:py-4 md:flex md:h-[calc(100vh-var(--header-h))] md:flex-col md:overflow-hidden">
    <!-- 搜索框 -->
    <!--
      手机：搜索框这一栏吸顶（与首页分类胶囊、设置页分区胶囊同一套）。

      ★ 只给 max-sm：TV 的 tv-nav 把 sticky 祖先当钉住层，左右键会进不去结果区。
      ★ 满宽用 `-mx-3` 抵消页面 `max-sm:px-3`；底色与顶栏同一层玻璃，
        滚动时读起来是"顶栏下面多了一条搜索条"。
    -->
    <form
      class="mx-auto flex max-w-2xl items-center gap-2 max-sm:sticky max-sm:top-[var(--header-h)] max-sm:z-20 max-sm:-mx-3 max-sm:max-w-none max-sm:border-b max-sm:border-line/60 max-sm:bg-[var(--color-header-veil)] max-sm:px-3 max-sm:py-2 max-sm:backdrop-blur-xl max-sm:backdrop-saturate-[180%]"
      @submit.prevent="submit"
    >
      <div class="relative flex-1">
        <svg
          class="pointer-events-none absolute left-4 top-1/2 h-4 w-4 -translate-y-1/2 text-ink-3 max-sm:left-3.5"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
        >
          <circle cx="11" cy="11" r="7" />
          <path d="m20 20-3.5-3.5" />
        </svg>
        <input
          ref="inputEl"
          v-model="keyword"
          type="search"
          enterkeyhint="search"
          placeholder="输入片名，回车搜索"
          data-tv-input-owner
          class="h-12 w-full rounded-full border border-transparent bg-field pl-11 pr-4 text-[15px] outline-none transition placeholder:text-ink-3 focus:border-accent/40 max-sm:h-10 max-sm:pl-10 max-sm:text-[14px]"
          @click="onSearchClick"
          @keyup.enter="submit"
        />
      </div>
      <!--
        「搜索」用文字按钮而不是实心大色块（2026-12-02 用户口径：竖屏搜索页
        不协调）：iOS 搜索的分量在输入框本身，旁边一整块 accent 会把页面
        压得头重脚轻。回车提交不变（enterkeyhint=search），按钮只是鼠标/遥控器的
        补充入口；hit 区 = 文字 + px-2 ≈ 44px 宽，够拇指。
      -->
      <button
        type="submit"
        class="h-12 max-sm:h-10 shrink-0 px-2 text-sm font-medium text-accent transition hover:text-accent-dim active:opacity-60 max-sm:text-[15px]"
      >
        搜索
      </button>
    </form>

    
    <!-- 结果区锚点：提交搜索后滚到这里（吸顶搜索条高度用 scroll-mt 让开） -->
    <div
      ref="resultsAnchor"
      aria-hidden="true"
      class="max-sm:scroll-mt-[calc(var(--header-h)+4.25rem)]"
    />


    <!--
      空闲态（2026-11-04 用户要求）：左栏热播榜、右栏最近搜索。
      进页面 / 清空关键词 / 搜索态按返回 都会回到这里。
    -->
    <div v-if="idle" class="mt-5 flex min-h-0 flex-1 flex-col gap-5 max-sm:mt-4 md:flex-row">
      <!-- 左栏：热播榜（固定 240px，与搜索态的站点栏同宽） -->
      <!--
      手机：热播榜排在最近搜索**之后**（用户反馈「搜索历史沉底」）。
      原来是 flex-col 里热播榜带 flex-1，把右栏的最近搜索推到屏幕外；
      md 以上仍是左榜右历史，不受影响。
    -->
      <aside class="max-sm:order-last md:w-[15rem] md:shrink-0 md:min-h-0 md:flex md:flex-col">
        <div class="mb-2 flex shrink-0 items-center gap-1.5">
          <button
            v-for="t in HOT_TABS"
            :key="t.id"
            class="rounded-full px-3 py-1 text-xs transition"
            :class="
              hotTab === t.id
                ? 'bg-accent font-medium text-on-accent'
                : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
            "
            @click="hotTab = t.id"
          >
            {{ t.label }}
          </button>
          <span class="ml-auto text-[11px] text-ink-3">热播榜</span>
        </div>
        <!--
          ★ 不要再标 data-tv-scroll / tabindex（2026-11-04 用户报「热搜榜单聚焦
            有误，并显示不全」）：标了之后这个容器本身成了焦点停靠点，tv-nav
            给它画的是"可滚区域"那根左侧竖条，而不是某一行的焦点框 ——
            用户看到的是"整列被一根竖线框住，不知道选中了哪一部"，
            而且上下键在这里是滚容器、不是逐行移动。
          行本身就可聚焦，滚动交给 scrollIntoView 跟着焦点走即可。
          p-1 给焦点环留空间：环画在行外面，容器 overflow 会把它裁掉。
        -->
        <div class="no-scrollbar min-h-0 flex-1 overflow-y-auto rounded-lg p-1">
          <button
            v-for="(h, i) in hotItems"
            :key="h.vod_id"
            class="flex h-10 w-full items-center gap-2 rounded-md px-2 text-left text-[13px] text-ink-2 transition hover:bg-card-hover hover:text-ink"
            :title="h.vod_name"
            @click="searchByName(h.vod_name)"
          >
            <span class="w-5 shrink-0 text-right font-mono text-[11px] text-ink-3">{{ i + 1 }}</span>
            <span class="min-w-0 flex-1 truncate">{{ h.vod_name }}</span>
            <span class="shrink-0 text-[10px] text-ink-3">{{ h.vod_remarks || '' }}</span>
          </button>
          <p v-if="!hotItems.length" class="py-6 text-center text-xs text-ink-3">
            {{ hotLoading ? '加载中…' : '热播榜暂时拿不到' }}
          </p>
        </div>
      </aside>

      <!-- 右栏：最近搜索（大胶囊，最多 12 个） -->
      <div class="min-w-0 flex-1 max-sm:order-first md:min-h-0 md:overflow-y-auto">
        <div class="mb-2 flex items-center gap-2">
          <h2 class="text-sm font-medium text-ink-2">最近搜索</h2>
          <button
            v-if="history.length"
            class="ml-auto text-[11px] text-ink-3 underline-offset-2 hover:text-ink-2 hover:underline"
            @click="clearSearchHistory(); refreshHistory()"
          >
            清空
          </button>
        </div>
        <div v-if="history.length" class="flex flex-wrap gap-2">
          <button
            v-for="h in history.slice(0, 12)"
            :key="h"
            class="group/chip flex items-center gap-1.5 rounded-full bg-card px-4 py-1.5 text-sm text-ink-2 transition hover:bg-card-hover hover:text-ink"
            @click="searchByName(h)"
          >
            {{ h }}
            <span
              class="hist-del"
              role="button"
              aria-label="删除这条搜索记录"
              @click.stop="removeSearchHistory(h); refreshHistory()"
            >
              ✕
            </span>
          </button>
        </div>
        <p v-else class="mt-6 max-w-md text-xs leading-relaxed text-ink-3">
          还没有搜索记录。输入片名开始搜索，或从热播榜里挑一个。
        </p>
      </div>
    </div>

    <!-- 搜索态：左栏站点筛选、右栏结果 -->
    <template v-else>
    <!-- 范围 -->
    <!--
      范围切换（2026-11-30）：竖屏贴左、收小一档 —— 原来居中独占一行，
      把"找到 N 部"和第一行结果一起往下推了约 48px。桌面仍是居中。
    -->
    <div class="mt-5 flex items-center justify-center gap-3 text-sm max-sm:mt-3 max-sm:justify-start max-sm:gap-2.5">
      <span class="text-[11px] text-ink-3">搜索范围</span>
      <button
        class="border-b-2 pb-0.5 transition"
        :class="scope === 'all' ? 'border-accent font-medium text-ink' : 'border-transparent text-ink-3 hover:text-ink-2'"
        @click="scope = 'all'; run()"
      >
        全部站点
      </button>
      <button
        class="border-b-2 pb-0.5 transition"
        :class="scope === 'current' ? 'border-accent font-medium text-ink' : 'border-transparent text-ink-3 hover:text-ink-2'"
        @click="scope = 'current'; run()"
      >
        仅当前站点
      </button>
      <span class="ml-auto text-[11px] text-ink-3 max-sm:hidden">下方胶囊是结果筛选，不重新搜索</span>
    </div>

    <!-- 状态 -->
    <div v-if="loading" class="mt-12 text-center text-sm text-ink-3">
      搜索中…
      <span v-if="searchProgress.total" class="ml-1 tabular-nums text-ink-3">
        {{ searchProgress.returned }}/{{ searchProgress.total }} 个源
      </span>
    </div>

    <EmptyState
      v-else-if="error && !list.length && !groups.length"
      class="mt-16"
      icon="🔍"
      :title="error"
      :hint="emptyHint"
    >
      <button
        type="button"
        class="rounded-md bg-card px-4 py-2.5 text-sm hover:bg-card-hover"
        @click="run()"
      >
        重新搜索
      </button>
      <button
        type="button"
        class="btn-primary-gradient rounded-md px-4 py-2.5 text-sm font-medium text-on-accent"
        @click="scope = scope === 'current' ? 'all' : 'current'; run()"
      >
        {{ scope === 'current' ? '搜全部站点' : '只搜当前站点' }}
      </button>
    </EmptyState>

    <!-- 聚合结果：每个源一张卡片 -->
    <div
      v-else-if="hits.length"
      class="mt-6 flex flex-col gap-3 md:mt-4 md:min-h-0 md:flex-1 md:flex-row md:gap-5"
    >
      <!-- 源筛选：桌面在左侧竖排；手机上变结果上方的横向胶囊，
           否则 375px 屏会被 152px 的侧栏吃掉四成宽度 -->
      <!--
        ★ data-tv-col：TV 的左右键默认只走「同一行」（tv-nav 的 rowBest，
          本来是为了不让首页海报右键跳到上方分类胶囊）。但源列表每项约 33px、
          右侧结果卡片至少 100px（列表视图约 104、海报网格约 230），两列行高
          天然对不齐 —— 只有「站点纵向中心刚好落进某张卡片带内」的那一两个能
          在同一行里找到候选，其余站点按 → 毫无反应
          （2026-11-16 用户报：「第三个能跳，第一二个不能」）。

        标列之后左右键会走 tv-nav 的跨列兜底：按 → 落到纵向最近的那张卡片、
        按 ← 从卡片回到最近的站点；上下键仍只在各自列内走，不会穿栏。
      -->
      <aside v-if="siteTabs.length > 1" data-tv-col="left" class="md:w-[15rem] md:shrink-0">
        <p class="mb-2 hidden text-[11px] text-ink-3 md:block">
          搜索({{ visibleHits.length }}/{{ hits.length }})
        </p>
        <!--
          ★ tv-unstick：TV 上必须把 md:sticky 去掉（2026-11-04，用户报
            「搜索页左右键无法聚焦到左侧源列表」）。

          tv-nav 的 pinned() 把**任何 position:sticky 祖先**都当成"钉住层"，
          并对它套用顶栏那套一维规则：
            · 焦点在海报上按 ←：钉住层候选被 skipPinned 跳过 → 永远进不去；
            · 焦点在源列表上按 →：只在钉住层内部找，到头就 return false。
          两头都断，源列表在遥控器上完全不可达。
          TV 上不需要侧栏吸附（视口高度固定、列表也不长），直接取消 sticky。
        -->
        <!--
          左右两栏各自滚动（2026-11-04 用户要求：「左侧源列表不要跟随右侧
          搜索结果区域滚动，两侧滚动要分离」）。

          ★ 原来是 md:sticky + 整页滚：左栏跟着页面一起走，右侧结果一长，
            左栏就被一起推上去。TV 上还有 tv-unstick 把 sticky 摘掉（因为
            tv-nav 把 sticky 祖先当"钉住层"，左右键会进不去），于是更明显。

          ★ md:p-2.5 不是装饰：焦点环是 3px + 9px 光晕（画在元素外面），
            容器 overflow 会把它们裁掉一半 —— 用户截图里"左边框显示不全"
            就是这个。留 10px 内边距，环能完整画出来。
        -->
        <div
          class="tv-unstick no-scrollbar flex gap-1.5 overflow-x-auto pb-1 [mask-image:linear-gradient(to_right,#000_86%,transparent)] md:h-full md:min-h-0 md:flex-col md:gap-1 md:overflow-x-hidden md:overflow-y-auto md:p-2.5 md:[mask-image:none]"
        >
          <button
            class="flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-full px-3 py-1.5 text-left text-[12px] transition md:rounded-lg md:px-2.5 md:py-2 md:text-[13px]"
            :class="
              siteFilter === null
                ? 'bg-accent font-medium text-on-accent'
                : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
            "
            @click="pickSite(null)"
          >
            <span class="truncate">全部</span>
            <span class="shrink-0 text-[11px] opacity-70 md:ml-auto">{{ hits.length }}</span>
          </button>
          <button
            v-for="t in siteTabs"
            :key="t.key"
            class="flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-full px-3 py-1.5 text-left text-[12px] transition md:rounded-lg md:px-2.5 md:py-2 md:text-[13px]"
            :class="
              siteFilter === t.key
                ? 'bg-accent font-medium text-on-accent'
                : 'bg-card text-ink-2 hover:bg-card-hover hover:text-ink'
            "
            :title="t.name"
            @click="pickSite(t.key)"
          >
            <span class="truncate">{{ t.name }}</span>
            <span class="shrink-0 text-[11px] opacity-70 md:ml-auto">{{ t.count }}</span>
          </button>
        </div>
      </aside>

      <div
        data-tv-col="right"
        class="min-w-0 flex-1 md:h-full md:min-h-0 md:overflow-y-auto md:p-2.5"
      >
        <div class="mb-3 flex flex-wrap items-center gap-x-3 gap-y-1.5 md:mb-4">
          <p class="text-xs text-ink-3">
            找到 {{ visibleHits.length }} 条<template
              v-if="!searchFinal && searchProgress.total && searchProgress.returned < searchProgress.total"
            >
              <span class="ml-1.5 font-normal text-ink-3 tabular-nums">
                （{{ searchProgress.returned }}/{{ searchProgress.total }} 个源已返回）
              </span></template
            ><template v-if="siteFilter">
              （仅 {{ siteTabs.find((t) => t.key === siteFilter)?.name }}）</template
            ><template v-if="noiseFiltered">
              <span
                class="ml-1.5 text-warn/80"
                title="设置 → 搜索与源 → 噪音过滤。想看到这些结果就把模式改成「仅排序降级」或清空词表。"
              >
                · 已滤掉 {{ noiseFiltered }} 条噪音
              </span></template
            ><template v-if="noiseDowngraded">
              <span
                class="ml-1.5 text-ink-3"
                title="这些条目排在最后了，往下翻能看到"
              >
                · {{ noiseDowngraded }} 条噪音已沉底
              </span></template
            ><template v-if="searchStopped">
              <span class="ml-1.5 text-ink-3" title="已保留停止前返回的结果">· 已停止搜索</span></template
            >
          </p>
          <!--
            停止搜索（聚合任务进行中显示，全端一致）：
            只保留已返回的结果并让后端在站点间隙收尾，不再等剩余慢源。
          -->
          <button
            v-if="!searchFinal && searchTaskId"
            class="ml-auto inline-flex items-center gap-1 rounded-md bg-elevated/70 px-2 py-1 text-[11px] text-ink-2 transition hover:bg-elevated hover:text-ink-1"
            title="停止本轮搜索（已返回的结果保留）"
            @click="stopSearch"
          >
            <svg viewBox="0 0 24 24" class="h-3.5 w-3.5" fill="currentColor">
              <rect x="6" y="6" width="12" height="12" rx="2" />
            </svg>
            停止搜索
          </button>
          <!--
            重新搜索（强刷）：绕过后端结果缓存。
            没有它的话同词再搜是毫秒级返回同一份缓存，用户点多少次都看不到新东西。
            disabled 时不给点：搜索进行中再点只会让后端 epoch 作废上一轮，白等一次。
          -->
          <button
            v-if="!loading && searchFinal"
            class="ml-auto inline-flex items-center gap-1 rounded-md px-2 py-1 text-[11px] text-ink-3 transition hover:bg-elevated hover:text-ink-1"
            :title="'绕过缓存，重新搜索全部源（约 10~30 秒）'"
            @click="run(true)"
          >
            <svg viewBox="0 0 24 24" class="h-3.5 w-3.5" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M21 12a9 9 0 1 1-3-6.7M21 3v6h-6" stroke-linecap="round" stroke-linejoin="round" />
            </svg>
            重新搜索
          </button>
        </div>

        <!-- 缩略图视图 -->
        <div v-if="layout === 'grid'" :key="`grid-${siteFilter || 'all'}`" class="poster-grid" :style="colsStyle(groupCols)">
          <button
            v-for="(h, i) in shownHits"
            :key="h.key"
            class="group rounded-lg text-left"
            :data-hit="`${h.site}|${h.vod_id}`"
            :title="`${h.vod_name} · ${h.site_name}`"
            @click="openHit(h)"
          >
            <div class="relative aspect-[2/3] overflow-hidden rounded-lg bg-elevated">
              <PosterImage :src="h.vod_pic" :alt="h.vod_name" :priority="i < 12" img-class="zoom-media" />
              <!-- 一卡一源（2026-11-30 用户裁定：不做同名合并，保持每个源一张卡） -->
              <span
                class="absolute left-1.5 top-1.5 max-w-[calc(100%-0.75rem)] truncate rounded bg-black/70 px-1.5 py-0.5 text-[10px] font-medium text-accent backdrop-blur"
              >
                {{ h.site_name }}
              </span>
              <!-- 备注角标（24集全之类） -->
              <span
                v-if="h.vod_remarks"
                class="poster-badge"
                :class="isScoreRemarks(h.vod_remarks) ? 'poster-badge--score' : ''"
              >
                {{ h.vod_remarks }}
              </span>
              <div class="pointer-events-none absolute inset-x-0 bottom-0 h-12 bg-gradient-to-t from-black/80 to-transparent" />
            </div>
            <p class="poster-title mt-2 truncate font-medium group-hover:text-accent">
              {{ h.vod_name }}
            </p>
            <p class="mt-0.5 truncate text-[11px] text-ink-3">
              {{ h.site_name }}<template v-if="linesOf(h) > 1"> · {{ linesOf(h) }} 线路</template>
            </p>
          </button>
        </div>

        <!-- 列表视图 -->
        <div v-else :key="`list-${siteFilter || 'all'}`" class="space-y-2">
          <button
            v-for="h in shownHits"
            :key="h.key"
            class="flex w-full items-center gap-4 rounded-lg border border-line bg-surface p-3 text-left transition hover:border-accent/30 hover:bg-elevated"
            :data-hit="`${h.site}|${h.vod_id}`"
            @click="openHit(h)"
          >
            <div class="h-20 w-14 shrink-0 overflow-hidden rounded bg-elevated">
              <PosterImage :src="h.vod_pic" :alt="h.vod_name" />
            </div>
            <div class="min-w-0 flex-1">
              <div class="truncate text-sm font-medium">{{ h.vod_name }}</div>
              <div class="mt-1.5 flex flex-wrap items-center gap-1.5">
                <span class="rounded bg-accent/15 px-1.5 py-0.5 text-[11px] font-medium text-accent">
                  {{ h.site_name }}
                </span>
                <span v-if="linesOf(h) > 1" class="text-[11px] text-ink-3">
                  {{ linesOf(h) }} 条线路
                </span>
                <span v-if="h.vod_remarks" class="text-[11px] text-ink-3">{{ h.vod_remarks }}</span>
              </div>
            </div>
            <svg class="h-4 w-4 shrink-0 text-ink-3" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <path d="m9 18 6-6-6-6" />
            </svg>
          </button>
        </div>

        <!-- 分批渲染的尾部哨兵：进视野再追加下一批（两种视图共用） -->
        <div v-if="hasMoreDom" ref="renderTail" class="h-px w-full" aria-hidden="true" />
      </div>
    </div>

    <!-- 单站结果 -->
    <div v-else-if="list.length" class="poster-grid mt-8" :style="colsStyle(listCols)">
      <PosterCard
        v-for="(item, i) in list"
        :key="item.vod_id"
        :item="item"
        :site="store.current"
        :priority="i < 12"
      />
    </div>
    <!-- 单站翻页哨兵：进视野自动取下一页（`pagecount` 之前拿到就扔，见 script） -->
    <div
      v-if="list.length && scope === 'current'"
      ref="moreEl"
      class="mt-6 flex h-11 items-center justify-center text-xs text-ink-3"
    >
      <span v-if="loadingMore" class="flex items-center gap-2">
        <span class="h-3.5 w-3.5 animate-spin rounded-full border-2 border-line-hover border-t-accent" />
        正在加载更多…
      </span>
      <button
        v-else-if="moreError"
        type="button"
        class="rounded-md bg-card px-3 py-2 hover:bg-card-hover"
        @click="loadMore"
      >
        加载失败，点此重试
      </button>
      <span v-else-if="listPage < listPageCount">继续下滑加载更多</span>
    </div>
    </template>
  </div>

</template>

<style scoped>
/*
 * 最近搜索的单条删除。
 *
 * 原来是 `opacity-0 group-hover/chip:opacity-60` —— 触屏没有 hover，
 * 手机上永远看不到这个 ✕，只能「清空」全部（实测 2026-11-12）。
 * 现在常显 + 32px 热区（胶囊本身只有 2.5 的纵向 padding，再大就会
 * 压到相邻 chip 的点击区）。
 */
.hist-del {
  display: grid;
  place-items: center;
  width: 2rem;
  height: 2rem;
  margin: -0.5rem -0.75rem -0.5rem -0.25rem;
  border-radius: 999px;
  font-size: 0.6875rem;
  line-height: 1;
  opacity: 0.55;
  transition: opacity 0.15s ease, background-color 0.15s ease;
}
.hist-del:hover,
.hist-del:active {
  opacity: 1;
  background: var(--color-card-hover);
}
@media (pointer: coarse) {
  .hist-del {
    opacity: 0.7;
  }
}
</style>
