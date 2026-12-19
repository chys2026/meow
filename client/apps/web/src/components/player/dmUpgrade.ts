/**
 * 弹幕后台补全 / 跨集沿用的纯函数（便于单测）。
 *
 * <p>为什么单独抽出来：这些判断都藏在 VideoPlayer 的异步流程里
 * （首屏、12 秒后的 fresh 检查、seek 事件、切集 watcher），
 * 直接测组件成本太高；把阈值和匹配规则抽出来，行为才有回归门禁。
 */

/** 弹幕候选的最小形状（与 `DanmakuCandidate` 兼容）。 */
export interface DanmakuCandidateLike {
  source?: string
  /** 360 候选的平台（qq/qiyi/youku…），source 固定是 "360" 时用它 */
  platform?: string
  episode?: number
  url?: string
  label?: string
}

/**
 * 候选的平台 key（归一成内置源能认的 iqiyi/tencent）。
 *
 * <p>360 候选的 `source` 恒为 "360"，真正平台在 `platform`；聚合源
 * 的 `source` 已经是 qq/iqiyi/youku。不归一的话「手选腾讯 → 下一集沿用」
 * 永远匹配不到（"360" ≠ "tencent"）。
 */
export function dmPlatformOf(c: DanmakuCandidateLike): string {
  const raw = (c.source === '360' ? c.platform : c.source) || c.platform || c.source || ''
  const s = raw.toLowerCase()
  if (s === 'qiyi' || s === 'iqiyi') return 'iqiyi'
  if (s === 'qq' || s === 'tencent') return 'tencent'
  if (s === 'imgo' || s === 'mango' || s === 'mgtv') return 'mango'
  if (s.startsWith('bilibili')) return 'bilibili'
  return s
}

/**
 * 手选弹幕源的展示名：抓取通道 + 平台名。
 *
 * <p>2026-12-19 用户反馈：手动搜索加载后来源只剩通用的「直取」，看不出是
 * 手动直连还是聚合站，也丢了平台名。这里把通道固定成「手动直连 / 聚合站」，
 * 平台名沿用上一版 v1.5.14 的展示名（如候选 label 爱爱 → 爱奇艺、腾疼 → 腾讯），
 * 不直接露后端分类短名；自动源继续走 `dmSourceLabel` 的短标签，非手选的
 * `direct` 仍显示「直取」。
 */
export function dmPickSourceLabel(label?: string, via?: string): string {
  const kind = via === 'aggregator' ? '聚合站' : via === 'direct' ? '手动直连' : ''
  const raw = (label || '').trim()
  if (!kind) return dmPlatformLabel(raw)
  const lb = dmPlatformLabel(raw)
  if (
    !lb ||
    lb === kind ||
    lb === '聚合' ||
    lb === '聚合站' ||
    lb === '弹幕聚合' ||
    lb === '直取' ||
    lb === '手动直连' ||
    lb === 'direct' ||
    lb === 'aggregator'
  ) {
    return kind
  }
  return `${kind} · ${lb}`
}

/** 平台 key / 后端分类短名的展示名（沿用 v1.5.14 的来源文案）。 */
export function dmPlatformLabel(platform?: string): string {
  const s = (platform || '').trim().toLowerCase()
  const map: Record<string, string> = {
    iqiyi: '爱奇艺',
    qiyi: '爱奇艺',
    '爱爱': '爱奇艺',
    '爱奇艺': '爱奇艺',
    tencent: '腾讯',
    qq: '腾讯',
    '腾疼': '腾讯',
    '腾讯': '腾讯',
    mango: '芒果',
    imgo: '芒果',
    mgtv: '芒果',
    '茫茫': '芒果',
    '芒果': '芒果',
    bilibili: 'B站',
    bilibili1: 'B站',
    '哔哔': 'B站',
    'b站': 'B站',
    youku: '优酷',
    '悠悠': '优酷',
    '优酷': '优酷',
    '360': '360',
    '采集站': '360',
    danmu_api: '聚合站',
    aggregator: '聚合站',
  }
  return map[s] || platform || ''
}

/**
 * 新结果是否「明显更全」。
 *
 * <p>阈值 1.2 倍与后端 `tellLaterIfBetter` 一致：几百条的差异不值得
 * 换一次来源（会让弹幕位置跳动），要换就换明显更全的。
 */
export function isBetterDanmaku(current: number, next: number, factor = 1.2): boolean {
  if (current <= 0 || next <= current) return false
  return next >= Math.ceil(current * factor)
}

/**
 * 后台补全拿到响应头后，是否可以跳过 body 下载与解析。
 *
 * <p>`X-Danmaku-Count` 是后端在响应头里给的**原始条数**（CORS 已 expose），
 * 比 `dmCount`（按片长过滤后的可用条数）大。若原始条数都不到当前的
 * 1.2 倍，过滤后的可用条数更不可能达到，直接 cancel 即可。
 *
 * <p>★ `count <= 0` 必须返回 false：header 缺失时 `Number(null)` 会得到 0，
 * 若把 0 当“更少”就会永久跳过所有升级（实测风险，不是理论问题）。
 * `fillEmpty`（当前 0 条）也必须放行，这是“从无到有”的路径。
 */
export function shouldSkipDanmakuBody(
  count: number,
  current: number,
  fillEmpty = false,
  factor = 1.2,
): boolean {
  if (!Number.isFinite(count) || count <= 0) return false
  if (fillEmpty || current <= 0) return false
  return count < Math.ceil(current * factor)
}

/**
 * 当前是否处于可以整份替换弹幕的安全点。
 *
 * <p>`currentTime < 15 秒`：刚开播，换来源用户几乎无感；
 * 或用户刚主动 seek（3 秒内）：画面本来就要跳，此时换不会显得突兀。
 * 播放中途超过 15 秒且没 seek 时绝不静默替换。
 */
export function isSafeDanmakuSwap(
  currentTime: number,
  lastSeekAt: number,
  now = Date.now(),
  paused = false,
): boolean {
  if (!Number.isFinite(currentTime)) return false
  /*
   * 2026-11-16 放宽：原来只有"开头 15 秒 / 3 秒内 seek"才算安全点。
   * 实测续播用户（从 30 分钟处继续看）永远满足不了 → 后台补全明明拿到了
   * 更全的聚合弹幕（有效 42292 vs 28046），却只能挂起等下一次主动拖动，
   * 用户感知就是"弹幕数一直不变"。
   *
   * 现在的判据：
   *   · 暂停中 —— 替换无感，最安全；
   *   · 开头 60 秒 —— "从第 1 集看/刚进这集"的主场景；
   *   · 10 秒内主动 seek —— 画面本来就要跳。
   * 播放中途（非暂停、非开头）仍不静默替换：弹幕突然变密/位置跳动的
   * 观感比"少几千条"更糟，继续走挂起（用户暂停或拖动后自动生效）。
   */
  if (paused) return true
  return currentTime < 60 || now - lastSeekAt < 10_000
}

/**
 * 后台补全用的 fresh 地址。
 *
 * <p>只在 12 秒检查时加 `fresh=1`：后端据此跳过 30 分钟缓存再抓一次。
 * 不加的话，客户端虽然绕过了 IndexedDB，拿到的仍是后端缓存里的同一份，
 * “后台补全”就永远不会生效（2026-11-09 实测踩过）。
 *
 * <p>本地缓存的 key 必须仍用**原地址**，所以这个函数只用于 fetch，
 * 不能拿返回值去读写 IndexedDB。
 */
/** 后台补全检查点（毫秒，相对首屏成功）：8/12/16/22/30 秒。 */
export const DM_UPGRADE_CHECKPOINTS = [8_000, 12_000, 16_000, 22_000, 30_000] as const

/**
 * 后台补全动作决策（纯函数，已有与 VideoPlayer 相同的输入）：
 * - 合法空/手选源/新结果不够多 → ignore
 * - 从 0 条补上或处于安全点 → apply
 * - 更全但播放中段不安全 → pending（等暂停/seek 再应用）
 */
export type DanmakuUpgradeAction = 'apply' | 'pending' | 'ignore'
export function decideDanmakuUpgrade(i: {
  empty: boolean
  hasOverride: boolean
  better: boolean
  fillEmpty: boolean
  safe: boolean
}): DanmakuUpgradeAction {
  if (i.empty || i.hasOverride) return 'ignore'
  if (!i.better && !i.fillEmpty) return 'ignore'
  return i.fillEmpty || i.safe ? 'apply' : 'pending'
}

export function freshDanmakuUrl(url: string): string {
  if (!url) return url
  return url + (url.includes('?') ? '&' : '?') + 'fresh=1'
}

/**
 * 手选源跨集沿用：在候选列表里找「同源同集」。
 *
 * <p>找的是 `dmResults`（手动搜索拿到的全剧候选），不猜 animeId；
 * 找不到就回退自动，绝不拿上一集的 URL 顶替。
 */
export function pickSameSourceCandidate<T extends DanmakuCandidateLike>(
  list: T[],
  source: string,
  episode: number,
): T | undefined {
  if (!source || !episode) return undefined
  const want = dmPlatformOf({ source })
  return list.find((r) => dmPlatformOf(r) === want && (r.episode || 0) === episode)
}

/**
 * 本剧候选缓存（切集优先解析同源，避免先放自动源再切源）。
 *
 * <p>手动搜索一次通常会拿到全剧各集候选；只把候选留在内存里时，
 * 重启 App 或换组件后切下一集就得重新搜 —— 搜索期间只能先加载自动源，
 * 等结果回来再切换（用户能看到来源闪一下）。把候选按「站点|片」落本地
 * 缓存，切集时能立刻命中同源同集，连请求都省了。
 *
 * <p>纯函数（JSON 字符串进出），便于单测；存储与过期策略由调用方决定。
 */
export interface SeriesCandidateCache {
  /** 和 DanmakuCandidate 兼容的常用字段（多余字段原样保留） */
  name?: string
  url?: string
  host?: string
  source?: string
  label?: string
  episode?: number
  part?: string
  id?: string
  platform?: string
  via?: string
}

const SERIES_CAND_MAX = 200

export function encodeSeriesCandidateCache(
  items: SeriesCandidateCache[],
  now = Date.now(),
): string {
  const clean = (items || [])
    .filter((x) => x && typeof x.url === 'string' && x.url)
    .slice(0, SERIES_CAND_MAX)
    .map((x) => ({
      name: x.name || '',
      url: x.url,
      host: x.host || '',
      source: x.source || '',
      label: x.label || '',
      episode: Number(x.episode) || 0,
      part: x.part || '',
      id: x.id || '',
      platform: x.platform || '',
      via: x.via || '',
    }))
  return JSON.stringify({ v: 1, at: now, items: clean })
}

export function decodeSeriesCandidateCache(
  raw: string | null | undefined,
  now = Date.now(),
  maxAgeMs = 7 * 24 * 3600 * 1000,
): SeriesCandidateCache[] {
  if (!raw) return []
  try {
    const obj = JSON.parse(raw) as { v?: number; at?: number; items?: unknown }
    if (!obj || obj.v !== 1 || !Array.isArray(obj.items)) return []
    const at = Number(obj.at) || 0
    if (at > 0 && now - at > maxAgeMs) return []
    return obj.items.filter(
      (x): x is SeriesCandidateCache =>
        !!x && typeof x === 'object' && typeof (x as SeriesCandidateCache).url === 'string',
    )
  } catch {
    return []
  }
}
