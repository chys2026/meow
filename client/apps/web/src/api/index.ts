import type {
  CategoryResult,
  DetailResult,
  HomeResult,
  PlayResult,
  SearchGroup,
  SearchResult,
  Site,
} from './types'
// 只借类型：HistoryItem 是进度状态的真源形状，另定义一份会漂。
import type { HistoryItem } from '../stores/history'
import { isLoopbackUrl } from '@/utils/loopback'
import { getPrefs } from '../stores/prefs'
import { enabledProxyPrefixes } from './gitAccel'
import { isDesktopShell, isIosShell, iosShellInfo, isTvShell } from '@/compat/shell'
import {
  activeTrace,
  currentTraceId,
  hostOf,
  noteHttp,
  setTraceSink,
  spanStart,
  type TraceRecord,
} from '@/trace'

export { isLoopbackUrl }

/**
 * 后端 API 客户端。
 *
 * - Web 开发：Vite 代理把 /api 转到后端，base 留空即可
 * - Web 生产：同源部署在 Nginx 后面，base 留空
 * - Tauri 桌面：页面是 file://，必须用绝对地址。**端口由插件管理器协商得出**
 *   （9979 被占用时会顺延到 9980/9981…），所以不能再写死 9979。
 *
 * 取值优先级：
 *   1. localStorage['meow.api']   —— 用户在设置页手填的地址，最高优先
 *   2. Tauri boot_info 返回的 backend_base —— 插件实际监听的端口
 *   3. VITE_API_BASE               —— 构建期注入
 *   4. 空串（同源）
 */
/**
 * 桌面端后端地址，由 `initBackend()` 从 Tauri 插件管理器拿。
 *
 * 之所以是模块级可变变量而不是 const：插件是**异步启动**的（JVM 要几秒），
 * 模块加载时还没 READY，拿不到端口。启动流程见 `initBackend()`。
 */
let desktopBase = ''

/**
 * TV 壳原生 prefs 里的后端地址（每次页面加载读一次）。
 *
 * <p>2026-12-01 投影仪实测：原生「写入 localStorage → reload」有竞争窗口，
 * 冷启动时注入可能被导航抢掉，于是 prefs 已是 `http://192.168.1.20:30010`
 * 而 localStorage 还留着旧的 `127.0.0.1:9978` —— 页面每 2 秒向死端口发
 * `/api/_hb`，首页却以为自己在连远端。native prefs 是 TV 端唯一真源，
 * 放在 localStorage 之前读；读不到（老壳/非 TV）再退回旧逻辑。
 */
let tvNativeApi: string | null = null
let tvNativeApiAt = 0
let tvNativeApiLs = ''
function nativeTvApi(): string {
  const ls =
    typeof localStorage !== 'undefined' ? localStorage.getItem('meow.api') || '' : ''
  const now = Date.now()
  // localStorage 变了或缓存过期就重读：用户在设置页切换本机/远端时
  // 原生 prefs 会立刻变，缓存太久会把请求继续打到旧地址。
  if (tvNativeApi !== null && now - tvNativeApiAt < 1500 && tvNativeApiLs === ls) {
    return tvNativeApi
  }
  tvNativeApi = ''
  tvNativeApiLs = ls
  tvNativeApiAt = now
  try {
    const w = window as unknown as { meowTv?: { connState?: () => string } }
    const raw = w.meowTv && typeof w.meowTv.connState === 'function' ? w.meowTv.connState() : ''
    if (raw) {
      const api = String((JSON.parse(raw) as { api?: unknown }).api || '').trim()
      if (api) tvNativeApi = api.replace(/\/$/, '')
    }
  } catch {
    /* 老壳/非 TV：走 localStorage */
  }
  return tvNativeApi
}

function resolveBase(): string {
  // 桌面端的地址由插件协商决定，**不能被历史遗留的手填地址劫持**。
  //
  // 实测踩坑：开发期在 Web 端调试时往 localStorage 写过
  // `meow.api = http://127.0.0.1:30011`，桌面版 WebView 复用了同一份
  // localStorage，导致视频流走了那个旧后端（0.3.3），而不是插件起的 9980。
  // 桌面端要手动指定地址，应走「设置 → 后端地址」，那条路径会同时写
  // localStorage 并打上 scope 标记（见 setRuntimeBase）。
  if (isDesktopShell()) {
    const manual = readManualForDesktop()
    if (!manual) return desktopBase
    /*
     * 手填的是回环地址时，插件协商出来的地址更权威。
     *
     * 典型场景：9979 被占用 → 插件顺延到 9980，而用户早先存的手填地址
     * 还钉在 9979。继续优先手填值会把「后端已启动」误判成「后端未连接」。
     * 如果用户真的想让 PC 连另一个本机服务（如 Docker 的 30011），
     * 正确做法是把本地后端插件关掉；关掉后 desktopBase 为空，这里仍用
     * 手填地址。
     */
    if (isLoopbackUrl(manual) && desktopBase && manual !== desktopBase) {
      return desktopBase
    }
    return manual
  }

  /*
   * iOS 壳：地址**只认宿主注入的桥**（`window.meowIos.apiBase`），localStorage 只是缓存。
   *
   * 踩过（2026-11-24 真机）：导入完成后从设置页回首页，界面报「连不上后端」，
   * 而 jvm.log 里连一条 `POST /api/Douban/home` 都没有 —— 请求打到了静态服务
   * 9979（它只做 GET/HEAD，POST 回 405；浏览器把这次 CORS 失败报成 Load failed）。
   * 根因：base 以前是从 localStorage 的 `meow.api` 推出来的，一旦那份缓存没写上/
   * 被清掉，非桌面壳就退回**同源**（9979）—— iOS 的同源不是后端。
   * 桥是每次文档加载都由 BootScript 注入的权威来源，所以放在 localStorage 之前。
   */
  if (isIosShell()) {
    const viaBridge = String(iosShellInfo()?.apiBase || '').trim()
    if (viaBridge) return viaBridge.replace(/\/$/, '')
  }

  /*
   * TV 壳：原生 prefs 才是权威（见 nativeTvApi 注释）。只在非空时优先，
   * 空地址（首次启动/未配置）继续走 localStorage/同源，保留原有引导流程。
   */
  if (isTvShell()) {
    const native = nativeTvApi()
    if (native) return native
  }

  const runtime =
    typeof localStorage !== 'undefined' ? localStorage.getItem('meow.api') : null
  const scope =
    typeof localStorage !== 'undefined' ? localStorage.getItem('meow.api.scope') : null
  // 裸 `meow.api` 只有两种来源可信：
  //   1) 设置页保存过（同时写了 `meow.api.scope`）；
  //   2) TV 壳的自动引导（`window.meowTv.bootstrapLocal`，历史行为不带 scope）。
  // 其余一律忽略：同一浏览器里 Web 调试留下的旧地址会把 fnOS 子路径入口
  // （/app/meow）的请求劫持到外网后端。
  if (runtime && (scope || isTvShell())) return runtime.replace(/\/$/, '')
  if (import.meta.env.VITE_API_BASE) return String(import.meta.env.VITE_API_BASE).replace(/\/$/, '')
  // 兜底：其他非 http(s) 的自定义协议环境
  if (typeof location !== 'undefined' && !/^https?:$/.test(location.protocol)) {
    return desktopBase
  }
  /*
   * 同源兜底必须带上「文档所在目录」当前缀。
   *
   * fnOS 微应用挂在 `/app/meow/` 下（网关注入前缀后转发），这时写死 `/api` 会打到
   * 宿主根 —— fnOS 自己那套 web 回 404，界面显示「后端未连接：同源 /api」
   * （2026-11-26 安卓飞牛 App + 全新 localStorage 实测；老设备因为有手填的
   * `meow.api` 才没暴露）。路由是 hash 模式，pathname 恒等于文档目录，直接拿来用。
   */
  if (typeof location !== 'undefined' && /^https?:$/.test(location.protocol)) {
    let dir = location.pathname
    if (dir.endsWith('/index.html')) dir = dir.slice(0, -'/index.html'.length) + '/'
    if (!dir.endsWith('/')) {
      // 末段没有扩展名就当目录（/app/meow），有扩展名就当文件
      const last = dir.slice(dir.lastIndexOf('/') + 1)
      dir = last.includes('.') ? dir.slice(0, dir.lastIndexOf('/')) : dir
    }
    const prefix = dir === '/' ? '' : dir.replace(/\/$/, '')
    return prefix
  }
  return ''
}

/**
 * 桌面端的手填地址。
 *
 * 只有用户在**桌面端**设置页保存过（写过 `meow.api.scope = 'desktop'`）
 * 才算数；否则一律忽略——避免 Web 调试期的残留把桌面端指到错误端口。
 */
function readManualForDesktop(): string {
  if (typeof localStorage === 'undefined') return ''
  const scope = localStorage.getItem('meow.api.scope')
  if (scope !== 'desktop') return ''
  const v = localStorage.getItem('meow.api')
  return v ? v.replace(/\/$/, '') : ''
}

/** base 现在是动态的：每次请求都重算，因为桌面端端口可能晚于首次渲染才就绪。 */
function base(): string {
  return resolveBase()
}

/*
 * 链路上报通道。
 *
 * 刻意不走 request()：那条路径会再记一个 http span、也会在失败时触发
 * noteNetFailure，把"上报链路"本身变成新的故障源。这里用原生 fetch，
 * 失败静默，keepalive 保证关窗前也能发出去。
 */
function uploadTrace(t: TraceRecord): void {
  try {
    const token =
      typeof localStorage !== 'undefined' ? localStorage.getItem('meow.authToken') : null
    const body = JSON.stringify(t)
    // 64KB 是后端 ingest 的硬上限；超了说明 meta 失控，宁可丢也不发坏包
    if (body.length > 60_000) return
    const headers: Record<string, string> = { 'Content-Type': 'application/json' }
    if (token) headers['X-Meow-Token'] = token
    void fetch(`${base()}/api/trace/ingest`, {
      method: 'POST',
      headers,
      body,
      /*
       * ★ 不带 keepalive（2026-12-01 极米投影仪实测）：该机 WebView 是
       *   Chromium 66，`fetch(..., {keepalive:true})` **必然** "Failed to fetch"
       *   （1ms、status=null），同参数去掉 keepalive 立刻 200。旧实现因此让
       *   客户端链路在投影仪上一条都没上报过 —— AI 面板/诊断中心看到的永远是
       *   空链路，还以为是"没埋点"。
       */
    }).catch(() => {
      /* 上报失败不影响业务 */
    })
  } catch {
    /* 同上 */
  }
}
setTraceSink(uploadTrace)

/**
 * 桌面端后端地址是否已确定。
 *
 * ★ 这个判断不能省，否则会出现"幽灵后端"：
 *   桌面端开发模式下页面是从 `http://localhost:5173` 加载的（devUrl），
 *   `__TAURI_INTERNALS__` 已经注入 → isDesktopShell() 为真 → 但插件还没就绪时
 *   desktopBase 是空串 → `fetch('' + '/api/sites')` 变成**相对地址**，
 *   于是请求打到 5173，被 Vite 的 `/api` 代理转发到 127.0.0.1:9979 …
 *   结果是：应用显示"已连接 · 39 源"，而那其实是另一个独立跑着的后端，
 *   用户完全不知道数据从哪来（实测踩过，截图里就是这个现象）。
 *
 * 所以桌面端只要还没拿到确定地址，就必须报错，绝不退化成同源请求。
 */
function backendUnavailable(): boolean {
  return (isDesktopShell() || isIosShell()) && !resolveBase()
}

/**
 * 把一行诊断写进宿主日志（只有注入了 `meowLog` 桥的壳会真正写出：iOS）。
 *
 * 为什么需要：真机上「连不上后端」有两种完全不同的成因 ——
 *   ① 请求到了后端但很慢（jvm.log 有 [req]/[slow]，能查）；
 *   ② 请求根本没发出去（打到静态服务 / 预检失败，jvm.log 一行都没有）。
 * 第 ② 种只能靠前端把「目标地址 + 错误原文 + 耗时」写进 launch.log 才查得动
 * （2026-11-24 真机就是这种：界面报断连，后端日志干净得像没发生）。
 */
function webLog(msg: string) {
  try {
    const bridge = (window as unknown as {
      webkit?: { messageHandlers?: { meowLog?: { postMessage?: (s: string) => void } } }
    }).webkit?.messageHandlers?.meowLog
    if (bridge && typeof bridge.postMessage === 'function') {
      bridge.postMessage(String(msg).slice(0, 400))
    }
  } catch {
    /* 记日志失败绝不影响业务 */
  }
}

/**
 * 客户端日志上送宿主（iOS 真机排障，2026-11-24）。
 *
 * WKWebView 里的 JS 异常 / 路由懒加载失败只进 Safari 控制台，端上拿不到；
 * 真机只能靠 PC 远程读 `/api/logs`。这里把错误 POST 给宿主，日志页就有 `[web]` 行。
 *
 * 三条约束：①绝不抛出（这条通道不能成为新的错误源）；②每分钟最多 20 条，
 * 报错风暴不许把宿主 2000 条的环形缓冲冲掉；③正文截断 600 字。
 */
let clientLogWindow = { at: 0, n: 0 }
export function reportClientLog(
  level: 'info' | 'warn' | 'error',
  text: string,
  tag = 'web',
): void {
  try {
    const now = Date.now()
    if (now - clientLogWindow.at > 60_000) clientLogWindow = { at: now, n: 0 }
    if (++clientLogWindow.n > 20) return
    const msg = String(text || '').slice(0, 600)
    if (!msg) return
    // 写操作令牌：后端把 _clientlog 纳入了写鉴权（2026-11-27，防日志注入/刷缓冲），
    // 没带就是 401 —— 而这条通道本身必须静默，所以只在有令牌时才带。
    const token =
      typeof localStorage !== 'undefined' ? localStorage.getItem('meow.authToken') : null
    void fetch(`${base()}/api/_clientlog`, {
      method: 'POST',
      headers: token
        ? { 'Content-Type': 'application/json', 'X-Meow-Token': token }
        : { 'Content-Type': 'application/json' },
      body: JSON.stringify({ level, tag, text: msg }),
      /*
       * ★ 不能用 keepalive：旧 WebView（实测 Chromium 66 / 极米投影仪）
       *   对 keepalive 请求直接抛 "Failed to fetch"，客户端日志因此从未进过
       *   `/api/logs`。日志通道不是离页关键路径，普通 fetch 足够。
       */
    }).catch(() => {
      /* 宿主没这条端点（旧版）/ 网络断了：静默 */
    })
  } catch {
    /* ignore */
  }
}

/**
 * 连续网络级失败计数（10 秒窗口）。
 *
 * 10 秒内 ≥5 次「连 HTTP 响应都没拿到」= 不是某个接口坏了，而是**内核网络进程
 * 被系统回收**（iOS 内存压力下常见）。症状成对出现：图片突然全碎 + 按钮点了没反应。
 * 这里抛事件让 App 弹一条「重载即恢复」的横幅，别让用户以为是图/按钮坏了。
 */
let netFailStamps: number[] = []
/**
 * 回前台宽限（2026-11-25 用户报「切后台几分钟回来弹后端连接中断」）。
 *
 * iOS/手机上应用切后台会被系统挂起：Java 网关线程、WebView 的请求一起停。
 * 回前台的第一次批量请求（首页、播放页续数据）必然失败几笔，凑满
 * 「5 次网络级失败/10s」就弹横幅 —— 但那只是挂起恢复，不是后端挂了。
 * 回前台后调用 holdNetFailures()，这段时间的失败不计数。
 */
let netGraceUntil = 0

export function holdNetFailures(ms = 4000): void {
  netGraceUntil = Date.now() + ms
  netFailStamps = []
}

function noteNetFailure() {
  const now = Date.now()
  if (now < netGraceUntil) return
  netFailStamps = netFailStamps.filter((t) => now - t < 10_000)
  netFailStamps.push(now)
  if (netFailStamps.length >= 5) {
    netFailStamps = []
    // 留在 launch.log 里：下次真机报「后端掉了」时，先看这条与前后请求的错误原文，
    // 区分「网关没响应」（连接被拒/重置）与「WebKit 网络进程被回收」（全是 Load failed）。
    webLog(`net-unhealthy: 5 次网络级失败/10s base=${base()}`)
    try {
      window.dispatchEvent(new CustomEvent('meow:net-unhealthy'))
    } catch {
      /* 非浏览器环境（测试）忽略 */
    }
  }
}

// ---------------------------------------------------------------- 启动引导

export interface PluginInfo {
  id: string
  name: string
  required: boolean
  fatal: boolean
  phase: 'stopped' | 'starting' | 'ready' | 'failed'
  port: number
  base: string
  error?: string | null
  installed: boolean
  version: string
  /** 用户是否希望它随应用启动（存 enabled.json，不是 manifest 的 autostart） */
  enabled: boolean
  /** 工具型插件（只提供文件，不作为进程运行，如 node 运行时） */
  tool: boolean
}

import { recordBootPlatform } from '@/api/appUpdate'

export interface BootInfo {
  /** 本壳的平台身份（windows-x64 / darwin-arm64 / darwin-x64），appUpdate 用它挑包 */
  platform: string
  backend_base: string | null
  plugins: PluginInfo[]
  ok: boolean
  fatal_reason: string | null
  /**
   * 桌面应用的真实版本（来自 Rust 的 CARGO_PKG_VERSION）。
   *
   * 插件安装要用它校验 `min_app_version`。不能用构建期注入的
   * `__APP_VERSION__`——那个读的是 Web 应用自己的 package.json（0.2.x），
   * 与桌面端版本号是两套，会导致"需要 0.6.0 或更高（当前 0.2.0）"的误判。
   */
  app_version?: string
  /** 以下为诊断中心「本机环境」使用的桌面宿主信息（旧壳没有则缺省） */
  os?: string
  os_version?: string
  kernel?: string
  arch?: string
  bits?: number
  build?: string
}

/**
 * 桌面端启动时调用：向 Tauri 要插件状态，把实际端口记进 `desktopBase`。
 *
 * 插件是异步启动的，这里会**轮询等待** required 插件就绪（最多 ~50s），
 * 期间前端应显示"正在启动后端"而不是直接报错。
 *
 * Web 端调用是无害的空操作。
 */
/**
 * 直接调用 Tauri 的 invoke，不依赖 `@tauri-apps/api` 包。
 *
 * 为什么不用官方包：web 应用是独立的 pnpm workspace，装 `@tauri-apps/api`
 * 会让 Web 构建多一个只有桌面端才需要的依赖；而 Tauri v2 注入的
 * `window.__TAURI_INTERNALS__.invoke` 正是官方包的底层实现。
 */
export async function tauriInvoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  const w = window as unknown as {
    __TAURI_INTERNALS__?: { invoke?: (c: string, a?: unknown) => Promise<unknown> }
    __TAURI__?: { core?: { invoke?: (c: string, a?: unknown) => Promise<unknown> } }
  }
  const fn = w.__TAURI_INTERNALS__?.invoke || w.__TAURI__?.core?.invoke
  if (!fn) throw new Error('Tauri invoke 不可用')
  return (await fn(cmd, args)) as T
}

export async function initBackend(
  onProgress?: (msg: string) => void,
): Promise<BootInfo | null> {
  if (!isDesktopShell()) return null

  const deadline = Date.now() + 60_000
  let last: BootInfo | null = null
  // 用户手填了地址就走远端，不必等本地 sidecar（可能用户压根不想启本地后端）
  const manual = readManualForDesktop()
  while (Date.now() < deadline) {
    try {
      const info = await tauriInvoke<BootInfo>('boot_info')
      last = info
      recordBootPlatform(info.platform)
      if (info.backend_base) {
        desktopBase = info.backend_base.replace(/\/$/, '')
        return info
      }
      /*
       * 只有**远端**手填地址才值得立刻返回（用户可能压根不想启本地后端）。
       * 回环地址（127.0.0.1 / localhost）很可能就是本地插件自己的地址，
       * 必须继续等它 bind —— 否则页面会在插件就绪前先 ping 一次，
       * 闪出「后端未连接」（2026-11-09 用户报「要点两次重试」）。
       */
      if (manual && !isLoopbackUrl(manual)) return info
      // 桌面端只有「用户在桌面端设置页保存过」的地址才算数（scope=desktop）。
      // 不能用历史残留的 bare meow.api —— 那会把 desktopBase 一直留空，
      // 结果是首页显示"后端未连接"（实测踩过）。
      const nowManual = readManualForDesktop()
      if (nowManual && !isLoopbackUrl(nowManual)) return info
      /*
       * 只认**已安装**的 required 插件。残留目录（如 `apiserver.bak-158`）
       * 里同样有完整的 required/manifest，2026-12-15 实测它会让这里误判
       * 「后端存在但还没起来」，把启动页硬生生卡满 60 秒。
       */
      const backend = info.plugins.find((p) => p.required && p.installed)
      // ★ 完全没装后端插件：立刻返回。
      //   否则会在这里死等 60 秒（界面卡在"正在启动后端…"），
      //   而用户真正该做的是去设置页下载插件。
      if (!backend) return info
      // 用户主动关掉了本地后端：立刻返回，不要傻等
      if (!backend.enabled) return info
      // 启动失败也立刻返回，让 UI 显示错误
      if (backend.phase === 'failed') return info
      onProgress?.(
        `正在启动${backend.name}…（${backend.port || '准备中'}）`,
      )
    } catch (e) {
      last = { backend_base: null, plugins: [], ok: false, fatal_reason: String(e), platform: '' }
    }
    await new Promise((r) => setTimeout(r, 600))
  }
  return last
}

/** 供设置页展示/调试 */
export function currentBase(): string {
  return resolveBase()
}

/**
 * 插件协商出来的本机后端地址（没有插件 / 未就绪时为空串）。
 *
 * 与 `currentBase()` 的区别：后者会把用户手填地址也算进去，判断"插件是否在跑
 * 以及它占了哪个端口"必须看这个值（设置页保存回环地址时要用）。
 */
export function pluginBase(): string {
  return desktopBase
}

/**
 * 重新从插件管理器取一次后端地址（**不轮询**，取到就用）。
 *
 * <p><b>为什么需要它</b>：`initBackend()` 只在启动时跑一次，而且会"提前放弃"——
 * 插件没装、被禁用、或启动失败时它立刻返回，`desktopBase` 就一直是空串。
 * 之后用户在设置页把插件装上/启动起来，页面**不会自己知道**：
 * `store.boot()` 仍然拿空 base 去 ping，首页继续 `Failed to fetch`，
 * 只能靠手动刷新页面才恢复（实测踩过：升级插件后首页空白）。
 *
 * <p>所以在"插件装好/启动完"这类动作之后调一次本函数，再 boot。
 * 与 `initBackend()` 的分工：那边负责**等**（最长 60 秒、带进度），
 * 这里只负责**取**（一次 boot_info，失败保持原值）。
 */
export async function refreshDesktopBase(): Promise<string> {
  if (!isDesktopShell()) return desktopBase
  try {
    const info = await tauriInvoke<BootInfo>('boot_info')
    if (info?.platform) recordBootPlatform(info.platform)
    const b = info?.backend_base
    /*
     * ★ backend_base 变 null 时必须**跟着清空**，不能沿用旧值。
     * 用户停掉「影视后端」后，旧实现把 desktopBase 留在了已关闭的端口上：
     * 设置页随后填了局域网地址、点重连，resolveBase 仍拿旧端口去 ping，
     * 报「暂时没有响应」——看起来像新填的地址没生效（2026-11-20 用户报）。
     * 停掉就是没有本地后端，空串才会让手填地址/降级提示真正接管。
     */
    desktopBase = b ? String(b).replace(/\/$/, '') : ''
  } catch {
    /* 取不到就沿用旧值：调用方接着 boot() 会把失败原因显示出来 */
  }
  return desktopBase
}

/**
 * 取一次 boot_info（不等待插件就绪，纯读取当前状态）。
 *
 * 设置页用它拿真实的应用版本号——见 BootInfo.app_version 的说明。
 * Web 端返回 null。
 */
export async function bootInfo(): Promise<BootInfo | null> {
  if (!isDesktopShell()) return null
  try {
    return await tauriInvoke<BootInfo>('boot_info')
  } catch {
    return null
  }
}

/**
 * 用户手填的后端地址（仅当来源与当前端匹配时返回）。
 *
 * 设置页要据此区分「插件托管」和「手连远端」两种状态；
 * 桌面端只认 scope=desktop 的值，避免 Web 调试残留被误判成用户设置。
 */
export function readManualApi(): string {
  if (typeof localStorage === 'undefined') return ''
  if (isDesktopShell()) return readManualForDesktop()
  return localStorage.getItem('meow.api') || ''
}

/** 设置页改了地址后调用，让 base 立即生效 */
export function setRuntimeBase(url: string | null) {
  if (typeof localStorage === 'undefined') return
  if (url && url.trim()) {
    localStorage.setItem('meow.api', url.trim())
    // 打上来源标记：只有桌面端主动保存的地址才在桌面端生效，
    // 避免 Web 调试期的残留污染桌面版（见 resolveBase 的注释）
    localStorage.setItem('meow.api.scope', isDesktopShell() ? 'desktop' : 'web')
  } else {
    localStorage.removeItem('meow.api')
    localStorage.removeItem('meow.api.scope')
  }
  /*
   * 广播一次：清空地址时 App 层要尝试「零配置自启」（TV 用内置 jar 起网关），
   * 否则用户清掉地址后只会看到「后端未连接」，得再去设置页点三个按钮。
   * 用自定义事件而不是 storage 事件：storage 只在**其他标签页**触发。
   */
  try {
    window.dispatchEvent(new CustomEvent('meow:apibase', { detail: url }))
  } catch {
    /* 无 window 环境（SSR/测试）忽略 */
  }
}

/**
 * `/api/health` 的 8 秒合并缓存。
 *
 * 判据：一次打开设置页至少打两次（顶栏连接状态 + 「连接」分区 + 启动时的
 * 能力探测），而健康状态本来就是秒级变化，8 秒内重复真的不会看到差别。
 * 合并的是**同一份数据**，不是"跳过刷新"：过期后照常重新请求。
 */
let healthCache: { at: number; data: unknown } | null = null
let healthInflight: Promise<unknown> | null = null

const HEALTH_TTL_MS = 8_000

/**
 * 轻量 HTTP 封装。
 *
 * 不用 ofetch：它在 Tauri 的 `tauri://localhost` 协议下会访问
 * `location[0]` 而抛 `Cannot read properties of undefined (reading '0')`。
 * 直接用原生 fetch，行为在 Web/桌面一致。
 */
async function request<T>(
  path: string,
  options: { method?: string; body?: unknown; timeout?: number; keepalive?: boolean } = {},
): Promise<T> {
  const { method = 'GET', body, timeout = 60_000, keepalive } = options
  const isHealth = method === 'GET' && path === '/api/health'
  if (isHealth) {
    const hit = healthCache
    if (hit && Date.now() - hit.at < HEALTH_TTL_MS) return hit.data as T
    if (healthInflight) return (await healthInflight) as T
  }
  const p = requestUncached<T>(path, { method, body, timeout, keepalive })
  if (!isHealth) return p
  healthInflight = p.then(
    (data) => {
      healthCache = { at: Date.now(), data }
      healthInflight = null
      return data
    },
    (e) => {
      // 失败不缓存：否则一次抖动会让"已连接"卡住 8 秒
      healthInflight = null
      throw e
    },
  )
  return (await healthInflight) as T
}

/**
 * 原始 `/api/health`（含 `spiderError` 等诊断字段）。
 *
 * <p>与 `/api/health/state`（站点健康）不同：这里问的是**后端自身**。
 * 导入配置后用它判断「源 jar 是否真的换了」——换了 spider 地址但下载失败时，
 * 后端会回退保留旧 jar，站点随新配置指向不存在的类 → 搜索/播放报
 * 「缺少依赖类」。只读，不改变任何加载行为（2026-12-02 加）。
 */
export interface BackendEnvInfo {
  /** 操作系统名（Android / iOS / Linux / Windows / macOS / 发行版名） */
  os?: string
  /** 发行版/系统版本补充（如 Debian GNU/Linux 12） */
  osRelease?: string
  /** 内核版本（Linux/Android/Darwin）或 Windows NT 版本 */
  kernel?: string
  arch?: string
  bits?: string
  java?: string
  javaVendor?: string
  vm?: string
  /** 后端部署形态：docker / kubernetes / container / host / embedded（旧后端缺省） */
  deploy?: string
}

export interface RuntimeStatusInfo {
  url?: string
  ok?: boolean
  py?: string
  breaker?: string
  fails?: number
  /** 老后端可能缺字段；错误响应也可能带 error */
  error?: string
  [key: string]: unknown
}

/**
 * 脚本运行时状态（`/api/runtime/status`）。
 *
 * <p>`probe=true` 时后端会做一次 800ms 活体探测（有缓存），诊断页用探测结果，
 * 避免只读 `/api/health` 里“上次没探测过”的 unknown 与插件列表打架。
 */
export async function getRuntimeStatus(probe = false): Promise<RuntimeStatusInfo> {
  return request<RuntimeStatusInfo>(`/api/runtime/status${probe ? '?probe=1' : ''}`, {
    timeout: 3_000,
  })
}

export async function getHealth(): Promise<{
  ok?: boolean
  version?: string
  docker?: boolean
  now?: number
  uptime?: number
  heapMaxMB?: number
  heapUsedMB?: number
  threads?: number
  dataDir?: string
  authRequired?: boolean
  authSource?: string
  capabilities?: string[]
  jsRuntimeBreaker?: string
  jsRuntimePy?: string
  jsRuntimeFails?: number
  pyRuntimeAddr?: string
  pyRuntimeState?: string
  sites?: number
  configuredSites?: number
  implementedSites?: number
  nativeSources?: number
  ext?: number
  jarFailedCount?: number
  disabledCount?: number
  /** 后端宿主的 OS/内核/架构/JVM 信息（新后端提供；旧后端缺省） */
  env?: BackendEnvInfo
  spiderJar?: boolean
  /** 源 jar 装载失败原因；空串 = 正常 */
  spiderError?: string
  /**
   * 源 jar 是加密壳（Guard 等）时的一句话说明；空 = 不是加密壳。
   *
   * **不等于不可用**：JVM 端有 unidbg 适配器（`jvm/GuardShell`），在 amd64 上
   * 模拟 ARM 壳解出明文 jar 再挂载；实测饭太硬/王二小都能解开。
   * 是否真的装上要看同一份 health 的 `jars[].ok`；挂上之后仍有少数站点
   * 依赖 Android UI/原生接口，会失败。
   */
  jarEncrypted?: string
  /** 每条外部 jar 的装载结果（同导入响应的 jars） */
  jars?: Array<{
    spec?: string
    name?: string
    ok?: boolean
    encrypted?: boolean
    encryptedReason?: string
    error?: string
  }>
  [key: string]: unknown
}> {
  return request('/api/health')
}

/**
 * 后端主机自己看到的私有网段（`GET /api/net/lan`）。
 *
 * <p>给「扫描局域网」当候选：桌面端页面是 `tauri.localhost`、保存的地址常是
 * 回环，单靠页面推不出真实网段（2026-12-07 用户报障）。后端跑在哪一侧，
 * 它的网卡就是那一侧的真实网段。失败/老后端返回空数组，调用方退回兜底。
 */
/**
 * 服务端代扫（`GET /api/net/scan`，2026-12-07 加）。
 *
 * <p>浏览器 fetch storm 在 WebView2 里会随机漏扫，后端 socket 扫没有这个
 * 毛病。**必须走后端自己的 base**（request() 已处理），页面相对路径在
 * 桌面端会打到 tauri.localhost 上拿不到。老后端 404 → 返回 null。
 */
export async function getServerScan(): Promise<
  Array<{ url: string; version?: string; sites?: number }> | null
> {
  try {
    const r = await request<{
      hits?: Array<{ url?: string; version?: string; sites?: number }>
    }>('/api/net/scan', { timeout: 15000 })
    if (!Array.isArray(r?.hits)) return null
    const hits = r.hits
      .filter((h): h is { url: string; version?: string; sites?: number } => !!h?.url)
      .map((h) => ({ url: String(h.url), version: h.version, sites: h.sites }))
    return hits
  } catch {
    return null
  }
}

export async function getLanSubnets(): Promise<string[]> {
  try {
    const r = await request<{ subnets?: string[] }>('/api/net/lan', { timeout: 2500 })
    return Array.isArray(r?.subnets) ? r.subnets.filter(Boolean) : []
  } catch {
    return []
  }
}

async function requestUncached<T>(
  path: string,
  options: { method?: string; body?: unknown; timeout?: number; keepalive?: boolean; retried?: boolean } = {},
): Promise<T> {
  const { method = 'GET', body, timeout = 60_000, keepalive } = options
  // 桌面端地址未定时不要发同源请求（会命中 dev 服务器代理，连到不该连的后端）
  if (backendUnavailable()) {
    throw new Error(
      isIosShell()
        ? 'iOS 壳没有拿到后端地址（本地网关可能还没起来），请稍候重试'
        : '后端尚未就绪：请稍候，或到「设置 → 本机插件」检查影视后端是否已安装并启动',
    )
  }
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeout)
  const startedAt = Date.now()
  let gotResponse = false
  try {
    // 写操作令牌：后端设了 authToken 才需要（见 policy.json）。
    // 每个请求都带——GET 上它被后端忽略，省掉"哪些请求要带"的分支。
    const token =
      typeof localStorage !== 'undefined' ? localStorage.getItem('meow.authToken') : null
    const headers: Record<string, string> = {}
    if (body) headers['Content-Type'] = 'application/json'
    if (token) headers['X-Meow-Token'] = token
    // 只有业务动作进行中才带链路头：健康检查/轮询不能把 trace 存储打满
    const traceId = currentTraceId()
    if (traceId) {
      headers['X-Meow-Trace'] = traceId
      // 场景/目标随请求带过去：成功链路不一定上报（10% 采样），
      // 后端自建的 trace 也要有正确的 scene，而不是全叫 backend。
      const at = activeTrace()
      if (at?.scene) headers['X-Meow-Scene'] = at.scene
      if (at?.goal) headers['X-Meow-Goal'] = at.goal
    }
    const res = await fetch(base() + path, {
      method,
      headers: Object.keys(headers).length ? headers : undefined,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: controller.signal,
      // keepalive：pagehide 时发的请求能活过页面卸载。
      // 没有它，关窗口前的最后一次进度推送会被浏览器直接砍掉（实测表现是
      // 下次打开还停在旧位置）。
      ...(keepalive ? { keepalive: true } : {}),
    })
    gotResponse = true
    noteHttp(method, path, res.status, Date.now() - startedAt, res.ok)
    if (!res.ok) {
      const text = await res.text().catch(() => '')
      // 后端异常时可能返回非 JSON（空响应 / HTML 错误页），
      // 直接 res.json() 会抛 "Unexpected end of JSON input"，
      // 对用户毫无信息量，这里尽量把真实原因带出来
      let detail = text
      try {
        const j = JSON.parse(text)
        detail = j?.msg || j?.message || text
      } catch {
        /* 不是 JSON 就原样展示 */
      }
      /*
       * 写操作令牌缺失/错误：后端统一回 401。通知设置页把令牌行展开并聚焦，
       * 否则用户只看到一条请求错误，不知道该去哪里补令牌。
       */
      if (res.status === 401) {
        try {
          window.dispatchEvent(new CustomEvent('meow:auth-required'))
        } catch {
          /* 非浏览器环境忽略 */
        }
      }
      throw new Error(`[${method}] ${path} → ${res.status} ${detail.slice(0, 200) || res.statusText}`)
    }
    const raw = await res.text()
    if (!raw) throw new Error(`[${method}] ${path} → 后端返回空响应（服务可能正在重启）`)
    const cost = Date.now() - startedAt
    // 慢请求留痕：真机上「后端像挂了」多半是 Zero 解释执行下的慢，不是断连
    if (cost >= 5000) webLog(`slow ${method} ${path} ${cost}ms`)
    try {
      return JSON.parse(raw) as T
    } catch {
      throw new Error(`[${method}] ${path} → 响应不是 JSON：${raw.slice(0, 160)}`)
    }
  } catch (e) {
    /*
     * 只记「没拿到任何 HTTP 响应」的失败。这类问题在真机上最难查：
     * 请求可能根本没到后端（打到静态服务的 405 / 预检失败），后端日志干净。
     */
    if (!gotResponse) {
      const name = (e as { name?: string })?.name || ''
      noteHttp(
        method,
        path,
        0,
        Date.now() - startedAt,
        false,
        name === 'AbortError' ? 'TIMEOUT' : 'NET_FAIL',
      )
      const why =
        name === 'AbortError'
          ? `timeout ${timeout}ms`
          : String((e as { message?: unknown })?.message ?? e)
      webLog(`fetch ${method} ${base()}${path} failed after ${Date.now() - startedAt}ms: ${why}`)
      noteNetFailure()
      /*
       * 回前台重绑窗口内的静默重试（2026-11-25 日志 A4）：
       * iOS 看门狗重绑 9978 的 1–2s 内，一批 GET 全失败（实测 7 条
       * /api/config/*）。只重试 GET 且只在宽限期内、最多一次 ——
       * POST 可能是建搜索任务/导入配置，重放不幂等。
       */
      if (method === 'GET' && Date.now() < netGraceUntil && !options.retried) {
        await new Promise((r) => setTimeout(r, 700))
        return requestUncached<T>(path, { ...options, retried: true })
      }
    }
    throw e
  } finally {
    clearTimeout(timer)
  }
}

export { request }

/** 后端返回的站点列表（含健康状态） */
export async function fetchSites(): Promise<Site[]> {
  const r = await request<{ sites: Site[] }>('/api/sites')
  return r.sites
}

/**
 * 配置里写了、但本构建加载不了的站点（issue #9 的「未生效」分组）。
 *
 * <p>不能混进 `/api/sites`：TV 端拿那张表往本地执行层导入，塞进去只会
 * 变成点开即失败的幽灵项。这里给设置页做单独展示。
 */
export type PendingSite = { key: string; name: string; api: string; reason: string }

export async function fetchPendingSites(): Promise<PendingSite[]> {
  try {
    const r = await fetch(`${apiBase()}/api/sites/pending`)
    if (!r.ok) return []
    const j = (await r.json()) as PendingSite[] | { pending?: PendingSite[]; sites?: PendingSite[] }
    if (Array.isArray(j)) return j
    return j.pending || j.sites || []
  } catch {
    return []
  }
}

export async function fetchHome(site: string): Promise<HomeResult> {
  return request<HomeResult>(`/api/${encodeURIComponent(site)}/home`, {
    method: 'POST',
    body: {},
  })
}

export async function fetchCategory(
  site: string,
  tid: string,
  page = 1,
  filters: Record<string, string> = {},
): Promise<CategoryResult> {
  return request<CategoryResult>(`/api/${encodeURIComponent(site)}/category`, {
    method: 'POST',
    body: { id: tid, page: String(page), filters },
  })
}

export async function fetchDetail(site: string, id: string): Promise<DetailResult> {
  const done = spanStart('detail', { site })
  try {
    const r = await request<DetailResult>(`/api/${encodeURIComponent(site)}/detail`, {
      method: 'POST',
      body: { id },
    })
    done(true)
    return r
  } catch (e) {
    done(false, 'DETAIL_FAIL')
    throw e
  }
}

export async function fetchSearch(
  site: string,
  wd: string,
  page = 1,
): Promise<SearchResult> {
  return request<SearchResult>(`/api/${encodeURIComponent(site)}/search`, {
    method: 'POST',
    body: { wd, pg: String(page) },
  })
}

/** 多站聚合搜索。threads 控制后端并发数（默认 12）。 */
export async function fetchSearchAll(
  wd: string,
  sites?: string[],
  threads?: number,
  refresh = false,
): Promise<{ groups: SearchGroup[] }> {
  return request('/api/search', { method: 'POST', body: { wd, sites, threads, refresh } })
}

/**
 * 异步聚合搜索：启动任务，立刻拿 taskId。
 *
 * <p>为什么不直接等结果：请求线程池只有 12 个（后端 `POOL`），一次同步搜索
 * 要占住一个 2~20 秒。实测 12 个并发搜索就能把池占满，`/api/health`
 * 从毫秒级涨到 **9.1 秒** —— 用户看到的是"整个应用卡死"。
 *
 * <p>`refresh` = 绕过结果缓存、强制真跑全部源。搜索页的「重新搜索」
 * 按钮用它；普通搜索走缓存（同词第二次是毫秒级）。
 */
/** 豆瓣演职员 + 评分（宿主代理 frodo，2026-11-30；只对豆瓣源可用） */
export interface DoubanCredits {
  ok: boolean
  actors?: Array<{ name: string; avatar: string }>
  directors?: string[]
  rating?: string
  /** 类型 / 片长 / 语言（豆瓣上游顺带返回，2026-11-30） */
  genre?: string
  duration?: string
  language?: string
}

export async function fetchDoubanCredits(id: string): Promise<DoubanCredits> {
  return request<DoubanCredits>(`/api/douban/credits?id=${encodeURIComponent(id)}`, { timeout: 12_000 })
}

export async function startSearch(
  wd: string,
  threads?: number,
  refresh = false,
): Promise<{ taskId: string; total: number; done: boolean }> {
  const done = spanStart('search.group')
  try {
    const r = await request<{ taskId: string; total: number; done: boolean }>('/api/search', {
      method: 'POST',
      body: { wd, threads, async: true, refresh },
    })
    done(true, undefined, { count: r.total || 0 })
    return r
  } catch (e) {
    done(false, 'SEARCH_FAIL')
    throw e
  }
}

/** 搜索结果缓存统计（设置页展示用）。 */
export interface SearchCacheStats {
  size: number
  max: number
  fresh: number
  stale: number
  ttlHitSec: number
  ttlMissSec: number
  ttlFailSec: number
}

export async function fetchSearchCacheStats(): Promise<SearchCacheStats> {
  return request<SearchCacheStats>('/api/search/cache')
}

/** 清空搜索结果缓存，返回清掉的条数。 */
export async function clearSearchCache(): Promise<{ ok: boolean; cleared: number }> {
  return request('/api/search/cache', { method: 'DELETE' })
}

/** 搜索任务快照。`groups` 是**当前已完成**的部分结果，可以边搜边显示。 */
export interface SearchSnapshot {
  taskId: string
  done: boolean
  returned: number
  total: number
  count: number
  /** 本轮因命中噪音词被后端剔除的条目数（0 = 没开过滤或没命中） */
  noiseFiltered?: number
  /** 「仅排序降级」模式下被标记沉底的条数（filter 模式恒为 0） */
  noiseDowngraded?: number
  groups: SearchGroup[]
  error?: string
}

export async function fetchSearchSnapshot(taskId: string): Promise<SearchSnapshot> {
  return request<SearchSnapshot>(`/api/search/task/${encodeURIComponent(taskId)}`)
}

/**
 * 停止一次聚合搜索（搜索页「停止搜索」）。
 *
 * <p>后端只在站点间隙收尾；已返回的结果留在快照里，前端停止轮询后仍可见。
 * 失败不重试 —— 停止是尽力而为，前端本地状态已经先停了。
 */
export async function cancelSearch(taskId: string): Promise<void> {
  if (!taskId) return
  try {
    await request('/api/search/cancel', { method: 'POST', body: { taskId } })
  } catch {
    /* 旧后端没有这个端点：忽略 */
  }
}

/**
 * 等一次聚合搜索跑完，返回完整结果。
 *
 * <p>给 AI 工具层用：它需要**完整**结果才能判断"哪部片是用户要的"，
 * 不能只拿首屏那几条。但它也不该走同步接口——同步搜索会占住一个请求线程
 * 5~8 秒，而请求池只有 12 个，AI 对话期间用户切到搜索页会互相拖慢。
 *
 * <p>所以是"起异步任务 + 轮询到 done"，与搜索页同一套机制，只是不等增量、
 * 只等最终态。超时兜底 45 秒（后端总预算 30 秒 + 余量）。
 */
export async function fetchSearchAllWait(
  wd: string,
  threads = 8,
  timeoutMs = 45_000,
): Promise<{
  groups: SearchGroup[]
  /**
   * 本轮聚合的规模（2026-11-27）。`total`=参与的源数，`returned`=已返回的源数，
   * `count`=结果条数。AI 诊断"为什么搜不到"要靠这两个数区分
   * 「源全失败（returned≪total）」和「源都正常但确实没这部片（count=0）」。
   */
  total?: number
  returned?: number
  count?: number
}> {
  const task = await startSearch(wd, threads)
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const snap = await fetchSearchSnapshot(task.taskId)
    if (snap.done) {
      if (snap.error) throw new Error(snap.error)
      return {
        groups: snap.groups || [],
        total: snap.total,
        returned: snap.returned,
        count: snap.count,
      }
    }
    await new Promise((r) => setTimeout(r, 400))
  }
  throw new Error('搜索超时（后端未在 45 秒内完成）')
}

export async function fetchPlay(
  site: string,
  flag: string,
  id: string,
): Promise<PlayResult> {
  const done = spanStart('play.resolve', { site, line: flag })
  try {
    const r = await request<PlayResult>(`/api/${encodeURIComponent(site)}/play`, {
      method: 'POST',
      body: { flag, id },
    })
    done(true)
    return r
  } catch (e) {
    done(false, 'PLAY_FAIL')
    throw e
  }
}

export interface ProbeLineResult {
  state: 'ok' | 'dead' | 'unknown'
  /** 后端预检拿到的 HTTP 状态（拿不到时不填） */
  status?: number
  ms?: number
  /** 机器可读原因：timeout / network / scheme / unsafe / HTTP_... */
  code?: string
  msg?: string
}

/**
 * 起播前线路预检（#16）：后端 GET Range: bytes=0-1，2 秒判死活。
 *
 * <p>为什么不让浏览器直接 fetch 源站：源站基本不给 CORS，跨域请求一律
 * TypeError，分不出"死链"和"没带 CORS 的活链"。后端探活只看状态码，
 * `dead` 才跳过；`unknown`（超时/私网/非 http）继续正常播放，不误杀。
 *
 * <p>2026-12-18：保留状态码/耗时/原因，错误页和复制诊断不再只得到一句
 * "预检失败（地址打不开）"。
 */
export async function probeLine(
  url: string,
  header?: string | Record<string, string>,
  timeoutMs = 3000,
): Promise<ProbeLineResult> {
  if (!/^https?:/i.test(url)) return { state: 'unknown', code: 'scheme' }
  const q = new URLSearchParams({ url })
  const h = typeof header === 'string' ? header : header ? JSON.stringify(header) : ''
  if (h) q.set('header', h)
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), timeoutMs)
  try {
    const r = await fetch(`${apiBase()}/api/line/probe?${q}`, { signal: ctl.signal })
    if (!r.ok) {
      return { state: 'unknown', status: r.status, code: `HTTP_${r.status}`, msg: `HTTP ${r.status}` }
    }
    const j = (await r.json()) as {
      state?: string
      status?: number
      ms?: number
      reason?: string
      msg?: string
    }
    return {
      state: j.state === 'dead' ? 'dead' : j.state === 'ok' ? 'ok' : 'unknown',
      status: Number(j.status) || undefined,
      ms: Number(j.ms) || undefined,
      code: typeof j.reason === 'string' ? j.reason : undefined,
      msg: typeof j.msg === 'string' ? j.msg : undefined,
    }
  } catch (e) {
    const name = (e as { name?: string })?.name || ''
    return {
      state: 'unknown',
      code: name === 'AbortError' ? 'timeout' : 'network',
      msg: name === 'AbortError' ? `timeout ${timeoutMs}ms` : String((e as Error)?.message || e),
    }
  } finally {
    clearTimeout(timer)
  }
}

/** 直播频道：CatVod 的 `urls` 里可能带 `$备用名` 后缀，由前端拆 */
export interface LiveChannel {
  name?: string
  urls?: string[]
  /**
   * 与 urls 一一对应的来源名（多源合并时由 `liveMerge.ts` 填）。
   * 单源解析出来没有这个字段 —— 面板会用"线路 2/5"作为兜底显示。
   */
  srcs?: string[]
}
export interface LiveGroup {
  site: string
  site_name: string
  group: string
  channels: LiveChannel[]
}
export interface LiveResult {
  groups?: LiveGroup[]
  tried?: number
  failed?: number
  /** config.lives 里的直连 IPTV 播放列表（spider 型直播之外的另一种来源） */
  playlists?: Array<{ name: string; url: string }>
}

export interface LivePlaylistResult {
  ok?: boolean
  groups?: Array<{ group: string; channels: LiveChannel[] }>
  channels?: number
  msg?: string
  /**
   * 源的 Last-Modified（RFC1123，如 `Mon, 12 Oct 2026 03:26:19 GMT`）。
   * 用来显示「更新于 X 天前」—— 实测 Guovin 那份停在 10-12（25 天前），
   * 而名字还叫"每日更新"，界面上不标出来用户没法判断该不该换源。
   */
  updated?: string
}

/** 解析一条 IPTV 播放列表（m3u 的 group-title / txt 的 #genre# 都支持） */
export async function fetchLivePlaylist(url: string): Promise<LivePlaylistResult> {
  try {
    return await request<LivePlaylistResult>('/api/live/playlist', {
      method: 'POST',
      body: { url },
      timeout: 30_000,
    })
  } catch (e: any) {
    return { ok: false, msg: e?.message || '播放列表获取失败' }
  }
}

/**
 * 聚合所有站点的直播频道。
 *
 * 后端预算 12 秒，拿不到就返回已拿到的部分——所以这个接口"慢但一定有回音"，
 * 不会像逐站请求那样把页面卡死。
 */
export async function fetchLive(): Promise<LiveResult> {
  try {
    return await request<LiveResult>('/api/live', { method: 'POST', body: {}, timeout: 20_000 })
  } catch (e: any) {
    return { groups: [], tried: 0, failed: 0 }
  }
}

/** `/api/parse` 的结果。`from` 是解析器名，便于用户判断是谁解析的。 */
export interface ParseResponse {
  ok?: boolean
  url?: string
  header?: string
  from?: string
  msg?: string
  code?: string
  /** 本次实际尝试的解析器数量 */
  tried?: number
  /** 每个解析器的失败明细（新后端） */
  attempts?: Array<{ name?: string; code?: string; msg?: string; httpStatus?: number }>
  /** 配置里需要浏览器、本次未尝试的数量 */
  skippedBrowser?: number
}

/**
 * 调后端解析器（type1 并发 / type4 fan-out）。
 *
 * 传的 `url` 是**播放页地址**，不是媒体地址——解析器返回的才是。
 * 老后端没有这个端点，404 时返回 `{ok:false}` 而不是抛，调用方据此降级。
 */
export async function fetchParse(
  url: string,
  flag = '',
  name = '',
  site = '',
): Promise<ParseResponse> {
  const done = spanStart('parse', { line: flag })
  try {
    const r = await request<ParseResponse>('/api/parse', {
      method: 'POST',
      // site：多包追加后，解析器表按站点所属包取；老后端忽略这个字段
      body: { url, flag, name, site },
    })
    done(!!r.ok, r.ok ? undefined : 'PARSE_FAIL', { host: hostOf(url) })
    return r
  } catch (e: any) {
    done(false, 'PARSE_FAIL')
    return { ok: false, msg: e?.message || '解析请求失败' }
  }
}

/** 代理地址也要带上 base，否则桌面版会拼成 file:///api/... */
export function proxyStream(
  url: string,
  header?: Record<string, string> | string,
  opts?: { base?: string; token?: string; site?: string },
): string {
  let h: Record<string, string> = {}
  if (typeof header === 'string') {
    try {
      h = JSON.parse(header)
    } catch {
      h = {}
    }
  } else if (header) {
    h = header
  }
  // 源站的鉴权头不止 Referer/UA：Cookie、Origin、自定义 token 都很常见。
  // 原生播放器（ExoPlayer）拿的是全部头，只转两个的话这类源会在 Web 端
  // 永久 403 —— 用户看到的是"同一条线路原生能播、我们播不了"。
  // 后端按白名单过滤并限制总长，这里只负责拼参数。
  const extra: Record<string, string> = {}
  for (const [k, v] of Object.entries(h)) {
    if (typeof v !== 'string' || !v) continue
    const lk = k.toLowerCase()
    if (lk === 'referer' || lk === 'user-agent') continue
    extra[k] = v
  }
  const params = new URLSearchParams({ url })
  if (h.Referer || h.referer) params.set('referer', h.Referer || h.referer)
  if (h['User-Agent'] || h['user-agent'])
    params.set('ua', h['User-Agent'] || h['user-agent'])
  if (Object.keys(extra).length) params.set('headers', JSON.stringify(extra))
  // 多包：分片代理按站点所属包取 headers/hosts/ads/rules；老后端忽略
  if (opts?.site) params.set('site', opts.site)
  const ct = opts?.token ? `&ct=${encodeURIComponent(opts.token)}` : ''
  return `${opts?.base || base()}/api/proxy/stream?${params.toString()}${ct}`
}

/** 投屏旁路基地址 + 一次性令牌。 */
export interface CastBase {
  base: string
  token: string
}

/**
 * 投给第三方设备前剔除敏感头。
 *
 * <p>投屏 URL 会被电视和沿途日志看到；Cookie / Authorization 一旦进 query 就是泄露。
 * 需要这些头的源在投屏场景下会失败——这是有意的取舍，后续可改成服务端 ticket
 * （URL 里只带 ticket，头留在后端）。
 */
export function sanitizeCastHeader(
  header?: Record<string, string> | string,
): Record<string, string> | undefined {
  let h: Record<string, string> = {}
  if (typeof header === 'string') {
    try {
      h = JSON.parse(header)
    } catch {
      h = {}
    }
  } else if (header) {
    h = header
  }
  const out: Record<string, string> = {}
  for (const [k, v] of Object.entries(h)) {
    if (typeof v !== 'string' || !v) continue
    const lk = k.toLowerCase()
    if (
      lk === 'cookie' ||
      lk === 'authorization' ||
      lk === 'proxy-authorization' ||
      lk === 'x-api-key' ||
      lk === 'token'
    )
      continue
    out[k] = v
  }
  return Object.keys(out).length ? out : undefined
}

let castBaseCache: CastBase | null = null

/** 页面本身就是从局域网 http 打开的？ */
function isLanPage(): boolean {
  if (typeof location === 'undefined') return false
  if (!/^https?:$/.test(location.protocol)) return false
  const h = (location.hostname || '').toLowerCase()
  if (!h) return false
  if (h === 'localhost' || h.startsWith('127.') || h === '[::1]') return false
  // tauri.localhost / TV 的 meow.local 都不是接收端能访问的地址
  if (h.endsWith('.localhost') || h.endsWith('.local')) return false
  return true
}

/**
 * 取"接收端能访问"的投屏基地址。
 *
 * <p>三种形态：
 * <ul>
 *   <li>页面本身是局域网 http（Docker / fnOS / 手动填 LAN 后端）→ 用 `location.origin`；
 *       同源与子路径部署都成立，不需要令牌</li>
 *   <li>PC（tauri.localhost）/ TV（meow.local）/ localhost 开发页 → 问后端要
 *       `/api/cast/base`，它在 0.0.0.0 起一个白名单+令牌的旁路监听</li>
 *   <li>拿不到（没有局域网地址 / 监听起不来）→ 返回 null，调用方提示用户</li>
 * </ul>
 *
 * @param peerHost 接收端 IP：多网卡时后端优先选与它同 /24 的网卡
 */
export async function castBase(peerHost = '', force = false): Promise<CastBase | null> {
  if (isLanPage()) return { base: location.origin, token: '' }
  if (castBaseCache && !force && !peerHost) return castBaseCache
  try {
    const q = peerHost ? `?peer=${encodeURIComponent(peerHost)}` : ''
    const r = await fetch(`${base()}/api/cast/base${q}`)
    if (!r.ok) return null
    const j = (await r.json()) as { ok?: boolean; base?: string; token?: string }
    if (!j.ok || !j.base) return null
    const out: CastBase = { base: j.base, token: j.token || '' }
    if (!peerHost) castBaseCache = out
    return out
  } catch {
    return null
  }
}

/**
 * 弹幕地址（后端统一抓取 + 转 XML）。
 *
 * <p>`year` 只用于后端挑候选：同名不同年的剧（三体 2022 动画 / 2023 剧版、
 * 凡人修仙传 2020 动漫 / 2025 真人剧）光靠片名分不开。传空则不参与打分。
 */
export function proxyDanmaku(
  name: string,
  episode = '1',
  opts?: { base?: string; token?: string; year?: string | number },
): string {
  const params = new URLSearchParams({ name, episode })
  if (opts?.year !== undefined && opts.year !== null && String(opts.year) !== '') {
    params.set('year', String(opts.year))
  }
  const ct = opts?.token ? `&ct=${encodeURIComponent(opts.token)}` : ''
  return `${opts?.base || base()}/api/proxy/danmaku?${params.toString()}${ct}`
}

function dmHeaderQuery(header?: string | Record<string, unknown>): { referer?: string; ua?: string } {
  if (!header) return {}
  let obj: Record<string, unknown> | null = null
  if (typeof header === 'string') {
    try {
      const parsed = JSON.parse(header)
      if (parsed && typeof parsed === 'object') obj = parsed as Record<string, unknown>
    } catch {
      return {}
    }
  } else {
    obj = header
  }
  if (!obj) return {}
  let referer = ''
  let ua = ''
  for (const [k, raw] of Object.entries(obj)) {
    const v = typeof raw === 'string' ? raw.trim() : ''
    if (!v || /[\r\n]/.test(v)) continue
    const lk = k.toLowerCase()
    if (lk === 'referer') referer = v
    else if (lk === 'user-agent' || lk === 'ua') ua = v
  }
  return { ...(referer ? { referer } : {}), ...(ua ? { ua } : {}) }
}

/**
 * 直接指定弹幕源地址（spider 自带 danmaku / 用户在弹幕搜索里手选之后用）。
 *
 * <p>spider 的弹幕地址（如 BiliGuard 的 B 站 oid 地址）是精确对应这一集的，
 * 应优先于按片名搜索；`fallback` 用于直取失败/为空时回退标题搜索链。
 */
export function proxyDanmakuByUrl(
  url: string,
  opts?: {
    header?: string | Record<string, unknown>
    via?: string
    fallback?: { name?: string; episode?: string; year?: string | number }
    base?: string
    token?: string
  },
): string {
  const params = new URLSearchParams({ url })
  if (opts?.via) params.set('via', opts.via)
  const h = dmHeaderQuery(opts?.header)
  if (h.referer) params.set('referer', h.referer)
  if (h.ua) params.set('ua', h.ua)
  const fb = opts?.fallback
  if (fb?.name) params.set('name', fb.name)
  if (fb?.episode) params.set('episode', fb.episode)
  if (fb?.year !== undefined && fb?.year !== null && String(fb.year) !== '') {
    params.set('year', String(fb.year))
  }
  const ct = opts?.token ? `&ct=${encodeURIComponent(opts.token)}` : ''
  return `${opts?.base || base()}/api/proxy/danmaku?${params.toString()}${ct}`
}

/**
 * 预取某集弹幕（后台抓，不阻塞调用方）。
 *
 * <p>后端立刻回 `{queued}` 或 `{cached}`，真正的抓取在 daemon 线程里跑。
 * 纯优化：**任何失败都必须静默**，调用方不需要 catch 也不需要反馈。
 *
 * <p>两个调用点：详情页（第 1 集，最常被点）、播放页片尾前（下一集）。
 * 集中在这里是为了让两处用同一份 URL 与 POST 语义——预取有副作用，
 * 用 POST 才不会被中间层或浏览器预取器当成可缓存 GET。
 *
 * <p>带 `opts.url` 时预热 spider 直取缓存（与主请求同 key `dmu|md5(url)`），
 * 否则按片名预热标题搜索缓存（`dm|片名|集号`）。
 */
export function prefetchDanmaku(
  name: string,
  episode: string,
  year?: string | number,
  opts?: {
    url?: string
    via?: string
    header?: string | Record<string, unknown>
    base?: string
    token?: string
  },
): void {
  if ((!name || !episode) && !opts?.url) return
  const params = new URLSearchParams()
  if (name) params.set('name', name)
  if (episode) params.set('episode', episode)
  if (year !== undefined && year !== null && String(year) !== '') {
    params.set('year', String(year))
  }
  const direct = opts?.url?.trim()
  if (direct) {
    params.set('url', direct)
    if (opts?.via) params.set('via', opts.via)
    const h = dmHeaderQuery(opts?.header)
    if (h.referer) params.set('referer', h.referer)
    if (h.ua) params.set('ua', h.ua)
  }
  const ct = opts?.token ? `&ct=${encodeURIComponent(opts.token)}` : ''
  void fetch(
    `${opts?.base || base()}/api/proxy/danmaku/prefetch?${params.toString()}${ct}`,
    { method: 'POST' },
  ).catch(() => {})
}

export interface DanmakuCandidate {
  name: string
  url: string
  host?: string
  /** 平台标识：iqiyi / tencent / 360 …（后端已解析） */
  source?: string
  /** 中文显示名：爱爱 / 腾疼 / 采集站 …（后端已映射） */
  label?: string
  /** 集数，用于数值排序 */
  episode?: number
  /** 稳定 id，形如 iqiyi:tvId:1 */
  id?: string
  /** 360 候选的真实平台（qq/qiyi/youku…）；source 固定为 "360" 时用它 */
  platform?: string
  /** 抓取路径：direct=API 直连，aggregator=danmu_api/聚合站 */
  via?: 'direct' | 'aggregator'
}

/** 来源分组（后端按 label 聚合） */
export interface DanmakuSourceGroup {
  label: string
  /** 合计 */
  count: number
  /** API 直连数量 */
  direct?: number
  /** danmu_api / 聚合站数量 */
  aggregator?: number
}

/**
 * 搜索弹幕源。自动抓取失败时的兜底：用户手动选一条。
 *
 * 后端已按 episode 数值排序，并给出中文分类 + 固定胶囊顺序。
 */
export async function searchDanmaku(
  name: string,
): Promise<{
  items: DanmakuCandidate[]
  sources: DanmakuSourceGroup[]
  fixed: string[]
}> {
  const q = new URLSearchParams({ name })
  const done = spanStart('danmaku.search')
  try {
    const r = await request<{
      items: DanmakuCandidate[]
      sources?: DanmakuSourceGroup[]
      fixed?: string[]
    }>(`/api/proxy/danmaku/search?${q.toString()}`)
    done(true, undefined, { count: (r.items || []).length })
    return { items: r.items || [], sources: r.sources || [], fixed: r.fixed || [] }
  } catch (e) {
    done(false, 'DANMAKU_SEARCH_FAIL')
    throw e
  }
}

/**
 * 图片代理。CatVod 的 vod_pic 常在 URL 后挂
 * `@Referer=xxx@User-Agent=yyy`，浏览器直接请求会被防盗链拦。
 */
export function proxyImage(url?: string): string {
  if (!url) return ''
  return `${base()}/api/proxy/image?url=${encodeURIComponent(url)}`
}

// ---------------------------------------------------------------- policy / dns

export interface Policy {
  safeDns?: boolean
  dnsProvider?: string
  /** 后端出站代理（http:// 或 socks5://）；播放默认只影响网页播放器 */
  proxy?: {
    url?: string
    connectTimeoutMs?: number
    /** GET /api/policy 的脱敏回显：true 表示已保存密码（url 里是 ***） */
    passwordSet?: boolean
  } | null
  /** 原生播放器（TV ExoPlayer / iOS VLCKit）的播放地址也经后端中转 */
  playViaProxy?: boolean
  /** 自定义弹幕 API（danmu_api / 兼容站），多个用换行或逗号分隔 */
  danmakuApi?: string
  /** 是否让腾讯参与自动抓取（默认 false，时间轴有问题） */
  danmakuTencent?: boolean
  /** drpy 运行时地址（如 http://127.0.0.1:9330）；空 = 未配置，js 源会判不可用 */
  jsRuntime?: string
  /** 是否按 ads 表丢弃 m3u8 广告分片（默认 false，非上游语义） */
  filterAds?: boolean
  /** 写操作令牌；设置后写端点要求 X-Meow-Token */
  authToken?: string
  /** CORS 额外白名单（局域网分端口部署时用） */
  corsOrigins?: string[]
  [k: string]: unknown
}

/** 读取后端偏好（目前存安全 DNS） */
export async function fetchPolicy(): Promise<Policy> {
  return request<Policy>('/api/policy')
}

/** 合并写入后端偏好 */
export async function savePolicy(patch: Policy): Promise<Policy> {
  return request<Policy>('/api/policy', { method: 'POST', body: patch })
}

/** iOS 局域网调试状态（默认关闭；打开后网关绑 0.0.0.0 并要求令牌）。 */
export interface LanDebugState {
  enabled: boolean
  port: number
  /** 形如 http://192.168.1.5:9978；关闭时为空串 */
  url: string
  /** 只有回环请求拿得到；局域网设备读不到 */
  token?: string
}

export async function fetchLanDebug(): Promise<LanDebugState> {
  return request<LanDebugState>('/api/_debug/lan')
}

export async function setLanDebug(enabled: boolean): Promise<LanDebugState> {
  return request<LanDebugState>('/api/_debug/lan', { method: 'POST', body: { enabled } })
}

export interface DnsResult {
  host: string
  ip: string
  provider?: string
  cached?: boolean
  msg?: string
}

/** 用 DoH 解析域名（安全 DNS 的探针，也用于设置页自检） */
export async function resolveDns(host: string, provider = 'ali'): Promise<DnsResult> {
  const q = new URLSearchParams({ host, provider })
  return request<DnsResult>(`/api/dns/resolve?${q.toString()}`)
}

// ---------------------------------------------------------------- 状态通道（出口 C）
//
// 后端把观看进度/收藏存在数据目录里，三端共用。与 WebDAV 是**两条独立通道**：
// WebDAV 要用户配地址，这条不用，所以有就试、没有就跳过，互相不影响。
//
// 这一节的函数全部吞掉网络错误返回安全默认值：状态同步失败不能打断播放/浏览，
// 调用方也不需要写 try/catch。

export interface FavoriteItem {
  site: string
  vod_id: string
  vod_name: string
  vod_pic?: string
  vod_remarks?: string
  flag?: string
  at: number
  /**
   * 收藏那一刻的站点展示名。
   *
   * <p>**只作兜底**：老数据常常是空串或已经等于 site key（写入时站点表还没加载），
   * 显示一律走 `useSiteName()` 按当前站点表纠正 —— 所以它是可选的。
   */
  siteName?: string
}

/**
 * 后端是否支持 /api/state/*。
 *
 * 只要 /api/health 答复了就缓存结论（含 false）：老版本后端不认识这些端点，
 * 不缓存的话每次播放都要白探一次。**请求本身失败时不缓存**——桌面端的
 * 后端可能还在启动，下一轮再探一次就对了。
 *
 * false 会在整个会话内生效，符合"健康检查里没 state 就整段跳过"的约定。
 */
let stateCap: boolean | null = null

/**
 * 探测是否已经有结论（不论 true/false）。
 *
 * 调用方据此决定要不要重试：`false` 且已 settled 说明后端明确不支持，
 * 重试多少次都一样；还没 settled 说明是网络失败（后端可能刚起）。
 */
export function stateCapabilitySettled(): boolean {
  return stateCap !== null
}

export async function hasStateCapability(): Promise<boolean> {
  if (stateCap !== null) return stateCap
  try {
    const h = await request<{ capabilities?: unknown }>('/api/health', { timeout: 8000 })
    const caps = Array.isArray(h?.capabilities) ? (h.capabilities as unknown[]) : []
    stateCap = caps.includes('state')
    return stateCap
  } catch {
    return false
  }
}

/**
 * 拉全量进度。
 *
 * 注意后端每项只回 8 个键（site/vod_id/pos/dur/flag/ep/ep_url/ep_at），
 * **没有片名和封面**——合并时要靠本地那条补，见 history.applyRemoteHistory。
 */
export async function fetchStateProgress(): Promise<HistoryItem[]> {
  if (!(await hasStateCapability())) return []
  try {
    const r = await request<{ items?: HistoryItem[] }>('/api/state/progress')
    return Array.isArray(r.items) ? r.items : []
  } catch {
    return []
  }
}

/**
 * 删一条服务端进度（历史页「移除」/ 播完清进度）。
 *
 * <p>只删本地会让下一次启动的并集合并把它拉回来（2026-12-01 论坛反馈），
 * 所以历史页的删除必须同时打到后端。真源 `state-progress.json` 是跨端共享的，
 * 删掉就是所有端都看不到这条。
 *
 * <p>老后端没有 DELETE（405）：返回 false，由调用方决定是否记墓碑。
 */
export async function deleteStateProgress(site: string, vodId: string): Promise<boolean> {
  if (!(await hasStateCapability())) return false
  try {
    const q =
      `?site=${encodeURIComponent(site)}&vodId=${encodeURIComponent(vodId)}`
    const r = await request<{ ok?: boolean; removed?: number }>(
      `/api/state/progress${q}`,
      { method: 'DELETE', timeout: 15_000 },
    )
    return r?.ok === true
  } catch {
    return false
  }
}

/**
 * 清空服务端进度（历史页「清空全部」）。
 *
 * <p>`all=true` 是显式开关：后端拒绝"一个参数都没带的 DELETE"，避免误清。
 */
export async function clearStateProgress(): Promise<boolean> {
  if (!(await hasStateCapability())) return false
  try {
    const r = await request<{ ok?: boolean; removed?: number }>(
      '/api/state/progress?all=true',
      { method: 'DELETE', timeout: 15_000 },
    )
    return r?.ok === true
  } catch {
    return false
  }
}

/**
 * 推一条进度。返回后端是否真的采用（`merged`）。
 *
 * `merged:false` 不算失败：后端按 `ep_at` 判新旧，另一台设备更新过就会拒收，
 * 此时本地那份才是该被覆盖的。
 *
 * `keepalive` 用于 pagehide——普通 fetch 会随页面卸载被浏览器砍掉，
 * 于是关窗口前的最后几秒进度永远到不了后端。
 */
export async function pushStateProgress(
  item: HistoryItem,
  opts: { keepalive?: boolean } = {},
): Promise<boolean> {
  const pos = Number(item?.pos)
  // 没有进度的条目不归这条通道管（后端对 pos 缺失直接 400）。
  if (!Number.isFinite(pos) || pos < 0) return false
  // 必须带上 ep_at：缺省时后端会用「当前时间」打戳（ApiServer.handleStateProgress），
  // 那条旧进度就会凭时间戳压掉别的设备上真正较新的进度。
  const epAt = Number(item.ep_at)
  if (!Number.isFinite(epAt) || epAt <= 0) return false
  if (!(await hasStateCapability())) return false
  try {
    const r = await request<{ merged?: boolean }>('/api/state/progress', {
      method: 'POST',
      body: {
        site: item.site,
        vod_id: item.vod_id,
        pos,
        dur: item.dur ?? 0,
        // undefined 会被 JSON.stringify 丢掉，后端据此沿用已存值——
        // 正是我们要的：只改进度时不要把 flag/ep 清空
        flag: item.flag,
        ep: item.ep,
        ep_url: item.ep_url,
        ep_at: epAt,
      },
      timeout: 15_000,
      keepalive: opts.keepalive,
    })
    return !!r.merged
  } catch {
    return false
  }
}

/**
 * 离页进度兜底：sendBeacon 版本。
 *
 * <p><b>为什么需要它（2026-12-01 极米投影仪实测）</b>：该机 WebView 是
 * Chromium 66，`fetch(..., {keepalive:true})` 必然 "Failed to fetch"
 * （1ms、status=null）；同参数去掉 keepalive 立刻 200。keepalive 在旧 WebView
 * 上**完全不可用**，所以离页时先走 sendBeacon（Chrome 39+，专为离页设计），
 * 它不可用或入队失败再退回 keepalive fetch（新内核 + 带鉴权令牌时才是对的）。
 *
 * <p>body 用 text/plain：这是 CORS 简单请求，不触发预检；宿主只按 JSON
 * 解析正文，不校验 Content-Type（见 ApiServer 的 handleStateProgress）。
 *
 * @return true = 浏览器已接收（不保证送达）；false = 需要走 fetch 兜底
 */
export function pushStateProgressBeacon(item: HistoryItem): boolean {
  try {
    const pos = Number(item?.pos)
    const epAt = Number(item.ep_at)
    if (!Number.isFinite(pos) || pos < 0) return false
    if (!Number.isFinite(epAt) || epAt <= 0) return false
    const nav = navigator as Navigator & {
      sendBeacon?: (url: string, data?: BodyInit | null) => boolean
    }
    if (typeof nav.sendBeacon !== 'function') return false
    const body = JSON.stringify({
      site: item.site,
      vod_id: item.vod_id,
      pos,
      dur: item.dur ?? 0,
      flag: item.flag,
      ep: item.ep,
      ep_url: item.ep_url,
      ep_at: epAt,
    })
    return nav.sendBeacon(
      `${base()}/api/state/progress`,
      new Blob([body], { type: 'text/plain;charset=UTF-8' }),
    )
  } catch {
    return false
  }
}

export async function fetchStateFavorites(): Promise<FavoriteItem[]> {
  if (!(await hasStateCapability())) return []
  try {
    const r = await request<{ items?: FavoriteItem[] }>('/api/state/favorites')
    return Array.isArray(r.items) ? r.items : []
  } catch {
    return []
  }
}

/**
 * 可跨端同步的设置项。
 *
 * 与后端 `STATE_PREFS_SYNC` 白名单**必须一致**：后端会丢弃不在名单里的键，
 * 前端这里少写一个就表现为"改了没同步"。两边都留一份是为了各自的类型/可读性，
 * 代价是改动时要同时改两处——已在 docs/26 §8.3 写明。
 */
export type SyncedPrefs = Partial<{
  homeCols: number
  searchThreads: number
  searchLayout: string
  cacheDays: number
  historyLimit: number
  danmaku: boolean
  danmakuDensity: string
  danmakuOpacity: number
  danmakuScale: number
  danmakuDuration: number
  danmakuArea: number
  autoNextMode: string
  autoNextDelay: number
  skipIntro: number
  skipOutro: number
  skipCountdown: number
  themeStyle: string
  themeMode: string
}>

/** 可跨端同步的键。与后端 `STATE_PREFS_SYNC` 白名单逐项对应，改一处要改两处。 */
export const SYNCED_PREF_KEYS = [
  'homeCols',
  'searchThreads',
  'searchLayout',
  'cacheDays',
  'historyLimit',
  'danmaku',
  'danmakuDensity',
  'danmakuOpacity',
  'danmakuScale',
  'danmakuDuration',
  'danmakuArea',
  'autoNextMode',
  'autoNextDelay',
  'skipIntro',
  'skipOutro',
  'skipMiddle',
  'skipCountdown',
  'themeStyle',
  'themeMode',
] as const

/** 拉远端设置。返回 null 表示"没有/拉不到"，与"空设置"区分开。 */
export async function fetchStatePrefs(): Promise<{ prefs: SyncedPrefs; at: number } | null> {
  if (!(await hasStateCapability())) return null
  try {
    const r = await request<{ prefs?: SyncedPrefs; at?: number }>('/api/state/prefs')
    const at = Number(r.at) || 0
    // at === 0 说明服务端从没被写过，别拿空设置去覆盖本地
    if (!at) return null
    return { prefs: r.prefs && typeof r.prefs === 'object' ? r.prefs : {}, at }
  } catch {
    return null
  }
}

/**
 * 推设置（增量）。返回后端采纳的键数与服务端时间戳；失败返回 null。
 *
 * 时间戳要带回来：调用方用它更新本地的 `syncedAt`，否则下次启动会认为
 * 远端"更新"而把自己刚推上去的设置再拉一遍。
 */
export async function pushStatePrefs(
  prefs: SyncedPrefs,
): Promise<{ applied: number; at: number } | null> {
  if (!prefs || !Object.keys(prefs).length) return { applied: 0, at: 0 }
  if (!(await hasStateCapability())) return null
  try {
    const r = await request<{ applied?: number; at?: number }>('/api/state/prefs', {
      method: 'POST',
      body: { prefs },
    })
    return { applied: Number(r.applied) || 0, at: Number(r.at) || 0 }
  } catch {
    return null
  }
}

export async function addStateFavorite(item: FavoriteItem): Promise<boolean> {
  if (!item?.site || !item?.vod_id) return false
  if (!(await hasStateCapability())) return false
  try {
    const r = await request<{ ok?: boolean }>('/api/state/favorites', {
      method: 'POST',
      body: {
        site: item.site,
        vod_id: item.vod_id,
        vod_name: item.vod_name,
        vod_pic: item.vod_pic,
        vod_remarks: item.vod_remarks,
        flag: item.flag,
        at: item.at,
      },
      timeout: 15_000,
    })
    return !!r.ok
  } catch {
    return false
  }
}

export async function removeStateFavorite(site: string, vodId: string): Promise<boolean> {
  if (!site || !vodId) return false
  if (!(await hasStateCapability())) return false
  try {
    // query 用 vodId（后端 stateQueryId 两种拼法都收，驼峰是 docs/25 的契约）
    const q = new URLSearchParams({ site, vodId })
    const r = await request<{ ok?: boolean }>(`/api/state/favorites?${q.toString()}`, {
      method: 'DELETE',
      timeout: 15_000,
    })
    return !!r.ok
  } catch {
    return false
  }
}

/** 后端地址给外部展示用 */
export function apiBase(): string {
  return base()
}

/**
 * 后端是不是跑在**这台机器**上。
 *
 * <p>为什么要专门判：片库的 `base` 是**后端那台机器**上的路径。只有后端在本机时，
 * 它才读得到"系统文件夹选择器 / TV 的 meowTv.listDirs"选出来的路径。TV 连远程
 * NAS、PC 连远程后端时，这两个本机选择器给出的路径后端一定打不开 —— 不判就会
 * 让用户选完才发现"目录不存在"。
 *
 * <p>★ 同源（apiBase 为空串）一律按"远程"处理：Docker / Web 部署时页面与后端同源，
 * 但后端在容器里，`D:/影视` 这种宿主机路径它读不到。
 */
export function backendIsLocal(): boolean {
  const b = apiBase()
  if (!b) return false
  return isLoopbackUrl(b)
}

/** 是否运行在 Tauri 桌面壳里（main.ts 判断要不要等 sidecar 就绪） */
export function isDesktop(): boolean {
  return isDesktopShell()
}

// ---------------------------------------------------------------- 插件管理

/** 列出本机插件状态。Web 端返回空数组。 */
export async function listPlugins(): Promise<PluginInfo[]> {
  if (!isDesktopShell()) return []
  const info = await tauriInvoke<BootInfo>('boot_info')
  return info.plugins || []
}

/** 手动启动一个插件（幂等）。 */
export async function startPlugin(id: string): Promise<PluginInfo> {
  return tauriInvoke<PluginInfo>('plugin_start', { id })
}

/** 手动停止一个插件。 */
export async function stopPlugin(id: string): Promise<void> {
  await tauriInvoke<void>('plugin_stop', { id })
}

/**
 * 切换某个插件"是否随应用启动"。持久化在 {appData}/enabled.json。
 *
 * 只改配置、不动当前进程：想让改动立刻生效，前端在切换后自己调用
 * startPlugin / stopPlugin（见设置页）。
 */
export async function setPluginEnabled(id: string, enabled: boolean): Promise<boolean> {
  return tauriInvoke<boolean>('plugin_set_enabled', { id, enabled })
}

// ---------------------------------------------------------------- 插件下载 / 更新

/**
 * 插件源清单（packages.json）里的单个包。
 *
 * 顶层 key 就是插件 id，不在结构里重复（见 build-release.ps1 注释）。
 */
export interface PackageInfo {
  display_name?: string
  version: string
  platform?: string[]
  desc?: string
  author?: string
  homepage?: string
  size: number
  sha256: string
  url: string
  requires?: string[]
  hidden?: boolean
  lasttime?: string
  api_version?: number
  min_app_version?: string
}

/** 插件源清单 */
export interface PluginIndex {
  schema_version: number
  generated_at?: string
  author?: { name?: string; url?: string }
  min_app_version?: string
  /** id → 包信息 */
  packages: Record<string, PackageInfo>
}

/** 供列表展示的扁平结构（前端模板用） */
export interface RemotePlugin extends PackageInfo {
  id: string
  label: string
}

export interface InstallProgress {
  id: string
  /** idle|downloading|verifying|extracting|installing|done|failed|cancelled */
  stage: string
  /** 0-100，未知总量时可能不准 */
  percent: number
  received: number
  total: number
  message: string
}

export interface InstalledInfo {
  version: string
  sha256: string
  installedAt?: string
}

/** 当前插件源地址 */
export async function getPluginSource(): Promise<string> {
  if (!isDesktopShell()) return ''
  return tauriInvoke<string>('plugin_source')
}

/** 一个插件源 */
export interface SourceItem {
  id: string
  name: string
  url: string
}

/** 插件源列表 + 当前选中 */
export interface SourceList {
  current: string
  items: SourceItem[]
}

export async function fetchPluginSources(): Promise<SourceList | null> {
  if (!isDesktopShell()) return null
  return tauriInvoke<SourceList>('plugin_sources')
}

export async function addPluginSource(url: string, name = ''): Promise<SourceList> {
  return tauriInvoke<SourceList>('plugin_add_source', { url, name })
}

export async function updatePluginSource(
  id: string,
  url: string,
  name = '',
): Promise<SourceList> {
  return tauriInvoke<SourceList>('plugin_update_source', { id, url, name })
}

export async function removePluginSource(id: string): Promise<SourceList> {
  return tauriInvoke<SourceList>('plugin_remove_source', { id })
}

export async function selectPluginSource(id: string): Promise<SourceList> {
  return tauriInvoke<SourceList>('plugin_select_source', { id })
}

/** 测试源是否可达，返回可读描述（含插件数量） */
export async function testPluginSource(url: string): Promise<string> {
  return tauriInvoke<string>('plugin_test_source', { url })
}

/** 直接导入一份清单 JSON 文本（没有服务器也能用） */
export async function importPluginManifest(text: string, name = ''): Promise<SourceList> {
  return tauriInvoke<SourceList>('plugin_import_manifest', { text, name })
}

/** 改插件源（兼容旧接口，等价于"新增或切换") */
export async function setPluginSource(url: string): Promise<void> {
  await tauriInvoke<void>('plugin_set_source', { url })
}

/** 拉远端索引。失败时抛错（网络 / 格式 / 版本不兼容）。 */
export async function fetchPluginIndex(): Promise<PluginIndex> {
  return tauriInvoke<PluginIndex>('plugin_index')
}

/** 已安装记录：{ [id]: { version, sha256, installedAt } } */
export async function fetchInstalledPlugins(): Promise<Record<string, InstalledInfo>> {
  if (!isDesktopShell()) return {}
  return tauriInvoke<Record<string, InstalledInfo>>('plugin_installed')
}

/** 下载并安装/升级。会阻塞到装完，期间用 fetchInstallProgress 轮询。 */
export async function installPlugin(id: string, appVersion: string): Promise<InstalledInfo> {
  return tauriInvoke<InstalledInfo>('plugin_install', { id, appVersion })
}

export async function fetchInstallProgress(): Promise<InstallProgress | null> {
  if (!isDesktopShell()) return null
  return tauriInvoke<InstallProgress>('plugin_progress')
}

export async function cancelInstall(): Promise<void> {
  await tauriInvoke<void>('plugin_cancel')
}

/** 从本地 zip 导入（离线安装）。返回插件 id。 */
export async function importPluginZip(path: string): Promise<string> {
  return tauriInvoke<string>('plugin_import', { path })
}

/** 卸载插件（先停进程再删目录）。 */
export async function uninstallPlugin(id: string): Promise<void> {
  await tauriInvoke<void>('plugin_uninstall', { id })
}

/** 探活结果：`reason` 只用于诊断/文案分支，不上屏原始值 */
export interface BackendProbe {
  ok: boolean
  /** 耗时（毫秒），用于区分「快速拒绝」和「连上但忙」 */
  ms: number
  reason: 'ok' | 'timeout' | 'refused' | 'bad-body' | 'no-base'
}

/**
 * 轻量探活：`GET /api/_hb`，**不走 `/api/health` 的 8 秒缓存**。
 *
 * <p>踩过（2026-11-30）：`ping()` 以前走 `request('/api/health')`，命中 8 秒成功
 * 缓存时后端刚死也会返回 true；紧接着 `/api/sites` 抛 `Failed to fetch`，
 * 页面把英文原文当成用户文案（截图里的「后端未连接 / Failed to fetch」）。
 *
 * <p>只认响应体恰好是 `ok`：fnOS 网关/反代在会话失效或服务未起时可能 302 到
 * 登录页、或回 SPA 的 index.html——`res.ok` 为真但根本不是后端。
 *
 * <p>故意**不走 `request()`**：那条路径会在网络失败时累计 `net-unhealthy`，
 * 而探活每 5 秒一次，不能让它自己把恢复横幅顶出来。
 */
export async function probeBackend(timeout = 2500): Promise<BackendProbe> {
  const startedAt = Date.now()
  if (backendUnavailable()) {
    return { ok: false, ms: 0, reason: 'no-base' }
  }
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeout)
  /*
   * 老后端可能还没有 `_hb`（看门狗是后加的），或反代把 200 换成了登录页/SPA HTML。
   * 这时退回 `/api/health`（同样 no-store）：能解析成 JSON 才算后端活着。
   */
  const healthFallback = async (): Promise<BackendProbe> => {
    try {
      const h = await fetch(`${base()}/api/health`, {
        cache: 'no-store',
        signal: controller.signal,
      })
      if (!h.ok) return { ok: false, ms: Date.now() - startedAt, reason: 'bad-body' }
      const j = await h.json().catch(() => null)
      // 必须像 `/api/health`（带 boolean ok）——反代的 JSON 错误页不算后端活着
      const valid = !!j && typeof j === 'object' && typeof (j as { ok?: unknown }).ok === 'boolean'
      return valid
        ? { ok: true, ms: Date.now() - startedAt, reason: 'ok' }
        : { ok: false, ms: Date.now() - startedAt, reason: 'bad-body' }
    } catch {
      return { ok: false, ms: Date.now() - startedAt, reason: 'bad-body' }
    }
  }
  try {
    const res = await fetch(`${base()}/api/_hb`, {
      cache: 'no-store',
      signal: controller.signal,
    })
    const ms = Date.now() - startedAt
    if (!res.ok) {
      // 404：老后端没有 _hb；其余 5xx 是服务真挂了，没必要再打一次
      return res.status === 404
        ? await healthFallback()
        : { ok: false, ms, reason: 'bad-body' }
    }
    const text = (await res.text()).trim()
    if (text === 'ok') return { ok: true, ms, reason: 'ok' }
    // 200 但不是 ok（登录页/SPA 兜底/老后端）：交给 /api/health 复核
    return await healthFallback()
  } catch (e) {
    const ms = Date.now() - startedAt
    const name = (e as { name?: string })?.name || ''
    return { ok: false, ms, reason: name === 'AbortError' ? 'timeout' : 'refused' }
  } finally {
    clearTimeout(timer)
  }
}

/** 从后端是否可达判断可用（保留旧导出名；探活判据见 `probeBackend`） */
export async function ping(): Promise<boolean> {
  try {
    return (await probeBackend()).ok
  } catch {
    return false
  }
}

/**
 * 导入外部 CatVod 配置（`POST /api/config/import`）。
 *
 * 超时给到 120s：那份配置本身要下载、里面 200+ 站点还要逐个判定
 * （csp_ 类在不在本地 jar、js 源是否可接受），实测 300 站的配置要 10–30s。
 */
export interface ConfigSkippedSite {
  api?: string
  key?: string
  reason?: string
}

/**
 * 导入策略。
 *
 * `replace` 整表换掉（原有行为）；`merge` 保留现有站点、把新的并进来。
 * 为什么要有后者：导入是破坏性的，用户想"再补一份配置"时原来只能整表换，
 * 自己手加的站和另一份配置独有的源全部消失，而且只有一次 .bak 可撤。
 */
export type ImportMode = 'replace' | 'merge'
/** merge 模式下的同 key 冲突处理：留现有的 / 用导入的 / 两个都要 */
export type ImportConflict = 'keep' | 'replace' | 'both'

/** diff 里展示用的最小站点形状（后端只回 key/name/api） */
export interface ConfigSiteLite {
  key: string
  name?: string
  api?: string
}

export interface ConfigImportDiff {
  toAdd: ConfigSiteLite[]
  toUpdate: ConfigSiteLite[]
  conflicts: Array<{ key: string; existing: ConfigSiteLite; incoming: ConfigSiteLite }>
  unchanged: number
  /** replace 模式下会消失的站点 key */
  removed: string[]
  total: number
  /** 导入后健康/停用状态会失效的站点 key（只在 site-health.json 里有记录时才算） */
  healthLost: string[]
  mode?: ImportMode
  onConflict?: string
}

export interface ConfigImportResult {
  ok?: boolean
  imported?: boolean
  /** true = 这是预览（dryRun），没写盘 */
  dryRun?: boolean
  mode?: ImportMode
  sites?: number
  totalSites?: number
  /** 本地站点表原始条数（含未实现的），与 diff.total 同口径 */
  existingSites?: number
  /**
   * 内置基线条数（静态注册的站）。
   *
   * 这些站不在配置文件里，**替换导入也删不掉** —— 预览时要说出来，
   * 否则用户会以为「替换 = 清空」。
   */
  builtinSites?: number
  /** 写进站点表的条数（含不可实现的）；sites 仍是"可用站数" */
  configured?: number
  /** 这份配置里 py / js 站点各多少（预览时提示运行时缺口） */
  pySites?: number
  jsSites?: number
  catSites?: number
  /** 这份配置自带的顶层 spider（dex jar），空 = 没有 */
  importedSpider?: string
  /** 本地当前的顶层 spider */
  localSpider?: string
  /** 两边顶层 spider 是否相同（两边都有且相等才为 true） */
  spiderSame?: boolean
  /** 多包：本包 id / 实际配置地址（追加后写入 _packs） */
  packId?: string
  packUrl?: string
  /** 本包自带的全局表名（只作用于它的站点） */
  packTables?: string[]
  /** 只有 class jar（JVM 可用；TV 上这些站会未生效） */
  packJvmOnly?: boolean
  /** 本包自带的直播源条数 */
  packLives?: number
  /** 本次并入中，顶层 jar 下放到站点的数量 */
  stampCount?: number
  /** 本次并入中，站点自带 jar 的数量 */
  ownJarCount?: number
  /** 配置里有、本构建加载不了的站点与原因（issue #9） */
  pendingSites?: PendingSite[]
  /** 每条外部 jar 的装载结果（ok / md5Ok / encrypted / error，issue #14/#10） */
  jars?: Array<{
    spec?: string
    name?: string
    ok?: boolean
    md5Ok?: boolean
    encrypted?: boolean
    encryptedReason?: string
    error?: string
  }>
  /**
   * JVM 的 dex→class 转换摘要。
   *
   * partial > 0 表示 d2j 非 0 退出或类级校验剔除了坏类，但产物仍可用；
   * 不能再只看 converted=1 就当完整成功（2026-12-14 20623 源）。
   */
  dex2jvm?: {
    converted?: number
    failed?: number
    partial?: number
    removedClasses?: number
    warnings?: string[]
    lastError?: string
    skipped?: string
  }
  /** 后端给的一句可行动结论（例如「已写入 100 站，当前只有 1 站可用」） */
  hint?: string
  jarsHint?: string
  skipped?: ConfigSkippedSite[]
  depot?: Array<{ url?: string; name?: string }>
  /** 当前生效的仓（多仓切换后用来打「当前」标记） */
  active?: string
  /**
   * 这次导入之后，缓存里那份多仓列表还代表不代表当前配置。
   * true = 换成了别的单仓地址，前端不该再把仓列表摆出来。
   */
  detached?: boolean
  url?: string
  msg?: string
  diff?: ConfigImportDiff
  /**
   * 四种并法各会怎样（dryRun 一次算齐）。
   *
   * 有它才能做到「读完再选策略」：切换 追加/替换/冲突策略 都从这份里取，
   * 不再重新请求（dryRun 每次都会重新抓配置，切一次就等一轮网络）。
   * 老后端没有这个字段，调用方要回退到 `diff`。
   *
   * 注意 `merge.replace` 是**冲突策略**（用导入的覆盖），与 `replace` 模式不是一回事。
   */
  plans?: {
    merge?: Partial<Record<ImportConflict, ConfigImportDiff>>
    replace?: ConfigImportDiff
  }
  /** 导入后留下的旧配置快照（供「恢复上一次配置」） */
  backup?: ConfigBackupInfo
  /**
   * 后台导入的状态（`GET /api/config/import` 返回）。
   *
   * 确认导入走后台线程：iOS 上 dex2jar 转换要 1~2 分钟，同步等响应的话
   * 客户端会先断（服务端只剩 Broken pipe）。`pending:true` 时要继续轮询。
   */
  state?: 'idle' | 'running' | 'converting' | 'done' | 'error'
  pending?: boolean
  /** 后台导入已跑了多久（毫秒），仅 running 时有 */
  elapsedMs?: number
  /** 后台导入当前阶段（读配置 / 下载并转换源 jar / 写入配置） */
  phase?: string
  /**
   * true = 站点表已落盘，源 jar 转换在后台继续（state 会先到 `converting`）。
   * 这期间直连站/原生站可用，jar 站等转换完成自动可用。
   */
  deferred?: boolean
  /**
   * true = 已有一个后台任务在跑，这次请求没有启动新任务。
   *
   * <p>读取/导入共用一条后台通道：上一次请求被客户端断开但服务端还在跑时，
   * 再点一次会拿到这个标记。调用方应当提示"稍等再试"，不能把旧任务的结果
   * 当成这次的结果。
   */
  already?: boolean
}

/** 导入前的配置快照。`exists:false` 表示没有可回滚的版本。 */
export interface ConfigBackupInfo {
  exists: boolean
  /** 备份时间（毫秒） */
  at?: number
  bytes?: number
  /** 备份里有多少站 */
  sites?: number
}

/** 多仓索引里的一个仓，含"我们能不能用"的判断结果。 */
export interface DepotEntry {
  name: string
  url: string
  /**
   * 拉取 + 解析成功。
   * 缓存里由"直接导入索引"生成的条目没有探测数据 → `undefined`（未知）。
   */
  ok?: boolean
  error?: string
  /** true = 探测超时（仓可能只是慢，不是坏） */
  timeout?: boolean
  /** 配置里的站点总数 */
  sites?: number
  /** 其中 csp_ 类的数量 */
  csp?: number
  /** csp_ 里我们的 jar 有对应类的数量 —— 决定"导入后真能用几站" */
  inJar?: number
  /**
   * false = 本机没有内置 jar，inJar 是"未知"而不是 0（issue #9）。
   * UI 不能把它算进"能用几站"，也不能显示成 0。
   */
  jarKnown?: boolean
  /** 苹果CMS 直连站（type=1），不需要 jar */
  direct?: number
  /**
   * true = 该仓自带顶层源包（`spider`/`spiderJvm`）。
   *
   * 多仓里每个仓的站点通常只在自己那份 jar 里，而 `inJar` 是拿**本机当前**
   * 的 jar 算的 —— 于是「饭太硬 / 王二小」这类仓会显示成"只能用很少几站"，
   * 读起来像仓坏了。有这个标记时，提示要说明"切过去会换源包"。
   */
  ownSpider?: boolean
  /** 给人看的一句话结论（短，放一颗胶囊里） */
  hint?: string
  /**
   * 探测时算出的"这个仓导进去真能加载几站"。
   *
   * <p>以前前端自己拿 `inJar + direct` 重算，`jarKnown === false` 时又会
   * 把整条判成"未知"涂成灰色 —— 同一行时灰时绿（2026-12-14 用户报障）。
   * 现在数字由后端算一次，前端只按它定色调。
   */
  usable?: number
  /** 需要补的一句话：缺哪个运行时、要换源包（单独一行小字，不塞进胶囊） */
  evidence?: string
  /** 这条结论探测后运行时变过：数字是旧口径（前端在「重新探测」旁统一提示一次） */
  staleRuntime?: boolean
  /** 上面那句的完整理由（放在 title 里，不占行宽） */
  hintDetail?: string
  /** 该仓自己也是多仓索引时，内含几个子仓 */
  nested?: number
}

export interface ConfigDepotResult {
  ok?: boolean
  /** true = 这个地址是单仓配置，不是多仓索引（后端原样返回一条探测结果） */
  single?: boolean
  entries?: DepotEntry[]
  msg?: string
  /** 索引地址（探测/导入时记录，GET 缓存返回） */
  index?: string
  /** 当前生效的仓 url */
  active?: string
  /** 上次探测时间（毫秒）；0 = 只有仓列表、还没探测过 */
  probedAt?: number
  /** 缓存超过 24h（列表还在，但建议刷新） */
  stale?: boolean
  /**
   * 缓存里的仓列表已经不代表当前配置（用户后来导入了别的源）。
   * 前端据此不摆出仓列表；重新探测会清掉它。
   */
  detached?: boolean
  /** 探测之后运行时/源包变了：列表数字是旧口径，提示重新探测一次 */
  runtimeChanged?: boolean
  /** 缓存是旧口径（条目没有 usable），数字判不了色调，提示重新探测 */
  legacy?: boolean
  /** GET 时：是否命中本地缓存 */
  cached?: boolean
}

/** 配置导入的 GitHub 加速前缀（仅 configImport 渠道启用时非空） */
function configProxies(): string[] {
  try {
    return enabledProxyPrefixes(getPrefs().gitAccel, 'configImport')
  } catch {
    return []
  }
}

export async function importConfig(
  url: string,
  opts: {
    mode?: ImportMode
    onConflict?: ImportConflict
    dryRun?: boolean
    /** 用导入配置的顶层 spider 覆盖本地（源包迁移时必须为 true） */
    replaceSpider?: boolean
    /**
     * replace 模式下连 parses / rules / hosts / doh / headers / ads / proxy / flags
     * 一起换成导入配置里的。默认 false（保留本地手改）。lives 永不在此列。
     */
    replaceTables?: boolean
    /**
     * true = 后台导入：服务端立刻回 202 `{ok, pending:true}`，真正写入在后台
     * 线程里跑，结果用 {@link getImportJobState} 轮询。
     *
     * 只对确认导入有意义（dryRun 预览不转换 jar，本来就快）。
     */
    background?: boolean
  } = {},
): Promise<ConfigImportResult> {
  return request<ConfigImportResult>('/api/config/import', {
    method: 'POST',
    body: {
      url,
      mode: opts.mode || 'replace',
      onConflict: opts.onConflict || 'keep',
      dryRun: !!opts.dryRun,
      proxies: configProxies(),
      replaceSpider: !!opts.replaceSpider,
      replaceTables: !!opts.replaceTables,
      background: !!opts.background,
    },
    timeout: 120_000,
  })
}

/**
 * 后台导入的进度/结果（`GET /api/config/import`）。
 *
 * 与 {@link getLastConfigImport} 的区别：这个**不吞异常** —— 轮询循环要靠
 * 「这次请求失败」来决定是否下一轮重试，把错误变成 `{imported:false}`
 * 会让循环误以为导入没发生。
 */
export async function getImportJobState(): Promise<ConfigImportResult> {
  /*
   * ?job=1 = 取"后台任务的结果"：预览任务的结果存在 lastJobResult，
   * 与 lastImport（上次导入摘要）分开存 —— 不带这个参数时后端仍回摘要。
   * 老后端忽略未知查询参数，行为不变。
   */
  return request<ConfigImportResult>('/api/config/import?job=1', { timeout: 20_000 })
}

// ---------------------------------------------------------------- 出站体检（egress）

/** 一个被探活/被观测到的出站目标。 */
export interface EgressTarget {
  host: string
  port: number
  /** 探活结果：true=TCP 连得上 */
  ok?: boolean
  /**
   * 分类：ok / timeout / refused / dns / unreachable / tls / socket / other。
   * **timeout 最值得提示**：连接被静默丢弃，典型是防火墙/运营商拦出站。
   */
  kind?: string
  ms?: number
  detail?: string
  /** 谁在用这个 host:port（站点名 / 直播源名） */
  refs?: string[]
  /** 来源：api / ext / pool / live / jar。ext/pool 才可能带非常规端口。 */
  source?: string
  /** 来源站点 key（可归因时） */
  site?: string
}

/** 运行时失败画像（不是探活，是被动记录的真实失败）。 */
export interface EgressObserved {
  host: string
  port: number
  kind: string
  detail?: string
  count: number
  firstAt?: number
  lastAt?: number
  refs?: string[]
}

/** ext 指向的域名池解析结果（当前值 vs 上次记录）。 */
export interface EgressPool {
  url: string
  base: string
  host: string
  port: number
  site?: string
  prevBase?: string
  changed?: boolean
  at?: number
}

export interface EgressAuditResult {
  ok?: boolean
  generatedAt?: number
  total?: number
  okCount?: number
  timeoutCount?: number
  refusedCount?: number
  dnsCount?: number
  otherCount?: number
  targets?: EgressTarget[]
  pools?: EgressPool[]
}

export interface EgressReport {
  ok?: boolean
  observed?: EgressObserved[]
  pools?: EgressPool[]
  lastAudit?: EgressAuditResult | null
  lastSourceCheck?: SourceUpdateResult | null
}

/** 逐站扫描的单站结果（home/detail）。 */
export interface EgressScanSite {
  key: string
  ok: boolean
  ms?: number
  count?: number
  detail?: number
  error?: string
}

export interface EgressScanResult {
  ok?: boolean
  generatedAt?: number
  total?: number
  okCount?: number
  deep?: boolean
  observeAvailable?: boolean
  sites?: EgressScanSite[]
  observed?: Array<{ host: string; port: number; state?: string; count: number }>
  msg?: string
}

/** 上游配置与本地配置的差异（只检查、不落盘）。 */
export interface SourceUpdateChange {
  key: string
  before: string
  after: string
}

export interface SourceUpdateResult {
  ok?: boolean
  url?: string
  checkedAt?: number
  updateAvailable?: boolean
  added?: number
  removed?: number
  extChanges?: SourceUpdateChange[]
  apiChanges?: SourceUpdateChange[]
  jarChanges?: SourceUpdateChange[]
  spiderChanged?: boolean
  oldSites?: number
  newSites?: number
  msg?: string
}

/**
 * 对当前配置里的站点/直播源端口做 TCP 探活。
 *
 * 结果里的 timeout = 连接被静默丢弃，最可能是部署机（飞牛）防火墙拦了**出站**，
 * UI 据此给出"放行哪些端口"的可行动提示。只探配置里写明的 host:port，
 * 不接收任意目标，避免变成端口扫描器。
 *
 * `resolvePools`：额外 GET ext 指向的域名池，把池子第一行的真实 host:port
 * 也纳入探活（肥猫这类源的非常规端口只在这里出现）。
 */
export async function auditEgress(
  opts: { resolvePools?: boolean } = {},
): Promise<EgressAuditResult> {
  return request<EgressAuditResult>('/api/egress/audit', {
    method: 'POST',
    body: { resolvePools: opts.resolvePools !== false },
    timeout: 40_000,
  })
}

/** 读运行时失败画像 + 最近一次体检结果。 */
export async function fetchEgressReport(): Promise<EgressReport> {
  return request<EgressReport>('/api/egress', { timeout: 15_000 })
}

/**
 * 深度扫描：逐站触发 home（可选 detail），同时观测进程真实出站连接。
 *
 * 慢（每站最多 timeoutMs），只由用户手动触发；结果只承诺端口并集。
 */
export async function scanEgress(
  opts: { actions?: Array<'home' | 'detail'>; limit?: number; timeoutMs?: number } = {},
): Promise<EgressScanResult> {
  return request<EgressScanResult>('/api/egress/scan', {
    method: 'POST',
    body: {
      actions: opts.actions || ['home'],
      limit: opts.limit ?? 40,
      timeoutMs: opts.timeoutMs ?? 8_000,
      observe: true,
    },
    timeout: 240_000,
  })
}

/** 清掉 Spider 实例缓存：下次请求重新 init，重拉 ext 指向的域名池。 */
export async function refreshSource(): Promise<{
  ok?: boolean
  cleared?: number
  searchCleared?: number
  msg?: string
}> {
  return request<{
    ok?: boolean
    cleared?: number
    searchCleared?: number
    msg?: string
  }>('/api/source/refresh', { method: 'POST', body: {}, timeout: 20_000 })
}

/** 用导入来源 URL 重拉配置，diff ext/jar/站点；只检查不应用。 */
export async function checkSourceUpdate(): Promise<SourceUpdateResult> {
  return request<SourceUpdateResult>('/api/source/check-update', {
    timeout: 30_000,
  })
}

// ---------------------------------------------------------------- 直播源（config.lives）

/** config.lives 里的一条直播源。 */
export interface LiveSource {
  name: string
  url: string
}

/**
 * 直播源的增删查（`/api/lives`）。
 *
 * 独立于站点配置：直播源的生命周期和点播站点完全不同（m3u 每天变），
 * 原来只能靠"导入整份配置"才能改它，代价是站点表被整张换掉。
 */
export async function fetchLives(): Promise<{
  ok?: boolean
  lives: LiveSource[]
  /**
   * 还没被删的内置源 URL 列表（设置页据此给条目打「内置」标签）。
   *
   * ★ 早期后端返回 boolean（那时只有一条内置源）；现在是数组 ——
   *   内置源有两条（Guovin / iptv-org），用户可能只删其中一条。
   *   旧后端返回 true 时按"没有可用内置源"处理（只是不显示标签，
   *   功能本身不受影响）。
   */
  builtin: string[]
}> {
  const r = await request<{ ok?: boolean; lives?: LiveSource[]; builtin?: unknown }>(
    '/api/lives',
    { timeout: 15_000 },
  )
  const b = r?.builtin
  return {
    ok: r?.ok,
    lives: r?.lives || [],
    builtin: Array.isArray(b) ? (b as string[]) : [],
  }
}

/**
 * 恢复内置直播源：清掉逐条禁用标记，被删的内置源重新补回列表。
 *
 * 内置源可以逐条删（删了不复活），但删错时不该逼用户去记
 * `guovin.github.io/iptv-api/result.m3u` 这种地址再手输一遍。
 */
export async function resetBuiltinLives(): Promise<{ ok?: boolean; builtin: string[] }> {
  const r = await request<{ ok?: boolean; builtin?: unknown }>('/api/lives', {
    method: 'POST',
    body: { resetBuiltin: true },
    timeout: 15_000,
  })
  return { ok: r?.ok, builtin: Array.isArray(r?.builtin) ? (r!.builtin as string[]) : [] }
}

export async function addLiveSource(input: {
  name?: string
  url: string
  /** true = 先真拉一遍解析，不出频道就不保存 */
  verify?: boolean
}): Promise<{
  ok?: boolean
  lives?: LiveSource[]
  msg?: string
  duplicate?: boolean
  verified?: boolean
  channels?: number
}> {
  return request('/api/lives', { method: 'POST', body: input, timeout: 45_000 })
}

export async function removeLiveSource(url: string): Promise<{
  ok?: boolean
  lives?: LiveSource[]
  removed?: number
  msg?: string
}> {
  return request('/api/lives', { method: 'DELETE', body: { url }, timeout: 20_000 })
}

/**
 * 探测多仓索引：列出每个仓能否使用、导入后真正能加载多少站。
 *
 * ★ 只读：不写配置文件、不动运行时站点表。用户挑好之后才调 importConfig。
 *   这也是它存在的理由之一——不能为了"看看有哪些仓"就把现有配置冲掉。
 */
export async function probeConfigDepot(url: string): Promise<ConfigDepotResult> {
  return request<ConfigDepotResult>('/api/config/depot', {
    method: 'POST',
    body: { url, proxies: configProxies() },
    timeout: 150_000,
  })
}

/**
 * 读多仓缓存（不探测）：重启后设置页仍能列出已知仓库并一键切换。
 * `cached=false` 表示还没有缓存（从没探测/导入过索引）。
 */
export async function getCachedDepot(): Promise<ConfigDepotResult> {
  return request<ConfigDepotResult>('/api/config/depot', { timeout: 10_000 })
}

/** 一条导入历史：哪个地址、什么时候、导进来几站。 */
export interface ConfigHistoryEntry {
  url: string
  /** 导入时间（毫秒） */
  at?: number
  /** 当次可用站数 */
  sites?: number
  /** 当次配置里的总站数 */
  total?: number
  /** merge / replace */
  mode?: string
  /** 这条是不是当前生效的配置（后端按 _activeUrl 判定） */
  active?: boolean
}

/**
 * 读导入历史（最近成功导入过的配置地址，最多 20 条）。
 *
 * 为什么要有：输入框里只有"最后粘贴的那一条"，多仓切仓/换源之后想回到
 * 上一条地址就得重新找。历史由后端落盘（config.import.history.json），
 * 重启后仍在，不依赖本机的 localStorage。
 */
export async function getConfigHistory(): Promise<{ entries: ConfigHistoryEntry[] }> {
  try {
    const r = await request<{ entries?: ConfigHistoryEntry[] }>('/api/config/history', {
      timeout: 10_000,
    })
    return { entries: r.entries || [] }
  } catch {
    // 老后端没有这个端点：当成"没有历史"，不影响导入
    return { entries: [] }
  }
}

/**
 * 删除一条导入历史（2026-12-07 用户反馈：历史面板没有删除入口）。
 *
 * 只删 config.import.history.json 里的记录，不碰当前配置/备份。
 * 老后端没有 DELETE → 404/501：返回 removed=0，调用方提示即可。
 */
export async function deleteConfigHistory(
  url: string,
): Promise<{ removed?: number; entries?: ConfigHistoryEntry[]; msg?: string }> {
  return request<{ removed?: number; entries?: ConfigHistoryEntry[]; msg?: string }>(
    `/api/config/history?url=${encodeURIComponent(url)}`,
    { method: 'DELETE', timeout: 15_000 },
  )
}

/**
 * 从当前配置里移除一个站点（后端会先备份再写盘重建）。
 *
 * 只能删配置文件里真实存在的站；内置站（不在 config.sites.json）返回 404。
 * 多实例 key（`Bili#2`）按 base key 删整站。
 */
export async function removeConfigSite(
  key: string,
): Promise<{ ok?: boolean; removed?: number; sites?: number }> {
  return request<{ ok?: boolean; removed?: number; sites?: number }>('/api/config/site/remove', {
    method: 'POST',
    body: { key },
    timeout: 60_000,
  })
}

/** 多包：已并入的源包清单（基础包 + 追加包）。 */
export interface ConfigPackInfo {
  id: string
  name: string
  url: string
  order: number
  sites: number
  jvmOnly?: boolean
  tables?: number
}

export async function fetchConfigPacks(): Promise<{
  ok?: boolean
  base: ConfigPackInfo
  packs: ConfigPackInfo[]
}> {
  return request('/api/config/packs', { timeout: 15_000 })
}

/** 卸载一个追加包：删它的站点 + `_packs` 条目（基础包不能卸载）。 */
export async function removeConfigPack(id: string): Promise<{
  ok?: boolean
  removed?: number
  sites?: number
  msg?: string
}> {
  return request('/api/config/packs/remove', {
    method: 'POST',
    body: { id },
    timeout: 60_000,
  })
}

/**
 * 导出配置。`pack` 空 = 完整多包；`base` = 基础包；其它 = 追加包 id。
 * 单包导出会把该包自己的表/spider 顶到顶层，外部壳可直接用。
 */
export async function exportConfig(pack = ''): Promise<Record<string, unknown>> {
  const q = pack ? `?pack=${encodeURIComponent(pack)}` : ''
  return request(`/api/config/export${q}`, { timeout: 30_000 })
}

/** 查导入前的配置快照。 */export async function getConfigBackup(): Promise<{ backup: ConfigBackupInfo }> {
  try {
    return await request<{ backup: ConfigBackupInfo }>('/api/config/backup', { timeout: 15_000 })
  } catch {
    return { backup: { exists: false } }
  }
}

/** 用备份覆盖回当前配置（撤销上一次导入）。 */
export async function restoreConfigBackup(): Promise<{
  ok?: boolean
  sites?: number
  backup?: ConfigBackupInfo
  msg?: string
}> {
  return request('/api/config/backup', { method: 'POST', body: {}, timeout: 60_000 })
}

/** 丢弃备份（确认新配置没问题了）。 */
export async function discardConfigBackup(): Promise<{ ok?: boolean; removed?: boolean }> {
  return request('/api/config/backup', { method: 'DELETE', timeout: 20_000 })
}

/** 最近一次导入的摘要（`GET` 同一路径）；没导入过时 `imported:false`。 */
export async function getLastConfigImport(): Promise<ConfigImportResult> {
  try {
    return await request<ConfigImportResult>('/api/config/import', { timeout: 15_000 })
  } catch {
    return { imported: false }
  }
}

/** 解析 vod_play_url / vod_play_from 为线路结构 */
export function parsePlayLines(
  from: string,
  url: string,
): Array<{ name: string; episodes: Array<{ name: string; url: string }> }> {
  if (!from || !url) return []
  const froms = from.split('$$$')
  const groups = url.split('$$$')
  return froms.map((name, i) => {
    const raw = groups[i] || ''
    const episodes = raw
      .split('#')
      .filter(Boolean)
      .map((item) => {
        const idx = item.indexOf('$')
        if (idx < 0) return { name: item, url: item }
        return { name: item.slice(0, idx), url: item.slice(idx + 1) }
      })
    return { name, episodes }
  })
}
