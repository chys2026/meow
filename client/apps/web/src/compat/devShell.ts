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
