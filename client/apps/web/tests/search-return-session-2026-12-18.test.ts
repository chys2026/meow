import { describe, it, expect, vi, afterEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import {
  rememberSearchSession,
  finishSearchSession,
  dropSearchSession,
  getReusableSearchSession,
} from '../src/api/searchSession'

const ROOT = join(__dirname, '..', '..', '..', '..')
const SEARCH = readFileSync(join(ROOT, 'client/apps/web/src/views/SearchView.vue'), 'utf8')
const DETAIL = readFileSync(join(ROOT, 'client/apps/web/src/views/DetailView.vue'), 'utf8')

/** 只去掉注释，保留字符串和代码，避免断言恰好命中注释 */
function stripComments(s: string): string {
  return s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '')
}

afterEach(() => {
  dropSearchSession()
  vi.useRealTimers()
})

describe('搜索任务会话：返回/详情复用同一个任务', () => {
  it('活动任务在有效期内可复用；收尾后 60 秒内仍可复用', () => {
    vi.useFakeTimers()
    vi.setSystemTime(1_700_000_000_000)
    rememberSearchSession('t1', '复联五')
    expect(getReusableSearchSession()).toMatchObject({ taskId: 't1', wd: '复联五', final: false })
    finishSearchSession('t1')
    expect(getReusableSearchSession()).toMatchObject({ taskId: 't1', final: true })
    vi.advanceTimersByTime(61_000)
    expect(getReusableSearchSession()).toBeNull()
  })

  it('stop/失败后 drop 的会话不会被详情页接上', () => {
    rememberSearchSession('t2', '繁花')
    dropSearchSession('t2')
    expect(getReusableSearchSession()).toBeNull()
  })
})

describe('搜索页返回接续任务（不再抢占旧任务）', () => {
  const code = stripComments(SEARCH)

  it('离开时把部分结果 + taskId 存进快照，卸载时先保存再停轮询', () => {
    expect(code).toContain('taskId?: string')
    const i = code.indexOf('onBeforeUnmount(')
    const seg = code.slice(i, i + 420)
    expect(seg).toContain('saveSearchSnap()')
    expect(seg.indexOf('saveSearchSnap()')).toBeLessThan(seg.indexOf('runSeq++'))
  })

  it('恢复 fast path：先 fetchSearchSnapshot(resumeTaskId)，只有接不上才 startSearch', () => {
    const i = code.indexOf('async function run(')
    const end = code.indexOf('function stopSearch(', i)
    const seg = code.slice(i, end > i ? end : i + 9000)
    expect(seg).toContain('resumeTaskId')
    const attach = seg.indexOf('fetchSearchSnapshot(activeTaskId)')
    const start = seg.indexOf('startSearch(k, getPrefs().searchThreads, force)')
    expect(attach).toBeGreaterThan(-1)
    expect(start).toBeGreaterThan(attach)
    expect(seg).toContain('rememberSearchSession(activeTaskId, k)')
    expect(seg).toContain('finishSearchSession(myTaskId)')
    expect(seg).toContain('dropSearchSession(myTaskId)')
  })

  it('静默刷新已有旧结果时，中途小快照不能缩小/覆盖旧列表', () => {
    expect(code).toContain('const keepOldUntilDone = silent && hadData && !resumed')
    expect(code).toMatch(/if \(!keepOldUntilDone\) \{\s*\n\s*groups\.value = groupsNow/)
    expect(code).toContain('if (groupsNow.length || !keepOldUntilDone)')
  })

  it('返回搜索页不再无条件聚焦输入框（不抢键盘/焦点）', () => {
    const i = code.indexOf('onMounted(() =>')
    const seg = code.slice(i, i + 500)
    expect(seg).toContain('if (!wd.value.trim())')
  })

  it('结果卡片带稳定 data-hit，返回时 useReturnRestore 能找回原卡片', () => {
    const hits = code.match(/:data-hit="`\$\{h\.site\}\|\$\{h\.vod_id\}`"/g) || []
    expect(hits.length).toBe(2)
  })
})

describe('详情页其他源：复用搜索任务 + 卸载清理 + 返回原搜索页', () => {
  const code = stripComments(DETAIL)

  it('优先复用共享会话，没有匹配组才自己 startSearch', () => {
    const i = code.indexOf('async function loadOtherSources')
    const body = code.slice(i, i + 3200)
    expect(body).toContain('getReusableSearchSession()')
    expect(body.indexOf('fetchSearchSnapshot(reusable.taskId)')).toBeLessThan(
      body.indexOf('startSearch(wd, getPrefs().searchThreads)'),
    )
    expect(body).toContain('otherOwnsTask = false')
  })

  it('卸载时作废 otherSeq，并且只取消详情自己起的任务', () => {
    const i = code.lastIndexOf('onBeforeUnmount(')
    const body = code.slice(i, i + 500)
    expect(body).toContain('otherSeq++')
    expect(body).toContain('otherOwnsTask')
    expect(body).toContain('cancelSearch(taskId)')
  })

  it('从搜索页点进来的详情，去搜索优先 router.back()（避免路由堆叠）', () => {
    const i = code.indexOf('function searchOtherSources')
    const body = code.slice(i, i + 400)
    expect(body).toContain('cameFromSearch()')
    expect(body).toContain('router.back()')
  })
})