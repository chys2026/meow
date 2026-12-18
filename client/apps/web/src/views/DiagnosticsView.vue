<script setup lang="ts">
/**
 * 诊断中心：链路 / 指标 / 体检 / 诊断包。
 *
 * 为什么独立成页而不是塞进日志页：
 *   · 日志是"行"，链路是"树"，两种浏览方式（轮询/展开）互斥；
 *   · TV 上多一层页签比多一个页面更难返回，独立路由更容易加返回键兜底。
 *
 * 数据全部只读：/api/trace、/api/metrics、meowDoctor、/api/diagnostics/bundle。
 * 不在这里做任何写操作（重置健康/清缓存仍在设置页，需用户确认）。
 */
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { apiBase, getLastConfigImport } from '@/api'
import { listTraces, type TraceRecord } from '@/trace'
import { meowDoctor, type DoctorCheck } from '@/ai/traceTools'
import { readClientLogs, readEvents } from '@/api/logs'
import { iosCopyText, iosSaveUrl } from '@/api/nativeBridge'
import {
  buildDiagnosticSnapshot,
  envGroups,
  formatDiagnosticEnvText,
  type DiagnosticSnapshot,
} from '@/utils/diagnosticEnv'

const router = useRouter()
const route = useRoute()

/** 诊断包导出的可见反馈：WKWebView 里点下载没反应时，用户至少知道发生了什么 */
const bundleMsg = ref('')
/** 「复制体检结果」的可见反馈（TV 上无剪贴板，必须给字） */
const copyMsg = ref('')
/** 本机环境卡片：单一快照供界面 / 复制 / 诊断包共用 */
const envSnapshot = ref<DiagnosticSnapshot | null>(null)
const envBusy = ref(false)
const envMsg = ref('')
const envGroupsView = computed(() => envGroups(envSnapshot.value))
const envText = computed(() =>
  envSnapshot.value ? formatDiagnosticEnvText(envSnapshot.value) : '',
)

async function loadEnv(): Promise<void> {
  if (envBusy.value) return
  envBusy.value = true
  envMsg.value = ''
  try {
    envSnapshot.value = await buildDiagnosticSnapshot()
  } catch {
    /* 采集失败不阻塞诊断页其余内容；卡片保留为等待数据 */
  } finally {
    envBusy.value = false
  }
}

/** 跨端复制：iOS 原生剪贴板 → navigator.clipboard → execCommand。 */
async function copyText(text: string): Promise<boolean> {
  if (!text) return false
  if (iosCopyText(text)) return true
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    /* 落到 execCommand */
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

async function copyEnv(): Promise<void> {
  if (!envSnapshot.value) await loadEnv()
  const ok = await copyText(envText.value)
  envMsg.value = ok ? '已复制运行环境' : '复制失败，请截屏或到诊断包导出'
  setTimeout(() => {
    if (envMsg.value) envMsg.value = ''
  }, 3000)
}

const TABS = ['env', 'trace', 'metrics', 'doctor', 'net', 'bundle'] as const
type Tab = (typeof TABS)[number]
const TAB_LABELS: Record<Tab, string> = {
  env: '本机环境',
  trace: '链路',
  metrics: '指标',
  doctor: '体检',
  net: '网络',
  bundle: '诊断包',
}
/** 进入诊断中心默认落在「本机环境」，其余页签按需加载 */
const tab = ref<Tab>('env')

const loading = ref(true)
const error = ref('')

interface SpanView {
  stage: string
  ok: boolean
  code?: string
  startMs: number
  durMs: number
  site?: string
}
interface TraceView {
  traceId: string
  scene: string
  goal: string
  startedAt: number
  endedAt: number
  ok: boolean
  code?: string
  spanCount?: number
  spans?: SpanView[]
  fails?: SpanView[]
  subject?: Record<string, string>
}

const traces = ref<TraceView[]>([])
const activeId = ref('')
const metricStages = ref<Array<{ stage: string; calls: number; fails: number; failRate: number; p95: number; avgMs: number }>>([])
const traceStats = ref<{ count?: number; dropped?: number; file?: string }>({})
const checks = ref<DoctorCheck[]>([])
const doctorBusy = ref(false)

const active = computed(() => traces.value.find((t) => t.traceId === activeId.value) || null)

/** 瀑布图时间轴：以这条链路的最大结束时间为宽度基准。 */
const timelineMax = computed(() => {
  const t = active.value
  if (!t || !t.spans?.length) return 1
  return Math.max(1, ...t.spans.map((s) => s.startMs + s.durMs))
})

function clock(at: number): string {
  if (!at) return '—'
  try {
    return new Date(at).toLocaleTimeString('zh-CN', { hour12: false })
  } catch {
    return '—'
  }
}

function durText(ms: number): string {
  if (ms >= 60_000) return `${(ms / 60_000).toFixed(1)}m`
  if (ms >= 1000) return `${(ms / 1000).toFixed(1)}s`
  return `${Math.round(ms)}ms`
}

function stageLabel(s: string): string {
  const m: Record<string, string> = {
    'ui.action': '界面动作',
    http: 'HTTP',
    detail: '详情',
    'play.resolve': '取播放地址',
    'play.attempt': '线路尝试',
    parse: '解析',
    'line.probe': '线路预检',
    'stream.frag': '分片',
    'player.start': '起播',
    'player.error': '播放器错误',
    'search.group': '聚合搜索',
    'danmaku.search': '弹幕搜索',
    'poster.fetch': '海报',
    'transcode.job': '转码',
  }
  return m[s] || s
}

function localToView(t: TraceRecord): TraceView {
  return {
    traceId: t.traceId,
    scene: t.scene,
    goal: t.goal,
    startedAt: t.startedAt,
    endedAt: t.endedAt,
    ok: t.ok,
    code: t.code,
    spanCount: t.spans.length,
    spans: t.spans.map((s) => ({
      stage: s.stage,
      ok: s.ok,
      code: s.code,
      startMs: s.startMs,
      durMs: s.durMs,
      site: s.site,
    })),
    fails: t.spans
      .filter((s) => !s.ok)
      .slice(0, 8)
      .map((s) => ({
        stage: s.stage,
        ok: s.ok,
        code: s.code,
        startMs: s.startMs,
        durMs: s.durMs,
      })),
    subject: t.subject as Record<string, string> | undefined,
  }
}

async function loadTraces(): Promise<void> {
  loading.value = true
  error.value = ''
  const local = listTraces(30).map(localToView)
  try {
    const r = await fetch(`${apiBase()}/api/trace?limit=50`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const j = (await r.json()) as {
      ok: boolean
      items?: TraceView[]
      stats?: { count?: number; dropped?: number; file?: string }
    }
    traceStats.value = j.stats || {}
    // 本地优先（有 subject/完整 span），服务端同 id 的跳过
    const seen = new Set(local.map((t) => t.traceId))
    const merged = [...local]
    for (const t of j.items || []) {
      if (!t?.traceId || seen.has(t.traceId)) continue
      seen.add(t.traceId)
      merged.push(t)
    }
    merged.sort((a, b) => (b.startedAt || 0) - (a.startedAt || 0))
    traces.value = merged.slice(0, 50)
    if (!activeId.value && traces.value.length) activeId.value = traces.value[0].traceId
  } catch (e) {
    // 后端旧/不可达时仍展示本地链路，不整页报错
    traces.value = local
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    loading.value = false
  }
}

async function loadMetrics(): Promise<void> {
  try {
    const r = await fetch(`${apiBase()}/api/metrics`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const j = (await r.json()) as { stages?: Record<string, any> }
    metricStages.value = Object.keys(j.stages || {})
      .map((k) => ({
        stage: k,
        calls: Number(j.stages?.[k]?.calls || 0),
        fails: Number(j.stages?.[k]?.fails || 0),
        failRate: Number(j.stages?.[k]?.failRate || 0),
        p95: Number(j.stages?.[k]?.p95 || 0),
        avgMs: Number(j.stages?.[k]?.avgMs || 0),
      }))
      .sort((a, b) => b.calls - a.calls)
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  }
}

async function runDoctor(): Promise<void> {
  doctorBusy.value = true
  try {
    const r = await meowDoctor()
    const base = (r.data?.checks || []) as DoctorCheck[]
    // 源健康是本地口径（/api/sites + 上次导入的 dex2jvm 摘要），
    // 后端 meowDoctor 不查这两个端点，所以在这里合并进同一张表。
    checks.value = [...base, ...(await sourceHealthChecks())]
  } finally {
    doctorBusy.value = false
  }
}

/**
 * 「源健康」两项体检：站点可用性 + JVM 转换降级。
 *
 * <p>为什么必须加：2026-12-15 的 20623（初忆 kstore）源导入后 66 站全空，
 * 根因是 dex2jar 写坏了混淆类的常量池，坏类又是字符串解码器，被剔掉后
 * 40 多个站全 NoClassDefFoundError。这种"导入成功、站点全空"在旧体检里
 * 一路绿灯 —— 因为旧体检只问"后端活没活、网通不通"，不问"源还能不能用"。
 */
async function sourceHealthChecks(): Promise<DoctorCheck[]> {
  const out: DoctorCheck[] = []
  type SiteRow = {
    key?: string
    name?: string
    health?: { ok?: number; fail?: number; degraded?: boolean; disabled?: boolean; unsupported?: boolean }
  }
  try {
    const r = await fetch(`${apiBase()}/api/sites`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const j = (await r.json()) as { sites?: SiteRow[] }
    const rows = j.sites || []
    const degraded: string[] = []
    const disabled: string[] = []
    let unsupported = 0
    let usable = 0
    for (const s of rows) {
      const h = s.health
      const label = s.name || s.key || '?'
      if (!h) {
        // 从没跑过 = 视为未知，不算可用也不算坏（新鲜装的用户不该被红点吓到）
        continue
      }
      if (h.disabled) disabled.push(label)
      if (h.degraded) degraded.push(label)
      if (h.unsupported) unsupported++
      if ((h.ok || 0) > 0 && !h.disabled && !h.unsupported) usable++
    }
    if (!rows.length) {
      out.push({ id: 'sites', title: '源可用性', ok: false, detail: '一个源都没有：先去设置页导入配置（或本机插件指向后端）' })
    } else if (!usable && rows.length) {
      out.push({
        id: 'sites',
        title: '源可用性',
        ok: false,
        detail: `${rows.length} 个源没有一个成功返回过内容${disabled.length ? `（${disabled.length} 个已停用）` : ''}，先看「运行日志」里的站点报错`,
      })
    } else {
      out.push({
        id: 'sites',
        title: '源可用性',
        ok: degraded.length === 0,
        detail:
          `${rows.length} 个源，${usable} 个正常` +
          (degraded.length ? `，${degraded.length} 个降级（${degraded.slice(0, 3).join('、')}${degraded.length > 3 ? ' 等' : ''}）：连续失败被暂时跳过` : '') +
          (disabled.length ? `，${disabled.length} 个已停用` : '') +
          (unsupported ? `，${unsupported} 个不支持` : ''),
      })
    }
  } catch (e) {
    /*
     * 读不到 ≠ 源有问题：自建/远端后端版本较旧时没有 /api/sites 或鉴权被拒，
     * 这里给「未知」而不是红点，否则老后端用户一进体检就满屏异常。
     */
    out.push({ id: 'sites', title: '源可用性', ok: true, detail: `读不到源列表（后端版本可能较旧）：${e instanceof Error ? e.message : String(e)}` })
  }

  /*
   * JVM 转换降级：removedClasses > 0 = d2j 剔过坏类。
   * 现在坏类会被 DexStub 补上占位（XOR 解码器/守卫计数器按引用方反推），
   * 所以剔了不等于挂；但它是"这个 jar 踩过 d2j 缺陷"的唯一痕迹，必须露出来，
   * 否则下次换个源再挂，用户还是只能看到"站点全空"。
   */
  try {
    const last = await getLastConfigImport()
    const d = last?.dex2jvm
    if (!d) {
      out.push({ id: 'dex2jvm', title: 'JVM 转换', ok: true, detail: '还没有导入过 dex 包（或后端不支持 dex2jvm 摘要）' })
    } else if (d.removedClasses && d.removedClasses > 0) {
      out.push({
        id: 'dex2jvm',
        title: 'JVM 转换',
        ok: true,
        detail: `本次导入有 ${d.removedClasses} 个类 d2j 转坏，已用占位实现补回（XOR 解码器/守卫计数按调用方反推）；若这批站点仍打不开，先在「运行日志」搜 NoClassDefFoundError`,
      })
    } else if (d.partial || d.failed) {
      out.push({ id: 'dex2jvm', title: 'JVM 转换', ok: false, detail: `转换不完整（partial=${d.partial || 0} failed=${d.failed || 0}）${d.lastError ? `：${d.lastError}` : ''}` })
    } else {
      out.push({ id: 'dex2jvm', title: 'JVM 转换', ok: true, detail: `上次导入转换正常（converted=${d.converted || 0}，无坏类）` })
    }
  } catch {
    out.push({ id: 'dex2jvm', title: 'JVM 转换', ok: true, detail: '读不到导入摘要（不影响其它体检项）' })
  }
  return out
}

/** 诊断包下载：带写令牌（自部署设了 authToken 时 GET 也要带）。 */
/** 诊断包里的 URL 去掉 query（可能有 token），只留 origin+path。 */
function redactText(s: string): string {
  return String(s || '').replace(/https?:\/\/[^\s"'<>]+/g, (u) => {
    try {
      const x = new URL(u)
      return x.origin + x.pathname
    } catch {
      return u.split('?')[0]
    }
  })
}

/** 前端现场：客户端事件、网络失败、原生网关状态/崩溃记录。 */
function clientSnapshot(): Record<string, unknown> {
  const events = [...readClientLogs(), ...readEvents()]
    .sort((a, b) => a.at - b.at)
    .slice(-300)
    .map((e) => ({
      at: e.at,
      level: e.level,
      tag: e.tag,
      text: redactText(String(e.text || '')).slice(0, 800),
    }))
  let native: Record<string, unknown> | null = null
  try {
    const tv = (window as unknown as {
      meowTv?: { connState?: () => string; crashLog?: () => string }
    }).meowTv
    const raw = tv?.connState?.()
    native = {
      conn: raw ? JSON.parse(raw) : null,
      crash: redactText(String(tv?.crashLog?.() || '')).slice(0, 4000),
    }
  } catch {
    native = null
  }
  // 运行环境诊断是客户端与后端环境的联合摘要；snapshot 内地址已脱敏、不含 token。
  const env = envSnapshot.value
  return {
    generatedAt: Date.now(),
    route: location.hash,
    events,
    native,
    env: env ? { ...env, envText: formatDiagnosticEnvText(env) } : null,
  }
}

/**
 * 诊断包下载：先把客户端现场 POST 给后端，再取 zip（包内含 client.json）。
 *
 * <p><b>iOS 必须走原生</b>：WKWebView 默认不支持 `<a download>`，blob URL 点击
 * 完全没反应（这也是「导出按钮点了没反应」的根因之一）。壳里用
 * {@code meowIos.saveUrl} 交给 URLSession 下载并弹分享面板。
 */
async function downloadBundle(): Promise<void> {
  bundleMsg.value = ''
  try {
    if (!envSnapshot.value) await loadEnv()
    const token = localStorage.getItem('meow.authToken') || ''
    const headers: Record<string, string> = {}
    if (token) headers['X-Meow-Token'] = token
    try {
      await fetch(`${apiBase()}/api/diagnostics/client`, {
        method: 'POST',
        headers: { ...headers, 'Content-Type': 'application/json' },
        body: JSON.stringify(clientSnapshot()),
      })
    } catch {
      /* 旧后端没有这个端点：仍然下载服务端部分 */
    }
    if (iosSaveUrl(`${apiBase()}/api/diagnostics/bundle`, 'meow-diagnostics.zip', headers)) {
      bundleMsg.value = '已交给系统下载，完成后可存到「文件」或用其它 App 打开。'
      return
    }
    const r = await fetch(`${apiBase()}/api/diagnostics/bundle`, { headers })
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const blob = await r.blob()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = 'meow-diagnostics.zip'
    a.click()
    setTimeout(() => URL.revokeObjectURL(url), 5000)
    bundleMsg.value = '已开始下载。'
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    error.value = msg
    bundleMsg.value = `导出失败：${msg}`
  }
}

function refresh(): void {
  if (tab.value === 'env') {
    void loadEnv()
    return
  }
  if (tab.value === 'trace') void loadTraces()
  else if (tab.value === 'metrics') void loadMetrics()
  else if (tab.value === 'doctor') {
    void runDoctor()
    void loadGuard()
  }
  else if (tab.value === 'net') void loadNet()
}

/* ------------------------------------------------------------------ 网络 */

/**
 * 单个域名的解析结果（服务端 `/api/dns/resolve?detail=1` 的返回）。
 *
 * <p>`trusted` 是后端"最终采信了谁"：system / system-fake-ip / doh / none。
 * 前端的结论全部从它来，不再自己猜。
 */
interface NetProbe {
  host: string
  system?: string[]
  systemMs?: number
  systemError?: string
  fakeIp?: boolean
  doh?: string
  dohMs?: number
  trusted?: string
}

const netProbes = ref<NetProbe[]>([])

/**
 * 后端 `system` 字段的容错。
 *
 * 2026-12-15 实测：老构建把 IP 列表序列化成字符串 `"[198.18.0.104]"`，
 * 而模板按数组调 `.join()` —— 渲染时抛 TypeError，整页直接空白。
 * 新后端已改成 JSON 数组，这里再兜一层，避免旧包把页面打没。
 */
function asIpList(v: unknown): string[] {
  if (Array.isArray(v)) return v.map(String)
  if (typeof v === 'string') {
    return v
      .replace(/^\[|\]$/g, '')
      .split(/[,\s]+/)
      .map((s) => s.trim())
      .filter(Boolean)
  }
  return []
}
const netBusy = ref(false)
const netBlocked = ref(0)
const netPolicy = ref<{ safeDns: boolean; dnsProvider: string }>({ safeDns: false, dnsProvider: '' })

/**
 * 后端"实际生效"的网络画像（`/api/net`）。
 *
 * <p>与下面的解析探针是两件事：探针回答"这台机器能不能解析域名"，
 * 画像回答"后端到底是本机还是远端、代理有没有真的生效、原生播放会不会
 * 经代理"。用户问得最多的"为什么搜索能通、播放不能播"只能靠画像解释。
 */
interface NetInfo {
  backend?: { clientLoopback?: boolean; version?: string }
  proxy?: {
    enabled?: boolean
    scheme?: string
    host?: string
    port?: number
    auth?: boolean
    connectTimeoutMs?: number
    envProxy?: boolean
  }
  dns?: { provider?: string; mobile?: boolean; timeoutMs?: number; chain?: string[]; safeDns?: boolean; via?: string }
  play?: { viaProxy?: boolean; nativeViaProxy?: boolean }
}
const netInfo = ref<NetInfo | null>(null)

interface EgressResult {
  url?: string
  via?: string
  ok?: boolean
  status?: number
  ms?: number
  error?: string
}
const egress = ref<EgressResult | null>(null)
const egressBusy = ref(false)

/** 读后端画像（不做出站探测，毫秒级） */
async function loadNetInfo(): Promise<void> {
  try {
    const r = await fetch(`${apiBase()}/api/net`)
    if (r.ok) netInfo.value = (await r.json()) as NetInfo
  } catch {
    netInfo.value = null
  }
}

/** 真出一次网：代理配得再对，也要知道它是否真能出网 */
async function runEgress(): Promise<void> {
  egressBusy.value = true
  egress.value = null
  try {
    const ctl = new AbortController()
    const timer = window.setTimeout(() => ctl.abort(), 12_000)
    try {
      const r = await fetch(`${apiBase()}/api/net?egress=1`, { signal: ctl.signal })
      if (r.ok) egress.value = ((await r.json()) as { egress?: EgressResult }).egress || null
    } finally {
      window.clearTimeout(timer)
    }
  } catch {
    egress.value = { ok: false, error: '探测超时或后端不可达' }
  } finally {
    egressBusy.value = false
  }
}

/* ------------------------------------------------ 熔断与上次异常 */

interface GuardSite {
  site: string
  count: number
  lastAction: string
  at: number
  ageMs: number
  blocked: boolean
  recoverable: boolean
  trial: boolean
}

interface GuardState {
  sites: GuardSite[]
  blocked: number
  retryAfterMs: number
  lastCrash: GuardSite | null
}

const guardState = ref<GuardState | null>(null)
const guardBusy = ref(false)
const guardMsg = ref('')

/** 拉取熔断快照（含上次异常退出摘要）。后端 `/api/debug/guard-breaker`。 */
async function loadGuard(): Promise<void> {
  try {
    const r = await fetch(`${apiBase()}/api/debug/guard-breaker`)
    if (r.ok) {
      const j = (await r.json()) as { state?: GuardState }
      guardState.value = j.state || null
    }
  } catch {
    guardState.value = null
  }
}

/** 解禁单个源（后端同时清零崩溃计数）。 */
async function clearGuard(site: string): Promise<void> {
  guardBusy.value = true
  guardMsg.value = ''
  try {
    const r = await fetch(`${apiBase()}/api/debug/guard-breaker`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ site, clear: true }),
    })
    if (r.ok) {
      const j = (await r.json()) as { state?: GuardState; cleared?: boolean }
      guardState.value = j.state || null
      guardMsg.value = j.cleared ? `已解禁 ${site}` : '解禁失败'
    }
  } catch {
    guardMsg.value = '操作失败，后端不可达'
  } finally {
    guardBusy.value = false
  }
}

/** 全部解禁。 */
async function clearGuardAll(): Promise<void> {
  guardBusy.value = true
  guardMsg.value = ''
  try {
    const r = await fetch(`${apiBase()}/api/debug/guard-breaker`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ all: true }),
    })
    if (r.ok) {
      const j = (await r.json()) as { state?: GuardState }
      guardState.value = j.state || null
      guardMsg.value = '已全部解禁'
    }
  } catch {
    guardMsg.value = '操作失败，后端不可达'
  } finally {
    guardBusy.value = false
  }
}

/** 上次异常退出的一句话摘要。 */
const guardLastCrashText = computed(() => {
  const lc = guardState.value?.lastCrash
  if (!lc) return ''
  const ago = lc.ageMs > 0 ? ` · 距今 ${durText(lc.ageMs)}` : ''
  return `上次进程在「${lc.site} · ${lc.lastAction || '?'}」中异常退出（第 ${lc.count} 次）${ago}`
})

/**
 * 自检探针：必须有公网可达的对照组。
 *
 * <p>`doh.pub` 兼作"这台机器到 DoH 服务商本身通不通"，因为 DoH 失败最常见的原因
 * 不是解析逻辑，而是这个域名自己也连不上。
 */
const NET_HOSTS = ['www.baidu.com', 'doh.pub', 'github.com']

/**
 * 一句话结论。
 *
 * <p>这一页的存在意义就是让用户不用看表格也能知道"我的网络到底怎么了、要不要动"。
 * 所以结论只分四种，且每种都带"需要你做什么"。
 */
const netConclusion = computed(() => {
  const list = netProbes.value
  if (!list.length) return ''
  const fake = list.find((p) => p.fakeIp)
  if (fake) {
    return `当前在代理/TUN 环境：${fake.host} 被解析成 ${(fake.system || [])[0] || 'fake-ip'}，域名由隧道自己分配。播放直接走系统解析，不需要额外设置；DoH 在这类网络下没有意义。`
  }
  const none = list.filter((p) => p.trusted === 'none')
  const dohOnly = list.filter((p) => p.trusted === 'doh')
  if (none.length) {
    return `${none.length} 个域名两路都解析不出（如 ${none[0].host}）：这台设备很可能出不了网，或该域名确实不存在。先确认 Wi-Fi/流量是否正常。`
  }
  if (dohOnly.length) {
    return `系统 DNS 没有结果，已用 DoH 兜底（${dohOnly[0].host}）。播放能用，但刮削/海报这类走系统 DNS 的请求可能偶发失败，建议检查路由器的 DNS 设置。`
  }
  return '系统 DNS 正常，出网正常。这一页没有需要处理的问题。'
})

async function loadNet(): Promise<void> {
  netBusy.value = true
  error.value = ''
  const out: NetProbe[] = []
  try {
    void loadNetInfo()
    try {
      const p = (await (await fetch(`${apiBase()}/api/policy`)).json()) as Record<string, unknown>
      netPolicy.value = {
        safeDns: !!p?.safeDns,
        dnsProvider: String(p?.dnsProvider || '未配置（默认 dnspub）'),
      }
    } catch {
      /* 旧后端没有这个端点：留空即可 */
    }
    for (const h of NET_HOSTS) {
      // 单个探针最多 6s：系统解析是毫秒级，慢就说明有问题，不必等后端把 DoH 链走完
      const ctl = new AbortController()
      const timer = window.setTimeout(() => ctl.abort(), 6000)
      try {
        const r = await fetch(
          `${apiBase()}/api/dns/resolve?detail=1&host=${encodeURIComponent(h)}`,
          { signal: ctl.signal },
        )
        if (r.ok) {
          // system 可能是数组、"[a, b]" 字符串或缺省：一律归一成数组再进模板
          const j = (await r.json()) as Omit<NetProbe, 'system'> & { system?: unknown }
          out.push({ ...j, system: asIpList(j.system) })
        }
      } catch {
        /* 超时/不可达：这一项不展示，结论里会体现 */
      } finally {
        window.clearTimeout(timer)
      }
    }
    netProbes.value = out
    /*
     * 顺带数一下"最近被本机安全策略拦了几次"。
     *
     * 这是 SSRF 防线唯一的可见出口：用户看到"12 次被本机拦下"就会去换原生播放器，
     * 而不是以为站点封了 IP。
     */
    try {
      const lr = (await (await fetch(`${apiBase()}/api/logs?limit=400`)).json()) as {
        items?: Array<{ text?: string }>
      }
      netBlocked.value = (lr.items || []).filter((i) => String(i.text || '').includes('blocked ')).length
    } catch {
      netBlocked.value = 0
    }
  } finally {
    netBusy.value = false
  }
}

onMounted(() => {
  // 播放失败页的「去诊断中心解禁」会带 ?tab=doctor 直达体检页签
  const q = String(route.query.tab || '')
  if (q === 'doctor') {
    tab.value = 'doctor'
    void runDoctor()
    void loadGuard()
    return
  }
  if (q && (TABS as readonly string[]).includes(q)) tab.value = q as Tab
  if (tab.value === 'env') void loadEnv()
  void loadTraces()
  if (tab.value === 'metrics') void loadMetrics()
  else if (tab.value === 'net') void loadNet()
})

/* ------------------------------------------------------------------ 结论与一键排查 */

function mostCommon(list: string[]): string {
  const count = new Map<string, number>()
  for (const s of list) count.set(s, (count.get(s) || 0) + 1)
  let best = ''
  let n = 0
  for (const [k, v] of count) {
    if (v > n) {
      best = k
      n = v
    }
  }
  return best
}

/**
 * 每个页签顶部的一句话结论。
 *
 * <p>原来这几个页签只有原始数据（瀑布、表格、通过/异常），用户看到"p95 320ms"
 * 不知道该不该动、动了什么。结论必须回答三件事：有没有问题、问题在哪、
 * 下一步做什么——且只用中文、不带术语缩写。
 */
const traceConclusion = computed(() => {
  const list = traces.value
  if (!list.length) return '还没有链路记录。播一集或搜一次，这里会出现从点击到出画的完整过程。'
  const fails = list.filter((t) => !t.ok)
  if (!fails.length) return `最近 ${list.length} 条链路全部正常，没有需要处理的。`
  const stage = mostCommon(fails.flatMap((f) => (f.fails || []).map((s) => s.stage)))
  const where = stage ? `，最常见断在「${stageLabel(stage)}」` : ''
  return `最近 ${list.length} 条里有 ${fails.length} 条失败${where}。点开红色的那条能看到具体断点。`
})

const metricsConclusion = computed(() => {
  const list = metricStages.value
  if (!list.length) return '还没有指标（后端重启后清零）。用一会儿再来看。'
  const voted = list.filter((s) => s.calls >= 3)
  const worst = [...(voted.length ? voted : list)].sort((a, b) => b.failRate - a.failRate)[0]
  const slow = [...list].sort((a, b) => b.p95 - a.p95)[0]
  if (worst && worst.failRate > 0.2) {
    return `「${worst.stage}」失败率 ${(worst.failRate * 100).toFixed(0)}%（${worst.fails}/${worst.calls}），明显偏高；最慢的一步是「${slow.stage}」（p95 ${durText(slow.p95)}）。`
  }
  return `各阶段失败率都正常；最慢的一步是「${slow.stage}」（p95 ${durText(slow.p95)}）。`
})

const doctorConclusion = computed(() => {
  if (!checks.value.length) return '点「重新体检」跑一遍，大约 5 秒。'
  const bad = checks.value.filter((c) => !c.ok)
  if (!bad.length) return `全部 ${checks.value.length} 项通过，没有需要处理的。`
  const names = bad.slice(0, 3).map((c) => c.title).join('、')
  return `${bad.length} 项异常：${names}${bad.length > 3 ? ' 等' : ''}。红色那几行就是问题，右侧是具体原因。`
})

const summary = ref('')
const checkAllBusy = ref(false)

/**
 * 一键排查：体检 + 网络 + 指标一次跑完，只给一句总话。
 *
 * <p>用户不需要知道有四个页签，他只要"我该不该动手、动哪里"。
 */
async function checkAll(): Promise<void> {
  checkAllBusy.value = true
  try {
    await Promise.all([loadEnv(), loadTraces(), loadMetrics(), runDoctor(), loadNet(), loadGuard()])
    const bads = checks.value.filter((c) => !c.ok)
    const fails = traces.value.filter((t) => !t.ok)
    const noNet = netProbes.value.filter((p) => p.trusted === 'none')
    const blocked = guardState.value?.blocked || 0
    if (blocked > 0) {
      summary.value = `有 ${blocked} 个加密源处于熔断状态（调用中崩溃被暂停）；到「体检」页签底部「熔断」区点「解禁」可恢复。`
    } else if (noNet.length) {
      summary.value = `网络有问题：${noNet.length} 个网站解析不出来，先检查 Wi-Fi / 流量，再看「网络」页签。`
    } else if (bads.length) {
      summary.value = `体检有 ${bads.length} 项异常（${bads.slice(0, 2).map((c) => c.title).join('、')}），按「体检」页签的红字逐项处理。`
    } else if (fails.length) {
      summary.value = `环境正常，但最近 ${fails.length} 条链路失败过——多半是某个源站本身坏了，点「链路」看断点，换个源即可。`
    } else {
      summary.value = '没发现问题：网络、后端、播放链路都正常。'
    }
  } finally {
    checkAllBusy.value = false
  }
}

/** 复制体检结果：iOS 走原生剪贴板，其它端走浏览器 API，最后兜底 execCommand。 */
async function copyDoctor(): Promise<void> {
  const text = checks.value.map((c) => `${c.ok ? '[OK]  ' : '[异常]'} ${c.title}：${c.detail}`).join('\n')
  if (!text) {
    copyMsg.value = '先点一次体检'
    return
  }
  const ok = await copyText(text)
  copyMsg.value = ok
    ? `已复制 ${checks.value.length} 项`
    : '复制失败，请到「运行日志」页导出'
}
</script>

<template>
  <div class="mx-auto w-full max-w-[80rem] px-4 py-5">
    <div class="mb-3 flex flex-wrap items-center gap-2">
      <button class="rounded-md px-2 py-1 text-[11px] text-ink-3 hover:text-ink" @click="router.back()">
        ← 返回
      </button>
      <h1 class="text-lg font-medium">诊断中心</h1>
      <span class="text-[11px] text-ink-3">
        链路 {{ traces.length }} 条
        <template v-if="traceStats.dropped"> · 已丢弃 {{ traceStats.dropped }}</template>
      </span>
      <div class="ml-auto flex items-center gap-1.5">
        <button
          class="rounded-md bg-accent px-2.5 py-1 text-[11px] text-on-accent disabled:opacity-50"
          :disabled="checkAllBusy"
          @click="checkAll"
        >
          {{ checkAllBusy ? '排查中…' : '一键排查' }}
        </button>
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
          @click="refresh"
        >
          刷新
        </button>
        <button
          class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
          @click="router.push('/logs')"
        >
          运行日志
        </button>
      </div>
    </div>

    <!-- 一键排查的结论：先给一句话，再让用户决定要不要看细节 -->
    <div
      v-if="summary"
      class="mb-3 rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2"
    >
      <span class="font-medium text-ink">排查结果：</span>{{ summary }}
    </div>

    <div class="mb-3 flex flex-wrap items-center gap-1.5">
      <button
        v-for="t in TABS"
        :key="t"
        class="rounded-md px-2.5 py-1 text-[11px] transition"
        :class="tab === t ? 'bg-accent text-on-accent' : 'bg-card text-ink-3 hover:bg-card-hover'"
        @click="tab = t; refresh()"
      >
        {{ TAB_LABELS[t] }}
      </button>
    </div>

    <p v-if="error" class="mb-3 rounded-md bg-warn/15 px-3 py-2 text-[11px] text-warn">
      {{ error }}（本端仍可查看其他页签）
    </p>

    <!-- 本机环境（页签最左、默认页）：可截屏或复制发给开发者 / bot -->
    <div v-if="tab === 'env'" class="rounded-lg border border-line bg-card p-3" data-env-panel>
      <div class="mb-2 flex flex-wrap items-center gap-2">
        <span class="text-[12px] font-medium text-ink">本机环境</span>
        <span
          v-if="envSnapshot?.client.simulatedTo"
          class="rounded bg-warn/15 px-1.5 py-0.5 text-[10px] text-warn"
        >
          开发模拟身份，非真实设备
        </span>
        <span class="text-[10px] text-ink-3">可截屏或复制发给开发者 / bot</span>
        <div class="ml-auto flex flex-wrap items-center gap-1.5">
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover disabled:opacity-50"
            :disabled="envBusy"
            @click="loadEnv()"
          >
            {{ envBusy ? '读取中…' : '刷新环境' }}
          </button>
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
            @click="copyEnv"
          >
            复制环境信息
          </button>
          <span v-if="envMsg" class="text-[11px] text-ok">{{ envMsg }}</span>
        </div>
      </div>
      <div class="grid gap-2 md:grid-cols-2">
        <div
          v-for="g in envGroupsView"
          :key="g.title"
          class="min-w-0 rounded-md border border-line/70 bg-card-hover/20 px-2.5 py-2"
        >
          <div class="mb-1 text-[10px] font-medium tracking-wide text-ink-3">{{ g.title }}</div>
          <div
            v-for="r in g.rows"
            :key="r.label + ':' + r.value"
            class="flex gap-2 text-[11px] leading-5"
          >
            <span class="w-24 shrink-0 whitespace-nowrap text-ink-3">{{ r.label }}</span>
            <span class="min-w-0 flex-1 break-words text-ink-2">{{ r.value }}</span>
          </div>
        </div>
      </div>
    </div>

    <!-- 链路 -->
    <!--
      ★ data-tv-col：lg 下是「左列表 + 右详情」两栏，左列表还是独立滚动容器。
      TV 上下键按"同一滚动区"隔离后，列表走到头会走跨区兜底落进右栏详情
      （设置页同款问题）；左右键才是换栏。宽屏电视 1138px ≥ lg，这里会命中。
    -->
    <div v-else-if="tab === 'trace'" class="grid gap-3 lg:grid-cols-[22rem_1fr]">
      <div class="col-span-full rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2">
        <span class="font-medium text-ink">结论：</span>{{ traceConclusion }}
      </div>
      <div data-tv-col="diag-list" class="max-h-[70vh] overflow-auto rounded-lg border border-line bg-card">
        <p v-if="loading" class="px-3 py-4 text-[11px] text-ink-3">读取中…</p>
        <p v-else-if="!traces.length" class="px-3 py-4 text-[11px] text-ink-3">
          还没有链路。去播放一集（或复现一次问题），这里会出现完整过程。
        </p>
        <button
          v-for="t in traces"
          :key="t.traceId"
          class="block w-full border-b border-line/60 px-3 py-2 text-left transition hover:bg-card-hover"
          :class="activeId === t.traceId ? 'bg-accent/10' : ''"
          @click="activeId = t.traceId"
        >
          <div class="flex items-center gap-2 text-[11px]">
            <span
              class="inline-block h-1.5 w-1.5 shrink-0 rounded-full"
              :class="t.ok ? 'bg-ok' : 'bg-hot'"
            />
            <span class="truncate text-ink">{{ t.scene }}/{{ t.goal || '—' }}</span>
            <span class="ml-auto shrink-0 text-ink-3">{{ clock(t.startedAt) }}</span>
          </div>
          <div class="mt-0.5 truncate text-[10px] text-ink-3">
            {{ t.traceId }} · {{ t.spanCount || (t.spans || []).length }} 段
            <template v-if="!t.ok && t.code"> · {{ t.code }}</template>
          </div>
        </button>
      </div>

      <div data-tv-col="diag-detail" class="min-w-0 rounded-lg border border-line bg-card p-3">
        <p v-if="!active" class="text-[11px] text-ink-3">左侧选一条链路。</p>
        <template v-else>
          <div class="mb-2 flex flex-wrap items-center gap-2 text-[11px]">
            <span class="font-medium text-ink">{{ active.scene }}/{{ active.goal }}</span>
            <span
              class="rounded px-1.5 py-0.5"
              :class="active.ok ? 'bg-ok/15 text-ok' : 'bg-hot/15 text-hot'"
            >
              {{ active.ok ? '正常' : '失败' }}{{ active.code ? ' · ' + active.code : '' }}
            </span>
            <span class="text-ink-3">{{ active.traceId }}</span>
            <span v-if="active.subject?.ep" class="text-ink-3">第 {{ active.subject.ep }} 集</span>
            <span v-if="active.subject?.line" class="text-ink-3">线路 {{ active.subject.line }}</span>
          </div>

          <!-- 失败优先：先给结论，再看瀑布 -->
          <div v-if="active.fails?.length" class="mb-3 rounded-md bg-hot/8 px-2.5 py-2">
            <p class="text-[11px] text-hot">断在：</p>
            <p v-for="(f, i) in active.fails" :key="i" class="mt-0.5 text-[11px] text-ink-2">
              {{ stageLabel(f.stage) }}（{{ f.stage }}）{{ f.code ? ' · ' + f.code : '' }}
              · {{ durText(f.durMs) }}
            </p>
          </div>

          <div class="space-y-1">
            <div v-for="(s, i) in active.spans || []" :key="i">
              <div class="flex items-center gap-2 text-[11px]">
                <span class="w-24 shrink-0 truncate" :class="s.ok ? 'text-ink-2' : 'text-hot'">
                  {{ stageLabel(s.stage) }}
                </span>
                <span class="w-14 shrink-0 text-right text-ink-3">{{ durText(s.durMs) }}</span>
                <div class="relative h-2 min-w-0 flex-1 overflow-hidden rounded bg-white/5">
                  <div
                    class="absolute top-0 h-full rounded"
                    :class="s.ok ? 'bg-accent/60' : 'bg-hot/70'"
                    :style="{
                      left: Math.min(100, (s.startMs / timelineMax) * 100) + '%',
                      width: Math.max(1.5, (s.durMs / timelineMax) * 100) + '%',
                    }"
                  />
                </div>
              </div>
              <p v-if="s.code" class="ml-24 pl-2 text-[10px] text-ink-3">{{ s.code }}</p>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 指标 -->
    <div v-else-if="tab === 'metrics'" class="space-y-2">
      <div class="rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2">
        <span class="font-medium text-ink">结论：</span>{{ metricsConclusion }}
      </div>
      <!--
        data-tv-scroll + tabindex=0：表格里没有任何可聚焦元素，遥控器上下键
        落不到它身上；标成停靠点后焦点能停在表格上、上下键翻页（日志页同款）。
      -->
      <div
        data-tv-scroll
        tabindex="0"
        class="max-h-[70vh] overflow-auto rounded-lg border border-line bg-card outline-none"
      >
      <table class="w-full text-left text-[11px]">
        <thead class="text-ink-3">
          <tr class="border-b border-line">
            <th class="px-3 py-2 font-normal">阶段</th>
            <th class="px-3 py-2 text-right font-normal">调用</th>
            <th class="px-3 py-2 text-right font-normal">失败</th>
            <th class="px-3 py-2 text-right font-normal">失败率</th>
            <th class="px-3 py-2 text-right font-normal">p95</th>
            <th class="px-3 py-2 text-right font-normal">均值</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="s in metricStages" :key="s.stage" class="border-b border-line/50">
            <td class="px-3 py-1.5 text-ink-2">{{ s.stage }}</td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ s.calls }}</td>
            <td class="px-3 py-1.5 text-right" :class="s.fails ? 'text-hot' : 'text-ink-3'">
              {{ s.fails }}
            </td>
            <td class="px-3 py-1.5 text-right" :class="s.failRate > 0.1 ? 'text-warn' : 'text-ink-3'">
              {{ (s.failRate * 100).toFixed(1) }}%
            </td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ durText(s.p95) }}</td>
            <td class="px-3 py-1.5 text-right text-ink-3">{{ durText(s.avgMs) }}</td>
          </tr>
          <tr v-if="!metricStages.length">
            <td colspan="6" class="px-3 py-4 text-ink-3">还没有指标（重启后清零，后端每次请求都会累计）。</td>
          </tr>
        </tbody>
      </table>
      </div>
    </div>

    <!-- 体检 -->
    <div v-else-if="tab === 'doctor'" class="space-y-1.5">
      <div class="rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2">
        <span class="font-medium text-ink">结论：</span>{{ doctorConclusion }}
      </div>
      <div class="mb-2 flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-accent px-3 py-1 text-[11px] text-on-accent disabled:opacity-50"
          :disabled="doctorBusy"
          @click="runDoctor"
        >
          {{ doctorBusy ? '检查中…' : '重新体检' }}
        </button>
        <button
          class="rounded-md bg-card px-3 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
          @click="copyDoctor"
        >
          复制结果
        </button>
        <span class="text-[11px] text-ink-3">
          {{ checks.length ? `${checks.filter((c) => !c.ok).length} 项异常 / 共 ${checks.length} 项` : '未运行' }}
        </span>
        <span v-if="copyMsg" class="text-[11px] text-ok">{{ copyMsg }}</span>
      </div>
      <!-- 体检条目本身不可聚焦：TV 上靠这个停靠点翻页，否则一屏之后的项看不到 -->
      <div
        data-tv-scroll
        tabindex="0"
        class="max-h-[70vh] space-y-1.5 overflow-auto outline-none"
      >
        <div
          v-for="c in checks"
          :key="c.id"
          class="flex flex-wrap items-center gap-2 rounded-md border border-line bg-card px-3 py-2 text-[11px]"
        >
          <span class="inline-block h-1.5 w-1.5 rounded-full" :class="c.ok ? 'bg-ok' : 'bg-hot'" />
          <span class="w-28 shrink-0 text-ink">{{ c.title }}</span>
          <span class="min-w-0 flex-1 truncate text-ink-3">{{ c.detail }}</span>
          <span :class="c.ok ? 'text-ok' : 'text-hot'">{{ c.ok ? '通过' : '异常' }}</span>
        </div>
      </div>

      <!-- 熔断与上次异常：被禁用的源、试用中的源、上次崩溃在哪个源 -->
      <div v-if="guardState && guardState.sites.length" class="mt-2 space-y-1.5">
        <div class="rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2">
          <span class="font-medium text-ink">熔断：</span>
          {{ guardLastCrashText || '本次启动后无异常退出记录。' }}
        </div>
        <div class="mb-1 flex flex-wrap items-center gap-2">
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover"
            :disabled="guardBusy"
            @click="clearGuardAll"
          >
            全部解禁
          </button>
          <span class="text-[11px] text-ink-3">
            只针对加密 Guard 源（调用中崩溃 2 次才暂停）；解禁会清零次数
          </span>
          <span v-if="guardMsg" class="text-[11px] text-ok">{{ guardMsg }}</span>
          <span class="text-[11px] text-ink-3">
            {{ guardState.blocked }} 个已禁用 / 共 {{ guardState.sites.length }} 条记录
          </span>
        </div>
        <div
          data-tv-scroll
          tabindex="0"
          class="max-h-[40vh] space-y-1.5 overflow-auto outline-none"
        >
          <div
            v-for="g in guardState.sites"
            :key="g.site"
            class="flex flex-wrap items-center gap-2 rounded-md border border-line bg-card px-3 py-2 text-[11px]"
          >
            <span
              class="inline-block h-1.5 w-1.5 rounded-full"
              :class="g.blocked ? 'bg-hot' : g.trial ? 'bg-warn' : 'bg-ok'"
            />
            <span class="w-32 truncate text-ink">{{ g.site }}</span>
            <span class="min-w-0 flex-1 truncate text-ink-3">
              {{ g.lastAction || '?' }} · 第 {{ g.count }} 次 · 距今 {{ durText(g.ageMs) }}
            </span>
            <span :class="g.blocked ? 'text-hot' : g.trial ? 'text-warn' : 'text-ink-3'">
              {{ g.blocked ? '已禁用' : g.trial ? '试用中' : '已记录' }}
            </span>
            <button
              v-if="g.blocked || g.trial"
              class="rounded-md bg-card px-2 py-0.5 text-[10px] text-ink-3 hover:bg-card-hover"
              :disabled="guardBusy"
              @click="clearGuard(g.site)"
            >
              解禁
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- 网络：一句话结论 + 每域名解析明细 -->
    <div v-else-if="tab === 'net'" class="space-y-3">
      <div class="flex flex-wrap items-center gap-2">
        <button
          class="rounded-md bg-accent px-3 py-1 text-[11px] text-on-accent disabled:opacity-50"
          :disabled="netBusy"
          @click="loadNet"
        >
          {{ netBusy ? '检测中…' : '重新检测' }}
        </button>
        <span class="text-[11px] text-ink-3">
          安全 DNS：{{ netPolicy.safeDns ? '开启' : '关闭' }} · 解析服务商：{{ netPolicy.dnsProvider }}
        </span>
      </div>

      <div
        v-if="netConclusion"
        class="rounded-md border border-line bg-card px-3 py-2 text-[11px] text-ink-2"
      >
        <span class="font-medium text-ink">结论：</span>{{ netConclusion }}
      </div>

      <!-- 后端画像：本机还是远端、代理有没有生效、原生播放会不会经代理 -->
      <div v-if="netInfo" class="rounded-lg border border-line bg-card px-3 py-2 text-[11px]">
        <div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-ink-2">
          <span>
            <span class="text-ink-3">后端：</span>
            {{ netInfo.backend?.clientLoopback ? '本机网关（同机）' : '远端后端' }}
            <span class="text-ink-3">v{{ netInfo.backend?.version }}</span>
          </span>
          <span>
            <span class="text-ink-3">代理：</span>
            <template v-if="netInfo.proxy?.enabled">
              {{ netInfo.proxy?.scheme }}://{{ netInfo.proxy?.host }}:{{ netInfo.proxy?.port }}
              <span class="text-ink-3">{{ netInfo.proxy?.auth ? '（带认证）' : '' }} · 局域网直连</span>
            </template>
            <span v-else class="text-ink-3">未配置（全部直连）</span>
          </span>
          <span>
            <span class="text-ink-3">DNS：</span>
            {{ netInfo.dns?.provider || '默认' }}
            <span class="text-ink-3">
              · {{ netInfo.dns?.safeDns ? '强制 DoH' : '系统优先、失败兜底' }}
              · {{ netInfo.dns?.mobile ? '移动端' : '桌面' }} {{ netInfo.dns?.timeoutMs }}ms
            </span>
          </span>
          <span>
            <span class="text-ink-3">原生播放：</span>
            {{ netInfo.play?.nativeViaProxy ? '经后端中转（代理生效）' : '直连源站' }}
          </span>
        </div>
        <div class="mt-2 flex flex-wrap items-center gap-2">
          <button
            class="rounded-md bg-card px-2.5 py-1 text-[11px] text-ink-3 transition hover:bg-card-hover disabled:opacity-50"
            :disabled="egressBusy"
            @click="runEgress"
          >
            {{ egressBusy ? '探测中…' : '测一次真实出站' }}
          </button>
          <span v-if="egress" class="text-[11px]" :class="egress.ok ? 'text-ok' : 'text-hot'">
            {{ egress.ok ? '通' : '不通' }} · 出口 {{ egress.via }} · {{ egress.ms }}ms
            <template v-if="egress.status"> · HTTP {{ egress.status }}</template>
            <template v-if="egress.error"> · {{ egress.error }}</template>
          </span>
          <span v-else class="text-[11px] text-ink-3">
            代理填对不等于能出网（订阅过期/端口错都会这样），这一项才作数。
          </span>
        </div>
      </div>

      <div
        v-if="netBlocked > 0"
        class="rounded-md bg-warn/10 px-3 py-2 text-[11px] text-warn"
      >
        最近日志里有 {{ netBlocked }} 条请求被本机安全策略拦下（地址指向回环/内网/元数据）。
        这不是站点封 IP：同一条线路用「原生播放器打开」通常能播。
      </div>

      <div
        data-tv-scroll
        tabindex="0"
        class="max-h-[70vh] overflow-auto rounded-lg border border-line bg-card outline-none"
      >
        <table class="w-full text-left text-[11px]">
          <thead class="text-ink-3">
            <tr class="border-b border-line">
              <th class="px-3 py-2 font-normal">域名</th>
              <th class="px-3 py-2 font-normal">系统解析</th>
              <th class="px-3 py-2 font-normal">DoH</th>
              <th class="px-3 py-2 text-right font-normal">耗时</th>
              <th class="px-3 py-2 font-normal">采信</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in netProbes" :key="p.host" class="border-b border-line/50">
              <td class="px-3 py-1.5 text-ink-2">{{ p.host }}</td>
              <td class="px-3 py-1.5 text-ink-3">
                <template v-if="p.system && p.system.length">
                  <span :class="p.fakeIp ? 'text-warn' : ''">{{ p.system.join(', ') }}</span>
                </template>
                <span v-else class="text-hot">{{ p.systemError || '无结果' }}</span>
              </td>
              <td class="px-3 py-1.5 text-ink-3">
                {{ p.doh || '未使用' }}
              </td>
              <td class="px-3 py-1.5 text-right text-ink-3">
                {{ p.systemMs || 0 }}ms<template v-if="p.dohMs"> + {{ p.dohMs }}ms</template>
              </td>
              <td class="px-3 py-1.5">
                <span
                  :class="
                    p.trusted === 'none'
                      ? 'text-hot'
                      : p.trusted === 'system-fake-ip'
                        ? 'text-warn'
                        : 'text-ok'
                  "
                >
                  {{
                    p.trusted === 'system'
                      ? '系统'
                      : p.trusted === 'system-fake-ip'
                        ? '系统（fake-ip）'
                        : p.trusted === 'doh'
                          ? 'DoH 兜底'
                          : '都没通'
                  }}
                </span>
              </td>
            </tr>
            <tr v-if="!netProbes.length">
              <td colspan="5" class="px-3 py-4 text-ink-3">
                {{ netBusy ? '检测中…' : '点「重新检测」跑一次。' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <p class="text-[11px] text-ink-3">
        说明：解析到 198.18.x.x 说明这台设备在 TUN 代理（Clash/Surge 等）里，域名由隧道分配，
        播放直接走系统解析；「都没通」才是真的没网。
      </p>
    </div>

    <!-- 诊断包 -->
    <div v-else class="rounded-lg border border-line bg-card p-4">
      <p class="text-[12px] text-ink-2">
        导出一个 zip：后端日志、最近链路、阶段指标、健康/站点快照。
      </p>
      <p class="mt-1 text-[11px] text-ink-3">
        链路只保留 stage/耗时/失败码/源 key，URL 只留 host，片名只留 hash；token 与完整媒体地址不会进包。
      </p>
      <button
        class="mt-3 rounded-md bg-accent px-3 py-1.5 text-[12px] text-on-accent"
        @click="downloadBundle"
      >
        下载诊断包
      </button>
      <p v-if="bundleMsg" class="mt-2 text-[11px] text-ink-3">{{ bundleMsg }}</p>
    </div>
  </div>
</template>
