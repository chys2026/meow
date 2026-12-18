import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { DanmakuRenderer, type Danmu } from '../src/components/player/danmaku'
import {
  decodeSeriesCandidateCache,
  encodeSeriesCandidateCache,
} from '../src/components/player/dmUpgrade'

const ROOT = join(__dirname, '..', '..', '..', '..')
const WEB = join(ROOT, 'client', 'apps', 'web')
const PLAY = readFileSync(join(WEB, 'src', 'views', 'PlayView.vue'), 'utf8')
const PLAYER = readFileSync(join(WEB, 'src', 'components', 'player', 'VideoPlayer.vue'), 'utf8')

describe('1~5 项弹幕优化回归门禁', () => {
  it('调试桥 __meowPrefetch.state 与 prefetchState 同步清空', () => {
    expect(PLAY).toContain('watch(\n  prefetchState,')
    expect(PLAY).toContain("if (dbg && typeof dbg === 'object') dbg.state = v")
    expect(PLAY).toContain("{ flush: 'sync' },")
  })

  it('恢复自动命中本地缓存 / 离线兜底时清空旧 diag', () => {
    const cacheAt = PLAYER.indexOf("dmSource.value = local.source || 'local'")
    expect(cacheAt).toBeGreaterThan(-1)
    expect(PLAYER.slice(cacheAt, cacheAt + 500)).toContain("dmDiag.value = ''")

    const offlineAt = PLAYER.indexOf("dmSource.value = (fallback.source || 'local') + '（离线）'")
    expect(offlineAt).toBeGreaterThan(-1)
    expect(PLAYER.slice(offlineAt, offlineAt + 260)).toContain("dmDiag.value = ''")
  })

  it('同源候选缓存：往返保留必要字段、过期作废、缺 url 过滤、坏 JSON 不抛', () => {
    const now = 1_700_000_000_000
    const raw = encodeSeriesCandidateCache(
      [
        { source: 'qq', episode: 3, url: 'https://dm.example/3.json', name: '某剧', label: '腾讯' },
        { source: 'qq', url: '' },
      ],
      now,
    )
    const items = decodeSeriesCandidateCache(raw, now + 1000)
    expect(items).toHaveLength(1)
    expect(items[0]).toMatchObject({
      source: 'qq',
      episode: 3,
      url: 'https://dm.example/3.json',
      name: '某剧',
      label: '腾讯',
    })
    expect(decodeSeriesCandidateCache(raw, now + 8 * 24 * 3600 * 1000)).toEqual([])
    expect(decodeSeriesCandidateCache('{bad', now)).toEqual([])
    expect(decodeSeriesCandidateCache('{"v":1,"at":1,"items":[{"x":1}]}', 1)).toEqual([])
    const many = Array.from({ length: 230 }, (_, i) => ({ url: `https://dm.example/${i}.json` }))
    expect(decodeSeriesCandidateCache(encodeSeriesCandidateCache(many, now), now)).toHaveLength(200)
  })

  it('手选源切集优先同源解析，命中缓存直接应用；未命中才等待搜索再回退自动源', () => {
    expect(PLAYER).toContain("const DM_SERIES_CAND_PREFIX = 'meow.dm.sourceCands:'")
    expect(PLAYER).toContain('function readDmSeriesCands()')
    expect(PLAYER).toContain('function writeDmSeriesCands(items: DanmakuCandidate[])')
    expect(PLAYER).toContain('function clearDmSeriesCands()')
    expect(PLAYER).toContain('const same = pickSameSourceCandidate(readDmSeriesCands(), pref.source, ep)')
    expect(PLAYER).toContain('applySameSourceCandidate(same, epKey)')
    // maybeLookup 先搜同源，找不到/超时/失败才 loadAutoFallback
    const lookupStart = PLAYER.indexOf('function maybeLookupSeriesCandidate(')
    const lookup = PLAYER.slice(lookupStart, lookupStart + 4500)
    const sameAt = lookup.indexOf('const same = r ? pickSameSourceCandidate')
    expect(sameAt).toBeGreaterThan(-1)
    expect(lookup.indexOf('if (same?.url) {', sameAt)).toBeGreaterThan(sameAt)
    expect(lookup.indexOf('loadAutoFallback()', sameAt)).toBeGreaterThan(sameAt)
    expect(lookup).toContain('DM_SERIES_LOOKUP_WAIT_MS')
    expect(PLAYER).toContain("const DM_SERIES_LOOKUP_WAIT_MS = 3_500")
  })

  it('高密度洪峰：超预算等距采样，记录 sampled/bursts，保留有代表性的一批上屏', () => {
    const host = document.createElement('div')
    Object.defineProperty(host, 'clientWidth', { value: 800, configurable: true })
    Object.defineProperty(host, 'clientHeight', { value: 450, configurable: true })
    document.body.appendChild(host)
    const r = new DanmakuRenderer(host)
    const list: Danmu[] = Array.from({ length: 800 }, (_, i) => ({
      time: 0,
      mode: 1,
      size: 25,
      color: '#ffffff',
      text: `洪峰弹幕${i}`,
      weight: i % 10 === 0 ? 8 : 1,
    }))
    r.load(list)
    r.sync(0.1)
    const st = r.debugState()
    expect(st.bursts).toBe(1)
    expect(st.sampled).toBeGreaterThan(0)
    expect(st.sampled).toBeLessThan(800)
    expect(st.dropped).toBeGreaterThanOrEqual(st.sampled)
    expect(r.debugActive().length).toBeGreaterThan(0)
    expect(r.debugActive().length).toBeLessThanOrEqual(64)
    r.destroy()
    host.remove()
  })
})