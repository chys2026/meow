import { describe, expect, it } from 'vitest'
import {
  formatPinyinBuffer,
  getPinyinCandidates,
  pickPinyinCandidate,
  splitFirstPinyin,
} from '../src/utils/tvPinyin'

/**
 * TV 搜索内置键盘的拼音切分/候选逻辑契约。
 *
 * 用户反馈（2026-12-17）：TV 搜索时弹系统输入法难用，希望 App 自带输入界面。
 * 这里只测纯逻辑，DOM/遥控焦点由 tv-nav 自己的测试覆盖。
 */
describe('TV 拼音键盘：音节切分', () => {
  it('整串是合法音节时直接取整串', () => {
    expect(splitFirstPinyin('qing')).toEqual({ first: 'qing', rest: '' })
  })

  it('多音节按最少音节切分，并取较长的第一音节', () => {
    // 方案 = fang'an（fang+an），不是 fan+gan
    expect(splitFirstPinyin('fangan')).toEqual({ first: 'fang', rest: 'an' })
    // 庆余年 = qing+yu+nian（余是 yu，不是 yun）
    expect(splitFirstPinyin('qingyunian')).toEqual({ first: 'qing', rest: 'yunian' })
    expect(splitFirstPinyin('yunian')).toEqual({ first: 'yu', rest: 'nian' })
  })

  it('未打完的音节留在 rest 里，继续输入后可切出', () => {
    expect(splitFirstPinyin('qingy')).toEqual({ first: 'qing', rest: 'y' })
    expect(splitFirstPinyin('q')).toEqual({ first: '', rest: 'q' })
  })

  it("用 ' 手动分词可强制歧义切分", () => {
    expect(splitFirstPinyin("xi'an")).toEqual({ first: 'xi', rest: 'an' })
    expect(splitFirstPinyin("fang'an")).toEqual({ first: 'fang', rest: 'an' })
  })
})

describe('TV 拼音键盘：候选与选字', () => {
  it('候选字不超过 16 个，且 qing 能选到常用字', () => {
    const c = getPinyinCandidates('qing')
    expect(c.length).toBeGreaterThan(0)
    expect(c.length).toBeLessThanOrEqual(16)
    expect(c).toContain('清')
  })

  it('选字消费掉第一个音节，剩余拼音继续可用', () => {
    const r = pickPinyinCandidate('qingyunian', '庆')
    expect(r).toEqual({ char: '庆', rest: 'yunian' })
    expect(getPinyinCandidates(r.rest)).toContain('余')
    // 再选「余」后剩下 nian → 能选到「年」
    const r2 = pickPinyinCandidate(r.rest, '余')
    expect(r2.rest).toBe('nian')
    expect(getPinyinCandidates(r2.rest)).toContain('年')
  })

  it('空输入/纯未完成音没有候选，不抛错', () => {
    expect(getPinyinCandidates('')).toEqual([])
    expect(getPinyinCandidates('q')).toEqual([])
    expect(pickPinyinCandidate('', 'x')).toEqual({ char: 'x', rest: '' })
  })

  it('展示缓冲按音节加空格；去掉引号不显示', () => {
    expect(formatPinyinBuffer('qingyunian')).toBe('qing yu nian')
    expect(formatPinyinBuffer("xi'an")).toBe('xi an')
  })
})