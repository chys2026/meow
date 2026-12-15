import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-03 出站体检（飞牛论坛反馈）回归门禁。
 *
 * 用户场景：源"返回空 / 直播黑屏"，真因是部署机（fnOS）防火墙拦**出站**端口，
 * 放行后同一批源立刻可用。应用要能：
 *  ① 从配置提取站点/直播源端口并由后端 TCP 探活（区分超时/拒绝/DNS）；
 *  ② 记录运行时真实失败（CMS 拉取 / 播放代理 / 直播列表）；
 *  ③ 在导入完成与「维护 → 出站端口」给出"放行哪些端口"的可行动提示。
 */
const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8').replace(/\r\n/g, '\n')
}

const api = read('server', 'host', 'src', 'shared', 'ApiServer.java')
const stats = read('server', 'host', 'src', 'shared', 'core', 'EgressStats.java')
const cms = read('server', 'host', 'src', 'shared', 'sources', 'CmsSource.java')
const sourcesTxt = read('server', 'host', 'sources.txt')
const apiIndex = read('client', 'apps', 'web', 'src', 'api', 'index.ts')
const settings = read('client', 'apps', 'web', 'src', 'views', 'SettingsView.vue')

describe('后端：出站体检路由与探活', () => {
  it('/api/egress 两条路由必须显式注册且在站点分派之前', () => {
    expect(api).toContain('"/api/egress".equals(path)')
    expect(api).toContain('"/api/egress/audit".equals(path)')
    const idxRoute = api.indexOf('"/api/egress".equals(path)')
    const idxSites = api.indexOf('if ("/api/sites".equals(path))')
    expect(idxRoute, '/api/egress 要排在 /api/sites 的站点分派之前').toBeGreaterThan(-1)
    expect(idxRoute).toBeLessThan(idxSites)
  })

  it('探活只收配置派生的目标，不接收任意目标（不能变成端口扫描器）', () => {
    expect(api).toContain('private static JSONArray egressTargets(boolean resolvePools)')
    // audit 处理器里不读 body 的 targets 字段
    const audit = api.slice(api.indexOf('private static String egressAuditJson'))
    expect(audit).not.toContain('optJSONArray("targets")')
    expect(api).toContain('s.connect(new java.net.InetSocketAddress(host, port), 2000)')
  })

  it('目标来源 = 站点 api + ext 递归 + 池子解析 + 直播源 + jar 内提取', () => {
    expect(api).toContain('addEgressTarget(map, api, "站点 "')
    expect(api).toContain('addEgressTarget(map, l.optString("url", ""), "直播 "')
    expect(api).toContain('collectHttpUrls(s.opt("ext"), extUrls, 0)')
    expect(api).toContain('resolveExtPools(extPoolSites, map)')
    expect(api).toContain('.put("source", source == null ? "" : source)')
    // jar 站（csp_*）由 addSpiderJarTargets 从 jar 字节里提取，配置层没有 URL
    expect(api).toContain('addSpiderJarTargets(map)')
  })

  it('ext 指向的域名池：GET 第一行 + 5 分钟缓存 + 记录变化', () => {
    expect(api).toContain('private static JSONObject resolvePoolBase(String url)')
    expect(api).toContain('Accept-Encoding", "identity"')
    expect(api).toContain('out == null ? 60_000L : 300_000L')
    expect(api).toContain('private static JSONArray poolReportJson()')
    expect(api).toContain('.put("changed", !old.isEmpty() && !old.equals(base))')
  })

  it('EgressStats 分类：timeout=被拦疑似，refused=源站没开', () => {
    expect(stats).toContain('if (t instanceof java.net.SocketTimeoutException) return "timeout";')
    expect(stats).toContain('if (t instanceof java.net.ConnectException) return "refused";')
    expect(stats).toContain('if (t instanceof java.net.UnknownHostException) return "dns";')
    // 只记异常不记 HTTP 状态（403/404 是源站行为，混进来会让结论失真）
    expect(stats).not.toContain('recordHttpStatus')
  })

  it('运行时画像挂钩：CMS / 播放代理 / 直播列表三处失败都要记录', () => {
    expect(cms).toContain('core.EgressStats.recordFromUrl(base, t, "CMS")')
    expect(api).toContain('core.EgressStats.recordFromUrl(current, e, "播放")')
    expect(api).toContain('core.EgressStats.recordFromUrl(url, t, "直播")')
    // 新 Java 必须进编译清单（AGENTS §四：漏了就是"编译过了但没编进去"）
    expect(sourcesTxt).toContain('server/host/src/shared/core/EgressStats.java')
  })

  it('直播列表失败要给出可行动原因（不再是 parse failed）', () => {
    expect(api).toContain('连接源站超时')
    expect(api).toContain('请放行该端口后重试')
    expect(api).not.toContain('"msg", "parse failed: " + t')
  })
})

describe('后端：jar 站端口提取（肥猫类配置）', () => {
  it('探活目标包含 spider jar 内的 URL 常量', () => {
    expect(api).toContain('addSpiderJarTargets(map)')
    expect(api).toContain('jar 站点包')
    expect(api).toContain('https?://[A-Za-z0-9.')
    // 有预算上限：极端包不能把探活拖爆
    expect(api).toContain('int budget = 48;')
  })
})

describe('前端：设置页出站体检 + 导入后提示', () => {
  it('API 客户端：POST /api/egress/audit + GET /api/egress', () => {
    expect(apiIndex).toContain("'/api/egress/audit'")
    expect(apiIndex).toContain("method: 'POST'")
    expect(apiIndex).toContain("'/api/egress'")
  })

  it('维护区有「出站端口」卡片与检测按钮', () => {
    expect(settings).toContain('检测源站/直播端口从部署机是否可达')
    expect(settings).toContain('runEgressAudit()')
    expect(settings).toContain('开始检测')
  })

  it('列表只显示不可达目标（可达的不列）', () => {
    expect(settings).toContain('egressBad')
    expect(settings).toContain("egressTargets.value.filter((t) => t.kind && t.kind !== 'ok')")
    expect(settings).toContain('个不可达，只显示前')
    // 旧实现把可达目标也列出来的写法不允许再出现
    expect(settings).not.toContain('egressTargets.slice(0, EGRESS_SHOW_MAX)')
  })

  it('超时提示要写到"去哪个防火墙放行"', () => {
    expect(settings).toContain('防火墙 → 出站规则')
    expect(settings).toContain('放行这些 TCP 端口后重试')
  })

  it('导入完成后自动体检，结果单独成行提示', () => {
    expect(settings).toContain('void runEgressAudit({ silent: true })')
    expect(settings).toContain('cfgEgressHint')
    // 模板里渲染提示
    expect(settings).toContain('v-if="cfgEgressHint"')
  })

  it('新开关复用设置页 ToggleSwitch（不用裸 checkbox）', () => {
    expect(settings).toContain('label="每天检查源更新"')
    expect(settings).toContain('label="深度扫描包含详情"')
    expect(settings).toContain('<ToggleSwitch')
  })

  it('出站卡片：复制端口 / 深度扫描 / 池子变化提示', () => {
    expect(settings).toContain('复制端口')
    expect(settings).toContain('copyEgressPorts')
    expect(settings).toContain('深度扫描')
    expect(settings).toContain('runEgressScan')
    expect(settings).toContain('域名池地址已变化')
  })
})

describe('后端：源生命周期（刷新/检查更新/定时）', () => {
  it('三条源路由显式注册且在站点分派之前', () => {
    expect(api).toContain('"/api/source/refresh".equals(path)')
    expect(api).toContain('"/api/source/check-update".equals(path)')
    const idx = api.indexOf('"/api/source/refresh".equals(path)')
    const idxSites = api.indexOf('if ("/api/sites".equals(path))')
    expect(idx).toBeGreaterThan(-1)
    expect(idx).toBeLessThan(idxSites)
  })

  it('刷新源地址 = 清实例缓存 + 清搜索缓存，不碰配置', () => {
    const start = api.indexOf('private static String sourceRefreshJson()')
    const fn = api.slice(start, api.indexOf('private static String activeSourceUrl()', start))
    expect(fn).toContain('CACHE.clear()')
    expect(fn).toContain('SEARCH_CACHE.clear()')
    expect(fn).not.toContain('backupConfigBeforeImport')
  })

  it('检查更新复用导入的抓取管线（HTML→/tv、base64、多仓）', () => {
    expect(api).toContain('private static JSONObject fetchSourceDoc(String url)')
    expect(api).toContain('fetchTextAccel(base, IMPORT_TIMEOUT_MS, null)')
    expect(api).toContain('looksLikeHtml(raw)')
    expect(api).toContain('appendTvPath(base)')
    expect(api).toContain('repoOf(urls, 0, base)')
  })

  it('定时检查默认关闭，只提示不自动应用', () => {
    expect(api).toContain('startSourceCheckScheduler()')
    expect(api).toContain('sc.optBoolean("enabled", false)')
    expect(api).toContain('sourceAutoCheck')
  })
})

describe('后端：深度扫描 + /proc 观测', () => {
  it('扫描逐站走内部 dispatch，home 可选 detail', () => {
    expect(api).toContain('private static String egressScanJson(String body)')
    expect(api).toContain('private static JSONObject scanOneSite(')
    expect(api).toContain('"/home"')
    expect(api).toContain('"/detail"')
    expect(api).toContain('core.MemoryExchange')
    // 多实例 key 的 # 必须编码，否则 URI 当 fragment 截掉
    expect(api).toContain('key.replace("#", "%23")')
  })

  it('观测读 /proc/self，非 Linux 明确 unavailable', () => {
    const obs = read('server', 'host', 'src', 'shared', 'core', 'EgressObserver.java')
    expect(obs).toContain('/proc/self/net/tcp')
    expect(obs).toContain('/proc/self/fd')
    expect(obs).toContain('socket:[')
    expect(obs).toContain('available()')
    expect(sourcesTxt).toContain('server/host/src/shared/core/EgressObserver.java')
  })
})
