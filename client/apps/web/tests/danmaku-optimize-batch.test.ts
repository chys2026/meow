import { describe, it, expect, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import {
  clearPlayPrefetch,
  deletePlayPrefetch,
  hasPlayPrefetch,
  playPrefetchAgeMs,
  prefetchKey,
  putPlayPrefetch,
  PREFETCH_TTL_MS,
} from '../src/utils/playPrefetch'

/**
 * 弹幕链路 2026-12-18 批次：
 *   1) 切集/换线弹幕隔离（旧 play/旧请求/旧渲染队列）
 *   2) 手选弹幕源持久化（本剧长期偏好）
 *   3) 投屏/原生交接使用当前手选弹幕
 *   10) 屏蔽规则增强（正则内逗号 / 同文合并 ×N）
 *   11) 预取状态可见 + TTL 过期刷新 + 详情页换线重评
 *   12) iOS 原生 overlay 与 Web 规则对齐（正则/合并/autoFit/空 dmUrl 清屏）
 */
const dir = join(__dirname, '..', 'src')
const PLAY = readFileSync(join(dir, 'views', 'PlayView.vue'), 'utf8')
const PLAYER = readFileSync(join(dir, 'components', 'player', 'VideoPlayer.vue'), 'utf8')
const RULES = readFileSync(join(dir, 'components', 'player', 'dmRules.ts'), 'utf8')
const DETAIL = readFileSync(join(dir, 'views', 'DetailView.vue'), 'utf8')
const SWIFT_PLAYER = readFileSync(
  join(dir, '..', '..', 'ios', 'Meow', 'NativeVlcPlayer.swift'),
  'utf8',
)
const SWIFT_OVERLAY = readFileSync(
  join(dir, '..', '..', 'ios', 'Meow', 'VlcDanmakuOverlay.swift'),
  'utf8',
)

beforeEach(() => clearPlayPrefetch())

describe('1) 切集/换线弹幕隔离', () => {
  it('PlayView：新 play 未归属当前时弹幕 URL 为空，load 用 epoch 丢弃晚到响应', () => {
    expect(PLAY).toContain('const playRequestKey =')
    expect(PLAY).toContain('if (!playBelongsToCurrent.value) return')
    expect(PLAY).toContain('const myEpoch = ++playEpoch')
    expect(PLAY).toContain('if (myEpoch !== playEpoch) return')
    expect(PLAY).toContain('if (myEpoch === playEpoch) loading.value = false')
  })

  it('VideoPlayer：URL 变更先清旧队列/作废旧请求；同集换线保留手选', () => {
    const fn = PLAYER.indexOf('function clearDanmakuForSwitch()')
    expect(fn).toBeGreaterThan(-1)
    const body = PLAYER.slice(fn, fn + 1100)
    expect(body).toContain('dmLoadSeq++')
    expect(body).toContain('dmAbort?.abort()')
    expect(body).toContain('dmRawList = []')
    expect(body).toContain('dm.value?.clear()')
    const w = PLAYER.indexOf('watch(\n  () => props.danmakuUrl')
    expect(w).toBeGreaterThan(-1)
    const wb = PLAYER.slice(w, w + 1300)
    expect(wb).toContain('if (dmOverrideUrl.value && dmOverrideEpKey === dmEpisodeKey()) return')
    expect(wb).toContain('clearDanmakuForSwitch()')
    expect(wb).toContain('if (!v) return')
  })
})

describe('2) 手选弹幕源持久化（本剧长期偏好）', () => {
  it('sessionStorage 当前集 + localStorage 本剧偏好，恢复时都读', () => {
    expect(PLAYER).toContain("const DM_OVERRIDE_PREFIX = 'meow.dm.override:'")
    expect(PLAYER).toContain("const DM_SERIES_PREF_PREFIX = 'meow.dm.sourcePref:'")
    expect(PLAYER).toContain('function readDmSeriesPref()')
    expect(PLAYER).toContain('function writeDmSeriesPref(')
    expect(PLAYER).toContain('const pref = dmSeriesPref.value || readDmSeriesPref()')
    expect(PLAYER).toContain('if (pref.url && pref.epKey === key)')
  })

  it('切集/重启后沿用：内置平台 prefer，非内置平台后台按片名找同源同集且防串集', () => {
    expect(PLAYER).toContain('function maybeLookupSeriesCandidate(')
    expect(PLAYER).toContain('const seq = ++dmSeriesLookupSeq')
    expect(PLAYER).toContain('if (seq !== dmSeriesLookupSeq) return')
    expect(PLAYER).toContain('if (props.danmakuUrl !== baseUrl || dmEpisodeKey() !== epKey || dmOverrideUrl.value) return')
    expect(PLAYER).toContain('pickSameSourceCandidate(r.items || [], source, ep)')
    expect(PLAYER).toContain('void loadDanmaku(withDmPrefer(baseUrl, source))')
    // 面板「恢复自动」才清长期偏好
    const clear = PLAYER.indexOf('function clearDmOverride()')
    const cb = PLAYER.slice(clear, clear + 500)
    expect(cb).toContain('clearDmSeriesPref()')
  })
})

describe('3) 投屏 / 原生交接跟当前手选弹幕', () => {
  it('VideoPlayer 上报手选源状态，PlayView 投屏优先手选 URL 并带 token', () => {
    expect(PLAYER).toContain("(e: 'dm-source-state', payload: { overrideUrl: string; prefer: string }): void")
    expect(PLAYER).toContain("emit('dm-source-state', {")
    expect(PLAY).toContain('@dm-source-state="onDmSourceState"')
    expect(PLAY).toContain('function buildCastCurrentDanmakuUrl(cb: { base: string; token: string })')
    expect(PLAY).toContain('if (ov) return proxyDanmakuByUrl(ov, { base: cb.base, token: cb.token })')
    expect(PLAY).toContain('const castDanmakuUrl = buildCastCurrentDanmakuUrl(cb)')
    expect(PLAY).toContain('nextDm = appendDmPrefer(nextDm, castDmState.value.prefer)')
  })

  it('原生 TV / iOS 交接也用当前手选 URL，meta 带 autoFit', () => {
    expect(PLAY).toContain('function activeNativeDanmakuUrl(): string')
    expect(PLAY).toContain(
      'openNative(nativePlayUrl(u), title, play.value?.header, handoffPos(), activeNativeDanmakuUrl(), meta)',
    )
    expect(PLAY).toContain('activeNativeDanmakuUrl(),\n    buildNativeMeta(),')
    expect(PLAY).toContain('autoFit: prefs.danmakuDensity !== \'custom\'')
  })
})

describe('10) 屏蔽规则增强', () => {
  it('分词不拆 /正则/ 内的逗号；同文 1.5s 合并 ×N 且不改 raw 原对象', () => {
    expect(RULES).toContain('export function splitDmBlockTokens(raw: string): string[]')
    expect(RULES).toContain('if (inRe) {')
    expect(RULES).toContain("if (ch === '/' && !cur.trim()) {")
    expect(RULES).toContain('const tokens = splitDmBlockTokens(raw)')
    expect(RULES).toContain("out[prev.idx] = { ...out[prev.idx], text: `${d.text} ×${prev.count}` }")
    expect(RULES).toContain('const prev = last.get(d.text)')
    // VideoPlayer 必须走抽出的共享规则（与跨端 golden fixture 同一实现）
    expect(PLAYER).toContain("} from './dmRules'")
    expect(PLAYER).toContain('filterDanmaku(usable, dmBlockWordsLocal.value)')
  })
})

describe('11) 预取体验收尾', () => {
  it('playPrefetch 支持年龄查询与删除（TTL 过期刷新用）', () => {
    const k = prefetchKey('s', 'f', 'ep')
    const t0 = 10_000
    putPlayPrefetch(k, { url: 'u' }, t0)
    expect(hasPlayPrefetch(k)).toBe(true)
    expect(playPrefetchAgeMs(k, t0 + 5000)).toBe(5000)
    expect(playPrefetchAgeMs('missing', t0)).toBeNull()
    deletePlayPrefetch(k)
    expect(hasPlayPrefetch(k)).toBe(false)
    // TTL 常量仍为 10 分钟（刷新阈值 8 分钟留余量）
    expect(PREFETCH_TTL_MS).toBe(10 * 60_000)
  })

  it('PlayView：8 分钟刷新阈值、onProgress 调用、诊断状态透传', () => {
    expect(PLAY).toContain('const PLAY_PREFETCH_STALE_MS = 8 * 60_000')
    expect(PLAY).toContain('function maybeRefreshNextPlayPrefetch()')
    expect(PLAY).toContain('maybeRefreshNextPlayPrefetch()\n  maybePrefetchNextDanmaku(p.pos, p.dur)')
    expect(PLAY).toContain('deletePlayPrefetch(key)')
    expect(PLAY).toContain('prefetchState.value = `下集地址：预取中（${next.name}）`')
    expect(PLAY).toContain('prefetchState.value = `下集弹幕：直取缓存预热（${next.name}）`')
    expect(PLAY).toContain(':prefetch-info="prefetchState"')
    expect(PLAYER).toContain('prefetchInfo?: string')
    expect(PLAYER).toContain('prefetch: props.prefetchInfo || \'\'')
    expect(PLAYER).not.toContain('预取 {{ debugSnapshot.biz.prefetch }}')
    expect(PLAYER).toContain('预取 {{ prefetchInfo }}')
  })

  it('详情页换线路重新评估首集预取，旧线路在途请求用 seq 作废', () => {
    expect(DETAIL).toContain('let prefetchFirstSeq = 0')
    expect(DETAIL).toContain('const seq = ++prefetchFirstSeq')
    expect(DETAIL).toContain('if (detailUnmounted || mySeq !== prefetchFirstSeq) return')
    const sl = DETAIL.indexOf('function selectLine(i: number)')
    const body = DETAIL.slice(sl, sl + 420)
    expect(body).toContain("const n = item.value?.vod_name || ''")
    expect(body).toContain('maybePrefetchFirstDanmaku(n)')
  })
})

describe('12) iOS 原生与 Web 规则统一', () => {
  it('iOS block 分词/正则/×N 合并/autoFit 与 Web 对齐', () => {
    expect(SWIFT_PLAYER).toContain('private static func splitBlockRules')
    expect(SWIFT_PLAYER).toContain('let words = splitBlockRules(raw)')
    expect(SWIFT_PLAYER).toContain('autoFit: fit')
    expect(SWIFT_OVERLAY).toContain('private var autoFit = true')
    expect(SWIFT_OVERLAY).toContain('func fitBoost()')
    expect(SWIFT_OVERLAY).toContain('private var effectiveAreaRatio')
    expect(SWIFT_OVERLAY).toContain('let visOpacity = effectiveOpacity()')
    expect(SWIFT_OVERLAY).toContain('NSRegularExpression(pattern: pattern, options: opts)')
    expect(SWIFT_OVERLAY).toContain('abs(item.timeMs - prev.timeMs) < 1_500')
    expect(SWIFT_OVERLAY).toContain('×\\(count)')
  })

  it('iOS 收到空 dmUrl 立即清屏并作废在途请求；Web 推空值 + autoFit', () => {
    expect(SWIFT_PLAYER).toContain('if s.isEmpty {')
    expect(SWIFT_PLAYER).toContain('danmakuRequestGeneration += 1')
    expect(SWIFT_PLAYER).toContain('danmaku.setItems([])')
    expect(PLAYER).toContain("iosNativeCmd('dmUrl', u || '')")
    expect(PLAYER).toContain('autoFit: p.danmakuDensity !== \'custom\'')
    expect(PLAYER).toContain('p.danmakuDensity,')
  })
})