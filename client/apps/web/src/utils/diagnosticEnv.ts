/**
 * 诊断中心「本机环境」快照与文本格式。
 *
 * 单一数据源：界面卡片、「复制信息」、诊断包里的 client.env 都用这里的快照，
 * 避免不同位置各拼一份、字段口径漂移。
 */

import {
  bootInfo,
  getHealth,
  getRuntimeStatus,
  type BootInfo,
  type PluginInfo,
  type RuntimeStatusInfo,
} from '@/api'
import {
  collectClientEnv,
  formLabel,
  shellLabel,
  type ClientEnv,
  type FpkClientInfo,
} from '@/compat/diagnosticEnv'
import { devShellOverride } from '@/compat/devShell'
import { currentShell } from '@/compat/shell'
import { fpkInfo, fpkInstalled, probeCapability } from '@/stores/appUpdate'
import { currentBackendProfile, type BackendProfile, type BackendProvider } from './backendProfile'

export interface PluginEnvView {
  id: string
  name: string
  version: string
  status: string
  required: boolean
  tool: boolean
}

export interface BackendEnvView {
  provider: BackendProvider
  providerLabel: string
  /** 脱敏后的生效地址（不含 query / 用户信息）；同源为空串 */
  base: string
  /** 页面自身来源（同源部署时后端地址就是它），去掉 query/hash */
  pageOrigin: string
  connected: boolean
  healthOk: boolean | null
  version: string
  deploy: string
  os: string
  kernel: string
  arch: string
  bits: string
  java: string
  heapMaxMB: number | null
  heapUsedMB: number | null
  threads: number | null
  uptimeSec: number | null
  /** 源/站点/jar 装载摘要 */
  sources: string
  /** 鉴权是否开启 + 配置来源（env / policy） */
  auth: string
  /** 后端时钟 - 客户端时钟（秒）；正数表示客户端慢 */
  clockSkewSec: number | null
  /** 后端数据目录（后端未提供时为空） */
  dataDir: string
  capabilities: string[]
  runtime: string
  /** 运行时明细行（与插件状态分开，界面/文本共用） */
  runtimeRows?: EnvRow[]
  /** PC：本机插件状态（即使当前在用外部后端也展示，便于解释“为什么没生效”） */
  localNote: string
}

export interface DiagnosticSnapshot {
  generatedAt: number
  client: ClientEnv
  backend: BackendEnvView
  plugins: PluginEnvView[]
  pluginsApplicable: boolean
}

export interface EnvRow {
  label: string
  value: string
}

export interface EnvGroup {
  title: string
  rows: EnvRow[]
}

const BACKEND_MISSING = '后端未提供'
const NONE_LABEL = '等待数据'

const PROVIDER_LABELS: Record<BackendProvider, string> = {
  'same-origin': '同源部署后端',
  remote: '外部后端（手填地址）',
  'desktop-plugin': '本机插件后端',
  'tv-local': 'TV 本机网关',
  'ios-embedded': 'iOS 端内后端',
  none: '未配置后端',
}

export function providerLabel(provider: BackendProvider): string {
  return PROVIDER_LABELS[provider] || provider
}

/** 地址脱敏：只保留协议 + 主机 + 端口 + 路径，去掉用户信息、query、hash。 */
export function sanitizeEndpoint(raw: string): string {
  const s = String(raw || '').trim()
  if (!s) return ''
  const withProto = /^[a-z][a-z0-9+.-]*:\/\//i.test(s) ? s : `http://${s}`
  try {
    const u = new URL(withProto)
    const path = u.pathname && u.pathname !== '/' ? u.pathname.replace(/\/$/, '') : ''
    return `${u.protocol}//${u.host}${path}`
  } catch {
    return s.replace(/[?#].*$/, '').replace(/\/\/[^/@]+@/, '//')
  }
}

function normalizeArch(raw: string): string {
  const a = String(raw || '').trim().toLowerCase()
  if (!a) return ''
  if (a === 'amd64' || a === 'x86_64' || a === 'x64') return 'x64'
  if (a === 'aarch64' || a === 'arm64' || a === 'arm64-v8a') return 'arm64'
  if (a === 'x86' || a === 'i386' || a === 'i686') return 'x86'
  if (a === 'arm' || a === 'armv7' || a === 'armeabi-v7a') return 'armv7'
  return String(raw).trim()
}

function normalizeBits(raw: unknown): string {
  const s = String(raw ?? '').trim().toLowerCase()
  if (!s) return ''
  if (s === '32' || s.startsWith('32')) return '32 位'
  if (s === '64' || s.startsWith('64')) return '64 位'
  return String(raw).trim()
}

function backendOsText(env: { os?: string; osRelease?: string } | undefined): string {
  if (!env) return BACKEND_MISSING
  const os = String(env.os || '').trim()
  const rel = String(env.osRelease || '').trim()
  if (!os && !rel) return BACKEND_MISSING
  if (!os) return rel
  if (!rel) return os
  if (rel.toLowerCase().includes(os.toLowerCase())) return rel
  // Android / iOS 的产品版本直接跟在系统名后；Linux 发行版用 · 分隔更清楚
  if (os === 'Android' || os === 'iOS') return `${os} ${rel}`
  return `${os} · ${rel}`
}

function pluginStatus(p: PluginInfo): string {
  if (!p.installed) return '未安装'
  if (!p.enabled) return '已停用'
  if (p.phase === 'ready') return '运行中'
  if (p.phase === 'starting') return '启动中'
  if (p.phase === 'failed') return '启动失败'
  return '已停止'
}

function pluginViews(plugins: PluginInfo[] | undefined): PluginEnvView[] {
  return (plugins || []).map((p) => ({
    id: String(p.id || ''),
    name: String(p.name || p.id || '插件'),
    version: String(p.version || ''),
    status: pluginStatus(p),
    required: !!p.required,
    tool: !!p.tool,
  }))
}

function localPluginNote(plugins: PluginInfo[] | undefined): string {
  const installed = (plugins || []).filter((p) => p.installed)
  if (!installed.length) return '未安装'
  const backend = installed.find((p) => p.required && !p.tool) || installed[0]
  return `${backend.name || backend.id}：${pluginStatus(backend)}${backend.version ? ` ${backend.version}` : ''}`
}

function pyCapText(raw: string): string {
  if (raw === 'yes') return '支持'
  if (raw === 'no') return '不支持'
  if (raw === 'unknown') return '未知'
  return raw || '未知'
}

function pyStateText(raw: string): string {
  switch (raw) {
    case 'running':
      return '运行中'
    case 'failed':
      return '启动失败'
    case 'unavailable':
      return '不可用'
    case 'disabled':
      return '按需未启动'
    case 'pending':
      return '等待启动'
    default:
      return raw
  }
}

/**
 * 部署形态：优先用后端上报的 `env.deploy`（能区分 k3s/containerd 与宿主机），
 * 旧后端只有 `docker` 布尔时再退回。
 */
function deployText(
  h: { docker?: boolean; env?: { deploy?: string } } | null,
  provider: BackendProvider,
): string {
  if (provider === 'ios-embedded' || provider === 'tv-local') return '端内进程'
  const kind = String(h?.env?.deploy || '').trim().toLowerCase()
  if (kind === 'docker') return 'Docker 容器'
  if (kind === 'kubernetes') return 'Kubernetes 容器'
  if (kind === 'container') return '容器（非 Docker）'
  if (kind === 'embedded') return '端内进程'
  if (kind === 'host') return '宿主机 / 非容器'
  if (h?.docker === true) return 'Docker 容器'
  if (h?.docker === false) return '宿主机 / 非容器'
  return BACKEND_MISSING
}

function breakerText(raw: string): string {
  if (raw === 'open') return 'open（已熔断）'
  if (raw === 'closed') return 'closed（未熔断）'
  return raw
}

function runtimeRowsFor(
  h: Awaited<ReturnType<typeof getHealth>> | null,
  rt: RuntimeStatusInfo | null,
  connected: boolean,
): EnvRow[] {
  if (!connected) return [{ label: '状态', value: '未连接，无法读取' }]
  const rows: EnvRow[] = []
  if (rt) {
    const url = sanitizeEndpoint(String(rt.url || '').trim())
    const okText = rt.ok === true ? '可用' : rt.ok === false ? '不可用' : '状态未知'
    rows.push({ label: 'JS 运行时', value: `${okText}${url ? ` · ${url}` : ''}` })
    if (rt.breaker) rows.push({ label: 'JS 熔断', value: breakerText(String(rt.breaker)) })
    if (typeof rt.fails === 'number') rows.push({ label: 'JS 连续失败', value: String(rt.fails) })
    if (rt.py) rows.push({ label: 'PY 能力', value: pyCapText(String(rt.py)) })
  } else if (h) {
    if (h.jsRuntimeBreaker) rows.push({ label: 'JS 熔断', value: breakerText(String(h.jsRuntimeBreaker)) })
    if (h.jsRuntimePy) rows.push({ label: 'PY 能力', value: pyCapText(String(h.jsRuntimePy)) })
    if (typeof h.jsRuntimeFails === 'number') {
      rows.push({ label: 'JS 连续失败', value: String(h.jsRuntimeFails) })
    }
  }
  if (h?.pyRuntimeState) {
    rows.push({ label: 'Python 引擎', value: pyStateText(String(h.pyRuntimeState)) })
  } else if (h?.pyRuntimeAddr) {
    const addr = sanitizeEndpoint(String(h.pyRuntimeAddr))
    rows.push({ label: 'Python 引擎', value: `已配置地址${addr ? ` · ${addr}` : ''}` })
  }
  if (!rows.length) return [{ label: '状态', value: '后端未上报运行时状态' }]
  return rows
}

function sourceText(h: Awaited<ReturnType<typeof getHealth>> | null): string {
  if (!h) return '未连接，无法读取'
  const parts: string[] = []
  const sites = typeof h.sites === 'number' ? h.sites : null
  const configured = typeof h.configuredSites === 'number' ? h.configuredSites : null
  if (sites != null) parts.push(`站点 ${sites}`)
  if (configured != null && configured > 0 && configured !== sites) parts.push(`配置 ${configured}`)
  if (typeof h.ext === 'number') parts.push(`扩展 ${h.ext}`)
  const nativeSources = typeof h.nativeSources === 'number' ? h.nativeSources : 0
  if (nativeSources > 0) parts.push(`原生源 ${nativeSources}`)
  const disabled = typeof h.disabledCount === 'number' ? h.disabledCount : 0
  if (disabled > 0) parts.push(`禁用 ${disabled}`)
  if (h.spiderJar === true) parts.push('jar 正常')
  else if (h.spiderJar === false) parts.push('无内置 jar')
  const jarFailed = typeof h.jarFailedCount === 'number' ? h.jarFailedCount : 0
  if (jarFailed > 0) parts.push(`jar 失败 ${jarFailed}`)
  if (h.spiderError) {
    const err = String(h.spiderError).replace(/\s+/g, ' ').trim().slice(0, 48)
    if (err) parts.push(`jar 错误：${err}`)
  }
  return parts.length ? parts.join(' · ') : BACKEND_MISSING
}

function authText(h: Awaited<ReturnType<typeof getHealth>> | null): string {
  if (!h) return '未连接，无法读取'
  if (!h.authRequired) return '未开启'
  const src = String(h.authSource || '').trim()
  if (src === 'env') return '已开启（环境变量）'
  if (src === 'policy') return '已开启（策略文件）'
  return '已开启'
}

function clockSkewText(skewSec: number | null, connected: boolean): string {
  if (!connected) return '未连接，无法读取'
  if (skewSec == null || !Number.isFinite(skewSec)) return BACKEND_MISSING
  const abs = Math.abs(Math.round(skewSec))
  if (abs <= 5) return '正常（≤5 秒）'
  const who = skewSec > 0 ? '本机慢' : '本机快'
  return `${abs >= 60 ? '⚠ ' : ''}${who} ${abs} 秒`
}

function fmtUptime(sec: number | null): string {
  if (sec == null || !Number.isFinite(sec) || sec < 0) return ''
  if (sec < 60) return `${Math.round(sec)} 秒`
  if (sec < 3600) return `${Math.floor(sec / 60)} 分钟`
  if (sec < 86400) return `${Math.floor(sec / 3600)} 小时 ${Math.floor((sec % 3600) / 60)} 分`
  return `${Math.floor(sec / 86400)} 天 ${Math.floor((sec % 86400) / 3600)} 小时`
}

export interface SnapshotInput {
  profile?: BackendProfile
  /** 测试注入；不传时按当前端真实读取 */
  boot?: BootInfo | null
  health?: Awaited<ReturnType<typeof getHealth>> | null
  healthFailed?: boolean
  /** 测试注入；未传时若后端已连接会调用 /api/runtime/status?probe=1 做活体探测 */
  runtimeStatus?: RuntimeStatusInfo | null
  skipFetch?: boolean
}

/**
 * 生成当前运行环境快照。
 *
 * 网络失败不影响客户端信息展示：后端区域明确降级为「未连接」，
 * 不沿用上次旧数据，避免截图里出现过期环境。
 */
export async function buildDiagnosticSnapshot(input: SnapshotInput = {}): Promise<DiagnosticSnapshot> {
  const profile = input.profile || currentBackendProfile()
  const boot =
    input.boot !== undefined
      ? input.boot
      : input.skipFetch || currentShell() !== 'tauri'
        ? null
        : await bootInfo().catch(() => null)

  // fnOS 托管页身份是异步探测出来的；诊断页冷启动直接进来时先等探测落定，
  // 否则会把 fpk 误报成普通 Web。测试注入 skipFetch 时不发请求。
  if (!input.skipFetch && !devShellOverride() && currentShell() === 'web') {
    await probeCapability().catch(() => 'none')
  }
  const fpk: FpkClientInfo | undefined =
    !input.skipFetch && currentShell() === 'fpk'
      ? {
          info: fpkInfo.value || undefined,
          installedVersion: fpkInstalled.value?.version || '',
        }
      : undefined

  const client = await collectClientEnv(
    boot
      ? {
          appVersion: boot.app_version,
          platform: boot.platform,
          os: boot.os,
          osVersion: boot.os_version,
          kernel: boot.kernel,
          arch: boot.arch,
          bits: boot.bits,
          build: boot.build,
        }
      : undefined,
    fpk,
  )

  let health: Awaited<ReturnType<typeof getHealth>> | null = null
  let connected = false
  if (input.health !== undefined) {
    health = input.health
    connected = !!input.health && !input.healthFailed
  } else if (!input.skipFetch && profile.provider !== 'none') {
    try {
      health = await getHealth()
      connected = true
    } catch {
      health = null
      connected = false
    }
  }

  // 运行时活体探测：/api/health 里的 PY 能力只是“上次探测结果”，没探测过就是 unknown，
  // 会跟下面插件列表（Python 运行时 / drpy 运行中）看起来矛盾。诊断页主动探一次，
  // 失败则退回 health 字段，不阻塞页面。
  const runtimeStatus: RuntimeStatusInfo | null =
    input.runtimeStatus !== undefined
      ? input.runtimeStatus
      : connected && !input.skipFetch && input.health === undefined
        ? await getRuntimeStatus(true).catch(() => null)
        : null

  const plugins = pluginViews(boot?.plugins)
  const hasLocalPlugins = client.shell === 'tauri'
  const h = health
  const envTyped = h?.env
  const javaParts: string[] = []
  const vmName = String(envTyped?.vm || '').trim()
  const androidVm = /^(dalvik|art)$/i.test(vmName)
  if (envTyped?.java) {
    javaParts.push(androidVm ? `${vmName}（Android Java ${envTyped.java}）` : `Java ${envTyped.java}`)
  }
  if (vmName && !androidVm) javaParts.push(vmName)
  if (envTyped?.javaVendor && !androidVm) javaParts.push(envTyped.javaVendor)
  const heap = typeof h?.heapMaxMB === 'number' ? h.heapMaxMB : null
  const heapUsed = typeof h?.heapUsedMB === 'number' ? h.heapUsedMB : null
  const threads = typeof h?.threads === 'number' ? h.threads : null
  const uptime = typeof h?.uptime === 'number' ? h.uptime : null
  const memoryParts: string[] = []
  if (javaParts.length) memoryParts.push(javaParts.join(' · '))
  if (heap != null) {
    memoryParts.push(heapUsed != null ? `堆上限 ${heap}MB（已用 ${heapUsed}MB）` : `堆上限 ${heap}MB`)
  } else if (heapUsed != null) {
    memoryParts.push(`堆已用 ${heapUsed}MB`)
  }
  if (threads != null) memoryParts.push(`线程 ${threads}`)
  if (uptime != null) memoryParts.push(`已运行 ${fmtUptime(uptime)}`)

  const deploy = deployText(h, profile.provider)
  let pageOrigin = ''
  try {
    if (typeof location !== 'undefined' && location.origin) {
      pageOrigin = sanitizeEndpoint(location.origin)
    }
  } catch {
    /* 非浏览器环境没有 origin */
  }
  const backendNow = typeof h?.now === 'number' ? h.now : null
  const clockSkewSec =
    connected && backendNow != null ? Math.round((backendNow - Date.now()) / 1000) : null
  const rawVersion = String(h?.version || '').trim()
  const hasBackendVersion = !!rawVersion && rawVersion.toLowerCase() !== 'unknown'
  let backendVersion = connected ? (hasBackendVersion ? rawVersion : BACKEND_MISSING) : '—'
  if (
    connected &&
    backendVersion === BACKEND_MISSING &&
    profile.provider === 'tv-local' &&
    client.shellVersion &&
    !client.shellVersion.startsWith('未知')
  ) {
    // TV 本机网关与 TV 壳同一 APK、同版本发布；health 未单独上报（空或字面量 unknown）时不能写成 unknown
    backendVersion = `${client.shellVersion}（随壳）`
  }

  const runtimeRows = runtimeRowsFor(h, runtimeStatus, connected)
  const runtimeSummary = runtimeRows
    .map((r) => (runtimeRows.length === 1 && r.label === '状态' ? r.value : `${r.label}：${r.value}`))
    .join(' · ')

  const backend: BackendEnvView = {
    provider: profile.provider,
    providerLabel: providerLabel(profile.provider),
    base: sanitizeEndpoint(profile.base),
    pageOrigin,
    connected,
    healthOk: typeof h?.ok === 'boolean' ? h.ok : null,
    version: backendVersion,
    deploy: connected ? deploy : '—',
    os: connected ? backendOsText(envTyped) : '未连接，无法读取',
    kernel: connected
      ? String(envTyped?.kernel || '').trim() || BACKEND_MISSING
      : '未连接，无法读取',
    arch: connected
      ? normalizeArch(String(envTyped?.arch || '')) || BACKEND_MISSING
      : '未连接，无法读取',
    bits: connected ? normalizeBits(envTyped?.bits) || BACKEND_MISSING : '未连接，无法读取',
    java: connected ? memoryParts.join(' · ') || BACKEND_MISSING : '未连接，无法读取',
    heapMaxMB: heap,
    heapUsedMB: heapUsed,
    threads,
    uptimeSec: uptime,
    sources: connected ? sourceText(h) : '未连接，无法读取',
    auth: connected ? authText(h) : '未连接，无法读取',
    clockSkewSec,
    dataDir: connected ? String(h?.dataDir || '').trim() : '',
    capabilities: Array.isArray(h?.capabilities) ? h.capabilities.map(String) : [],
    runtime: runtimeSummary,
    runtimeRows,
    localNote: hasLocalPlugins ? localPluginNote(boot?.plugins) : '',
  }

  return {
    generatedAt: Date.now(),
    client,
    backend,
    plugins,
    pluginsApplicable: hasLocalPlugins,
  }
}

/** 诊断中心卡片的三组行数据（界面与复制文本共用同一口径）。 */
export function envGroups(s: DiagnosticSnapshot | null): EnvGroup[] {
  if (!s) {
    return [{ title: '本机环境', rows: [{ label: '状态', value: NONE_LABEL }] }]
  }
  const c = s.client
  const b = s.backend
  const sim = c.simulatedTo
    ? `（开发模拟；真实壳：${shellLabel(c.realShell)}）`
    : ''
  const buildText =
    c.shellBuild && !c.shellBuild.startsWith('未知') ? `（构建 ${c.shellBuild}）` : ''
  const appVer = `壳 ${c.shellVersion}${buildText} · Web ${c.webVersion}`

  // TV 壳运行在手机形模拟器上时，设备形态识别会报 phone；端型仍以 TV 壳为准，避免「TV · phone」自相矛盾
  const isTvPhoneShape = c.shell === 'tv' && c.form === 'phone'
  const formText = isTvPhoneShape ? '' : formLabel(c.form)
  const clientRows: EnvRow[] = [
    { label: '端型', value: `${shellLabel(c.shell)}${formText ? ` · ${formText}` : ''}${sim}` },
    { label: '设备', value: c.deviceModel },
    { label: '系统', value: c.osName },
    { label: '内核', value: c.kernel },
    { label: '架构/位数', value: `${c.arch} / ${c.bits}` },
    { label: '页面引擎', value: c.engine },
    { label: 'WebView 内核', value: c.webviewKernel },
    { label: '视口', value: c.viewport },
    { label: '版本', value: appVer },
  ]
  if (c.runtime && !c.runtime.startsWith('未知')) {
    clientRows.push({ label: '壳运行时', value: c.runtime })
  }

  const state = b.connected
    ? b.healthOk === false
      ? '已连接 · 后端自检异常'
      : '已连接'
    : '未连接'
  const addr =
    b.base ||
    (b.provider === 'same-origin'
      ? b.pageOrigin
        ? `同源（${b.pageOrigin}）`
        : '同源（当前页面）'
      : '—')
  const backendRows: EnvRow[] = [
    { label: '类型', value: `${b.providerLabel} · ${state}` },
    { label: '地址', value: addr },
    { label: '版本/部署', value: `${b.version} · ${b.deploy}` },
    {
      label: '宿主',
      value: `系统 ${b.os} · 内核 ${b.kernel} · ${b.arch} / ${b.bits}`,
    },
    { label: '源与站点', value: b.sources },
    { label: '鉴权', value: b.auth },
    { label: 'JVM/资源', value: b.java },
    { label: '时钟偏差', value: clockSkewText(b.clockSkewSec, b.connected) },
  ]
  if (b.dataDir) backendRows.push({ label: '数据目录', value: b.dataDir })
  if (b.localNote && b.provider !== 'desktop-plugin') {
    backendRows.push({ label: '本机插件', value: b.localNote })
  }

  const runtimeRows: EnvRow[] = b.runtimeRows?.length
    ? b.runtimeRows
    : [{ label: '状态', value: b.runtime }]
  const pluginRows: EnvRow[] = []
  if (s.pluginsApplicable) {
    if (s.plugins.length) {
      for (const p of s.plugins) {
        pluginRows.push({
          label: p.name,
          value: `${p.version || '版本未知'} · ${p.status}`,
        })
      }
    } else {
      pluginRows.push({ label: '状态', value: '无已安装插件' })
    }
  } else {
    pluginRows.push({ label: '说明', value: '当前端不使用本机插件（由壳 / 后端托管）' })
  }

  return [
    { title: '客户端', rows: clientRows },
    { title: '当前后端', rows: backendRows },
    { title: '运行时', rows: runtimeRows },
    { title: '插件', rows: pluginRows },
  ]
}

/** 可复制的纯文本格式；诊断包里的 client.envText 也用这一份。 */
export function formatDiagnosticEnvText(s: DiagnosticSnapshot): string {
  const lines = ['## 猫窝运行环境']
  try {
    lines.push(`生成时间: ${new Date(s.generatedAt).toLocaleString('zh-CN', { hour12: false })}`)
  } catch {
    lines.push(`生成时间: ${new Date(s.generatedAt).toISOString()}`)
  }
  const c = s.client
  lines.push(`端型: ${shellLabel(c.shell)}${c.simulatedTo ? `（开发模拟；真实壳 ${shellLabel(c.realShell)}）` : ''}`)
  lines.push(`设备形态: ${c.shell === 'tv' && c.form === 'phone' ? 'TV 端（Android 壳）' : formLabel(c.form)}`)
  lines.push(`设备: ${c.deviceModel}`)
  lines.push(`系统: ${c.osName}`)
  lines.push(`内核: ${c.kernel}`)
  lines.push(`架构/位数: ${c.arch} / ${c.bits}`)
  lines.push(`页面引擎: ${c.engine}`)
  lines.push(`WebView 内核: ${c.webviewKernel}`)
  lines.push(`视口: ${c.viewport}`)
  const buildText =
    c.shellBuild && !c.shellBuild.startsWith('未知') ? `（构建 ${c.shellBuild}）` : ''
  lines.push(`应用版本: 壳 ${c.shellVersion}${buildText} / Web ${c.webVersion}`)
  if (c.runtime && !c.runtime.startsWith('未知')) lines.push(`壳运行时: ${c.runtime}`)

  const b = s.backend
  const state = b.connected ? (b.healthOk === false ? '已连接（后端自检异常）' : '已连接') : '未连接'
  const addr = b.base || (b.provider === 'same-origin' && b.pageOrigin ? b.pageOrigin : '')
  lines.push(`当前后端: ${b.providerLabel} · ${state}${addr ? ` · ${addr}` : ''}`)
  lines.push(`后端版本: ${b.version} · ${b.deploy}`)
  lines.push(`后端宿主: 系统 ${b.os} · 内核 ${b.kernel} · ${b.arch} / ${b.bits}`)
  lines.push(`源与站点: ${b.sources}`)
  lines.push(`鉴权: ${b.auth}`)
  lines.push(`JVM/资源: ${b.java}`)
  lines.push(`时钟偏差: ${clockSkewText(b.clockSkewSec, b.connected)}`)
  if (b.dataDir) lines.push(`数据目录: ${b.dataDir}`)
  const rtRows = b.runtimeRows?.length ? b.runtimeRows : [{ label: '状态', value: b.runtime }]
  lines.push('运行时:')
  for (const r of rtRows) lines.push(`  ${r.label}: ${r.value}`)
  if (b.localNote && b.provider !== 'desktop-plugin') lines.push(`本机插件: ${b.localNote}`)
  if (s.pluginsApplicable) {
    if (s.plugins.length) {
      lines.push('插件:')
      for (const p of s.plugins) {
        lines.push(`  ${p.name} ${p.version || '版本未知'} [${p.status}]`)
      }
    } else {
      lines.push('插件: 无已安装插件')
    }
  } else {
    lines.push('插件: 当前端不使用本机插件（由壳 / 后端托管）')
  }
  return lines.join('\n')
}