import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-08 多包追加（方案 3）门禁。
 *
 * 目标：任意源包（自带顶层 jar + 站点 jar + 自己的全局表）通过「并入」
 * 叠加到当前配置后，每个包的站点仍按它自己的 jar/表工作；替换行为不变。
 * 这里锁住关键落点，防止后续重构把某一段删掉导致“能导入、一半站坏”。
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('多包追加：数据层', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('追加包快照写入 _packs，站点标 _pack，顶层 jar 下放到站点', () => {
    expect(server).toContain('private static String packIdFor(')
    expect(server).toContain('private static JSONObject snapshotPack(')
    expect(server).toContain('saved.put("_packs", packs)')
    expect(server).toContain('out.put("_pack", packId)')
    expect(server).toContain('out.put("jar", packJar)')
    expect(server).toContain('saved.remove("_packs")')
  })

  it('预览给出 stampCount/ownJarCount/packTables，供 UI 说明', () => {
    expect(server).toContain('.put("stampCount", stampCount)')
    expect(server).toContain('.put("ownJarCount", ownJarCount)')
    expect(server).toContain('.put("packTables", packTables)')
    expect(server).toContain('.put("packJvmOnly"')
    // js/py 站的 api 是脚本地址，不该被盖上包顶层 jar
    expect(server).toContain('api.startsWith("csp_") && out.optString("jar", "").isEmpty()')
  })

  it('检查更新按包过滤，不把其他包的站算成 removed', () => {
    expect(server).toContain('String checkPackId = packIdFor(cfgBase)')
    expect(server).toContain('boolean samePack = checkPack != null ? checkPackId.equals(sp) : sp.isEmpty()')
    expect(server).toContain('.put("tablesChanged", tablesChanged)')
    // 追加包下放的 jar 不能被当成“每站都有更新”
    expect(server).toContain('if (newJar.isEmpty()) newJar = fresh.optString("spider", "")')
  })

  it('TV 同步合并后的 saved，而不是新包原文', () => {
    expect(server).toContain('platform.Bridge.notifyConfigImported(saved.toString(), url, !isMerge)')
    expect(server).toContain('if (isMerge) absolutizeSavedJars(saved)')
  })

  it('追加包的 lives 并入（按 url 去重）', () => {
    expect(server).toContain('JSONArray packLives = packSnap.optJSONArray("lives")')
    expect(server).toContain('seenLive.add(u)')
  })

  it('包清单 / 卸载 / 导出接口', () => {
    expect(server).toContain('"/api/config/packs"')
    expect(server).toContain('"/api/config/packs/remove"')
    expect(server).toContain('"/api/config/export"')
    expect(server).toContain('private static JSONObject removeConfigPack(')
    expect(server).toContain('private static JSONObject exportConfigJson(')
    expect(server).toContain('private static void copyConfigTables(')
  })
})

describe('多包追加：运行时隔离', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  const jars = readRepo('server/host/src/shared/core/Jars.java')
  const siteCtx = readRepo('server/host/src/shared/core/SiteCtx.java')

  it('Jars 按包建 loader，站点按 _pack/站点 jar 定位', () => {
    expect(jars).toContain('mountAllPacks()')
    expect(jars).toContain('SITE_LOADERS.put(siteKey, loader)')
    expect(jars).toContain('PACK_MAIN.get(pack)')
    expect(jars).toContain('class SiteJarLoader extends URLClassLoader')
    // 站点级 jar 的 spider 和 parser 都必须子优先，否则包主 jar 会盖掉
    expect(jars).toContain('name.startsWith("com.github.catvod.parser.")')
    expect(jars).toContain('loadForSite(String site, String fqcn)')
    // 同名类跨包不能按类名互相覆盖：站点键必须带 #n
    expect(jars).toContain('String siteKey = n == 1 ? cls : cls + "#" + n')
    expect(jars).toContain('SITE_LOADERS.get(exact)')
  })

  it('取类/取表按站点，不再全局先命中', () => {
    expect(server).toContain('core.Jars.loadForSite(k, "com.github.catvod.spider." + k)')
    expect(server).toContain('loadClassForSite(site, "com.github.catvod.parser.Json" + e.url)')
    expect(server).toContain('private static JSONArray tableForSite(String site, String name)')
    expect(server).toContain('private static String packOf(String site)')
    // 多实例键 AppRJ#2 必须精确命中 B 包，不能剥成 AppRJ 后落回基础包
    expect(server).toContain('SITE_PACK.getOrDefault(s, "")')
    expect(server).toContain('tableForSite(core.SiteCtx.site(), "rules")')
    // 其余四张表也必须走同一个按站点取表入口
    for (const t of ['headers', 'hosts', 'ads', 'doh']) {
      expect(server).toContain(`tableForSite(core.SiteCtx.site(), "${t}")`)
    }
    expect(siteCtx).toContain('ThreadLocal<String> PACK')
  })

  it('解析/分片代理带上 site，Proxy 多包依次尝试', () => {
    expect(server).toContain('String site = req.optString("site"')
    expect(server).toContain('List<ParseEntry> all = loadParses(site)')
    expect(server).toContain('core.SiteCtx.set(site, packOf(site))')
    expect(server).toContain('List<Class<?>> proxies = new ArrayList<>(core.Jars.proxyClasses())')
    expect(jars).toContain('public static List<Class<?>> proxyClasses()')
  })

  it('TV 站点 jar 按运行时键登记（csp 类名#n，非 csp key#n）', () => {
    const localSites = readRepo('client/apps/tv/app/src/main/java/com/meow/tv/LocalSites.java')
    const host = readRepo('client/apps/tv/app/src/main/java/com/meow/tv/LocalSpiderHost.java')
    expect(localSites).toContain('registerSiteJar(s.key, s.jar, s.md5)')
    expect(localSites).toContain('int n = seenCsp.merge(cls, 1, Integer::sum)')
    expect(localSites).toContain('String key = n == 1 ? cls : cls + "#" + n')
    expect(localSites).not.toContain('registerSiteJar(api.substring(4)')
    // 多实例站点要精确命中自己的 jar，不能剥成基名后拿错包
    expect(host).toContain('String[] jm = SITE_JAR.get(exact)')
  })

  it('Android 取类必须带 site（否则同名类跨包全局先命中）', () => {
    const bridge = readRepo('server/host/src/shared/platform/Bridge.java')
    const gateway = readRepo('client/apps/tv/app/src/main/java/com/meow/tv/GatewayServer.java')
    expect(bridge).toContain('interface SiteClassLoaderHook')
    expect(bridge).toContain('loadClassForSite(String site, String fqcn)')
    expect(server).toContain('platform.Bridge.loadClassForSite(site, fqcn)')
    expect(gateway).toContain('installSiteClassLoader')
  })
})

describe('多包追加：UI 与顺序', () => {
  const view = read('src/views/SettingsView.vue')
  const store = read('src/stores/app.ts')
  const header = read('src/components/layout/AppHeader.vue')
  const api = read('src/api/index.ts')

  it('并入不再因顶层 jar 不同而禁用，并说明新站用自己的程序包/表', () => {
    expect(view).toContain('const mergeBlocked = computed(')
    expect(view).toContain('新站会使用它自己的程序包和表')
    expect(view).toContain('cfgPreview.packJvmOnly')
    expect(view).not.toContain("if (importMode.value === 'merge' && mergeBlocked.value)")
  })

  it('同名冲突默认两个都要，并显示选中项白话说明', () => {
    expect(view).toContain("const importConflict = ref<ImportConflict>('both')")
    expect(view).toContain('两个都保留；冲突站并存，各自用自己的程序和表。')
    expect(view).toContain('保留现在的站；导入里与它冲突的站不加入。')
    expect(view).toContain('用导入的站替换现在的冲突站；旧站不再保留。')
    expect(view).toContain('同一个 key 但 api 不同时：{{ conflictHint }}')
  })

  it('替换模式的预览用替换口径，不写成“并”', () => {
    expect(view).toContain("importMode === 'replace' ? '这样替换会' : '这样并会'")
    expect(view).toContain('同名覆盖')
    expect(view).toContain("importMode === 'replace' ? '同名站' : '同名冲突'")
    expect(view).toContain("importMode === 'replace' ? '替换后' : '写入后'")
  })

  it('豆瓣固定第一，内置源（红果）固定紧跟第二，追加包按 packOrder 分组', () => {
    expect(store).toContain("if (a.key === 'Douban' && b.key !== 'Douban') return -1")
    expect(store).toContain("a.api?.startsWith('builtin:') || a.key === '红果'")
    expect(store).toContain("if (aBuiltin !== bBuiltin) return aBuiltin ? -1 : 1")
    expect(store).toContain('const ap = a.packOrder ?? 0')
    expect(header).toContain('const siteGroups = computed(')
    expect(header).toContain('v-for="g in siteGroups"')
  })

  it('后端 /api/sites 也稳定排序：豆瓣 → 内置源（红果）→ 其余', () => {
    const server = readRepo('server/host/src/shared/ApiServer.java')
    expect(server).toContain('ordered.sort((a, b) -> Integer.compare(siteOrderRank')
    expect(server).toContain('private static int siteOrderRank(String key, String name)')
    expect(server).toContain('if (isBuiltinCmsSite(key)) return 1')
  })

  it('解析/代理请求带 site，后端按包取表', () => {
    expect(api).toContain('body: { url, flag, name, site }')
    expect(api).toContain("if (opts?.site) params.set('site', opts.site)")
  })

  it('设置页有源包清单、卸载与导出单包', () => {
    expect(view).toContain('fetchConfigPacks')
    expect(view).toContain('removeConfigPack')
    expect(view).toContain('导出范围')
    expect(view).toContain('完整多包只有猫窝自家端能按包取表')
  })
})
