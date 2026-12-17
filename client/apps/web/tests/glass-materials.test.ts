/**
 * 玻璃材质分级（2026-12-04 用户要求"把这些玻璃化"）。
 *
 *  - 内容弹层：.glass-dialog（0.92 + 14px 模糊）—— 源配置历史 / 观看统计 / 片库添加
 *  - 浮层菜单：.tile-menu / .pill-menu 用 strip-veil + mat-thick（0.82）
 *  - 维护区磁贴：.tile--panel 轻磨砂（内容层，只在不伤对比度的前提下加）
 *
 * 约束（tokens.css 里记过的坑）：
 *  1. 不用 color-mix 算透明度（切主题会留旧值）；
 *  2. 老内核没有 backdrop-filter：浮在 UI 文本上的菜单/弹框用实底（透明
 *     会透出背景文字），只有播放器浮层（浮在视频上）保留 rgba（2026-12-06）；
 *  3. 弹窗底用 ::before + opacity，父级 isolation，主题切换实时重算。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const SRC = join(__dirname, '..', 'src')
const read = (...p: string[]) => readFileSync(join(SRC, ...p), 'utf8')
const tokens = read('styles', 'tokens.css')
const sourceDlg = read('components', 'common', 'SourceConfigDialog.vue')
const watchStats = read('components', 'common', 'WatchStatsPanel.vue')
const libraryDlg = read('components', 'library', 'LibraryAddDialog.vue')
const tileSelect = read('components', 'common', 'TileSelect.vue')
const pillSelect = read('components', 'common', 'PillSelect.vue')
const tilePanel = read('components', 'common', 'TilePanel.vue')

describe('玻璃材质分级', () => {
  it('定义了共享的厚玻璃类（0.92 + 模糊 + 老内核实底降级）', () => {
    expect(tokens).toContain('.glass-dialog {')
    expect(tokens).toContain('.glass-dialog::before')
    expect(tokens).toContain('opacity: 0.92')
    expect(tokens).toContain('blur(14px)')
    expect(tokens).toContain("html[data-legacy-css='1'] .glass-dialog")
    expect(tokens).toContain('.glass-dialog::before {\n    opacity: 1;')
  })

  it('添加片库弹框单独加厚一档（0.96），不拉高全局弹层', () => {
    expect(tokens).toContain('.glass-dialog.glass-dialog-dense::before')
    expect(tokens).toContain('opacity: 0.96')
    expect(libraryDlg).toContain('glass-dialog glass-dialog-dense')
  })

  it('三个内容弹层用同一个类，不再各自写实底/透明度', () => {
    for (const [name, src] of [
      ['SourceConfigDialog', sourceDlg],
      ['WatchStatsPanel', watchStats],
      ['LibraryAddDialog', libraryDlg],
    ] as const) {
      expect(src, name + ' 未用 glass-dialog').toContain('class="glass-dialog')
      expect(src, name + ' 仍是实底').not.toMatch(/rounded-xl[^"]*bg-base/)
    }
  })

  it('下拉菜单用玻璃底（strip-veil + mat-thick），老内核实底降级', () => {
    for (const [name, src, cls] of [
      ['TileSelect', tileSelect, 'tile-menu'],
      ['PillSelect', pillSelect, 'pill-menu'],
    ] as const) {
      expect(src, name + ' 菜单不是玻璃').toContain('background: var(--color-strip-veil)')
      expect(src, name + ' 没有模糊').toContain('backdrop-filter: var(--mat-thick)')
      const at = src.indexOf(`html[data-legacy-css='1'] .${cls}`)
      expect(at, name + ' 缺少老内核降级').toBeGreaterThan(-1)
      // 2026-12-06：降级只准丢模糊，不准把底色换成实色（投影仪会变成不透明色块）
      const legacyBlock = src.slice(at, at + 260)
      // 2026-12-06：菜单多半压在实底卡片/视频上，保留 0.82 透明、只丢模糊
      expect(legacyBlock, name + ' 老内核丢了透明度').toContain('--color-strip-veil')
    }
  })

  it('TilePanel 磁贴带轻磨砂，且只限这一组', () => {
    expect(tilePanel).toContain('tile tile--panel')
    expect(tokens).toContain('.tile--panel {')
    expect(tokens).toContain('backdrop-filter: blur(10px)')
    // 不能把磨砂加到全站 .tile（设置页几十个磁贴，内容层不该玻璃化）
    expect(tokens).not.toMatch(/\.tile:hover\s*\{[^}]*backdrop-filter/)
  })
})
