import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { dmPickSourceLabel, dmPlatformLabel } from '../src/components/player/dmUpgrade'

/**
 * 手选弹幕来源显示（2026-12-19）：
 *   · 手动搜索加载后来源要准确：体现「手动直连 / 聚合站」并保留平台名
 *   · 左上角顶栏、弹幕面板、沿用提示、调试快照统一用同一套展示
 *   · 切换集恢复/沿用仍能还原通道与平台名
 */
const ROOT = join(__dirname, '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')

describe('手选来源展示名', () => {
  it('区分手动直连与聚合站，并保留平台名', () => {
    expect(dmPickSourceLabel('爱爱', 'direct')).toBe('手动直连 · 爱奇艺')
    expect(dmPickSourceLabel('腾疼', 'aggregator')).toBe('聚合站 · 腾讯')
    expect(dmPickSourceLabel('采集站', 'direct')).toBe('手动直连 · 360')
    expect(dmPickSourceLabel('', 'direct')).toBe('手动直连')
    expect(dmPickSourceLabel('', 'aggregator')).toBe('聚合站')
    expect(dmPickSourceLabel('爱爱')).toBe('爱奇艺')
  })

  it('聚合类标签不与通道重复（聚合站 · 聚合）', () => {
    expect(dmPickSourceLabel('聚合', 'aggregator')).toBe('聚合站')
    expect(dmPickSourceLabel('聚合站', 'aggregator')).toBe('聚合站')
    expect(dmPickSourceLabel('弹幕聚合', 'aggregator')).toBe('聚合站')
    expect(dmPickSourceLabel('直取', 'direct')).toBe('手动直连')
  })

  it('平台 key / 后端分类短名沿用上一版中文展示名', () => {
    expect(dmPlatformLabel('iqiyi')).toBe('爱奇艺')
    expect(dmPlatformLabel('qiyi')).toBe('爱奇艺')
    expect(dmPlatformLabel('爱爱')).toBe('爱奇艺')
    expect(dmPlatformLabel('tencent')).toBe('腾讯')
    expect(dmPlatformLabel('qq')).toBe('腾讯')
    expect(dmPlatformLabel('腾疼')).toBe('腾讯')
    expect(dmPlatformLabel('mango')).toBe('芒果')
    expect(dmPlatformLabel('bilibili1')).toBe('B站')
    expect(dmPlatformLabel('360')).toBe('360')
    expect(dmPlatformLabel('采集站')).toBe('360')
  })
})

describe('VideoPlayer 来源显示与持久化', () => {
  const player = read('src/components/player/VideoPlayer.vue')

  it('左上角/面板来源优先用手选通道与平台名；非手选的 direct 仍按上一版显示「直取」', () => {
    expect(player).toContain('const manual = dmPickSourceLabel(dmManualLabel.value, dmManualVia.value)')
    expect(player).toContain("direct: '直取'")
    expect(player).toContain("danmu_api: '聚合站'")
    expect(player).toContain("aggregator: '聚合站'")
    expect(player).not.toContain("direct: '手动直连'")
  })

  it('手选/沿用/恢复都记录并还原 label + via', () => {
    expect(player).toContain('const dmManualLabel = ref(\'\')')
    expect(player).toContain('const dmManualVia = ref(\'\')')
    expect(player).toContain('function dmCandidateVia(')
    expect(player).toContain('JSON.stringify({ url, source, label: label || \'\', via: via || \'\' })')
    expect(player).toContain('dmManualLabel.value = label')
    expect(player).toContain('dmManualVia.value = via')
    expect(player).toContain('dmManualLabel.value = pref.label || \'\'')
    expect(player).toContain('dmManualVia.value = pref.via || \'\'')
    // 恢复 session 时不能再把本剧偏好的 label 覆写成 source key
    expect(player).toContain('const label = o.label || savedPref?.label || \'\'')
    expect(player).toContain('const via = o.via || savedPref?.via || \'\'')
  })

  it('页面提示沿用准确来源名，平台提示不再露出原始 key', () => {
    expect(player).toContain('已沿用弹幕源 ${dmPickSourceLabel(label, via)')
    expect(player).toContain('本剧偏好的弹幕源「${prefName}」检索较慢')
    expect(player).toContain('dmPlatformLabel(dmPlatformOf({ source: prefer }))')
  })

  it('手动搜索列表与筛选胶囊统一叫「手动直连 / 聚合站」', () => {
    expect(player).toContain("viaOf(r) === 'direct' ? '手动直连' : '聚合站'")
    expect(player).toContain(':title="`${s.label} · 手动直连`"')
    expect(player).toContain(':title="`${s.label} · 聚合站`"')
  })
})