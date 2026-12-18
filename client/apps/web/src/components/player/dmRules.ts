/**
 * 弹幕屏蔽/刷屏合并纯规则（Web 单一口径，原生层用同一份 golden fixture 对齐）。
 *
 * <p>从 VideoPlayer 抽出，便于单测直接跑真实实现，而不是靠源码字符串断言。
 * 规则与 Android `NativePlayerActivity.parseDmBlockRules` / iOS `splitBlockRules` +
 * `VlcDanmakuOverlay.parse` 保持同口径（见 `client/shared/danmaku-golden/`）。
 */
import type { Danmu } from './danmaku'

export interface DmBlockRule {
  re?: RegExp
  lower?: string
}

/**
 * 屏蔽词分词：逗号/中文逗号/换行分隔；但 `/正则/` 里的逗号、空格不拆
 * （剪辑/引流正则常带逗号，旧实现会把它拆成两条普通词，正则直接失效）。
 */
export function splitDmBlockTokens(raw: string): string[] {
  const s = String(raw || '')
  const out: string[] = []
  let cur = ''
  let inRe = false
  let esc = false
  const push = () => {
    const t = cur.trim()
    if (t) out.push(t)
    cur = ''
  }
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]
    if (inRe) {
      cur += ch
      if (esc) esc = false
      else if (ch === '\\') esc = true
      else if (ch === '/') inRe = false
      continue
    }
    if (ch === '/' && !cur.trim()) {
      inRe = true
      cur += ch
      continue
    }
    if (ch === ',' || ch === '，' || ch === '\n' || ch === '\r') {
      push()
      continue
    }
    cur += ch
  }
  push()
  return out
}

export function parseDmBlockRules(raw: string): DmBlockRule[] {
  const rules: DmBlockRule[] = []
  const tokens = splitDmBlockTokens(raw)
  for (const token of tokens) {
    const m = /^\/(.+)\/([a-zA-Z]*)$/.exec(token)
    if (m) {
      try {
        // 去掉 g/y，避免 test() 的 lastIndex 状态导致漏判
        const flags = m[2].replace(/[^imsu]/g, '')
        rules.push({ re: new RegExp(m[1], flags) })
        continue
      } catch {
        /* 非法正则退回普通词匹配，不能让一条坏规则让屏蔽失效 */
      }
    }
    rules.push({ lower: token.toLowerCase() })
  }
  return rules
}

export function isBlockedDmText(text: string, rules: DmBlockRule[]): boolean {
  if (!text) return true
  // 纯符号/纯空白（去掉常见标点后什么都不剩）
  if (!/[\p{L}\p{N}]/u.test(text)) return true
  for (const r of rules) {
    if (r.re) {
      r.re.lastIndex = 0
      if (r.re.test(text)) return true
    } else if (r.lower && text.toLowerCase().includes(r.lower)) {
      return true
    }
  }
  return false
}

export function filterDanmaku(list: Danmu[], rawRules: string): Danmu[] {
  const rules = parseDmBlockRules(rawRules)
  if (!rules.length && !list.length) return list

  const out: Danmu[] = []
  // 同文本 1.5 秒内连发 = 刷屏：合并成一条并标 ×N（不修改 dmRawList 原对象）
  const last = new Map<string, { idx: number; time: number; count: number }>()
  for (const d of list) {
    if (isBlockedDmText(d.text, rules)) continue
    const prev = last.get(d.text)
    if (prev && Math.abs(d.time - prev.time) < 1.5) {
      prev.count += 1
      out[prev.idx] = { ...out[prev.idx], text: `${d.text} ×${prev.count}` }
      continue
    }
    last.set(d.text, { idx: out.length, time: d.time, count: 1 })
    out.push(d)
  }
  return out
}