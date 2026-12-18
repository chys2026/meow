import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-18 搜索四块优化：
 * 1. 首屏策略：B 站分类衍生源（6 个每源 20 条 UGC）排到主 jar 源之后；
 * 2. 慢源收尾：≥80% 源已返回且已有结果，空闲 1.5s 收尾（至少跑满 5s）；
 * 3. 缓存首帧：缓存并入后立刻 publish 初始快照 + 进度按全部目标源口径 + 前端 80ms 快轮询；
 * 4. 结果覆盖度：mostlyCached 分母修正为全部目标源，且给冷源 900ms 短窗口补缓存。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const SERVER = readFileSync(join(ROOT, 'server/host/src/shared/ApiServer.java'), 'utf8')
const SEARCH = readFileSync(join(ROOT, 'client/apps/web/src/views/SearchView.vue'), 'utf8')

describe('首屏策略：分类 UGC 源排到主源之后', () => {
  it('按 csp_Bili 识别低优先分类源，只排后不删除', () => {
    const i = SERVER.indexOf('private static boolean isLowPriorityCategorySite')
    expect(i).toBeGreaterThan(-1)
    const seg = SERVER.slice(i, i + 700)
    expect(seg).toContain('startsWith("csp_Bili")')
    expect(seg).toContain('sortJarFirstThenScore')
    expect(seg).toContain('lowJars')
    expect(SERVER).toContain('primaryJars.addAll(lowJars)')
  })

  it('冷热重排保持主 jar → 低优先分类源 → 脚本的顺序', () => {
    const i = SERVER.indexOf('ordered.addAll(coldMainJar)')
    expect(i).toBeGreaterThan(-1)
    const seg = SERVER.slice(i, i + 260)
    expect(seg).toContain('ordered.addAll(coldMainJar)')
    expect(seg).toContain('ordered.addAll(warmMainJar)')
    expect(seg).toContain('ordered.addAll(coldLowJar)')
    expect(seg).toContain('ordered.addAll(warmLowJar)')
    expect(seg).toContain('ordered.addAll(coldScript)')
    expect(seg).toContain('ordered.addAll(warmScript)')
    expect(seg.indexOf('warmMainJar')).toBeLessThan(seg.indexOf('coldLowJar'))
  })

  it('前端源筛选不再按命中数降序把 20 条的 B 站分类源顶到前面', () => {
    expect(SEARCH).not.toContain('sort((a, b) => b.count - a.count)')
    expect(SEARCH).toContain('按当前 hits 中首次出现')
  })
})

describe('慢源收尾：80% 返回后 1.5s 空闲收尾', () => {
  it('尾收参数与触发条件齐全', () => {
    expect(SERVER).toContain('SEARCH_TAIL_MIN_MS = 5_000L')
    expect(SERVER).toContain('SEARCH_TAIL_IDLE_MS = 1_500L')
    expect(SERVER).toContain('lastResultProgress')
    expect(SERVER).toContain('merged.size() > resultCountBefore')
    expect(SERVER).toContain('progressRef = lastResultProgress')
    expect(SERVER).toContain('boolean tailReady')
    expect(SERVER).toContain('returned * 10 >= totalTargets * 8')
    expect(SERVER).toContain('System.currentTimeMillis() - searchStart >= SEARCH_TAIL_MIN_MS')
    expect(SERVER).toContain('else if (tailReady) {')
    expect(SERVER).toContain('idleWindow = SEARCH_TAIL_IDLE_MS;')
  })
})

describe('缓存首帧：初始快照直出 + 快轮询 + 进度口径', () => {
  it('缓存并入后立刻发布快照，进度包含缓存命中源', () => {
    const i = SERVER.indexOf('if (!merged.isEmpty()) publishSnapshot(task, merged, true)')
    expect(i).toBeGreaterThan(-1)
    expect(SERVER.indexOf('while (remaining-- > 0)', i)).toBeGreaterThan(i)
    expect(SERVER).toContain('task.total = totalAll')
    expect(SERVER).toContain('task.returned = cacheHits')
    expect(SERVER).toContain('task.returned = cacheHits + returned')
  })

  it('前端无结果前 1.2s 用 80ms 快轮询', () => {
    expect(SEARCH).toContain('const SEARCH_POLL_BOOT_MS = 80')
    expect(SEARCH).toContain('!groupsNow.length && pollElapsed < 1200')
    expect(SEARCH).toContain('SEARCH_POLL_BOOT_MS')
  })
})

describe('结果覆盖度：缓存多数时给冷源短窗口 + 缩写别名扩展', () => {
  it('mostlyCached 分母修正为全部目标源，并保留 900ms 冷源窗口', () => {
    expect(SERVER).toContain('SEARCH_CACHED_GRACE_MS = 900L')
    expect(SERVER).toContain('cacheHits * 10 >= totalAll * 8')
    expect(SERVER).not.toContain('cacheHits * 10 >= totalTargets * 8')
    expect(SERVER).toContain('cachedGraceOver')
    expect(SERVER).toContain('SEARCH_CACHED_GRACE_MS - (System.currentTimeMillis() - loopStart)')
  })

  it('短且带数字的关键词通过豆瓣 suggest 做扩写（复联五 → 复仇者联盟5）', () => {
    expect(SERVER).toContain('resolveSearchAlias(')
    expect(SERVER).toContain('SEARCH_ALIAS_CACHE')
    expect(SERVER).toContain('core.Scrape.suggest(')
    expect(SERVER).toContain('isOrderedSubsequence(w, t)')
    expect(SERVER).toContain('if (t.contains(w)) continue')
    expect(SERVER).toContain('别名扩展：「" + inputWd + "」→「" + resolvedWd + "」')
    const sc = readFileSync(join(ROOT, 'server/host/src/shared/core/Scrape.java'), 'utf8')
    expect(sc).toContain('public static JSONArray suggest(String title)')
    expect(sc).toContain('searchDouban(title, 800, 900)')
  })
})