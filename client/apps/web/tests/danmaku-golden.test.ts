import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { parseDanmakuXml } from '../src/components/player/danmaku'
import { filterDanmaku } from '../src/components/player/dmRules'

/**
 * 跨端弹幕解析/屏蔽/合并 golden 夹具。
 *
 * 同一份 fixture 由：
 *   - Web：本文件直接跑生产 parseDanmakuXml + filterDanmaku
 *   - Android：DanmakuRulesGoldenCheck 直接跑生产 DanmakuRules.parse（纯 Java）
 *   - iOS：VlcDanmakuOverlay.parse + NativeVlcPlayer.splitBlockRules（需 macOS 实跑）
 * 使用；这里同时做源码契约检查，防止三端再次分叉。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const GOLDEN = join(ROOT, 'client', 'shared', 'danmaku-golden')

function readGolden(name: string): string {
  return readFileSync(join(GOLDEN, name), 'utf8')
}

describe('跨端弹幕 golden fixture', () => {
  it('Web 生产解析/过滤/合并与 expected 完全一致', () => {
    const xml = readGolden('parity.xml')
    const block = readGolden('parity.block.txt')
    const expected = readGolden('parity.expected.tsv').trim()
    const filtered = filterDanmaku(parseDanmakuXml(xml), block)
    const got = filtered
      .map((d) => `${Math.round(d.time * 1000)}\t${d.mode}\t${d.text}`)
      .join('\n')
    expect(got).toBe(expected)
  })

  it('Android 生产类使用同一套规则，且 golden 校验器引用共享夹具', () => {
    const rules = readFileSync(
      join(
        ROOT,
        'client',
        'apps',
        'tv',
        'app',
        'src',
        'main',
        'java',
        'com',
        'meow',
        'tv',
        'DanmakuRules.java',
      ),
      'utf8',
    )
    const check = readFileSync(
      join(
        ROOT,
        'client',
        'apps',
        'tv',
        'app',
        'src',
        'test',
        'java',
        'com',
        'meow',
        'tv',
        'DanmakuRulesGoldenCheck.java',
      ),
      'utf8',
    )
    expect(rules).toContain('Pattern.compile("<d\\\\b([^>]*)>(.*?)</d>"')
    expect(rules).toContain('Pattern pAttr = Pattern.compile(')
    expect(rules).toContain("|'([^']*)')")
    expect(rules).toContain('<![CDATA[')
    expect(rules).toContain('if (mode >= 7) continue')
    expect(rules).toContain('decodeEntities(decodeEntities(rawText))')
    expect(rules).toContain('" ×" + prev.count')
    expect(rules).toContain('hasLetterOrDigit(text)')
    expect(rules).toContain('Pattern.compile(body, f)')
    expect(check).toContain('parity.xml')
    expect(check).toContain('parity.expected.tsv')
  })

  it('iOS 解析/过滤/合并与 Web/Android 同口径', () => {
    const swift = readFileSync(
      join(ROOT, 'client', 'apps', 'ios', 'Meow', 'VlcDanmakuOverlay.swift'),
      'utf8',
    )
    const native = readFileSync(
      join(ROOT, 'client', 'apps', 'ios', 'Meow', 'NativeVlcPlayer.swift'),
      'utf8',
    )
    expect(swift).toContain('"<d\\\\b([^>]*)>(.*?)</d>"')
    expect(swift).toContain('let pRe = try? NSRegularExpression(')
    expect(swift).toContain('<![CDATA[')
    expect(swift).toContain('if mode >= 7 { continue }')
    expect(swift).toContain('decodeEntities(decodeEntities(text))')
    expect(swift).toContain(' ×\\(count)')
    expect(native).toContain('splitBlockRules')
  })
})