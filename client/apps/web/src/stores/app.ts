import { defineStore } from 'pinia'
import { fetchSites, isDesktop, ping } from '@/api'
import { currentShell, isIosShell } from '@/compat/shell'
import type { BackendProvider, TvBackendMode } from '@/utils/backendProfile'
import { currentBackendProfile } from '@/utils/backendProfile'
import { backendErrorText } from '@/utils/backendError'
import { bootMask } from '@/utils/bootMask'
import type { Site } from '@/api/types'

/**
 * 桌面端冷启动时后端可能还没 bind 端口：先重试几次再报错。
 *
 * <p>踩过（2026-11-09）：插件 autostart 线程与页面首轮 ping 之间有 ~1–2 秒
 * 竞态。手填了回环地址时 `initBackend()` 以前会立刻返回，`store.boot()` 随即
 * ping 一个还没监听的端口 → 首页闪「后端未连接」，用户要点两次重试才进。
 * 这里多给 3 次机会（400ms 间隔，总约 1.2 秒），覆盖正常的 JVM 启动窗口。
 *
 * <p><b>iOS 也要重试</b>（2026-11-24）：iOS 的宿主是进程内的 JVM 线程，导入源包时
 * dex2jar 会把它压住几十秒 —— 从设置页返回首页正好赶上，ping 超时就会被报成
 * 「连不上后端」，用户以为整个后端挂了（真机实测报障）。给 3 次 × 1.2 秒，
 * 转换还在跑时先等一等，别急着下结论。
 */
async function pingWithStartupRetry(): Promise<boolean> {
  const attempts = isDesktop() || isIosShell() ? 4 : 1
  const gap = isIosShell() ? 1200 : 400
  for (let i = 0; i < attempts; i++) {
    try {
      if (await ping()) return true
    } catch {
      // 网络层错误（Failed to fetch）与「返回 false」同等对待，继续重试
    }
    if (i < attempts - 1) await new Promise((r) => setTimeout(r, gap))
  }
  return false
}

/**
 * 后端状态机（2026-11-30）。
 *
 * - `boot`：首屏还在探活（配合 App 的启动宽限）
 * - `starting`：已知有人在启动后端（TV bootstrap / PC 插件 / 宽限期）
 * - `online`：health + sites 都拿到了
 * - `degraded`：后端活着，但站点表拿不到（接口/代理层问题）
 * - `offline`：连不上
 *
 * `error` 只放**用户文案**（`utils/backendError.ts`），原始异常放 `detail`。
 * 旧代码把 `e.message` 直接塞进 `error`，于是 `Failed to fetch` 被贴到首页。
 */
export type BackendPhase = 'boot' | 'starting' | 'online' | 'degraded' | 'offline'

interface State {
  sites: Site[]
  current: string
  online: boolean
  loading: boolean
  error: string
  phase: BackendPhase
  provider: BackendProvider
  /** 生效地址（同源为空串） */
  backendBase: string
  /** TV 原生记录的形态：local / remote / paused */
  mode: TvBackendMode
  gatewayRunning: boolean | null
  gatewayRetryCount: number
  /** TV 原生 bootstrap/ensure 的 message */
  nativeMessage: string
  /** 原始错误（诊断用；不直接上屏） */
  detail: string
  /** 启动宽限截止时间：在此之前失败显示 starting 而不是 offline */
  graceUntil: number
  /** PC 插件是否已安装（错误卡据此给安装引导） */
  pluginInstalled: boolean
}

function emit(name: string) {
  try {
    window.dispatchEvent(new CustomEvent(name))
  } catch {
    /* 非浏览器环境（测试）忽略 */
  }
}

export const useAppStore = defineStore('app', {
  state: (): State => ({
    sites: [],
    current: localStorage.getItem('meow.site') || '',
    online: false,
    loading: false,
    error: '',
    phase: 'boot',
    provider: 'same-origin',
    backendBase: '',
    mode: '',
    gatewayRunning: null,
    gatewayRetryCount: 0,
    nativeMessage: '',
    detail: '',
    graceUntil: 0,
    pluginInstalled: true,
  }),

  getters: {
    /** 有 ext 的站点优先展示（通常可用性更好）；豆瓣固定第一，追加包按顺序 */
    sortedSites(state): Site[] {
      return [...state.sites].sort((a, b) => {
        /*
         * 内置豆瓣固定第一（用户 2026-12-08 口径）：它是唯一不依赖源包的基础入口，
         * 不参与包排序/健康沉底，保证任何时候都在下拉最上面。
         */
        if (a.key === 'Douban' && b.key !== 'Douban') return -1
        if (b.key === 'Douban' && a.key !== 'Douban') return 1
        /*
         * 内置源（红果）固定紧跟豆瓣排第二（用户 2026-12-18 口径）：
         * 不参与包排序/健康沉底，导入再多源也保证下拉里 豆瓣→红果→其他。
         */
        const aBuiltin = a.api?.startsWith('builtin:') || a.key === '红果'
        const bBuiltin = b.api?.startsWith('builtin:') || b.key === '红果'
        if (aBuiltin !== bBuiltin) return aBuiltin ? -1 : 1
        /*
         * 多包：基础包（无 packOrder）在前，追加包按追加顺序（1、2…）；
         * 同包内再按健康/ext/名称排。
         */
        const ap = a.packOrder ?? 0
        const bp = b.packOrder ?? 0
        if (ap !== bp) return ap - bp
        // 被跳过的源沉到底：自动降级与手动停用都是"当前不参与聚合"的状态，
        // 只认 degraded 会让手动停用的源仍混在可用源里（用户以为它还在用）
        const ad = a.health?.degraded || a.health?.disabled ? 1 : 0
        const bd = b.health?.degraded || b.health?.disabled ? 1 : 0
        if (ad !== bd) return ad - bd
        const ae = a.ext ? 1 : 0
        const be = b.ext ? 1 : 0
        if (ae !== be) return be - ae
        return a.name.localeCompare(b.name, 'zh-CN')
      })
    },
    currentSite(state): Site | undefined {
      return state.sites.find((s) => s.key === state.current)
    },
    /** 首页是否该渲染内容（starting/boot 走骨架，offline 让位给错误卡） */
    contentReady(state): boolean {
      return state.online
    },
  },

  actions: {
    /** 由恢复调度器写入：形态 / 地址 / TV 原生状态 */
    setBackendProfile(p: {
      provider: BackendProvider
      base: string
      mode?: TvBackendMode
      gatewayRunning?: boolean | null
      gatewayRetryCount?: number
      nativeMessage?: string
    }) {
      this.provider = p.provider
      this.backendBase = p.base
      if (p.mode !== undefined) this.mode = p.mode
      if (p.gatewayRunning !== undefined) this.gatewayRunning = p.gatewayRunning
      if (p.gatewayRetryCount !== undefined) this.gatewayRetryCount = p.gatewayRetryCount
      if (p.nativeMessage !== undefined) this.nativeMessage = p.nativeMessage
    },

    /** 设置启动宽限（毫秒）。宽限内失败显示 starting，不弹大红卡片。 */
    beginGrace(ms: number) {
      this.graceUntil = Math.max(this.graceUntil, Date.now() + Math.max(0, ms))
    },

    /** 进入「已知有人在启动」态（TV bootstrap / 原生 ensure） */
    markStarting(reason = '', graceMs = 0) {
      this.online = false
      this.phase = 'starting'
      this.error = reason
      if (graceMs > 0) this.beginGrace(graceMs)
    },

    /** 只更新离线原因，不切换 phase（静默重试不得清空/闪烁卡片） */
    markOffline(detail = '') {
      this.online = false
      if (detail) this.detail = detail
      this.applyOfflinePhase()
    },

    applyOfflinePhase() {
      this.phase = Date.now() < this.graceUntil ? 'starting' : 'offline'
      this.error = backendErrorText({
        provider: this.provider,
        shell: currentShell(),
        base: this.backendBase,
        mode: this.mode,
        detail: this.detail,
        nativeMessage: this.nativeMessage,
        pluginInstalled: this.pluginInstalled,
      })
    },

    /**
     * 探活 + 拉站点表。
     *
     * `silent`：恢复调度器的周期重试用它 —— **不能清空 error/phase**，否则
     * 离线大卡每 5 秒消失又出现（旧实现的闪烁根因）。成功/失败只按结果写状态。
     */
    async boot(opts: { silent?: boolean } = {}) {
      const silent = opts.silent === true
      // 每次 boot 都重算形态：设置页改地址/启停插件后直接调 boot，不依赖调度器先刷新
      const profile = currentBackendProfile(this.mode)
      this.provider = profile.provider
      this.backendBase = profile.base

      if (!silent) {
        this.phase = 'boot'
        this.error = ''
        this.detail = ''
      }
      this.loading = !silent
      // 非静默 boot（首屏 / 设置页改地址后的重连）超过 150ms 才显示数据遮罩；
      // 品牌层在场时它只更新文案，不抢层。
      if (!silent) bootMask.showData('正在连接后端…')
      const wasOnline = this.online
      let probeOk = false
      try {
        probeOk = await pingWithStartupRetry()
        if (!probeOk) {
          this.online = false
          this.detail = this.detail || 'probe failed'
          this.applyOfflinePhase()
          return
        }
        const sites = await fetchSites()
        this.sites = sites
        if (!this.current || !this.sites.some((s) => s.key === this.current)) {
          this.current = this.sites[0]?.key || ''
        }
        this.online = true
        this.phase = 'online'
        this.error = ''
        this.detail = ''
        this.nativeMessage = ''
        if (!wasOnline) emit('meow:backend-online')
      } catch (e: any) {
        const detail = String(e?.message || e || '')
        this.detail = detail
        if (probeOk) {
          /*
           * health 通了但站点表失败：后端活着，问题在接口/代理层。
           * 不能报「连不上后端」——设置页会显示「已连接」，两处必须一致。
           */
          this.online = true
          this.phase = 'degraded'
          this.error = '已连接后端，但站点表读取失败。点刷新重试。'
          if (!wasOnline) emit('meow:backend-online')
        } else {
          this.online = false
          this.applyOfflinePhase()
        }
      } finally {
        this.loading = false
        if (!silent) bootMask.hideData()
        if (!this.online && wasOnline) emit('meow:backend-offline')
      }
    },

    /** 只刷新站点表（含健康标记），不重跑 ping，用于打开"站点明细"时取最新状态 */
    async refreshSites() {
      try {
        this.sites = await fetchSites()
      } catch {
        /* 刷新失败保留旧列表，不打断设置页 */
      }
    },

    setCurrent(key: string) {
      this.current = key
      localStorage.setItem('meow.site', key)
    },
  },
})
