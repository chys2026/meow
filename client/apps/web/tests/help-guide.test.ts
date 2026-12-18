import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { GUIDE_TOPICS, findGuideTopic, guideTopicById } from '../src/help/guideTopics'
import { parseCommand } from '../src/ai/commands'

/**
 * 应用内「帮助与指南」+ AI 无模型命令。
 *
 * 三个入口共用一个主题表：
 *  · 设置搜索行左侧「? 指南」；
 *  · 首页空态 / 转码错误 → /settings?help=1[&topic=...]；
 *  · AI 面板 /指南、/帮助。
 *
 * 文档正文只在站点维护，所以这里锁的是**入口、深链和 TV 可达性**，
 * 不是帮助文案本身。
 */
const SRC = join(__dirname, '..', 'src')
const read = (rel: string) => readFileSync(join(SRC, rel), 'utf8')

describe('指南主题表', () => {
  it('主题都有文档路径，且覆盖源包 / 片库 / 播放 / FAQ', () => {
    expect(GUIDE_TOPICS.length).toBeGreaterThanOrEqual(6)
    for (const t of GUIDE_TOPICS) {
      expect(t.path.startsWith('/guide/'), `${t.id} 的 path 不是文档站路径`).toBe(true)
      expect(t.title.length).toBeGreaterThan(0)
      expect(t.desc.length).toBeGreaterThan(0)
    }
    expect(guideTopicById('playback')?.title).toContain('播放')
  })

  it('关键词能命中：SMB → 片库，转码 → 播放，备份 → 更新/备份', () => {
    expect(findGuideTopic('smb 根路径怎么填')?.id).toBe('library')
    expect(findGuideTopic('转码')?.id).toBe('playback')
    expect(findGuideTopic('备份')?.id).toBe('update-backup')
  })
})

describe('设置页：搜索行左侧「? 指南」', () => {
  const view = read('views/SettingsView.vue')
  const dialog = read('components/common/HelpGuideDialog.vue')

  it('按钮在搜索行里，点击打开同一个弹框', () => {
    expect(view).toContain('帮助与指南')
    expect(view).toContain('@click="openHelp()"')
    expect(view).toContain('<HelpGuideDialog')
    expect(view).toContain(':initial-topic="helpTopic"')
  })

  it('支持 /settings?help=1&topic=... 深链，打开后清掉参数', () => {
    expect(view).toMatch(/route\.query\.help/)
    expect(view).toMatch(/delete q\.help/)
    expect(view).toContain("openHelp(typeof topic === 'string' ? topic : '')")
  })

  it('弹框具备 TV 契约：scope / first / 初始焦点 / 可滚', () => {
    expect(dialog).toContain('data-tv-scope')
    expect(dialog).toContain('data-tv-first')
    expect(dialog).toContain('__meowTvFocus')
    expect(dialog).toContain('overflow-y-auto')
    // 列表项本身是 button（tv-nav 的 FOCUSABLE 才收）
    expect(dialog).toMatch(/<button[\s\S]{0,240}data-guide-topic/)
  })
})

describe('场景化入口', () => {
  it('源配置区有《源包》说明，直接打开对应主题', () => {
    expect(read('views/SettingsView.vue')).toContain("openGuideDoc('https://upchr.github.io/meow/guide/source-pack')")
  })

  it('首页无站点空态有「先看使用指南」', () => {
    expect(read('views/HomeView.vue')).toContain("query: { help: '1' }")
  })

  it('转码能力缺失时有《播放与转码》说明', () => {
    const play = read('views/PlayView.vue')
    expect(play).toContain("query: { help: '1', topic: 'playback' }")
    expect(play).toContain('看《播放与转码》说明')
  })
})

describe('AI 面板：无模型也能查指南', () => {
  const ai = read('components/ai/AiPanel.vue')
  const cmd = read('ai/commands.ts')

  it('/指南 与 /帮助 都能解析', () => {
    expect(parseCommand('/指南 片库')?.spec.name).toBe('指南')
    expect(parseCommand('/指南 片库')?.arg).toBe('片库')
    expect(parseCommand('/帮助')?.spec.name).toBe('帮助')
    expect(parseCommand('/help')?.spec.name).toBe('帮助')
  })

  it('命令表与面板执行分支都在（零模型）', () => {
    expect(cmd).toContain("name: '指南'")
    expect(cmd).toContain("name: '帮助'")
    expect(ai).toContain("spec.name === '指南'")
    expect(ai).toContain("spec.name === '帮助'")
    expect(ai).toContain('findGuideTopic(arg)')
  })
})
