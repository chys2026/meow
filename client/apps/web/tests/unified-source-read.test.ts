import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-07 用户要求统一「读取 / 多仓探测」：
 * 只留一个「读取」按钮，单仓出预览、多仓先列仓再自动探测；
 * 探测期间按钮带计时，避免十几秒空白被当成卡死。
 */
const ROOT = join(__dirname, '..')
const SETTINGS = readFileSync(join(ROOT, 'src/views/SettingsView.vue'), 'utf8')

describe('源读取：单入口', () => {
  it('多仓索引读取后自动探测（先列表、后补数字）', () => {
    const i = SETTINGS.indexOf('if (!urlOverride && (r.depot?.length || 0) > 1)')
    const seg = SETTINGS.slice(i, i + 1400)
    expect(seg).toContain('void probeDepot()')
    expect(seg).toContain('正在探测各仓能用几站')
    // 多仓提示走 depotMsg（列表行），不再塞进导入结果区
    expect(seg).toContain('cfgMsg.value = \'\'')
  })

  it('不再有独立的「多仓探测 / 重新探测所有仓」链接', () => {
    expect(SETTINGS).not.toContain('重新探测所有仓')
    expect(SETTINGS).not.toContain('>多仓探测<')
    expect(SETTINGS).toContain('多仓索引直接「读取」')
  })

  it('探测中显示已等秒数，且不能重复触发', () => {
    expect(SETTINGS).toContain('const depotElapsed = ref(0)')
    expect(SETTINGS).toContain('startDepotTimer()')
    expect(SETTINGS).toContain('stopDepotTimer()')
    expect(SETTINGS).toContain('if (depotBusy.value) return')
    expect(SETTINGS).toContain('`探测中 ${depotElapsed}s`')
    // 计时器在主 onBeforeUnmount 里清理（避免多一个 hook 抢在 clearFlash 之前）
    expect(SETTINGS).toContain('stopDepotTimer()')
  })
})
