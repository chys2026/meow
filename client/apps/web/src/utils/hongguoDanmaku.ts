/**
 * 红果播放地址到本集弹幕地址的精确派生。
 *
 * 只识别红果 CMS 门面的 /hongguo/stream，避免把腾讯、爱奇艺或其他 CMS
 * 线路误导向不存在的弹幕接口。
 */
function firstPlayUrl(rawUrl: unknown): string {
  if (typeof rawUrl === 'string') return rawUrl
  if (Array.isArray(rawUrl)) {
    for (const item of rawUrl) {
      if (typeof item === 'string' && item.trim()) return item
    }
  }
  return ''
}

export function hongguoDanmakuUrlFromPlayUrl(
  rawUrl: unknown,
  base: string = 'http://localhost/',
): string {
  const playUrl = firstPlayUrl(rawUrl)
  if (!playUrl.trim()) return ''
  try {
    let u = new URL(playUrl, base)
    if (/\/api\/proxy\/stream\/?$/.test(u.pathname)) {
      const target = u.searchParams.get('url')
      if (target) u = new URL(target, base)
    }
    if (!/\/hongguo\/stream\/?$/.test(u.pathname)) return ''
    u.pathname = u.pathname.replace(/\/stream\/?$/, '/danmaku')
    return u.toString()
  } catch {
    return ''
  }
}

export interface DirectDanmakuTarget {
  url: string
  /** hongguo 为本轮按播放地址派生；spider 为播放接口显式返回的弹幕地址。 */
  source: 'hongguo' | 'spider'
  header?: string | Record<string, string>
}

type PlayLike = {
  url?: unknown
  danmaku?: unknown
  header?: string | Record<string, string>
} | null | undefined

/**
 * 统一解析播放结果对应的精确弹幕地址。
 *
 * 红果派生地址优先于通用 `play.danmaku`，保证红果不会被旧的/通用 spider
 * 弹幕字段带到剧名或其他源；非红果播放地址仍完全回落到原有 spider 字段。
 */
export function resolveDirectDanmakuTarget(
  play: PlayLike,
  base: string = 'http://localhost/',
): DirectDanmakuTarget | null {
  if (!play) return null

  const hongguoUrl = hongguoDanmakuUrlFromPlayUrl(play.url, base)
  if (hongguoUrl) return { url: hongguoUrl, source: 'hongguo' }

  const spiderUrl = typeof play.danmaku === 'string' ? play.danmaku.trim() : ''
  if (spiderUrl) {
    return { url: spiderUrl, source: 'spider', header: play.header }
  }

  return null
}
