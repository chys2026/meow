/**
 * TV 搜索内置键盘的拼音切分 / 候选字工具。
 *
 * 只做「音节切分 + 常用字候选」：不需要联网、不依赖输入法服务，遥控器上
 * 逐字选择即可（候选字按词频排序，最多 16 个一行）。支持用 `'` 手动分词
 * （例如 fang'an / fan'gan 这种歧义切分）。
 */
import { PINYIN_CHARS } from './tvPinyinDict'

const MAX_SYLLABLE_LEN = 6
const MAX_CANDIDATES = 16
const INF = 1e9
const SYLLABLE_KEYS = Object.keys(PINYIN_CHARS)

/** 是否是完整合法的拼音音节（以精简字库的键为准） */
export function isPinyinSyllable(s: string): boolean {
  return !!s && Object.prototype.hasOwnProperty.call(PINYIN_CHARS, s)
}

/** s 是不是某个合法音节的前缀（允许用户还没打完当前音节） */
function isSyllablePrefix(s: string): boolean {
  if (!s || s.length > MAX_SYLLABLE_LEN) return false
  for (let i = 0; i < SYLLABLE_KEYS.length; i++) {
    if (SYLLABLE_KEYS[i].length >= s.length && SYLLABLE_KEYS[i].startsWith(s)) return true
  }
  return false
}

/**
 * 把一段连续拼音切分成若干完整音节，末尾允许留一个未打完的音节（返回 0.5 分）。
 * 无法切分时返回 INF。
 */
function suffixCost(s: string): number {
  if (!s) return 0
  const dp: number[] = new Array(s.length + 1).fill(INF)
  dp[0] = 0
  for (let i = 0; i < s.length; i++) {
    if (dp[i] >= INF) continue
    for (let l = 1; l <= MAX_SYLLABLE_LEN && i + l <= s.length; l++) {
      if (isPinyinSyllable(s.slice(i, i + l))) {
        dp[i + l] = Math.min(dp[i + l], dp[i] + 1)
      }
    }
  }
  let best = dp[s.length]
  if (best >= INF) {
    // 末尾未打完：留一个前缀片段（如 qingy → qing | y）
    for (let j = 0; j < s.length; j++) {
      if (dp[j] >= INF) continue
      const tail = s.slice(j)
      if (tail.length <= MAX_SYLLABLE_LEN && isSyllablePrefix(tail)) {
        best = Math.min(best, dp[j] + 0.5)
      }
    }
  }
  return best
}

/**
 * 取当前输入的第一个音节。
 *
 * - 带 `'`：按 `'` 硬切（第一个 `'` 前的内容就是第一音节）；
 * - 整串本身是一个音节：直接返回；
 * - 否则在合法切分里选总音节数最少的；数量相同时选较长的第一音节
 *   （方案：fang+an 优于 fan+gan；庆余年 qing+yu+nian）；
 * - 都不合法时退回最长的合法前缀，剩下的等用户继续输入。
 * - 真正的歧义（xian 是「先」还是「西安」）用 `'` 分隔：xi'an。
 */
export function splitFirstPinyin(input: string): { first: string; rest: string } {
  const s = (input || '').replace(/^'+/, '')
  if (!s) return { first: '', rest: '' }
  const quote = s.indexOf("'")
  if (quote >= 0) {
    return { first: s.slice(0, quote), rest: s.slice(quote + 1) }
  }
  if (isPinyinSyllable(s)) return { first: s, rest: '' }

  let bestFirst = ''
  let bestRest = ''
  let bestScore = INF
  const max = Math.min(MAX_SYLLABLE_LEN, s.length - 1)
  for (let l = 1; l <= max; l++) {
    const prefix = s.slice(0, l)
    if (!isPinyinSyllable(prefix)) continue
    const rest = s.slice(l)
    const cost = suffixCost(rest)
    if (cost >= INF) continue
    const score = cost + 1
    if (score < bestScore || (score === bestScore && l > bestFirst.length)) {
      bestScore = score
      bestFirst = prefix
      bestRest = rest
    }
  }
  if (bestFirst) return { first: bestFirst, rest: bestRest }

  // 无法完全切分：返回最长合法前缀，让用户至少能先选当前这个字
  let fallback = ''
  for (let l = 1; l <= Math.min(MAX_SYLLABLE_LEN, s.length); l++) {
    if (isPinyinSyllable(s.slice(0, l))) fallback = s.slice(0, l)
  }
  if (fallback) return { first: fallback, rest: s.slice(fallback.length) }
  return { first: '', rest: s }
}

/** 取当前拼音串的候选字（不修改输入） */
export function getPinyinCandidates(input: string): string[] {
  const { first } = splitFirstPinyin(input)
  if (!first) return []
  const chars = PINYIN_CHARS[first]
  if (!chars) return []
  return chars.slice(0, MAX_CANDIDATES).split('')
}

/**
 * 选中候选字：消耗掉当前第一个音节，返回要追加的字与剩余拼音缓冲。
 * 例：pick('qingyunian', '庆') → { char: '庆', rest: 'yunian' }
 */
export function pickPinyinCandidate(input: string, char: string): { char: string; rest: string } {
  const { rest } = splitFirstPinyin(input)
  return { char, rest: rest.replace(/^'+/, '') }
}

/** 展示用：给拼音缓冲加上音节间隔（qing'yunian → qing yu nian） */
export function formatPinyinBuffer(input: string): string {
  let s = (input || '').replace(/^'+/, '')
  if (!s) return ''
  const parts: string[] = []
  let guard = 0
  while (s && guard++ < 32) {
    const { first, rest } = splitFirstPinyin(s)
    if (!first) {
      parts.push(s)
      break
    }
    parts.push(first)
    s = rest.replace(/^'+/, '')
  }
  return parts.join(' ')
}