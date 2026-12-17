/**
 * 开发期「壳身份」覆盖（仅 `import.meta.env.DEV`）。
 *
 * 身份规范见 `site/docs/dev/device-adaptive.md` §1.1：
 * 唯一出口是 `html[data-shell]`，由 `compat/deviceProfile.ts` 开机写入，
 * 业务只读 `currentShell()`。**不允许**在运行中改身份，也不允许业务自己再判 UA。
 *
 * 这里只做一件事：把开发者选的身份写进 localStorage，
 * `deviceProfile.write()` 启动时优先采用它；切换后必须 reload。
 *
 * `tauri` 在浏览器里没有真实 IPC，所以额外装一个最小 Tauri 桩：
 * 只实现启动链路用到的 `boot_info`（返回空插件），避免 initBackend 空转 60 秒。
 */
import type { Shell } from './shell'

const SHELL_KEY = 'meow.dev.shell'
const PLATFORM_KEY = 'meow.dev.platform'

export type DevIdentity = 'auto' | 'web' | 'pc' | 'macos' | 'tv' | 'ios' | 'fnos'

/** 当前覆盖的壳（没有覆盖返回 null） */
export function devShellOverride(): Shell | null {
  if (!import.meta.env.DEV) return null
  try {
    const v = localStorage.getItem(SHELL_KEY)
    if (v === 'web' || v === 'tauri' || v === 'tv' || v === 'ios' || v === 'fpk') return v
  } catch {
    /* 隐私模式 */
  }
  return null
}

/** 当前覆盖的平台（只用于桌面端区分 Windows / macOS） */
export function devPlatformOverride(): 'windows-x64' | 'darwin-arm64' | null {
  if (!import.meta.env.DEV) return null
  try {
    const v = localStorage.getItem(PLATFORM_KEY)
    if (v === 'windows-x64') return 'windows-x64'
    if (v === 'darwin-arm64') return 'darwin-arm64'
  } catch {
    /* 隐私模式 */
  }
  return null
}

/** 把覆盖还原成 UI 选项（用于下拉回显） */
export function devIdentityChoice(): DevIdentity {
  if (!import.meta.env.DEV) return 'auto'
  const shell = devShellOverride()
  if (shell === 'tv') return 'tv'
  if (shell === 'ios') return 'ios'
  if (shell === 'fpk') return 'fnos'
  if (shell === 'web') return 'web'
  if (shell === 'tauri') return devPlatformOverride() === 'darwin-arm64' ? 'macos' : 'pc'
  return 'auto'
}

/** 写入/清除覆盖；调用方负责 reload */
export function setDevIdentity(id: DevIdentity): void {
  if (!import.meta.env.DEV) return
  try {
    if (id === 'auto') {
      localStorage.removeItem(SHELL_KEY)
      localStorage.removeItem(PLATFORM_KEY)
      return
    }
    const shell: Record<Exclude<DevIdentity, 'auto'>, string> = {
      web: 'web',
      pc: 'tauri',
      macos: 'tauri',
      tv: 'tv',
      ios: 'ios',
      fnos: 'fpk',
    }
    localStorage.setItem(SHELL_KEY, shell[id])
    if (id === 'macos') localStorage.setItem(PLATFORM_KEY, 'darwin-arm64')
    else if (id === 'pc') localStorage.setItem(PLATFORM_KEY, 'windows-x64')
    else localStorage.removeItem(PLATFORM_KEY)
  } catch {
    /* 隐私模式：忽略 */
  }
}

/**
 * 浏览器里模拟 tauri 壳时的最小 IPC 桩。
 *
 * 只实现启动必需的 `boot_info`：返回空插件列表，initBackend 会立刻返回，
 * 不会卡在「正在启动后端…」。其它命令一律抛错，让调用方按失败处理。
 */
export function installDevTauriStub(): void {
  if (!import.meta.env.DEV) return
  if (devShellOverride() !== 'tauri') return
  const w = window as unknown as {
    __TAURI_INTERNALS__?: { invoke?: (cmd: string, args?: unknown) => Promise<unknown> }
  }
  if (w.__TAURI_INTERNALS__) return
  w.__TAURI_INTERNALS__ = {
    invoke: async (cmd: string) => {
      if (cmd === 'boot_info') {
        return {
          platform: devPlatformOverride() ?? 'windows-x64',
          backend_base: null,
          plugins: [],
          ok: true,
          fatal_reason: null,
          app_version: 'dev',
        }
      }
      if (cmd === 'plugin_progress') return null
      if (cmd === 'desktop_open_url') return null
      throw new Error(`dev shell: 未模拟的 Tauri 命令 ${cmd}`)
    },
  }
}

/**
 * 浏览器里模拟 iOS 壳时的最小桥。
 *
 * 真机 iOS 壳会注入 `setApiBackend`，设置页据此显示“可连外部后端”和
 * 扫描入口；浏览器里没有 WKWebView 桥，补这个桩让模拟 iOS 与真机一致。
 *
 * 端内默认地址用当前页面地址：dev 页面在 5173，`/api` 由 Vite 代理到
 * 本机后端；用户填外部地址后，和真机一样 reload 让桥改写 apiBase。
 */
const IOS_DEV_API_KEY = 'meow.dev.iosApiBackend'

export function installDevIosStub(): void {
  if (!import.meta.env.DEV) return
  if (devShellOverride() !== 'ios') return
  const w = window as unknown as {
    meowIos?: Record<string, unknown> & {
      setApiBackend?: (u: string) => boolean
    }
  }
  if (w.meowIos) return
  let saved = ''
  try {
    saved = localStorage.getItem(IOS_DEV_API_KEY) || ''
  } catch {
    /* 隐私模式 */
  }
  w.meowIos = {
    platform: 'ios',
    version: 'dev',
    build: 'dev',
    runtime: '模拟 iOS 桥',
    // 没有手填外部地址时走当前 dev 页面，/api 由 Vite 代理到 9979。
    apiBase: saved || location.origin,
    apiBackend: saved,
    setApiBackend(u: string) {
      try {
        const v = String(u || '').trim()
        if (v) localStorage.setItem(IOS_DEV_API_KEY, v)
        else localStorage.removeItem(IOS_DEV_API_KEY)
        return true
      } catch {
        return false
      }
    },
  }
}

/**
 * 模拟 TV 时把真实 TV 壳的 `tv-nav.js` 装进来。
 *
 * 不装的话 `data-shell='tv'` 只有样式与分区，方向键没人处理；
 * 装了以后方向键 / 确认键与电视一致（脚本是独立 IIFE，不依赖原生桥）。
 * 同时恢复鼠标指针：真实电视没有鼠标，但开发机上要靠它点下拉。
 */
export function installDevTvNav(): void {
  if (!import.meta.env.DEV) return
  if (devShellOverride() !== 'tv') return
  const style = document.createElement('style')
  style.dataset.devTv = '1'
  style.textContent = 'html[data-dev="1"], html[data-dev="1"] * { cursor: auto !important; }'
  document.head.appendChild(style)
  if ((window as unknown as { __meowTvNav?: unknown }).__meowTvNav) return
  const s = document.createElement('script')
  s.src = '/dev/tv-nav.js'
  s.dataset.devTv = '1'
  document.head.appendChild(s)
  installDevTvKeys()
}

/**
 * 浏览器里把键盘映射成 TV 遥控器动作。
 *
 * `tv-nav.js` 只暴露 `window.__meowTvNav(action)`，真实电视由原生壳调用；
 * WebView 的 keydown 不会自动进来，所以开发期补这一层。
 * 输入框内不拦截，保持可打字。
 */
function installDevTvKeys(): void {
  if ((window as unknown as { __meowDevTvKeys?: boolean }).__meowDevTvKeys) return
  ;(window as unknown as { __meowDevTvKeys?: boolean }).__meowDevTvKeys = true
  const map: Record<string, string> = {
    ArrowUp: 'up',
    ArrowDown: 'down',
    ArrowLeft: 'left',
    ArrowRight: 'right',
    Enter: 'enter',
    Escape: 'back',
  }
  window.addEventListener(
    'keydown',
    (e) => {
      const action = map[e.key]
      if (!action) return
      const t = e.target as HTMLElement | null
      if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
      const nav = (window as unknown as { __meowTvNav?: (a: string, n?: number) => unknown }).__meowTvNav
      if (typeof nav !== 'function') return
      e.preventDefault()
      nav(action, 1)
    },
    true,
  )
}
