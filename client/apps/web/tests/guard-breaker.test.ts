/**
 * GuardBreaker 熔断只在加密 Guard 源上生效，并且用户能在界面上解禁（2026-12-17）。
 *
 * 线上反馈：非加密的肥猫 AppDrama2 被「该源在当前设备已崩溃 2 次，已自动禁用」挡住；
 * 解禁后重启一次又出现；播放失败页没有恢复入口；源健康弹框只看 HealthRoutes，看不到熔断。
 *
 * 这里锁的是约定，不是实现细节：
 *  1. 只有 Guard 源写 gcall/gcall-throw、只有 gcall 参与崩溃判定；普通源怎么正常关闭都不算。
 *  2. 成功返回无条件写 gcall-ok（不能受 trace=2 才写的 call-ok 影响）。
 *  3. 解禁单个/全部必须同时清零 count 与 trial；重置源健康也要解除熔断。
 *  4. `/api/_shell/*` 不能掉进站点分派。
 *  5. 错误文案、播放错误页、源健康弹框、诊断中心都必须指得着解禁入口。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8').replace(/\r\n/g, '\n')
}

const api = read('server', 'host', 'src', 'shared', 'ApiServer.java')
const breaker = read('server', 'host', 'src', 'shared', 'core', 'GuardBreaker.java')
const jars = read('server', 'host', 'src', 'shared', 'core', 'Jars.java')
const healthRoutes = read('server', 'host', 'src', 'shared', 'routes', 'HealthRoutes.java')
const healthTs = read('client', 'apps', 'web', 'src', 'api', 'health.ts')
const settings = read('client', 'apps', 'web', 'src', 'views', 'SettingsView.vue')
const diagnostics = read('client', 'apps', 'web', 'src', 'views', 'DiagnosticsView.vue')
const play = read('client', 'apps', 'web', 'src', 'views', 'PlayView.vue')
const diagDoc = read('site', 'docs', 'reference', 'diagnostics.md')
const faqDoc = read('site', 'docs', 'guide', 'faq.md')

describe('后端：熔断只认 Guard 源与 gcall', () => {
  it('GuardBreaker.pendingOp 只解析 gcall / gcall-ok / gcall-throw', () => {
    expect(breaker).toContain('if (what.startsWith("gcall ")) {')
    expect(breaker).toContain('what.startsWith("gcall-ok ") || what.startsWith("gcall-throw ")')
    // gcall-throw 行尾带异常文本（含空格），配对时只取「站点.动作」第一段
    expect(breaker).toContain("int gap = op.indexOf(' ');")
    expect(breaker).not.toContain('if (what.startsWith("call ")) {')
    expect(breaker).not.toContain('what.startsWith("call-ok ") || what.startsWith("call-throw ")')
  })

  it('ApiServer.call 仅对 Guard 源写 gcall，且成功返回无条件写 gcall-ok', () => {
    expect(api).toContain('boolean guardSite = core.Jars.isGuardSite(site);')
    expect(api).toContain('if (guardSite && core.GuardBreaker.blocked(site)) {')
    expect(api).toContain('core.SearchTrace.mark("gcall " + site + "." + action);')
    expect(api).toContain('if (guardSite) core.SearchTrace.mark("gcall-ok " + site + "." + action);')
    expect(api).toContain('if (guardSite) core.SearchTrace.mark("gcall-throw " + site + "." + action + " " + t);')
    // gcall-ok 不能被 SearchTrace.verbose() 包住（默认 trace=1 也要配对）
    expect(api).not.toMatch(/if \(core\.SearchTrace\.verbose\(\)\)\s*core\.SearchTrace\.mark\("gcall-ok/)
    // 聚合搜索跳过也只对 Guard 源生效
    expect(api).toContain('if (core.Jars.isGuardSite(s) && core.GuardBreaker.blocked(s)) {')
  })

  it('Jars.isGuardSite 有缓存、剥 #n 多实例后缀、并在类缓存失效时清掉', () => {
    expect(jars).toContain('public static boolean isGuardSite(String site)')
    expect(jars).toContain('if (hash > 0) base = base.substring(0, hash);')
    expect(jars).toContain('GUARD_SITE_CACHE.put(site, yes)')
    const clears = jars.match(/GUARD_SITE_CACHE\.clear\(\);/g) || []
    expect(clears.length).toBeGreaterThanOrEqual(2) // reload + invalidateClassCache
  })

  it('启动时清掉旧版写进表里的非 Guard 记录（肥猫/豆瓣/_shell）', () => {
    expect(breaker).toContain('if (!core.Jars.isGuardSite(k)) {')
    expect(breaker).toContain('it.remove();')
  })

  it('解禁单个/全部与重置源健康都会清零 count 与 trial', () => {
    expect(breaker).toContain('e.put("blocked", false);\n        e.put("count", 0);\n        e.put("trial", false);')
    expect(breaker).toMatch(/e\.put\("blocked", false\);\s*e\.put\("count", 0\);\s*e\.put\("trial", false\);/)
    expect(breaker).toContain('boolean touched = e.optBoolean("blocked", false) || e.optInt("count", 0) > 0')
    expect(healthRoutes).toContain('core.GuardBreaker.clearAll();')
  })

  it('/api/_shell/* 显式 404，不能掉进站点分派', () => {
    expect(api).toContain('if (path.startsWith("/api/_shell/")) {')
    expect(api).toContain('shell endpoint not available')
  })

  it('熔断错误文案给出界面恢复路径', () => {
    expect(api).toContain('恢复：设置 → 诊断中心 → 体检 → 熔断 → 点「解禁」')
  })
})

describe('前端：用户找得到并使用解禁入口', () => {
  it('api/health.ts 暴露熔断查询与单源解禁', () => {
    expect(healthTs).toContain('export async function fetchGuardBreaker()')
    expect(healthTs).toContain('export async function clearGuardBreaker(site: string)')
    expect(healthTs).toContain("body: { site, clear: true }")
  })

  it('源健康弹框显示「已熔断」并提供行内「解禁」，重置会清熔断', () => {
    expect(settings).toContain('fetchGuardBreaker')
    expect(settings).toContain('clearGuardBreaker(s.key)')
    expect(settings).toContain("if (g?.blocked) return '已熔断'")
    expect(settings).toContain("if (g?.trial) return '熔断试用中'")
    expect(settings).toContain('@click="clearGuardForSite(s)"')
    expect(settings).toContain('解除全部加密 Guard 源的熔断')
  })

  it('播放失败页识别熔断报错并直达诊断中心体检页签', () => {
    expect(play).toContain('const guardBlockedError = computed')
    expect(play).toContain('/已自动禁用|已崩溃 \\d+ 次/')
    expect(play).toContain('去诊断中心解禁')
    expect(play).toContain("void router.push({ name: 'diagnostics', query: { tab: 'doctor' } })")
  })

  it('诊断中心支持 ?tab=doctor 直达，熔断区说明只针对 Guard 源并清零次数', () => {
    expect(diagnostics).toMatch(/const q = String\(route\.query\.tab \|\| ''\)[\s\S]{0,80}q === 'doctor'/)
    expect(diagnostics).toContain('void runDoctor()\n    void loadGuard()')
    expect(diagnostics).toContain('只针对加密 Guard 源（调用中崩溃 2 次才暂停）；解禁会清零次数')
    expect(diagnostics).toContain('guardState.value?.blocked')
  })
})

describe('文档：恢复入口写清楚（不改 bot）', () => {
  it('诊断手册与 FAQ 都给出「设置 → 诊断中心 → 体检 → 熔断」与接口', () => {
    for (const doc of [diagDoc, faqDoc]) {
      expect(doc).toContain('该源在当前设备已崩溃 2 次，已自动禁用')
      expect(doc).toContain('/api/debug/guard-breaker')
      expect(doc).toContain('去诊断中心解禁')
    }
    expect(faqDoc).toContain('普通源（肥猫子仓、豆瓣、drpy 等）不会触发')
  })
})
