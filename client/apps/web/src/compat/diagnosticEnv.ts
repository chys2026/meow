/**
 * 诊断中心「本机环境」采集器。
 *
 * 数据来源的单一出口：
 *   · 壳身份：真实壳（忽略开发期模拟身份），并单独标记是否处于模拟；
 *   · 原生信息：优先读 PC boot_info / TV deviceInfo() / iOS meowIos 桥；
 *   · 浏览器兜底：UA-CH（High Entropy）优先，UA 只用来补浏览器/系统名；
 *   · 浏览器拿不到的内核/架构/位数一律明确写「未知」，绝不猜测。
 *
 * UA / navigator.userAgent 的读取保留在 compat/ 内，符合设备判据门禁。
 */

import { hasIosBridge, hasTvBridge, iosShellInfo, isTauriRuntime, type Shell } from './shell'
import { isMeowTvUa, uaText } from './ua'
import { devShellOverride } from './devShell'

export interface DesktopClientInfo {
  appVersion?: string
  platform?: string
  os?: string
  osVersion?: string
  kernel?: string
  arch?: string
  bits?: string | number
  build?: string
}

export interface FpkDepLike {
  ok?: boolean
  version?: string | null
}

export interface FpkDepsLike {
  java?: FpkDepLike
  node?: FpkDepLike
  python?: FpkDepLike
}

export interface FpkClientInfo {
  info?: {
    app?: string
    role?: string
    version?: string
    deps?: FpkDepsLike
  }
  installedVersion?: string
}

export interface ClientEnv {
  /** 界面/运行实际采用的壳（开发模拟时等于 simulatedTo） */
  shell: Shell
  /** 忽略模拟身份后的真实壳 */
  realShell: Shell
  simulatedTo: Shell | null
  form: string
  deviceModel: string
  /** 完整系统名（含版本，如 Windows 11 (10.0.22631) / Android 9） */
  osName: string
  kernel: string
  arch: string
  bits: string
  engine: string
  /** 渲染内核版本：Chromium x / WebKit x / Gecko（不是浏览器产品版本） */
  webviewKernel: string
  /** 视口尺寸与像素比（TV/PC 布局排障用） */
  viewport: string
  shellVersion: string
  shellBuild: string
  webVersion: string
  /** iOS 端内 JVM 等壳注入的运行时说明 */
  runtime: string
}

const MISSING_NATIVE = '未知（旧版壳未提供）'
const MISSING_WEB = '未知（浏览器不提供）'

function detectRealShell(): Shell {
  if (isTauriRuntime()) return 'tauri'
  if (hasTvBridge() || isMeowTvUa()) return 'tv'
  if (hasIosBridge()) return 'ios'
  if (typeof document !== 'undefined' && document.documentElement.dataset.shell === 'fpk') {
    return 'fpk'
  }
  return 'web'
}

function parseMaybeJson<T>(raw: unknown): T | null {
  if (typeof raw !== 'string' || !raw.trim()) return null
  try {
    return JSON.parse(raw) as T
  } catch {
    return null
  }
}

function displayShell(real: Shell, simulatedTo: Shell | null): Shell {
  return simulatedTo ?? real
}

function formOfSafe(): string {
  if (typeof document === 'undefined') return ''
  return document.documentElement.dataset.form || ''
}

function platformParts(platform: string): { osName: string; arch: string; bits: string } {
  const p = String(platform || '').trim()
  if (p === 'windows-x64') return { osName: 'Windows', arch: 'x64', bits: '64 位' }
  if (p === 'darwin-arm64') return { osName: 'macOS', arch: 'arm64', bits: '64 位' }
  if (p === 'darwin-x64') return { osName: 'macOS', arch: 'x64', bits: '64 位' }
  if (p === 'android-arm64' || p === 'arm64-v8a') {
    return { osName: 'Android', arch: 'arm64', bits: '64 位' }
  }
  if (p === 'android-armv7') return { osName: 'Android', arch: 'armv7', bits: '32 位' }
  if (p === 'android-x86_64' || p === 'x86_64') {
    return { osName: 'Android', arch: 'x86_64', bits: '64 位' }
  }
  return { osName: '', arch: '', bits: '' }
}

function normalizeArch(raw: string): string {
  const a = String(raw || '').trim().toLowerCase()
  if (!a) return ''
  if (a === 'aarch64' || a === 'arm64' || a === 'arm64-v8a') return 'arm64'
  if (a === 'x86_64' || a === 'amd64' || a === 'x64') return 'x64'
  if (a === 'x86' || a === 'i386' || a === 'i686' || a === 'x32') return 'x86'
  if (a === 'arm' || a === 'armv7' || a === 'armeabi-v7a') return 'armv7'
  return String(raw).trim()
}

function normalizeBits(raw: unknown): string {
  if (typeof raw === 'number') return raw === 32 ? '32 位' : raw === 64 ? '64 位' : ''
  const s = String(raw || '').trim().toLowerCase()
  if (!s) return ''
  if (s === '32' || s.startsWith('32')) return '32 位'
  if (s === '64' || s.startsWith('64')) return '64 位'
  return String(raw).trim()
}

interface UaHighEntropy {
  architecture?: string
  bitness?: string
  platformVersion?: string
  model?: string
  uaFullVersion?: string
  fullVersionList?: Array<{ brand?: string; version?: string }>
}

interface UaDataLike {
  brands?: Array<{ brand?: string; version?: string }>
  platform?: string
  getHighEntropyValues?: (hints: string[]) => Promise<UaHighEntropy>
}

function withTimeout<T>(p: Promise<T>, ms: number): Promise<T | null> {
  return new Promise((resolve) => {
    let done = false
    const timer = setTimeout(() => {
      if (done) return
      done = true
      resolve(null)
    }, ms)
    p.then(
      (v) => {
        if (done) return
        done = true
        clearTimeout(timer)
        resolve(v)
      },
      () => {
        if (done) return
        done = true
        clearTimeout(timer)
        resolve(null)
      },
    )
  })
}

async function readUaCh(): Promise<{ data: UaDataLike | null; high: UaHighEntropy | null }> {
  if (typeof navigator === 'undefined') return { data: null, high: null }
  const nav = navigator as Navigator & { userAgentData?: UaDataLike }
  const data = (() => {
    try {
      return nav.userAgentData || null
    } catch {
      return null
    }
  })()
  if (!data || typeof data.getHighEntropyValues !== 'function') return { data, high: null }
  const high = await withTimeout(
    data.getHighEntropyValues(['architecture', 'bitness', 'platformVersion', 'model', 'uaFullVersion', 'fullVersionList']),
    600,
  )
  return { data, high }
}

function osNameFromUa(ua: string): string {
  const android = ua.match(/Android\s+([\d.]+)/i)
  if (android) return `Android ${android[1]}`
  const ios = ua.match(/(?:iPhone OS|CPU OS)\s+([\d_]+)/i)
  if (ios) return `iOS ${ios[1].replace(/_/g, '.')}`
  const win = ua.match(/Windows NT\s+([\d.]+)/i)
  if (win) return 'Windows'
  const mac = ua.match(/Mac OS X\s+([\d_]+)/i)
  if (mac) return `macOS ${mac[1].replace(/_/g, '.')}`
  if (/CrOS/i.test(ua)) return 'ChromeOS'
  if (/Linux/i.test(ua)) return 'Linux'
  return ''
}

function platformToOsName(platform: string, platformVersion: string, ua: string): string {
  const p = (platform || '').trim().toLowerCase()
  const pv = (platformVersion || '').trim()
  if (p === 'windows') {
    const major = Number((pv.match(/^(\d+)/) || [])[1] || 0)
    if (major >= 13) return pv ? `Windows 11 (${pv})` : 'Windows 11'
    if (major >= 1) return pv ? `Windows 10 (${pv})` : 'Windows 10'
    return 'Windows'
  }
  if (p === 'macos') return pv ? `macOS ${pv}` : 'macOS'
  if (p === 'android') return pv ? `Android ${pv}` : 'Android'
  if (p === 'ios') return pv ? `iOS ${pv}` : 'iOS'
  if (p === 'linux') return 'Linux'
  if (p === 'chrome os' || p === 'chromeos') return 'ChromeOS'
  return osNameFromUa(ua)
}

function browserFromUa(ua: string): { engine: string; name: string; version: string } {
  if (!ua) return { engine: '', name: '', version: '' }
  if (/MeowTV/i.test(ua)) {
    const ver = (ua.match(/Chrome\/([\d.]+)/) || [])[1] || ''
    return { engine: 'Android WebView / Chromium', name: 'MeowTV WebView', version: ver }
  }
  if (/FNAppType\/|FNOS\//i.test(ua)) {
    const chrome = (ua.match(/Chrome\/([\d.]+)/) || [])[1] || ''
    const fnVer = (ua.match(/FNAppVer\/([\d.]+)/) || [])[1] || ''
    return {
      engine: 'Android WebView / Chromium',
      name: fnVer ? `飞牛 App WebView ${fnVer}` : '飞牛 App WebView',
      version: chrome,
    }
  }
  const edge = ua.match(/Edg\/([\d.]+)/)
  if (edge) return { engine: 'Chromium', name: 'Edge', version: edge[1] }
  const opera = ua.match(/OPR\/([\d.]+)/)
  if (opera) return { engine: 'Chromium', name: 'Opera', version: opera[1] }
  const firefox = ua.match(/(?:Firefox|FxiOS)\/([\d.]+)/)
  if (firefox) return { engine: /FxiOS/.test(ua) ? 'WebKit' : 'Gecko', name: 'Firefox', version: firefox[1] }
  const chrome = ua.match(/Chrome\/([\d.]+)/)
  if (chrome) {
    const isWebView = /;\s*wv\)/i.test(ua)
    return {
      engine: 'Chromium',
      name: isWebView ? 'Android WebView' : 'Chrome',
      version: chrome[1],
    }
  }
  const safari = ua.match(/Version\/([\d.]+).*Safari\//)
  if (safari) return { engine: 'WebKit', name: 'Safari', version: safari[1] }
  return { engine: '', name: '', version: '' }
}

function webVersionSafe(): string {
  try {
    return typeof __APP_VERSION__ === 'string' ? __APP_VERSION__ : ''
  } catch {
    return ''
  }
}

function fpkDepsText(deps?: FpkDepsLike): string {
  if (!deps) return ''
  const parts: string[] = []
  for (const [name, d] of [
    ['Java', deps.java],
    ['Node', deps.node],
    ['Python', deps.python],
  ] as const) {
    if (!d) continue
    const ver = String(d.version || '').trim()
    if (d.ok) parts.push(`${name} ${ver || '可用'}`)
    else parts.push(`${name} 缺失`)
  }
  return parts.join(' · ')
}

/**
 * 采集当前设备环境（异步是因为 UA-CH 高熵值只能异步取）。
 *
 * @param desktop PC 壳 boot_info 返回的系统信息；旧壳没有时传空即可。
 * @param fpk fnOS 壳探到的应用版本与依赖（fpk 页面本身是浏览器环境）。
 */
export async function collectClientEnv(
  desktop?: DesktopClientInfo,
  fpk?: FpkClientInfo,
): Promise<ClientEnv> {
  const override = devShellOverride()
  const realShell = override ? 'web' : detectRealShell()
  const shell = displayShell(realShell, override)
  const form = formOfSafe()
  const webVersion = webVersionSafe()
  let viewport = ''
  try {
    if (typeof window !== 'undefined' && window.innerWidth > 0 && window.innerHeight > 0) {
      const dpr = Number(window.devicePixelRatio || 1)
      viewport = `${Math.round(window.innerWidth)}×${Math.round(window.innerHeight)} · DPR ${Number(dpr.toFixed(2))}`
    }
  } catch {
    /* 视口不可用就不展示 */
  }

  let deviceModel = ''
  let osName = ''
  let kernel = ''
  let arch = ''
  let bits = ''
  let engine = ''
  let webviewKernel = ''
  let shellVersion = ''
  let shellBuild = ''
  let runtime = ''

  const setNativeDefaults = () => {
    deviceModel = deviceModel || MISSING_NATIVE
    osName = osName || MISSING_NATIVE
    kernel = kernel || MISSING_NATIVE
    arch = arch || MISSING_NATIVE
    bits = bits || MISSING_NATIVE
    engine = engine || MISSING_NATIVE
  }

  if (shell === 'tauri') {
    const p = platformParts(String(desktop?.platform || ''))
    deviceModel = 'PC'
    const osBase = String(desktop?.os || '').trim() || p.osName
    const osVer = String(desktop?.osVersion || '').trim()
    osName = osBase ? (osVer ? `${osBase} · ${osVer}` : osBase) : ''
    kernel = String(desktop?.kernel || '').trim()
    arch = normalizeArch(String(desktop?.arch || '')) || p.arch
    bits = normalizeBits(desktop?.bits) || p.bits
    shellVersion = String(desktop?.appVersion || '').trim()
    shellBuild = String(desktop?.build || '').trim() || MISSING_NATIVE
    setNativeDefaults()
    // Tauri Windows 用 WebView2（Chromium），macOS/Linux 用 WebKit；版本从 UA 取，
    // 架构/内核不从 UA 猜。
    const rawUa = uaText()
    const ua = browserFromUa(rawUa)
    const chromeVer = (rawUa.match(/Chrome\/([\d.]+)/) || [])[1] || ''
    const webkitVer = (rawUa.match(/AppleWebKit\/([\d.]+)/) || [])[1] || ''
    if (chromeVer) {
      webviewKernel = `Chromium ${chromeVer}`
      engine = /Edg\//.test(rawUa) ? `WebView2 (${webviewKernel})` : `${ua.name || 'Chromium'} ${ua.version || chromeVer}`.trim()
    } else if (webkitVer) {
      webviewKernel = `WebKit ${webkitVer}`
      engine = `WKWebView (${webviewKernel})`
    } else {
      engine = ua.engine && ua.version ? `${ua.name} ${ua.version} (${ua.engine})` : ua.name || MISSING_NATIVE
    }
  } else if (shell === 'tv') {
    const w = window as unknown as {
      meowTv?: {
        deviceInfo?: () => string
        deviceName?: () => string
        appVersion?: () => string
        platform?: () => string
      }
    }
    const bridge = w.meowTv
    const info =
      parseMaybeJson<{
        model?: string
        manufacturer?: string
        android?: string
        sdk?: number
        kernel?: string
        arch?: string
        bits?: string | number
        abis?: string[]
        webview?: string
        webviewKernel?: string
        appVersion?: string
        appBuild?: string | number
      }>(bridge?.deviceInfo?.()) || null
    try {
      if (info) {
        const maker = String(info.manufacturer || '').trim()
        const model = String(info.model || '').trim()
        deviceModel = [maker, model].filter(Boolean).join(' ').trim()
        osName = info.android ? `Android ${info.android}` : ''
        if (info.sdk) osName = `${osName} (SDK ${info.sdk})`
        kernel = String(info.kernel || '').trim()
        arch = normalizeArch(String(info.arch || (info.abis && info.abis[0]) || ''))
        bits = normalizeBits(info.bits)
        engine = String(info.webview || '').trim()
        webviewKernel = String(info.webviewKernel || '').trim()
        if (!webviewKernel && engine) {
          const m = engine.match(/(?:Chrome\/|Android WebView\s+)([\d.]+)/)
          if (m) webviewKernel = `Chromium ${m[1]}`
        }
        shellVersion = String(info.appVersion || '').trim()
        shellBuild = info.appBuild != null ? String(info.appBuild) : ''
      }
      if (!deviceModel) deviceModel = String(bridge?.deviceName?.() || '').trim()
      if (!shellVersion) shellVersion = String(bridge?.appVersion?.() || '').trim()
    } catch {
      /* 老桥访问异常按未知处理 */
    }
    // 老壳没有 deviceInfo()：只从 UA 补系统名/WebView 版本，内核/架构/位数不猜
    if (!osName || !engine || !webviewKernel) {
      const rawUa = uaText()
      const ua = browserFromUa(rawUa)
      if (!osName) osName = platformToOsName('android', '', rawUa)
      if (!engine) engine = ua.engine && ua.version ? `${ua.name} ${ua.version} (${ua.engine})` : ua.name
      if (!webviewKernel) {
        const chromeVer = (rawUa.match(/Chrome\/([\d.]+)/) || [])[1] || ''
        if (chromeVer) webviewKernel = `Chromium ${chromeVer}`
      }
    }
    if (!shellVersion) shellVersion = MISSING_NATIVE
    if (!shellBuild) shellBuild = MISSING_NATIVE
    setNativeDefaults()
  } else if (shell === 'ios') {
    const info = iosShellInfo()
    try {
      const name = String(info.deviceModel || info.model || '').trim()
      const machine = String(info.machine || '').trim()
      deviceModel = [name, machine && machine !== name ? `(${machine})` : ''].filter(Boolean).join(' ')
      osName = [String(info.systemName || 'iOS').trim(), String(info.systemVersion || '').trim()]
        .filter(Boolean)
        .join(' ')
      kernel = String(info.kernel || '').trim()
      arch = normalizeArch(String(info.arch || ''))
      bits = normalizeBits(info.bits)
      engine = String(info.engine || '').trim()
      shellVersion = String(info.version || '').trim()
      shellBuild = String(info.build || '').trim()
      runtime = String(info.runtime || '').trim()
    } catch {
      /* 桥访问异常按未知处理 */
    }
    // WKWebView 引擎：原生未给时只报 WKWebView/WebKit，不把 WebKit 版本冒充 Safari 版本
    const wk = uaText().match(/AppleWebKit\/([\d.]+)/)
    if (!engine) engine = wk ? `WKWebView (WebKit ${wk[1]})` : 'WKWebView (WebKit)'
    webviewKernel = wk ? `WebKit ${wk[1]}` : 'WebKit'
    if (!shellVersion) shellVersion = MISSING_NATIVE
    if (!shellBuild) shellBuild = MISSING_NATIVE
    setNativeDefaults()
  } else {
    // web / fpk：页面所在浏览器环境；浏览器不提供内核，不能编
    deviceModel = form === 'phone' ? '手机' : form === 'tablet' ? '平板' : form === 'desktop' ? '桌面设备' : ''
    if (!deviceModel) deviceModel = MISSING_WEB
    const { data, high } = await readUaCh()
    const ua = uaText()
    const uaBrowser = browserFromUa(ua)
    const platform = String(data?.platform || '')

    // 系统：优先 UA-CH 的 platformVersion；没有再用 UA 的系统名
    const chOs = platformToOsName(platform, String(high?.platformVersion || ''), ua)
    osName = chOs || MISSING_WEB

    // 浏览器/WebView 版本：优先 fullVersionList / uaFullVersion / brands，其次 UA
    let browserName = uaBrowser.name
    let browserVer = uaBrowser.version
    let browserEngine = uaBrowser.engine
    const fullList = high?.fullVersionList || data?.brands || []
    const cleanBrands = fullList
      .map((b) => ({
        brand: String(b?.brand || '').trim(),
        version: String(b?.version || '').trim(),
      }))
      .filter((b) => b.brand && !/not.?a.?brand/i.test(b.brand))
    const chromiumBrand = cleanBrands.find((b) => /chrom|edge|opera|brave|vivaldi/i.test(b.brand))
    if (chromiumBrand) {
      if (/Microsoft Edge/i.test(chromiumBrand.brand)) browserName = 'Edge'
      else if (/Opera/i.test(chromiumBrand.brand)) browserName = 'Opera'
      else if (/Google Chrome/i.test(chromiumBrand.brand)) browserName = 'Chrome'
      else if (/Chromium/i.test(chromiumBrand.brand)) browserName = 'Chromium'
      else browserName = chromiumBrand.brand
      browserVer = chromiumBrand.version || browserVer
      browserEngine = browserEngine || 'Chromium'
    } else if (high?.uaFullVersion && browserName) {
      browserVer = high.uaFullVersion
    }
    engine = browserName
      ? `${browserName}${browserVer ? ' ' + browserVer : ''}${browserEngine ? ` (${browserEngine})` : ''}`
      : MISSING_WEB
    // WebView/浏览器内核版本单独给出：Chrome/Edge/Opera 都是 Chromium，按 UA 里的
    // Chrome/ 版本（Edge 的 Edg/ 是产品版本，不能当内核版本）；Safari 取 WebKit。
    const chromeCore = (ua.match(/Chrome\/([\d.]+)/) || [])[1] || ''
    const webkitCore = (ua.match(/AppleWebKit\/([\d.]+)/) || [])[1] || ''
    if (chromeCore) webviewKernel = `Chromium ${chromeCore}`
    else if (browserEngine === 'Chromium' && chromiumBrand?.version) {
      webviewKernel = `Chromium ${chromiumBrand.version}`
    } else if (webkitCore) webviewKernel = `WebKit ${webkitCore}`
    else if (/Gecko\//.test(ua)) webviewKernel = 'Gecko'
    else webviewKernel = MISSING_WEB

    arch = normalizeArch(String(high?.architecture || ''))
    bits = normalizeBits(high?.bitness)
    if (!arch) arch = MISSING_WEB
    if (!bits) bits = MISSING_WEB
    if (high?.model && browserName && /Android/i.test(ua)) {
      const model = String(high.model).trim()
      if (model) deviceModel = model
    }
    kernel = MISSING_WEB
    shellVersion = MISSING_NATIVE
    shellBuild = MISSING_NATIVE
    runtime = MISSING_WEB
    if (shell === 'fpk') {
      // fnOS 托管页：页面引擎/设备系统仍属浏览器所在机器；应用版本与 Java/Node/Python
      // 依赖由 meowd 壳提供，不能和 Web 包版本混在一起。
      const ver = String(fpk?.installedVersion || fpk?.info?.version || '').trim()
      if (ver) shellVersion = ver
      const deps = fpkDepsText(fpk?.info?.deps)
      if (deps) runtime = `fnOS 依赖：${deps}`
    }
  }

  return {
    shell,
    realShell,
    simulatedTo: override,
    form,
    deviceModel,
    osName: osName || MISSING_NATIVE,
    kernel: kernel || MISSING_NATIVE,
    arch: arch || MISSING_NATIVE,
    bits: bits || MISSING_NATIVE,
    engine: engine || MISSING_NATIVE,
    webviewKernel: webviewKernel || MISSING_NATIVE,
    viewport: viewport || MISSING_WEB,
    shellVersion: shellVersion || MISSING_NATIVE,
    shellBuild: shellBuild || MISSING_NATIVE,
    webVersion: webVersion || MISSING_NATIVE,
    runtime: runtime || MISSING_NATIVE,
  }
}

export const SHELL_LABELS: Record<Shell, string> = {
  tauri: 'PC (Tauri)',
  tv: 'TV (Android)',
  ios: 'iOS',
  fpk: 'fnOS 托管页',
  web: 'Web 浏览器',
}

export const FORM_LABELS: Record<string, string> = {
  phone: 'phone（手机）',
  tablet: 'tablet（平板）',
  desktop: 'desktop（桌面）',
  'tv-large': 'tv-large（电视大屏）',
}

export function shellLabel(shell: Shell): string {
  return SHELL_LABELS[shell] || shell
}

export function formLabel(form: string): string {
  return FORM_LABELS[form] || form || '未知'
}