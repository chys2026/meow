import { describe, it, expect } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { mergeSubnets } from '../src/utils/lanScanWeb'

/**
 * 2026-12-07 两件用户报障的门禁。
 *
 * 一、PC 扫描不到 fpk：
 *   桌面端页面 origin 是 `tauri.localhost`、保存的地址常是回环，页面推不出网段，
 *   原实现只兜底扫 192.168.1/192.168.0 —— 家里是 192.168.31.x / 10.x 的永远零结果。
 *   修法：后端用自己网卡报真实网段（`/api/net/lan`），前端优先用它。
 *
 * 二、多仓里「饭太硬 / 王二小」显示"一个都加载不了"：
 *   `inJar` 是拿**本机当前** jar 算的，这两个仓的站点都在它们自带的源包里，
 *   数字本身没错、措辞读起来像"仓坏了"。修法：`ownSpider` + `hintDetail`。
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('局域网扫描：网段候选', () => {
  it('真实网段（后端网卡）排在兜底网段之前，且去重', () => {
    expect(mergeSubnets([], ['192.168.31'])).toEqual(['192.168.31'])
    expect(mergeSubnets(['192.168.1'], ['192.168.1', '192.168.31'])).toEqual([
      '192.168.1',
      '192.168.31',
    ])
  })

  it('有真实线索时不再扫兜底网段（否则白等一轮）', () => {
    const out = mergeSubnets([], ['10.0.0'])
    expect(out).not.toContain('192.168.1')
    expect(out).not.toContain('192.168.0')
  })

  it('没有任何线索才用兜底网段', () => {
    expect(mergeSubnets([], [])).toEqual(['192.168.1', '192.168.0'])
  })

  it('非法网段与非 /24 形态被丢掉，最多保留两个', () => {
    expect(
      mergeSubnets([], ['localhost', '192.168', '1.2', '192.168.1.5', '192.168.1']),
    ).toEqual(['192.168.1'])
    expect(mergeSubnets([], ['192.168.1', '192.168.2', '192.168.3'])).toHaveLength(2)
    // 全都是垃圾时仍退回兜底，不能一个网段都不扫
    expect(mergeSubnets([], ['localhost', '1.2'])).toEqual(['192.168.1', '192.168.0'])
  })

  it('扫描结果带上实际扫过的网段，供"没找到"时说明覆盖面', () => {
    const src = read('src/utils/lanScanWeb.ts')
    expect(src).toContain('return { hits: uniqS, probed: -1, subnets: [], httpsBlocked }')
    expect(src).toContain('export async function scanLanBackends(')
  })

  /**
   * 2026-12-07 两轮反馈：
   *   · 「扫描好慢」→ 后端按显示名过滤虚拟网卡；前端逐段早停；30011 降级为补扫。
   *   · 「偶尔漏扫」→ 700ms/80 并发在 WebView2 里会把 20ms 的响应拖过超时。
   *     现在先串行复核「缓存里 + 当前手填」的已知后端（2.5s），再 60 并发/1200ms sweep。
   */
  it('漏扫兜底：后端代扫 /api/net/scan，前端只补手填后端', () => {
    const server = readRepo('server/host/src/shared/ApiServer.java')
    expect(server).toContain('"/api/net/scan".equals(path)')
    expect(server).toContain('private static JSONObject netScanJson()')
    expect(server).toContain('private static void tryConnect(')
    const src = read('src/utils/lanScanWeb.ts')
    expect(src).toContain('serverHits: Array<{ url: string; version?: string; sites?: number }> | null = null')
    expect(src).toContain('if (manual && isLanUrl(manual)')
    const api = read('src/api/index.ts')
    expect(api).toContain('export async function getServerScan()')
    expect(api).toContain("'/api/net/scan'")
  })

  it('扫描耗时与可靠性：虚拟网卡过滤 + 分段早停 + 已知后端复核', () => {
    const server = readRepo('server/host/src/shared/ApiServer.java')
    expect(server).toContain('virtualNicName(d)')
    expect(server).toContain('d.contains("vmnet")')
    const src = read('src/utils/lanScanWeb.ts')
    expect(src).toContain('const PROBE_TIMEOUT_MS = 1200')
    expect(src).toContain('const CONFIRM_TIMEOUT_MS = 2500')
    expect(src).toContain('if (local.length) break')
    // 已知后端必须先复核，否则"上次有、这次漏"
    expect(src).toContain('const known = new Set<string>()')
    expect(src).toContain('const h = await probe(u, CONFIRM_TIMEOUT_MS)')
    // 30011 只在常规端口零命中时补扫
    expect(src).toContain('const FALLBACK_PORTS = [30011]')
    expect(src).toContain('if (!hits.length && subnets.length)')
  })
})

describe('后端网段端点：/api/net/lan', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('显式路由表里有它（不写就会被站点分派当成 site=net）', () => {
    expect(server).toContain('"/api/net/lan".equals(path)')
    expect(server).toContain('private static JSONObject lanSubnetsJson()')
  })

  it('只报私有网段且跳过 /16 容器网段与虚拟网卡', () => {
    expect(server).toContain('getNetworkPrefixLength() < 24')
    expect(server).toContain('privateSubnet(sub)')
    expect(server).toContain('n.startsWith("docker")')
    // VM 网卡宿主常是 .1：排在后面（前端按顺序扫、命中即停）
    expect(server).toContain('private static int rankSubnet(String ip)')
  })
})

describe('多仓：探测提示只报站数，不重复解释换源包', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  const settings = read('src/views/SettingsView.vue')

  it('探测结果带 ownSpider / hintDetail，提示去专业化', () => {
    expect(server).toContain('o.put("ownSpider", ownSpider)')
    expect(server).toContain('o.put("hintDetail"')
    expect(server).toContain('"按现在的源包 0 站能用"')
    expect(server).toContain('"按现在的源包只有 " + usable + " 站能用"')
    // 2026-12-14：缺组件从 hint 里拆出来进 evidence（行内只放一颗短胶囊 + 一行小字）
    expect(server).toContain('gaps.add(needPy + " 站缺 Python 运行时")')
    expect(server).toContain('if (!gaps.isEmpty()) o.put("evidence", String.join(" · ", gaps))')
    expect(server, '结论里不再拼"要先装组件"那句长文案').not.toContain('整仓站点都要先装组件')
    // 2026-12-10 用户口径：行内提示只报站数，"切过去会换源包"重复且多余
    expect(server, '行内提示不要再说换源包').not.toContain('切过去会换源包')
    expect(server, '不要再出现"跑不了"的旧口径').not.toContain('该壳只带 ARM 原生库')
  })

  it('设置页列表用 hintDetail 做 title，并纠正"我们 jar"的口径', () => {
    expect(settings).toContain('e.hintDetail ||')
    expect(settings).toContain('按现在的源包能带起来多少站')
  })
})

describe('PC 连外部后端（fpk）', () => {
  const settings = read('src/views/SettingsView.vue')
  const api = read('src/api/index.ts')

  it('扫描前先取后端网段', () => {
    expect(settings).toContain('const extra = await getLanSubnets()')
    expect(settings).toContain('scanLanBackends(extra, serverHits)')
    expect(api).toContain('export async function getLanSubnets()')
    expect(api).toContain("request<{ subnets?: string[] }>('/api/net/lan'")
  })

  it('扫描没结果、地址还是本机时不再静默关闭弹框（"点了没反应"）', () => {
    expect(settings).toContain("webScan.msg = '还没填地址")
    expect(settings).toContain('if (isLoopbackUrl(addr) && !webScan.found.length)')
  })

  /**
   * ★ 2026-12-07 真因回归门禁：「保存并重连」在所有非 iOS 平台静默失效。
   *
   * 旧实现把 computed `iosBackendConfigurable` 直接当条件（对象恒 truthy），
   * 导致 PC / Web / TV 也进 iOS 分支静默 return。现在身份统一用布尔
   * `const ios = isIosShell()`，条件必须直接用 `if (ios)`，不能再把对象/computed
   * 当条件使用。
   */
  it('iOS 分支用布尔身份判断（不能把 computed 当 truthy 吞掉所有平台保存）', () => {
    expect(settings).toContain('const ios = isIosShell()')
    expect(settings).toContain('if (ios) {')
    expect(settings, '不能又把 computed/对象直接当条件').not.toMatch(
      /if\s*\(\s*iosBackendConfigurable\s*\)/,
    )
  })

  it('30011 / 飞牛网关地址的失败文案给对端口', () => {
    expect(settings).toContain('function backendFailHint(url: string): string')
    expect(settings).toContain("u.port === '30011'")
    expect(settings).toContain("u.pathname.startsWith('/app/')")
    expect(settings).toContain('${backendFailHint(url)}')
  })

  /**
   * 2026-12-07 用户纠正：JVM 端**已经有** Guard 适配器（jvm/GuardShell，
   * unidbg 在 amd64 上模拟 ARM 壳），实测能把饭太硬/王二小的 .guard 解成
   * 明文 jar 并挂载。所以"加密壳 = 本机跑不了"是错的口径：
   *   · 解密失败 → 报真实错误
   *   · 解密成功 → 只说"个别站点可能缺 Android 组件"，不能吓人
   */
  it('加密 Guard 壳按 jars[].ok 分档：失败报错误，成功不报"跑不了"', () => {
    expect(settings).toContain('h?.jarEncrypted')
    expect(settings).toContain('加密 Guard 壳未装载')
    expect(settings).toContain('jars.find((j) => j?.encrypted && j?.ok === false)')
    expect(settings, '又写回了"本机跑不了"的旧口径').not.toContain('源包是加密壳，本机跑不了')
  })

  it('后端不再按 ABI 断言 Guard 跑不了（Jars 文案回归门禁）', () => {
    const jars = readRepo('server/host/src/shared/core/Jars.java')
    // 去掉注释再看：注释里保留了旧文案作为"别再写回去"的说明
    const code = jars.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\n]*/g, '')
    expect(code, '旧文案会把"已解密挂载"误报成整体不可用').not.toContain('该壳只带 ARM 原生库')
    expect(jars).toContain('unidbg 适配器')
    expect(jars).toContain('加密源包：已解密挂载')
    expect(api).toContain('jarEncrypted?: string')
  })
})

describe('源 jar 状态块：不叠词、不孤悬、成功解密不标黄', () => {
  const settings = read('src/views/SettingsView.vue')

  it('不再硬编码「加密 Guard 壳：」（后端 encryptedReason 已带「加密源包：」）', () => {
    expect(settings).not.toContain('— 加密 Guard 壳：{{')
    expect(settings).toContain("j.encryptedReason || '加密源包（本构建不支持解密）'")
  })

  it('只在读取/导入结果在场时显示（否则会孤悬在多仓列表下面）', () => {
    expect(settings).toContain('cfgJars.length && (cfgPreview || cfgSummary)')
  })

  it('读取结果组紧挨预览卡、排在多仓候选列表之前（2026-12-07 第二轮：只在下方挂着仍算孤悬）', () => {
    const preview = settings.indexOf('data-cfg-preview')
    const result = settings.indexOf('导入后的出站体检结论')
    const rows = settings.indexOf('多仓候选：按"能用几站"排序')
    expect(preview).toBeGreaterThan(0)
    expect(result).toBeGreaterThan(preview)
    expect(rows).toBeGreaterThan(result)
  })

  it('加密但已挂载走中性色，只有真失败才标黄', () => {
    expect(settings).toContain("j.ok && j.md5Ok ? 'text-ink-3' : 'text-warn'")
  })
})

describe('Guard 适配器：ext 必须一路传到 init', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  const jars = readRepo('server/host/src/shared/core/Jars.java')
  const shell = readRepo('server/host/src/jvm/GuardShell.java')
  const serve = readRepo('server/tools/guard/src/jvm/GuardServeMain.java')

  /**
   * 2026-12-07 实测：WoGG 的 ext 是 `{"Cloud-drive":"tvfan/…"}`，
   * companion 里 init(Context, "") 直接 `new JSONObject("")` 抛 JSONException，
   * 站点恒空。ext 是站点的业务配置，不是可选装饰。
   */
  it('ApiServer → Jars → GuardShell → companion 四段都带 ext', () => {
    expect(server).toContain('forwardGuard(site, action, body,')
    expect(server).toContain('EXT.getOrDefault(site, "")')
    expect(jars).toContain('public static String forwardGuard(String site, String action, String body, String ext)')
    expect(shell).toContain('public static String forward(Class<?> c, String site, String action, String body, String ext)')
    expect(shell).toContain('writeString(out, ext == null ? "" : ext)')
    expect(serve).toContain('ext = readString(in)')
    expect(serve).toContain('.invoke(o, app, ext == null ? "" : ext)')
  })

  it('init 失败不再静默（否则只能看到 home 返回空）', () => {
    expect(serve).toContain('init FAIL')
  })

  it('Android 桩覆盖 Guard 载荷高频引用', () => {
    for (const rel of [
      'server/host/src/android/widget/Button.java',
      'server/host/src/android/widget/Adapter.java',
      'server/host/src/android/widget/ListAdapter.java',
      'server/host/src/android/database/Cursor.java',
      'server/host/src/android/database/sqlite/SQLiteClosable.java',
      'server/host/src/android/database/sqlite/SQLiteDatabase.java',
    ]) {
      expect(existsSync(join(REPO, rel)), `缺桩：${rel}`).toBe(true)
    }
    const pm = readRepo('server/host/src/android/content/pm/PackageManager.java')
    expect(pm).toContain('class NameNotFoundException')
    // BiliGuard 系 init 要 getApplicationInfo(String,int)，缺了 7 个站全挂
    expect(pm).toContain('ApplicationInfo getApplicationInfo(String p, int f)')
    for (const rel of [
      'server/host/src/android/content/pm/ApplicationInfo.java',
      'server/host/src/android/webkit/WebView.java',
      'server/host/src/android/webkit/WebSettings.java',
      'server/host/src/android/webkit/WebViewClient.java',
      'server/host/src/android/webkit/WebResourceRequest.java',
      'server/host/src/android/webkit/CookieManager.java',
    ]) {
      expect(existsSync(join(REPO, rel)), `缺桩：${rel}`).toBe(true)
    }
  })
})

/**
 * 2026-12-13 iOS 真机三连（用户报障原文）：
 *   ① 多仓里「Park源」显示"这个仓的站点现在一个都加载不了"，实际是统计没算 park:；
 *   ② 切到 Park 源后真跑不了 —— `park:` 被送进 pyrt（只跑 .py、只转发 .js）；
 *   ③ 设置页在 0 个 .py 站时把 CPython 的「按需未启动」显示成红字「不可用」。
 */
describe('iOS 运行时：park 统计 / park 路由 / CPython 按需启动', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  const jars = readRepo('server/host/src/shared/core/Jars.java')
  const panel = read('src/components/common/RuntimeDepsPanel.vue')
  const node = readRepo('client/apps/ios/Meow/NodeBridge.swift')
  const supervisor = readRepo('client/apps/ios/Meow/RuntimeSupervisor.swift')

  it('park: / hgx: 站进统计桶，不再"四个桶全 0 → 一个都加载不了"', () => {
    expect(server).toContain('apiLow.startsWith("park:")')
    expect(server).toContain('apiLow.startsWith("hgx:")')
    expect(server).toContain('int csp = 0, inJar = 0, dir = 0, script = 0, scriptPy = 0, park = 0, hgx = 0, hpp = 0, cat = 0;')
    expect(server).toContain('int engineUsable = engineUp ? park + hgx + hpp + cat : 0;')
    expect(server).toContain('o.put("nodeEngine", (park + hgx + hpp + cat) > 0')
    expect(server).toContain('apiLow.startsWith("cat:")')
  })

  it('Node 引擎判定不认 pyrt（否则整仓 park 站会被判成能用）', () => {
    expect(server).toContain('private static boolean nodeEngineUsable()')
    expect(server).toContain('return runtimeHealth(js) && !runtimeSupportsPy();')
  })

  it('park:/hgx: 路由先 drpy 再 jsRuntime（pyrt 跑不了 Node 引擎）', () => {
    const parkRoute = server.slice(server.indexOf('String parkBase = ""'))
    expect(parkRoute, 'park 必须先看 drpyRuntimeAddr').toContain('if (parkBase.isEmpty()) parkBase = drpyRuntimeAddr();')
    expect(server).toContain('if (hgxBase.isEmpty()) hgxBase = drpyRuntimeAddr();')
  })

  it('iOS 壳把 drpy 地址写进 parkRuntimeAddr/hgxRuntimeAddr', () => {
    expect(node).toContain('static func writeEngineRuntimes(url: String)')
    expect(node).toContain('for key in ["parkRuntimeAddr", "hgxRuntimeAddr", "drpyRuntimeAddr"]')
    expect(node).toContain('writeEngineRuntimes(url: "http://127.0.0.1:\\(drpyPort)")')
    expect(supervisor).toContain('NodeBridge.writeEngineRuntimes(')
  })

  it('CPython 按需未启动（disabled）不再显示成「不可用」', () => {
    expect(panel).toContain("if (iosPyState.value === 'disabled' || iosPyState.value === 'pending') return 'idle'")
    expect(panel).toContain("'未启动（当前配置无 .py 站）'")
  })

  it('加密源包在无解密能力的端上直说「本端不支持」，不再劝用户重导', () => {
    expect(jars).toContain('public static boolean guardSupported()')
    expect(jars).toContain('if (Transcode.isIos()) {')
    expect(jars).toContain('core.GuardLocal.available()')
    expect(jars).toContain('"本端不支持加密源包"')
    expect(server).toContain('if (core.Jars.guardSupported()) caps.put("guard");')
  })

  it('多仓缓存带运行时指纹，运行时变了不再冒充现状', () => {
    expect(server).toContain('private static String depotRuntimeFingerprint()')
    expect(server).toContain('.put("rtfp", depotRuntimeFingerprint())')
    expect(server).toContain('boolean runtimeChanged = c.has("rtfp")')
  })

  it('/api/health 的 pyRuntimeAddr 跟实际路由一致（不再与 /api/policy 打架）', () => {
    expect(server).toContain('if (pyAddr.isEmpty() && "running".equals(pyState))')
    expect(server).toContain('o.put("pyRuntimeState", pyState);')
  })
})

/**
 * 2026-12-14 用户（竖屏多仓探测）：
 *   ① 运行时变化时八个仓每行都挂「运行时已变化…」，行行超长换行；
 *   ② 有的提示顶出卡片右边界；
 *   ③ 同一列提示时灰时绿，问"为什么有时是灰的"；
 *   ④ 点「切到这个仓」没有任何反馈。
 */
describe('多仓探测列表：旧口径提示收口 + 胶囊色调 + 切仓 loading', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  const settings = read('src/views/SettingsView.vue')
  const api = read('src/api/index.ts')

  it('运行时变化只在「重新探测」说一次，不再往每条 hint 尾巴上拼', () => {
    expect(server, '后端只打 staleRuntime 标记').toContain('e.put("staleRuntime", true);')
    expect(server, '不再拼接那句后缀').not.toContain('"运行时已变化，点「重新检测」重算"')
    expect(server).toContain('.put("runtimeChanged", runtimeChanged)')
    // 前端读标记，落在探测按钮下面的独立一行
    expect(api).toContain('runtimeChanged?: boolean')
    expect(settings).toContain('depotRuntimeChanged ? \'运行时已变化，下面的数字是旧口径\'')
  })

  it('探测结果带 usable，前端只按它定色调（不再让 jarKnown 决定灰/绿）', () => {
    expect(server).toContain('o.put("usable", usable);')
    expect(api).toContain('usable?: number')
    expect(settings).toContain('function depotToneClass(e: DepotEntry): string')
    expect(settings).toContain("return u >= 5 ? 'bg-ok/15 text-ok' : 'bg-warn/15 text-warn'")
    // 判不了时用 bg-card（看得见），不再是 bg-field 这种和行底色一样的隐形胶囊
    expect(settings).toContain("if (u === null) return 'bg-card text-ink-3'")
    expect(settings, '旧口径按 jarKnown 涂灰的写法要清掉').not.toContain(
      "e.jarKnown === false\n                ? 'bg-field text-ink-3'",
    )
  })

  it('仓名不会被长提示挤成竖排：结论独占第二行', () => {
    // 第一行只有仓名 / 当前 / 切仓按钮
    expect(settings).toContain('class="flex items-center gap-2"')
    // 第二行才是胶囊 + evidence，各自 break-words 折行
    expect(settings).toContain(
      'class="min-w-0 max-w-full rounded-full px-2 py-0.5 text-[10px] leading-snug break-words"',
    )
    expect(settings).toContain('v-if="e.ok && e.evidence"')
    // 2026-12-14 用户：「脚本源的提示还是长，把子仓名字都挤成一条了」
    // 仓名/胶囊/按钮不能再挤在同一条 flex 行里
    expect(settings, '旧的一条行写法要清掉').not.toContain(
      'class="min-w-[4.5rem] flex-1 break-words text-xs"',
    )
    expect(api).toContain('evidence?: string')
  })

  it('旧口径缓存（v1）标 legacy，提示重探一次', () => {
    expect(server).toContain('private static final int DEPOT_CACHE_V = 2;')
    expect(server).toContain('boolean legacy = c.optInt("v", 0) < DEPOT_CACHE_V;')
    expect(api).toContain('legacy?: boolean')
    expect(settings).toContain("depotLegacy.value = r.legacy === true")
  })

  it('「切到这个仓」有 loading：按钮转「切换中…」并锁住其它行', () => {
    expect(settings).toContain("const depotSwitchUrl = ref('')")
    expect(settings).toContain("{{ depotSwitchUrl === e.url ? '切换中…' : '切到这个仓' }}")
    expect(settings).toContain(':disabled="cfgBusy || !!depotSwitchUrl"')
    expect(settings).toContain('if (cfgBusy.value || depotSwitchUrl.value) return')
  })
})
