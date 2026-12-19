import platform.Headers;
import platform.HttpExchange;
import platform.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 影视仓 Web/PC 后端。
 *
 * 在原有 SpiderHost 基础上扩展成给 Vue 前端用的 REST API：
 *
 *   GET  /api/health
 *   GET  /api/sites
 *   GET  /api/config
 *   POST /api/{site}/home|category|detail|search|play|action
 *   POST /api/search                多站聚合搜索
 *   GET  /api/proxy/danmaku         弹幕（Fongmi 协议，两段式）
 *   GET  /api/proxy/stream          视频代理（注入 Referer/UA，支持 Range）
 *   GET  /api/proxy/hxq             韩圈代理
 *
 * 启动：java -cp "classes;libs/*" ApiServer [port]
 */
public class ApiServer {

    private static volatile int port = 9979;

    /**
     * 当前实际监听端口。
     *
     * <p>片库 SMB 转码（F2，2026-11-17）不再预拷整份文件，而是把
     * {@code http://127.0.0.1:<port>/api/library/stream?...} 交给 ffmpeg 自己拉，
     * 所以运行期必须能读到真实端口（PC 会顺延、TV 网关是 9978、fpk 是 30011）。
     */
    public static int currentPort() {
        return port;
    }

    /** 站点 key -> 显示名。按 config 的 29 个唯一 api 注册。 */
    private static final Map<String, String> SITES = new LinkedHashMap<>();
    /**
     * 运行时站点 key → 所属追加包 id（基础包不在表里）。
     *
     * <p>表隔离（tableFor）、站点下拉分组、检查更新、类加载分组都靠它。
     * 在 {@link #loadMultiInstances()} 里按配置重建；多实例 key 形如 Bili#2。
     */
    private static final Map<String, String> SITE_PACK = new HashMap<>();

    /**
     * 配置文件（config.sites.json）里实际出现的站点 key。
     *
     * <p>用来判断"配置是不是权威"：配置里有站点时，源码里那份 44 条静态基线
     * （历史内置源名字）里**没进配置**的条目不再对外可见 —— 否则「替换式导入」
     * 重启后又被并回来，垃圾源删不掉（2026-11-11 用户要求剥离垃圾源）。
     */
    private static final java.util.Set<String> CONFIG_SITE_KEYS =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * 站点 key -> 原始 api（只记**非 csp_** 的那些）。
     *
     * <p>jar 型站点的 api 恒为 `csp_类名`，类名就是 key，所以不必存；
     * 但 drpy 型站点的 api 是脚本地址（`./api/drpy2.min.js`），
     * 不记下来就没法知道该把请求转给 JS 运行时——这正是之前
     * "导入带 drpy 的配置后这些站直接消失"的原因。
     */
    private static final Map<String, String> API = new ConcurrentHashMap<>();
    /**
     * 内置源：不依赖 config.sites.json / spider.jar，后端自己知道去哪儿找实现。
     * key -> Node 运行时（drpy）上的苹果 CMS 门面路径（见 server/drpy/hongguo-cms.js）。
     *
     * <p>红果短剧：上游是私有 API（签名 + 设备指纹 + DRM 解密），没有可放进 jar 的
     * 公开协议实现，所以复用已有 Node 运行时里的 hongguo-web 内核；PC/Docker 走
     * drpy 插件，TV/iOS 走端内 node 模块（同一份 server/drpy 载荷）。
     */
    private static final Map<String, String> BUILTIN_CMS = new HashMap<>();
    /** 内置源走本机 Node 门面（签名+分页聚合），单独给更长读超时，不拖慢普通采集站。 */
    private static final int BUILTIN_CMS_READ_MS = 15_000;
    static {
        BUILTIN_CMS.put("红果", "/hongguo/cms");
        SITES.put("Douban", "豆瓣");
        SITES.put("红果", "红果短剧");
        SITES.put("YGP", "豆瓣预告");
        SITES.put("Config", "配置中心");
        SITES.put("Duopan", "闪电优汐");
        SITES.put("AppRJ", "潮流");
        SITES.put("AppQi", "肥猫");
        SITES.put("AppDrama2", "干饭");
        SITES.put("Hxq", "韩圈");
        SITES.put("AppYQK", "优奇客");
        SITES.put("AppFQ", "番茄");
        SITES.put("Gulu", "咕噜");
        SITES.put("AppGet", "蔬菜");
        SITES.put("Jpys", "金牌");
        SITES.put("Wwys", "农民");
        SITES.put("Jianpian", "荐片");
        SITES.put("SaoHuo", "骚火");
        SITES.put("Gz360", "瓜子");
        SITES.put("Czsapp", "厂长");
        SITES.put("SP360", "360");
        SITES.put("Bili", "哔哩");
        SITES.put("Dm84", "动漫巴士");
        SITES.put("FirstAid", "急救");
        SITES.put("Kugou", "酷狗");
        SITES.put("Kanqiu", "看球");
        SITES.put("GuaziTY", "瓜子体育");
        SITES.put("MiSou", "米搜");
        SITES.put("PanSearch", "盘搜");
        SITES.put("Push", "推送");

        // 下面这批类 jar 里一直就有（47 个顶层类），但从未登记进 SITES——
        // 属于"有资源没接线"：不是没实现，只是没注册，所以首页一直少这些源。
        // 不注册的三个内部类：Init（静态初始化）、Proxy（端口探测/代理）、GoProxy（goproxy）——
        // 它们不是内容源，注册进去只会让搜索去请求一个没有 home 的类。
        // Ali / AList / Market 也先不放：实测缺 android.app.Dialog / ProgressDialog stub，
        // 注册了启动即 NoClassDefFoundError，比不注册更吵。
        SITES.put("WangPan", "网盘");
        SITES.put("XBPQ", "苹果CMS");
        SITES.put("DuoDuoTv", "多多TV");
        SITES.put("AppYsV2", "影视V2");
        SITES.put("Qfeng", "清风");
        SITES.put("Xlys", "小鹿影视");
        SITES.put("App3Q", "3Q影视");
        SITES.put("App99", "99影视");
        SITES.put("AppDrama", "花语无敌");
        SITES.put("Jiaozi", "饺子");
        SITES.put("TingBook", "花语在线");
        SITES.put("Tvyb", "TV影吧");
        SITES.put("JSDemo", "JS示例");
        // 这三个原本卡在缺 android.app.Dialog / ProgressDialog stub。
        // 补了 stub 后类能加载；但注意它们都**不是影视内容源**：
        //   Ali    阿里云盘，需要 ext 里带 refresh token 才有内容
        //   AList  需要 ext 指向一个 AList 服务
        //   Market 应用市场，靠 Dialog 弹安装确认，无头 JVM 里没有意义
        SITES.put("Ali", "阿里云盘");
        SITES.put("AList", "AList");
        SITES.put("Market", "应用市场");

        // ★ 公开壳不再内置扩展 jar 站点（原 Jable 的 spider-ext.jar）。
        //   需要它的用户：把 spider-ext.jar 放进源包，配置里用站点级 jar 指过去。
    }

    /** 站点 ext。带 | 的是"域名|密钥"格式，多个站点可能共用同一个 spider 但不同 ext。 */
    private static final Map<String, String> EXT = new HashMap<>();
    static {
        EXT.put("SaoHuo", "https://shdy5.us");
        EXT.put("Jpys", "https://y2s52n7.com");
        EXT.put("Wwys", "https://vip.wwgz.cn:5200");
        EXT.put("Dm84", "https://dm84.net");
        EXT.put("AppRJ", "http://v.rbotv.cn");
        // ★ 第三方服务令牌不写进源码（公开库要求）。
        //   私有部署要保留这几个 ext，设对应环境变量即可：
        //     MEOW_EXT_APPQI / MEOW_EXT_APPGET / MEOW_EXT_APPDRAMA2
        //   值就是原来冒号后面那整串（含 url|token 的 | 部分）。
        putEnvExt("AppQi", "MEOW_EXT_APPQI");
        putEnvExt("AppGet", "MEOW_EXT_APPGET");
        EXT.put("Jianpian", "https://api.ztcgi.com");        EXT.put("Czsapp", "https://www.czzy89.com");
        EXT.put("Duopan", "{\"site_urls\":[\"http://shandian.blog/\",\"http://sd.sduc.site/\"]}");
        putEnvExt("AppDrama2", "MEOW_EXT_APPDRAMA2");
        // ⚠️ 不要在这里调 loadMultiInstances()。
        // 它要读 DataPaths.file("config.sites.json")，而 DataPaths 的根目录
        // 依赖 main() 里 MainArgs.set(args) 传入的 --data-dir。
        // 静态块在类加载时执行，早于 main()，此时参数还是空的，
        // 结果就是 --data-dir 被静默忽略、永远落到 cwd/data。
        // 改为在 main() 里显式调用（见 initAfterArgs）。
    }

    /** 从环境变量注册一个 ext；未设置或为空则不注册（公开源码不含令牌）。 */
    private static void putEnvExt(String key, String env) {
        String v = System.getenv(env);
        if (v != null && !v.trim().isEmpty()) EXT.put(key, v.trim());
    }

    /**
     * 依赖启动参数的一次性初始化，必须在 {@code main()} 里 MainArgs.set 之后调用。
     */
    private static void initAfterArgs() {
        /*
         * 日志落盘：data/logs/backend.log（2MB 轮转，只留两份）。
         *
         * 内存环形缓冲重启即清空，而"崩了/卡死之后重启来看日志"恰恰是最常见的
         * 排查姿势——现场全丢了。落盘这一份就是给这种时候用的；网页面板**不**
         * 回填它，免得把上次启动前的旧错误混进当前这次排查。
         * 必须在参数解析之后：静态块早于 --data-dir（见上面的注释）。
         */
        try {
            core.LogBuffer.attachFile(core.DataPaths.of("logs").resolve("backend.log").toString());
        } catch (Throwable t) {
            System.err.println("[log] 初始化落盘失败：" + t);
        }
        /*
         * 链路落盘：data/logs/trace-YYYYMMDD.ndjson（5MB 轮转，保留 7 天）。
         * 同样必须在参数解析之后，否则文件落到 cwd。
         */
        try {
            core.TraceStore.attachFile(core.DataPaths.root().toFile());
        } catch (Throwable t) {
            System.err.println("[trace] 初始化落盘失败：" + t);
        }
        /*
         * 诊断包里的健康快照：由主类注入，routes 不反向依赖 ApiServer。
         * 用 lambda 捕获静态方法，取的是**打包当时的实时值**。
         */
        try {
            routes.TraceRoutes.setContextProvider(() -> {
                JSONObject o = new JSONObject();
                try {
                    JSONObject h = new JSONObject(healthJson());
                    o.put("version", h.optString("version", ""));
                    o.put("health", h);
                    o.put("healthState", new JSONObject(healthStateJson()));
                    o.put("sites", SITES.size());
                    o.put("ext", EXT.size());
                    /*
                     * 源 key 清单（不含 api URL）：URL 里常带 token/账号，
                     * 诊断包要能发给别人看，所以只留"装了哪些源"。
                     */
                    JSONArray keys = new JSONArray();
                    java.util.List<String> sorted = new java.util.ArrayList<>(SITES.keySet());
                    java.util.Collections.sort(sorted);
                    for (String k : sorted) keys.put(k);
                    o.put("siteKeys", keys);
                    /*
                     * policy 脱敏：按 key 名抹掉密钥类字段（authToken / apiKey /
                     * password / cookie…）。llmRelay 本身不存 key，但自建实例
                     * 可能往里写过别的字段。
                     */
                    JSONObject pol = new JSONObject(loadPolicy().toString());
                    java.util.Iterator<String> it = pol.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (k.matches("(?i).*(token|apikey|api_key|secret|password|passwd|cookie|authorization).*")) {
                            pol.put(k, "***");
                        }
                    }
                    o.put("policy", pol);
                    o.put("runtime", new JSONObject(runtimeStatusJson()));
                    /*
                     * 诊断包里的出站段：预检目标 + 运行时失败画像 + 池子解析
                     * + 最近一次源更新检查。用户报"源空/直播黑屏"时，
                     * 这一份就能判断是不是部署机出站被拦。
                     */
                    o.put("egress", egressDiagnosticsJson());
                } catch (Throwable ignored) {
                }
                return o;
            });
        } catch (Throwable ignored) {
        }
        // 类加载期不能读 policy.json（那时 --data-dir 还没解析），在这里补读。
        SearchCache.reloadTtl();
        // 基线必须在 loadMultiInstances 之前拍：它会把多实例塞进 SITES，
        // 之后再拍就把这些派生项也当成基线，导入时清不掉、只会越滚越多。
        snapshotBaseline();
        loadMultiInstances();
        /*
         * 外部 spider jar：必须在 loadMultiInstances 之后（它才刚读完配置），
         * 且在第一个请求之前。Android 上这是空操作（见 core.Jars.isJvm）——
         * TV 自己的 DexClassLoader 钩子由 GatewayServer 装。
         */
        core.Jars.reload();
        // jar 的 Proxy 端口探测只覆盖 9978–9999，fpk 的 30011 不在范围内
        core.Jars.pinProxyPort(port);
        // 启动时也要算一次「未生效站点」：否则加密壳/jar 未装载的站在
        // 点开时只会回"缺少依赖类"，而不是导入期那句话（issue #10）
        computeUnsupportedReasons();
        // 健康域已搬到 routes.HealthRoutes：先把核心注册表以最小接口注入，
        // 再让它读回落盘状态。注入必须在 load 之前——load 之后立刻可能有
        // 并发请求查 isSkipped，那时还没绑定就会 NPE。
        routes.HealthRoutes.bind(new routes.HealthRoutes.SiteSource() {
            @Override
            public int siteCount() {
                return implementedSiteCount();
            }

            @Override
            public int extCount() {
                return implementedExtCount();
            }

            @Override
            public boolean spiderJarPresent() {
                return ApiServer.spiderJarPresent();
            }

            @Override
            public java.util.List<String> siteKeys() {
                return implementedSiteKeys();
            }

            @Override
            public boolean probeCall(String site) {
                try {
                    String out = call(site, "home", "{}");
                    return out != null && !isErrorPayload(out);
                } catch (Throwable t) {
                    return false;
                }
            }
        });
        routes.CacheRoutes.bindPolicy(() -> loadPolicy().optString("cacheDir", ""));
        /*
         * 缓存一集时顺带把弹幕抓下来（见 VideoCache.prefetchDanmaku 的注释）。
         *
         * 这里调的就是播放时那条 fetchDanmakuAuto —— 不能另写一份抓取逻辑：
         * 磁盘缓存 key 是 `dm|<剧名>|<集>`，自己拼一遍极容易和播放路径错开
         * （剧名 strip 规则、集数解析规则各差一点，缓存就永远命中不了）。
         * 走同一个函数还能顺带吃到内存 TTL 缓存与负缓存。
         */
        core.VideoCache.bindDanmakuPrefetcher((vodName, ep) -> {
            String clean = cleanName(vodName);
            int epNo;
            try {
                epNo = parseEpisodeNo(ep);
            } catch (Exception e) {
                epNo = 1;
            }
            String xml = fetchDanmakuAuto(clean, epNo);
            System.out.println("[cache] 弹幕预取 " + clean + " 第" + epNo + "集 → "
                    + countTags(xml) + " 条");
        });
        loadHealth();
        // 缓存任务清单：重启后仍要能列出"上一轮没下完的"，否则用户在离线页
        // 找不到自己点过的整季下载，只能重新点一遍（然后重下已经有的分片）。
        core.VideoCache.loadManifest();
        // 源更新定时检查（默认关闭，policy.sourceAutoCheck 控制）；只提示不自动应用
        startSourceCheckScheduler();
    }

    /**
     * 从 config.sites.json 展开多实例站点。
     *
     * 原配置里同一个 spider 类会注册成多个站点（AppDrama2 → 干饭/行动/再来/一碗，
     * Bili → 合集/明星MV/少儿/小学/初中/高中，AppGet → 蔬菜/方舟/番薯），
     * 区别只在 init 时的 ext。不展开的话这些源在搜索里根本不会出现——
     * 这正是「影视仓能搜到十几个源、我们只有三个」的直接原因。
     *
     * key 用 "类名#序号"，instance() 里会剥掉 # 后面的部分再加载类。
     */
    private static void loadMultiInstances() {
        try {
            /*
             * 配置文件是**权威**：一旦存在站点表，静态基线里那些"没进配置"的
             * 默认站就不该再出现在列表/搜索里（见 siteVisible）。
             *
             * 踩过（2026-11-11 用户要"剥离垃圾源、只留能用的"）：源码里那份
             * 44 条 SITES.put 基线会在每次 rebuildSites / 冷启动时 **重新并进来**，
             * 于是「替换式导入」重启后又变回"配置 + 44 条幽灵站"，
             * 荐片这类跑不起来的基线站永远删不掉。
             */
            synchronized (CONFIG_SITE_KEYS) {
                CONFIG_SITE_KEYS.clear();
            }
            synchronized (SITE_PACK) {
                SITE_PACK.clear();
            }
            java.io.File f = core.DataPaths.file("config.sites.json");
            if (!f.exists()) return;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            JSONArray arr = new JSONObject(txt).optJSONArray("sites");
            if (arr == null) return;

            java.util.Map<String, Integer> seen = new java.util.HashMap<>();
            /*
             * 非 csp_ 站的 key 占用登记：useKey -> api。
             *
             * 原来这里直接 SITES.put(key)，同一份配置里两个不同的 drpy 源只要
             * key 撞了（"某某影院"这类可读名字特别容易撞），后一个会**静默**
             * 顶掉前一个 —— 导入报告只报站数，用户完全看不出少了一个。
             * csp_ 分支早就用 #2/#3 编号解决同一个问题，这里补齐。
             *
             * 只和**配置文件内部**比，不和静态基线比：配置里写 "豆瓣" 仍然
             * 覆盖内置那个（ADR-D7：改源不发版）。
             */
            java.util.Map<String, String> takenKey = new java.util.HashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "");
                if (api.isEmpty()) continue;
                // 非 csp_ 的 api（drpy 的 .js、以及未来的 py:）不再丢弃：
                // 记进 API 表，由 call() 分派到对应运行时。
                if (!api.startsWith("csp_")) {
                    String key = s.optString("key", "");
                    if (key.isEmpty()) continue;
                    String useKey = key;
                    boolean duplicate = false;
                    for (int n = 1; ; n++) {
                        String prev = takenKey.get(useKey);
                        if (prev == null) break;              // 空位
                        if (prev.equals(api)) {               // 同 key 同 api = 重复条目
                            duplicate = true;
                            break;
                        }
                        useKey = key + "#" + (n + 1);         // 同 key 不同 api = 并列
                    }
                    if (duplicate) continue;
                    takenKey.put(useKey, api);
                    CONFIG_SITE_KEYS.add(useKey);
                    SITES.put(useKey, cleanSiteName(s.optString("name", key), key));
                    API.put(useKey, api);
                    Object extObj = s.opt("ext");
                    String ext = extObj == null || extObj == JSONObject.NULL ? ""
                            : (extObj instanceof String ? (String) extObj : String.valueOf(extObj));
                    if (!ext.isEmpty()) EXT.put(useKey, ext);
                    String pk = s.optString("_pack", "");
                    if (!pk.isEmpty()) SITE_PACK.put(useKey, pk);
                    continue;
                }
                String cls = api.substring(4);

                Object extObj = s.opt("ext");
                String ext = extObj == null || extObj == JSONObject.NULL ? ""
                        : (extObj instanceof String ? (String) extObj : String.valueOf(extObj));

                int n = seen.merge(cls, 1, Integer::sum);
                String key = n == 1 ? cls : cls + "#" + n;
                // 配置里的 ext 一律优先，**包括首个实例**。
                //
                // 早先只在 n>1 时写 ext，理由是"硬编码那份实测可用"。但那样会让
                // 单实例站点的 ext 永远无法通过配置修改 —— 导入一份外部配置后，
                // 里面只有一条 csp_Market 时它的 ext 被静默丢弃，表现为
                // "导入成功但站点还是报错"（实测：Market/AList 的 init 拿不到 ext 就 NPE）。
                // ADR-D7 要的是"改源不发版"，所以配置该赢；配置里 ext 为空时才保留硬编码默认值。
                //
                // 这里原来还要求 n>1 才补 SITES，导致"jar 里有这个类、但我们没静态
                // 注册"的站导入后进不了站点表 —— 文件里写着、界面上找不到。
                // 缺了就补，静态注册那份不受影响（put 只在 key 不存在时发生）。
                if (!SITES.containsKey(key)) {
                    SITES.put(key, cleanSiteName(s.optString("name", cls), cls));
                }
                CONFIG_SITE_KEYS.add(key);
                if (!ext.isEmpty()) EXT.put(key, ext);
                String pk = s.optString("_pack", "");
                if (!pk.isEmpty()) SITE_PACK.put(key, pk);
            }
            System.out.println("[api] multi-instance sites: " + SITES.size());
        } catch (Throwable t) {
            System.out.println("[api] config.sites.json ignored: " + t);
        }
    }

    /** 去掉配置里用于装饰的 emoji / 方框字符 */
    private static String cleanSiteName(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == 0x2503 || c == 0xFE0F || c == 0x20E3) continue;
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_') sb.append(c);
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? fallback : out;
    }

    private static final Map<String, Object> CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(12);
    /**
     * 图片上游拉取并发闸（2026-11-30 性能批）。
     *
     * <p>图片代理和 API 共用 HTTP 监听线程：一张坏图床（connect 6s / read 15s）
     * 就会占住一个线程，几十张同时拉会把 API 一起拖到无响应（历史上出现过
     * `/api/proxy/image` 单请求 229s）。上游拉取最多 16 个并发，其余线程留给
     * 普通 API；缓存命中的图片不走这里，不受影响。
     */
    private static final java.util.concurrent.Semaphore IMAGE_UPSTREAM =
            new java.util.concurrent.Semaphore(16);
    /**
     * 同 URL 图片并发合并（single-flight）：详情海报和卡片墙经常同时请求
     * 同一张图，多条重试也可能撞在一起。只让第一条去拉，其余等它的字节；
     * 等不到（超时/失败）再各自回退拉取。（2026-11-30 性能批）
     */
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CompletableFuture<byte[]>> IMAGE_INFLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 扇出池：搜索 / 直播这类「一次打 200+ 个源」的场景专用。
     *
     * <p><b>为什么不能共用 POOL</b>：POOL 只有 12 个线程，而搜索要提交 270 个任务。
     * 每个任务在池线程里先抢 Semaphore 再干活，12 个慢源（drpy 常 30s 才超时）
     * 占满线程后，后面 258 个任务连"开始"的机会都没有——20 秒总预算一过，
     * 聚合结果就是空的。实测日志：5 个 drpy 源各跑 30s，groups=0。
     *
     * <p>并发上限靠 gate（Semaphore）控制，池本身给足线程，
     * 这样"哪些源在跑"由 gate 决定，而不是被池大小意外截断。
     */
    /**
     * 聚合搜索的线程池。
     *
     * <p><b>为什么从 cachedThreadPool 换成有界池</b>：270 个源会一次性 submit
     * 270 个任务，cached 池会同时创建 270 个线程（每个约 512KB~1MB 栈），
     * TV 上这是几十到上百 MB 的瞬时占用。改成有界池后线程数封顶，
     * 超出部分排队。
     *
     * <p><b>为什么可以有队列（不学 Fongmi 的"排队即超时"）</b>：Fongmi 用
     * {@code withTimeout} 从 submit 时刻开始计时，线程池只有 20 个，
     * 站点超过 20 个时后面的任务还没跑就已经在倒计时 —— 这是它的缺陷。
     * 我们不用 per-task timeout，而在聚合层用共享的
     * {@code searchDeadline} + 收尾判据，排队中的任务不会"还没开始就失败"。
     *
     * <p>容量取 {@code threads 上限 × 4} 的量级：够放下一整批源，
     * 又能在极端情况下（配置错误导致 source 表异常膨胀）及早拒绝而不是 OOM。
     */
    /*
     * 扇出池：搜索 / 直播这类「一次打 200+ 个源」的场景专用。
     *
     * ★ 必须是 cached（不排队），不能是"固定 N 线程 + 队列"。
     *
     * 踩过（实测极米 Z6X Pro，Android 9 / 4 核 A55）：
     * 曾经改成 `ThreadPoolExecutor(cores*2, cores*2, 队列 2048)` —— 理由是
     * "270 个源会一次创建 270 个线程，内存吃不消"。结果投影仪上聚合搜索
     * 从"能出 11 个源"退化成 **1 个源**：
     *
     *   Gulu 单站 20s、Jianpian 20s、FirstAid 20s（都卡在 socket 读）
     *   8 个线程被这 3 类慢源占死，剩下 41 个源在队列里**永远等不到执行**，
     *   收尾一到就全被丢掉。进度实测 `returned=1/44` —— 44 个任务只完成了 1 个。
     *
     * cached 池的语义是"来一个跑一个"，慢源各占自己的线程、快源立刻能跑，
     * 这才是聚合搜索要的：**慢源不该阻塞快源**。
     *
     * 担心内存的话，看实测：TV 网关只有 44 个源（drpy 源在这个形态下是
     * unsupported 被跳过），cached 池最多 44 个线程；MuMu/docker 270 个源时
     * 线程数会上去，但它们内存充裕。真正的保护是"源表规模"，不是核数。
     */
    /**
     * 搜索线程的栈大小。
     *
     * <p>ART 默认每线程栈 1MB（`Thread` 默认值）。搜索线程只做"发请求 + 解析 JSON"，
     * 调用深度很浅，512KB 足够，且 12 个线程就省下 6MB 虚拟内存 ——
     * 32 位进程地址空间只有 4GB（其中 3GB 给用户态），这类累积不能忽视。
     *
     * <p>不能压更小：spider 内部有递归解析（如酷狗的树形分类），
     * 256KB 实测在个别源上会 `StackOverflowError`。
     *
     * <p><b>必须定义在所有用它的线程工厂之前</b>：静态字段按文件顺序初始化，
     * 放到后面拿到的是 0（`Thread` 会当成"用默认栈"），静默失效。
     */
    private static final long SEARCH_STACK_BYTES = searchStackBytes();

    /**
     * 搜索线程栈大小（字节）：默认 512KB，可用 {@code -Dmeow.stackKB=N} 覆盖。
     *
     * <p>为什么要能配（2026-12-14 真机「一搜索就闪退」）：512KB 是给 32 位 Android
     * 省地址空间定的预算，所以这些线程**显式**请求 512KB，把 {@code -Xss} 顶掉。
     * 但 iOS 端内跑的是 Zero 解释器（{@code -Xint}），它的栈帧比 HotSpot 模板解释器/
     * JIT 大得多，dex2jar 出来的混淆代码（Guard 载荷）调用链又深 —— 512KB 上
     * 一旦踩到栈保护页，进程是被**原生 SIGSEGV 直接带走**的：没有 StackOverflowError、
     * 没有 hs_err、没有 Java 栈，jvm.log 只会原地截断。iOS 宿主因此用
     * {@code -Dmeow.stackKB=8192} 放到 8MB（64 位虚拟地址不要钱）。
     */
    static long searchStackBytes() {
        int kb = 512;
        try {
            kb = Integer.parseInt(System.getProperty("meow.stackKB", "512").trim());
        } catch (Throwable ignored) {
        }
        if (kb < 128) kb = 128;
        if (kb > 65536) kb = 65536;
        return kb * 1024L;
    }

    /**
     * 单源超时控制用的**共享**池。
     *
     * <p>只做"包一层 Future.get(timeout)"，不承担并发度控制（那是 searchPool 的事）。
     * 线程数取 24：足够覆盖同时在等的源，又不会像"每源一线程"那样把栈内存吃光
     * （实测 44 个源 = 44 个线程时 VmRSS 293MB，堆上限只有 192MB）。
     *
     * <p><b>32 位进程压到 8</b>：这里和 searchPool 是**两份**线程预算 ——
     * 搜索池 6 个线程每个都会往这里再提交一个（`inner.get(超时)`），
     * 24 个线程里有 18 个永远空转，白占 32 位进程的地址空间。
     * 实测崩溃时线程数从 71 涨到 108，"多出来的 36 个"正是这两个池。
     */
    /**
     * 单源超时的执行池。
     *
     * <p><b>为什么是 cached 而不是固定 N 线程</b>（2026-10-30 OECT 实测）：
     * 超时后 `cancel(true)` 对卡在 `socket.read()` 的 OkHttp **无效** ——
     * 被放弃的任务仍要跑到 jar 内部超时才退出（实测 Tvyb / TingBook
     * 各卡 **96 秒**）。固定 24 线程时，这些"已放弃但还没退出的残骸"
     * 会把池彻底占满，下一轮 submit 只能排队，8 秒超时全返回空。
     *
     * <p><b>上限必须贴近 effThreads，不能开大</b>（2026-10-30 修正）：
     * 早先给 96，"让残骸各自占线程别堵住新任务"。但那等于**放弃约束** ——
     * 慢源可以同时占满几十个线程、一路跑到 jar 内部的 96 秒，
     * 期间 searchPool 拼命提交新任务，整机线程数失控（实测 28 个
     * meow-site-to + 15 个 OkHttp 连接线程）。
     *
     * <p>改成 {@code effThreads + 8}：只留 8 个缓冲位给"已放弃但还没退出"
     * 的残骸，再多就 AbortPolicy 拒绝 —— 那个源本轮直接放弃。
     * 这样慢源对线程池的消耗是有界的，且随并发设置自动缩放。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SITE_TIMEOUT_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    /*
                     * core=0 + SynchronousQueue：任务来就建线程、空闲 60 秒回收，
                     * 但 max 由 sharedSiteTimeoutPool() 按本轮并发设置，
                     * 不是写死的常量。
                     */
                    0, 32, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(null, r, "meow-site-to", SEARCH_STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    /*
                     * AbortPolicy 而不是 CallerRuns：超限时抛
                     * RejectedExecutionException，调用方 catch 后把这个源
                     * 当"本轮放弃"处理。绝不能让 searchPool 线程自己跑
                     * spider —— 那会把它也卡住，正是我们要避免的。
                     */
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /**
     * 慢源专用小池（2026-11-29）。
     *
     * <p>为什么需要：有些源**自己**就要跑 9~12 秒（jar 内置 3 次重试 + 退避，
     * Gulu 实测 9.4~10.7 秒）。放在主流槽里只有两种结局：被 8 秒预算砍掉
     * （永远拿不到结果），或者放宽全局预算把整轮搜索都拖慢。
     *
     * <p>所以给它们一条独立通道：容量 3、预算按历史耗时自适应（上限 20 秒）。
     * 最多同时 3 个慢源在跑，结果到了就并进 merged —— 主流槽不受影响，
     * 首屏速度不变。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SEARCH_SLOW_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    0, 3, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(null, r, "meow-site-slow", SEARCH_STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /**
     * 慢通道的并发闸门。
     *
     * <p>与主 gate 分开：慢源若还用主信号量，就会占掉快源的槽 ——
     * 那等于没分流。容量 2 是"慢池 3 个线程里最多 2 个同时真在跑网络"，
     * 留 1 个位置给"已放弃但还没退出"的残骸（与主池 +8 缓冲同理）。
     */
    private static final java.util.concurrent.Semaphore SEARCH_SLOW_GATE =
            new java.util.concurrent.Semaphore(2, true);

    /**
     * 把超时池的上限对齐到本轮并发：{@code effThreads + 8}。
     *
     * <p>+8 是"残骸缓冲"：慢源被 8 秒超时放弃后仍会跑到 jar 内部超时才退出，
     * 期间各占一个线程。留 8 个缓冲位够吸收常见情况（实测同时卡住的
     * 通常 2~4 个），再多就拒绝 —— 拒绝比无限扩张好，至少线程数有界。
     */
    private static void alignSiteTimeoutPool(int effThreads) {
        try {
            int want = Math.max(4, Math.min(32, effThreads + 8));
            if (want > SITE_TIMEOUT_POOL.getMaximumPoolSize()) {
                SITE_TIMEOUT_POOL.setMaximumPoolSize(want);
            } else if (want < SITE_TIMEOUT_POOL.getMaximumPoolSize()) {
                SITE_TIMEOUT_POOL.setMaximumPoolSize(want);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 超时池线程数：32 位 8 个，其余 24 个。
     *
     * <p>32 位取值必须 ≥ searchPool 的并发上限（6）并留一点余量给
     * 探活（`probeOne` 也用这个池）：比它小会让搜索线程在 `submit` 上堵住，
     * 等于把并发上限又砍一刀。
     */
    private static int timeoutPoolSize() {
        try {
            String m = System.getProperty("sun.arch.data.model");
            if (m != null && m.trim().startsWith("32")) return 8;
        } catch (Throwable ignored) {
        }
        return 24;
    }

    /**
     * 源站扇出池。
     *
     * <p>★ 2026-11-25 从"无上限 cached"改成**固定 64 线程**（日志 A7：旧包线程
     * 峰值 188，新包 135）。iOS 上 JVM 与 WKWebView 同进程，线程数会直接顶高
     * 常驻内存，极端时触发 Jetsam 把整个 App 带走。
     *
     * <p>为什么是"固定线程 + 无界队列"而不是"cached + 上限 + CallerRuns"：
     * 一次搜索会提交 200+ 个源任务，无界队列负责排队、不会 reject，也不会像
     * CallerRuns 那样把任务塞回聚合线程同步跑（那等于取消并发限流，
     * `tests/health-classification.test.ts` 有门禁）。64 与 4 核设备上的
     * 搜索并发（≤24）留了余量，探活/解析也共用这个池。
     */
    private static final int FANOUT_MAX = 64;
    private static final ExecutorService FANOUT = new java.util.concurrent.ThreadPoolExecutor(
            FANOUT_MAX, FANOUT_MAX, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(null, r, "meow-fanout", SEARCH_STACK_BYTES);
                t.setDaemon(true);
                return t;
            });

    /**
     * 单条解析器的超时。
     *
     * <p>公共 jx 接口经常半死（连得上但不返回），type 4 要并发跑好几条，
     * 没有上限就会把整个 /api/parse 拖到前端放弃。15s 是实测可接受的上界
     * ——超过这个时间用户已经在怀疑"是不是卡住了"。
     */
    private static final int PARSE_TIMEOUT_MS = 15_000;
    /**
     * 后端版本；健康检查与前端能力协商用。
     *
     * <p>★ 不在编译期写死版本号：它一旦参与编译，凡是"按源码 hash 做缓存键"的下游
     * （PC 插件 zip、apiserver.jar、Docker 层）每发一版都会失效——插件链实测每版
     * 多花 77s 并多存一份约 80MB 的缓存。真实版本由打包脚本写到 VERSION 文件里，
     * 运行时解析（顺序见 {@link #resolveVersion()}）。
     *
     * <p>代价：打包必须带上 VERSION。四条路径都有断言兜底：
     * build-fpk.sh / build-plugin.ps1 / build-plugin-linux.sh / Dockerfile.apiserver。
     */
    public static final String VERSION = resolveVersion();

    private static String resolveVersion() {
        String v = System.getProperty("meow.version");
        if (v == null || v.trim().isEmpty()) v = System.getenv("MEOW_VERSION");
        if (v == null || v.trim().isEmpty()) v = firstVersionFile();
        return (v == null || v.trim().isEmpty()) ? "unknown" : v.trim();
    }

    private static String firstVersionFile() {
        // 相对当前目录：Docker（WORKDIR /app）、PC 插件目录、NAS 应用目录都直接 chdir 进来
        String[] rel = {"VERSION", "seed/apiserver/VERSION", "app/seed/apiserver/VERSION"};
        for (String r : rel) {
            String s = readSmallText(new File(r));
            if (s != null) return s;
        }
        // 再试 jar / classes 所在目录（fpk：app/seed/apiserver/{apiserver.jar,VERSION} 同级）
        try {
            java.security.CodeSource cs = ApiServer.class.getProtectionDomain().getCodeSource();
            if (cs != null) {
                File self = new File(cs.getLocation().toURI());
                File dir = self.isDirectory() ? self : self.getParentFile();
                if (dir != null) {
                    String s = readSmallText(new File(dir, "VERSION"));
                    if (s != null) return s;
                }
            }
        } catch (Throwable ignored) {
            // 拿不到自身位置（罕见），落到 unknown
        }
        return null;
    }

    /** 读一个小文本文件并 trim；不存在/读失败/空白都返回 null。 */
    private static String readSmallText(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[256];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            String s = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (Throwable ignored) {
            return null;
        }
    }
    /** 进程启动时间（毫秒），用于 uptime。 */
    private static volatile long STARTED_AT = 0;

    /**
     * 聚合搜索的总时间预算（毫秒）。
     *
     * <p>各 spider 内部没有统一的超时约束，个别站会卡在 socket 读上几十秒。
     * 到点就放弃未返回的站、用已有结果返回，避免一个慢站拖死整个搜索。
     * 可用 {@code -Dmeow.searchTimeout=毫秒} 覆盖。
     */
    private static final long SEARCH_TOTAL_TIMEOUT_MS = resolveSearchTimeout();

    private static long resolveSearchTimeout() {
        try {
            String v = System.getProperty("meow.searchTimeout");
            if (v != null && !v.trim().isEmpty()) {
                return Math.max(3_000L, Long.parseLong(v.trim()));
            }
        } catch (Throwable ignored) {
        }
        // 30 秒：异步任务不再占请求线程池，放宽不会拖累别的接口。
        // 实测最慢的真源（Jiaozi 首轮 30.8s）仍会被截，但它本来也没结果。
        return 30_000L;
    }

    /**
     * 聚合搜索的空闲收尾窗口（毫秒）。
     *
     * <p>已经有结果后，连续这么久没有新站返回就直接返回现有结果。
     */
    private static final long SEARCH_IDLE_MS = 3_500L;
    /**
     * 慢源收尾窗口（2026-12-18）。
     *
     * <p>实测投影仪 `.88` 搜「流浪地球2」：4s 已有 156 条、8s 时 48/56 源返回，
     * 但最后 8 个空源把任务拖到 18s 才 done（条目数没有再增加）。用户看到的是
     * 「重新搜索」按钮一直不回来、排序一直不生效。
     *
     * <p>规则：已有结果、已返回 ≥80% 源、且至少跑满 5s 后，只需要 1.5s
     * 没有新源返回就收尾。若仍有源持续返回会不断重置 lastProgress，不会误截。
     */
    private static final long SEARCH_TAIL_MIN_MS = 5_000L;
    private static final long SEARCH_TAIL_IDLE_MS = 1_500L;
    /**
     * 多数命中缓存时，给少数冷源一个短窗口（毫秒）。
     *
     * <p>原逻辑 mostlyCached 成立就立刻 break，冷源刚提交连跑都没跑完；
     * 而且误用 futures.size()（冷源数）当分母，43 命中 + 7 冷源也会立刻收尾，
     * 导致冷源永远补不进结果缓存。给 900ms 短窗口：快冷源能补上记录，
     * 慢源也不会像以前那样拖满 8~18s。缓存结果已在初始快照里先展示给用户。
     */
    private static final long SEARCH_CACHED_GRACE_MS = 900L;
    /**
     * 跳过之后至少要保留多少个源参与搜索。
     *
     * <p>失效判据是"累计失败"，遇到"配置刚导入还没跑过""整段网络异常"
     * 这类情况时可能一次把所有源判死 → 稳定返回 0 条，用户看到的是
     * "搜索坏了"。留一批源，宁可慢也不能没结果。
     */
    private static final int MIN_ALIVE_SITES = 8;

    /**
     * 空闲收尾的最早生效时间（毫秒）——在这之前无论多安静都不收尾。
     *
     * <p><b>为什么必须有这道门槛（实测数据）</b>：原来只有"空闲 2.5 秒就收尾"一条规则，
     * 于是快站在 0.2~0.6 秒就全回来了，2.5 秒后立刻收尾 —— 慢源还没跑完。
     * 逐站实测（MuMu，关键词「我不是大师」，各三轮）：
     * <pre>
     *   Jpys 0.2s / AppGet 0.1s / Bili 0.4s   ← 快源
     *   Gz360 17.9s → 0.8s → 0.8s             ← 首轮要冷启动（DNS + TLS 建连）
     * </pre>
     * 17.9 秒的 Gz360 永远赶不上 2.5 秒的收尾，表现就是<b>同一个关键词搜两次、
     * 源数不一样</b>（实测 6 轮里 Gz360 只出现 1 次、SP360 4 次）。
     *
     * <p><b>2026-10-29 调整：8 秒 → 3 秒</b>。原来定 8 秒是因为同步搜索下
     * "首屏 = 全部耗时"，必须一次等够才不会漏慢源。改成"后台任务 + 轮询快照"
     * 之后首屏由轮询保证（实测 1.06 秒就能看到第一批结果），等待预算不再需要
     * 替首屏兜底 —— 降到 3 秒即可，慢源继续在后台跑，用户随时能看到增量。
     */
    private static final long SEARCH_MIN_MS = resolveMinWait();

    /**
     * 收尾前的最短等待：**按设备能力自适应**。
     *
     * <p>同一份代码在不同设备上的"合适等待"差一个量级：
     * <ul>
     *   <li>docker / MuMu：单源 0.1~1s，3 秒足够让绝大多数源回来</li>
     *   <li>极米 Z6X Pro（armeabi-v7a）：单源冷启动 8~10s（实测），
     *       3 秒就收尾等于只收到最快的那 1~2 个源 —— 用户看到"只有 1 条结果"</li>
     * </ul>
     *
     * <p>判据用 {@code Runtime.maxMemory()} 而不是核数：这两个设备的核数一样（4），
     * 但堆上限差很多（192MB vs 512MB+）。堆小的设备往往同时是低端芯片，
     * 用它当代理指标比读 CPU 频率可靠（后者在 Android 上取不到）。
     *
     * <p>小堆（<256MB）等 8 秒、大堆等 3 秒。慢一点总比搜不到强 ——
     * 首屏已经由"后台任务 + 轮询快照"保证（实测 0.78 秒就能看到第一批结果），
     * 这里的等待只影响"最终能收到多少源"。
     */
    private static long resolveMinWait() {
        long heap = Runtime.getRuntime().maxMemory();
        return heap < 256L * 1024 * 1024 ? 8_000L : 3_000L;
    }

    /**
     * 聚合搜索里**单个源**的硬超时。
     *
     * <p>spider 内部 OkHttp 的超时是 30 秒（{@code merge/n/c} 与
     * {@code merge/q/d0} 里写死的 {@code readTimeout(30, SECONDS)}），
     * 而聚合要同时打几十个源。有源连不通时它占着线程干等 30 秒，把池占满，
     * 能用的源反而排不上队 —— 实测投影仪上 44 个源只出了 1 个结果。
     *
     * <p><b>这个"放弃等待"只是不再等，线程并不会因此释放</b>：
     * {@code Future.cancel(true)} 依赖 {@code Thread.interrupt()}，而
     * {@code java.net.Socket} 的阻塞读**不检查中断标志**。用 -javaagent
     * 在 {@code okhttp3.RealCall.execute()} 上插桩实测（2026-10-30）：
     * 外层 8 秒超时之后，仍有 11~20 个 Call 活着，最长到 **36 秒**才结束，
     * 且 {@code canceled=false}。所以真正兜住并发的是
     * {@code SITE_TIMEOUT_POOL} 的冗余容量（见 {@link #alignSiteTimeoutPool}），
     * 不是这里的 cancel。
     *
     * <p>8 秒的依据：实测可用源的冷启动首次请求在 0.2~1.3 秒之间（最慢的
     * Jpys 首轮 9.1 秒但次轮 0.2 秒），8 秒已能覆盖正常源的长尾；
     * 超过 8 秒的源对交互式搜索没有价值，让它失败比让它拖住整批更划算。
     */
    private static final long SEARCH_SITE_TIMEOUT_MS = resolveSiteTimeout();

    /**
     * 单源硬超时：小堆设备给 6 秒、其余 8 秒。
     *
     * <p>为什么要按设备分：小堆设备上线程池也小（按堆算出来的），
     * 队列轮转慢。16 个线程跑 44 个源，每源 8 秒 = 最坏要 24 秒；
     * 压到 6 秒是 18 秒，给收尾留出余量。
     *
     * <p>为什么不能更短：实测可用源的**冷启动首次**请求要 8~10 秒
     * （`Gz360` 10.7s→0.8s、`Jpys` 9.1s→0.2s），压太狠会把它们也砍掉。
     * 6 秒是"能保住大部分可用源、又不让慢源占满队列"的折中。
     */
    private static long resolveSiteTimeout() {
        long heap = Runtime.getRuntime().maxMemory();
        return heap < 256L * 1024 * 1024 ? 6_000L : 8_000L;
    }

    public static void main(String[] args) throws Exception {
        // 先把参数交给 DataPaths（它可能在任何静态初始化里被调用）
        core.DataPaths.MainArgs.set(args);
        /*
         * 日志降噪要在加载 guard 载荷之前装：壳自带的迷你 HTTP 服务每个请求
         * 刷五行（心跳 1s 一次），端上 jvm.log 单次会话能到几十 MB。
         * 只丢已知固定前缀，见 core.OutNoise。
         */
        core.OutNoise.install();
        /*
         * 代理认证器只装在 JVM 后端；TV local 有自己的 OkProxySelector 认证链，
         * 走 GatewayServer 反射启动（不经过 main），不会被这里覆盖。
         */
        core.Outbound.install();
        String argBind = null;
        for (String a : args) {
            // 支持三种写法：裸数字 / --port=NNNN / --port NNNN 的后半段
            if (!a.isEmpty() && !a.startsWith("--")) {
                try {
                    port = Integer.parseInt(a.trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (a.startsWith("--port=")) {
                try {
                    port = Integer.parseInt(a.substring("--port=".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (a.startsWith("--bind=")) {
                argBind = a.substring("--bind=".length()).trim();
            }
        }
        // 端口也可用环境变量覆盖（Docker / PC sidecar 友好）
        String envPort = System.getenv("MEOW_PORT");
        if (envPort != null && !envPort.trim().isEmpty()) {
            try {
                port = Integer.parseInt(envPort.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        /*
         * iOS：把源 jar 的下载交给原生（NSURLSession）。
         *
         * Zero 解释执行下 JVM 的 TLS 与大文件 IO 都很贵（1~5MB 的 jar 要十几秒），
         * 原生是秒级。原生注册失败 / 下载出错时 Bridge.nativeDownload 返回 false，
         * Jars 会回退到原来的 HttpURLConnection 路径，功能不受影响。
         */
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("ios")) {
            platform.Bridge.installDownloader(platform.IosNative::download);
        }
        // 参数就绪后再做依赖 DataPaths 的初始化（静态块里做会丢掉 --data-dir）
        boot();
        /*
         * 加密源崩溃熔断：上一轮如果死在某个源的调用里，这里把它标成 blocked，
         * 之后聚合搜索不再提交它、单独点它直接回一句人话，避免"放着也会崩"。
         * 必须在 boot() 之后（要 DataPaths 就绪）且在开始接请求之前。
         */
        try {
            JSONObject crash = core.GuardBreaker.boot(VERSION);
            if (crash != null) {
                System.out.println("[guard] previous run crashed in " + crash.optString("blocked")
                        + "." + crash.optString("action") + " x" + crash.optInt("count")
                        + " -> blocked");
            }
        } catch (Throwable ignored) {
        }
        String bind = "0.0.0.0";
        if (argBind != null && !argBind.isEmpty()) bind = argBind;
        String envBind = System.getenv("MEOW_BIND");
        if (envBind != null && !envBind.trim().isEmpty()) bind = envBind.trim();
        /*
         * 局域网调试：iOS 默认只绑回环，开关打开后改绑 0.0.0.0（并按请求强制令牌）。
         * 其他平台（PC / Docker / TV）保持原行为：默认 0.0.0.0，不受这个开关影响。
         */
        JSONObject policy0 = loadPolicy();
        LAN_DEBUG_ENABLED = policy0.optBoolean("lanDebug", false);
        LAN_DEBUG_TOKEN = policy0.optString("lanToken", "");
        if (IS_IOS && LAN_DEBUG_ENABLED && LAN_DEBUG_TOKEN.isEmpty()) {
            // 老配置只开了开关没存令牌：补一个，否则局域网请求会全部 401。
            LAN_DEBUG_TOKEN = newLanToken();
            policy0.put("lanToken", LAN_DEBUG_TOKEN);
            savePolicy(policy0);
        }
        if (IS_IOS && LAN_DEBUG_ENABLED) bind = "0.0.0.0";
        BIND_ADDR = bind;

        listen(bind, port, 48);
        STARTED_AT = System.currentTimeMillis();
        logStartupTail(port);
    }

    /**
     * 起服务之后的日志尾巴。抽出来是因为 Android 侧不打印这些
     * （stdout 在 Android 上等于丢弃），但 JVM 侧仍需完整交代。
     */
    private static void logStartupTail(int actualPort) {
        System.out.println("[api] " + VERSION + " listening on http://127.0.0.1:" + actualPort);
        System.out.println("[api] sites: " + siteCount() + " | ext: " + implementedExtCount());
        System.out.println("[api] data: " + core.DataPaths.root().toAbsolutePath());
        System.out.println("[api] danmaku api: " + (danmakuApiConfigured()
                ? "configured"
                : (bundledDanmakuHost().isEmpty()
                        ? "not configured (using built-in hosts)"
                        : "built-in node host (danmaku-host.txt)")));
        /*
         * 说清 /spider-latest.jar 下发的是哪种形态。
         *
         * 这个端点同时服务 PC 插件和 Android 客户端，两者要的形态不同（class vs dex）。
         * 以前只有 class 版可发，电视台客户端拿到必然报「jar 里没有类」，
         * 而这种失败发生在客户端，后端日志里一点痕迹都没有——加这行省掉一轮猜。
         */
        File served = findSpiderJarForClient();
        if (served == null) {
            System.out.println("[api] spider jar: NOT FOUND (clients cannot load sites)");
        } else {
            boolean dex = hasClassesDex(served);
            System.out.println("[api] spider jar: " + served.getPath()
                    + " (" + (dex ? "dex — Android OK" : "class only — Android CANNOT load") + ")");
        }
    }

    /**
     * 初始化：参数已就绪、DataPaths 已可用之后跑。
     *
     * <p>JVM 的 {@code main} 与 Android 的 {@code GatewayServer.start} 都调它，
     * 这样站点表、多实例、健康状态、缓存清单的加载逻辑只有一份。
     */
    public static void boot() {
        /*
         * ★ 必须在 initAfterArgs() 之前设。
         *
         * 安全 DNS（safeDns）模式下，Scrape.httpConnection 会连 DoH 解析出的
         * 真实 IP，再把 Host 头设回原域名。HttpURLConnection 默认禁止改 Host，
         * 而它只在**类第一次初始化时**读一次 sun.net.http.allowRestrictedHeaders。
         *
         * initAfterArgs() 里 Jars.reload() 可能已经发起 HTTP（下载/校验 spider jar），
         * 一旦 HttpURLConnection 先初始化，这里再设就无效 → Host 被静默丢掉 →
         * 豆瓣 frodo 等按 Host 分流的站点返回 EOF/400，原生源表现为空列表。
         * 2026-11-11 OECT 实测：safeDns=true 时豆瓣 0 条，safeDns=false 正常。
         */
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
        initAfterArgs();
        System.setProperty("http.agent", "okhttp/3.12.0");
        try {
            java.security.Security.addProvider((java.security.Provider) Class
                    .forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
                    .getDeclaredConstructor().newInstance());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 起 HTTP 监听。JVM 与 Android 只在这一步分叉——由 {@code platform.ServerProvider}
     * 决定用哪种传输实现，之后的 {@link #handle} 完全相同。
     *
     * @param bind    监听地址；Android 侧固定 {@code 127.0.0.1}
     * @param port    端口
     * @param threads 工作线程数
     */
    public static platform.HttpServer listen(String bind, int port, int threads) throws Exception {
        platform.ServerProvider.autoDetect();
        BIND_ADDR = bind;
        LISTEN_THREADS = threads;
        platform.HttpServer server = platform.HttpServer.create(
                new InetSocketAddress(bind, port), 0);
        server.start(ApiServer::handle, threads);
        // 回写实际端口：片库 SMB 转码要拼内部回环流地址（F2，2026-11-17），
        // TV 网关/PC 顺延端口时也必须跟着变。
        ApiServer.port = port;
        core.Transcode.apiPort = port;
        // 上次进程可能把转码 ffmpeg 留成孤儿（继续占 VDEC/RGA、永远不写 .done）
        core.Transcode.killStaleTranscodes();
        HOST = server;
        startHostKeeper(bind, port, threads);
        resumePendingJarConversion();
        return server;
    }

    /** 当前监听器；看门狗重绑时替换。 */
    private static volatile platform.HttpServer HOST;

    /** 守夜/看门狗只起一次（listen 可能被重绑逻辑再次调用）。 */
    private static volatile boolean hostKeeperStarted;

    /** 当前监听地址；局域网调试开关会在运行时改它并重绑。 */
    private static volatile String BIND_ADDR = "0.0.0.0";

    /** listen() 的工作线程数，重绑时要沿用。 */
    private static volatile int LISTEN_THREADS = 48;

    /**
     * 是否 iOS 端内宿主。
     *
     * <p>局域网调试开关只对 iOS 生效：PC / Docker / TV 本来就要给局域网或前端访问，
     * 默认拒绝非回环请求会把它们全打断。
     */
    private static final boolean IS_IOS =
            "true".equals(System.getProperty("meow.dex2jar.inprocess", ""))
                    || System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("ios");

    /**
     * 局域网调试（iOS 专用）。
     *
     * <p>默认关闭：网关只绑 127.0.0.1，别的设备连不上。
     * 打开后绑 0.0.0.0，且**所有非回环请求**（含 GET）都必须带 16 位令牌，
     * 令牌只在回环请求的 /api/_debug/lan 里下发。
     * 与 policy.json 的 authToken 分开：后者是"写操作令牌"，这里保护整台手机的网关。
     */
    private static volatile boolean LAN_DEBUG_ENABLED;
    private static volatile String LAN_DEBUG_TOKEN = "";

    /**
     * 宿主保活 + 自探活。
     *
     * <p><b>★ 为什么要一条非 daemon 的守夜线程</b>（2026-11-24 真机实测）：
     * 端内 JVM 是从 JNI 里起来的，{@code ApiServer.main} 起完监听就返回；
     * JDK 的 HTTP 分发线程是从**调用线程**继承 daemon 属性的，而 JNI attach
     * 的线程是 daemon —— 于是整个 VM 里可能只剩线程池那几条"可回收"的线程。
     * 一旦最后一条非 daemon 线程结束，VM 会 DestroyJavaVM：端口被关掉，
     * App 还活着，之后每个请求都立刻 {@code Load failed}（导入完成后就撞上）。
     * 这条线程从头到尾只 sleep，唯一作用就是"本进程活着期间 VM 不许退"。
     *
     * <p><b>看门狗</b>（daemon）：每 5 秒真发一次 {@code GET /api/_hb}。
     * 连接被拒（监听 socket 不在了）时 1.2 秒后再确认一次，仍然不通就停掉旧监听器
     * 重绑同一端口 —— 万一分发线程被异常带走，网关能自己回来，而不是让用户看着
     * "设置页已连接、首页断连"。探活成功每 60 秒打一行 {@code [hb] ok}，给日志留时间戳。
     *
     * <p><b>为什么是 5 秒而不是 15 秒</b>（2026-11-25）：iOS 从后台回来时，系统可能已经把
     * 监听 socket 收走；15 秒一轮 + 连续 2 次 = 最多 30 秒断连，前端早报了 5 次网络失败。
     * 连接被拒说明没有新连接可服务，确认 1.2 秒后重绑不会误伤在途视频流。
     */
    private static void startHostKeeper(final String bind, final int port, final int threads) {
        if (hostKeeperStarted) return;
        hostKeeperStarted = true;

        Thread keeper = new Thread(() -> {
            for (;;) {
                try {
                    Thread.sleep(3_600_000L);
                } catch (InterruptedException ignored) {
                    // 没人会中断它；真被中断也继续睡
                }
            }
        }, "meow-host-keeper");
        keeper.setDaemon(false);
        keeper.start();

        Thread watchdog = new Thread(() -> {
            long lastBeat = 0;
            long lastBusy = 0;
            for (;;) {
                try {
                    Thread.sleep(5_000L);
                    /*
                     * 端内壳主动停用网关（TV 设置页「停用本机执行」）时，
                     * GatewayServer.stop() 会把看门狗关掉；否则 5 秒后它发现
                     * 端口连不上，会「好心」重绑 —— 用户刚停用又被拉起来。
                     */
                    if (!WATCHDOG_ENABLED) continue;
                    int st = probeState(port);
                    long now = System.currentTimeMillis();
                    if (st > 0) {
                        if (now - lastBeat >= 60_000L) {
                            lastBeat = now;
                            System.out.println("[hb] ok threads=" + Thread.activeCount()
                                    + " sites=" + siteCount());
                        }
                    } else if (st == 0) {
                        /*
                         * 连得上但没响应 = 线程池满了（长流/慢源），**不是监听死了**。
                         * 这里绝对不能重绑：重绑会掐掉所有在途的视频流，用户看到的就是
                         * "看着看着所有线路都播不出来"（2026-11-24 真机）。
                         */
                        if (now - lastBusy >= 60_000L) {
                            lastBusy = now;
                            System.out.println("[busy] gateway saturated (probe timed out), skip rebind");
                        }
                    } else {
                        /*
                         * 连接被拒 = 没有进程在听这个端口（分发线程死了 / VM 正在退）。
                         * 1.2 秒后再确认：这期间如果有请求进来也会立刻失败，不会误伤在途流。
                         */
                        System.out.println("[watchdog] connect failed; confirming");
                        Thread.sleep(1_200L);
                        if (!WATCHDOG_ENABLED) continue;
                        if (probeState(port) < 0) {
                            rebindListener(port, threads);
                        } else {
                            System.out.println("[watchdog] back before rebind");
                        }
                    }
                } catch (InterruptedException ignored) {
                    // kickWatchdog()（App 回前台）会中断 sleep：马上进入下一轮探活
                } catch (Throwable t) {
                    System.out.println("[watchdog] " + t);
                }
            }
        }, "meow-host-watchdog");
        watchdog.setDaemon(true);
        WATCHDOG = watchdog;
        watchdog.start();
    }

    /** 看门狗线程；端内壳回前台时 {@link #kickWatchdog()} 唤醒它。 */
    private static volatile Thread WATCHDOG;

    /**
     * 看门狗是否允许自动重绑。
     *
     * <p>端内壳「停用本机执行」会调 {@code setWatchdogEnabled(false)}：用户明确要求
     * 停掉网关时，看门狗不能 5 秒后又把它拉起来。重新启动网关（GatewayServer.start）
     * 会再置 true；线程本身只睡不退出，重开即可继续探活。
     */
    private static volatile boolean WATCHDOG_ENABLED = true;

    /** 端内壳用（反射调用）：暂停/恢复看门狗的自动重绑。 */
    public static void setWatchdogEnabled(boolean enabled) {
        WATCHDOG_ENABLED = enabled;
        // 关/开都踢一下：关掉要立刻停止（避免正好在重绑窗口），开启要立刻恢复探活
        kickWatchdog();
    }

    /**
     * 端内壳回前台时踢一下看门狗。
     *
     * <p>iOS 挂起时整进程冻结，看门狗也停；回前台后如果干等 5 秒，用户会先看到
     * 「后端连接中断」再等重绑。JNI（JvmBridge）在 scenePhase == active 时调这里，
     * 让探活立刻跑一轮。
     */
    public static void kickWatchdog() {
        Thread t = WATCHDOG;
        if (t != null) t.interrupt();
    }

    /** 真发一次 HTTP 请求（只连上不算数：分发线程死了 backlog 仍会接连接）。 */
    /**
     * 探活三态：**1 = 有 HTTP 响应；0 = 连上了但没响应（线程池满了）；-1 = 连不上（监听没了）**。
     *
     * <p>为什么必须分开（2026-11-24 真机）：iOS 上视频分片走 `/api/proxy/stream`，
     * Zero 解释执行下每片要几秒、还一直占着网关线程。十几路之后线程池（16）满了，
     * 新连接进得来但没人处理 —— 旧探活把这种情况当"监听死了"直接重绑，
     * **把正在播的流全掐了**，而真正要做的只是"别在忙的时候动它"。
     */
    private static int probeState(int port) {
        java.net.Socket s = new java.net.Socket();
        try {
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1200);
            } catch (Throwable refused) {
                return -1;
            }
            s.setSoTimeout(2500);
            s.getOutputStream().write(("GET /api/_hb HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            java.io.InputStream in = s.getInputStream();
            int c = in.read();
            return c == 'H' ? 1 : 0;
        } catch (Throwable t) {
            // 连上了但读超时/被重置：多半是忙，不是死
            return 0;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 分发线程被带走后的自愈：停掉旧监听器，在原端口重建。 */
    private static void rebindListener(int port, int threads) {
        String bind = BIND_ADDR;
        try {
            platform.HttpServer old = HOST;
            if (old != null) {
                try {
                    old.stop();
                } catch (Throwable ignored) {
                }
            }
            platform.HttpServer again = platform.HttpServer.create(
                    new InetSocketAddress(bind, port), 0);
            again.start(ApiServer::handle, threads);
            HOST = again;
            System.out.println("[watchdog] listener rebound on " + bind + ":" + port);
        } catch (Throwable t) {
            System.out.println("[watchdog] rebind failed: " + t);
        }
    }

    /**
     * CORS 策略：`any`（默认，不限制来源）或 `list`（只放行白名单）。
     *
     * <p><b>★ 默认不拦截</b>（2026-11-02 用户明确要求："默认不拦截"）。
     *
     * <p>为什么要可配而不是硬编码网段：部署形态太多了 —— 局域网、Tailscale、
     * ZeroTier、frp 反代、Cloudflare Tunnel、公网域名……靠 `isPrivateHost()`
     * 猜网段必然漏（用户就是被"Tailscale 的 100.x 不在 RFC1918 里"卡住的）。
     * 网络边界该由**部署者**声明，不该由代码猜。
     *
     * <p>读取顺序：环境变量 `MEOW_CORS` → policy.json 的 `corsOrigins` → 默认 `*`。
     * <ul>
     *   <li>`MEOW_CORS=*` 或未设置 → 任何 Origin 都放行（本机自用 / 内网部署）</li>
     *   <li>`MEOW_CORS=https://a.com,https://b.com` → 只放行这些（公网暴露时用）</li>
     *   <li>`MEOW_CORS=none` → 只放行本机与各端壳，其余全拦（最严）</li>
     * </ul>
     *
     * <p>注意：CORS 只防"浏览器里的第三方页面"。任何能直连端口的人本来就能
     * 用 curl 写，所以真正的访问控制是网络边界 + `MEOW_AUTH_TOKEN`（若需要）。
     */
    /** 从环境变量/policy 解析出 CORS 策略。返回 null 表示"any"。 */
    private static String[] corsAllowList() {
        String raw = System.getenv("MEOW_CORS");
        if (raw == null || raw.trim().isEmpty()) {
            // 兼容旧配置：policy.json 里显式写了 corsOrigins 才当白名单
            JSONArray p = loadPolicy().optJSONArray("corsOrigins");
            if (p == null || p.length() == 0) return null;   // 默认 any
            String[] out = new String[p.length()];
            for (int i = 0; i < p.length(); i++) out[i] = p.optString(i, "").trim().toLowerCase();
            return out;
        }
        String v = raw.trim();
        if ("*".equals(v) || "any".equalsIgnoreCase(v)) return null;
        if ("none".equalsIgnoreCase(v)) return new String[0];
        String[] parts = v.split(",");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : parts) {
            String t = s.trim().toLowerCase();
            if (!t.isEmpty()) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 计算本次请求该发的 `Access-Control-Allow-Origin`。
     *
     * <p>返回 {@code null} = **不下发**这个头（浏览器会拦下跨源读取）。
     *
     * <p>这个函数同时是"来源是否可信"的**唯一判据**（{@link #originAllowed}
     * 直接复用它）。两份判据分开写会漂移 —— 2026-11-02 的
     * "Tailscale 部署全站 403" 就是漂移的结果。
     *
     * <p>策略见 {@link #corsAllowList()}：默认 `*`（不限制）。
     */
    private static String corsAllowedOrigin(String origin) {
        if (origin == null || origin.isEmpty()) return "*";   // 非浏览器，不受约束
        String o = origin.trim().toLowerCase();
        String[] allow = corsAllowList();
        // null = 默认放行（本机自用 / 内网部署，用户明确要求"默认不拦截"）
        if (allow == null) return origin;
        // 空数组 = none：只放行本机与各端壳
        // 桌面壳：Tauri 在 Windows 用 http://tauri.localhost，其它平台用 tauri://localhost
        if (o.equals("tauri://localhost") || o.equals("http://tauri.localhost")
                || o.equals("https://tauri.localhost")) return origin;
        // file:// 页面（TV WebView / 本地 HTML 壳）
        if (o.equals("null")) return origin;
        /*
         * TV 内置页（WebViewAssetLoader）与 meow.local 永远放行：
         * 它们的来源既不是 http(s) 也不是任何"部署域名"，写进白名单也没法枚举。
         */
        if (o.startsWith("http://") || o.startsWith("https://")) {
            String host = hostOf(o);
            if (host.equals("localhost") || host.equals("127.0.0.1")
                    || host.equals("[::1]") || host.equals("::1")
                    || host.equals("meow.local")) {
                return origin;
            }
            if (host.equals("appassets.androidplatform.net")
                    || host.endsWith(".androidplatform.net")) return origin;
        }
        for (String x : allow) {
            if (!x.isEmpty() && x.equals(o)) return origin;
        }
        System.out.println("[cors] blocked origin " + origin);
            core.LogBuffer.warn("cors", "blocked origin " + core.LogBuffer.scrub(origin));
        return null;
    }

    /**
     * 从 `scheme://host[:port]` 里取出 host。
     *
     * <p>★ 原来用 `lastIndexOf(':')`，IPv6 字面量会被切坏：
     * `http://[::1]:30010` → `[::1]` 侥幸对，但 `http://[::1]`（无端口）
     * → `[::` 就错了。改成"先看有没有括号，有就取到右括号为止"。
     */
    private static String hostOf(String originLower) {
        int p = originLower.indexOf("://");
        if (p < 0) return originLower;
        String hostPort = originLower.substring(p + 3);
        // 去掉可能的 userinfo（Origin 头不会带，防御性处理）
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);
        if (hostPort.startsWith("[")) {
            int end = hostPort.indexOf(']');
            return end > 0 ? hostPort.substring(0, end + 1) : hostPort;
        }
        int colon = hostPort.lastIndexOf(':');
        return colon > 0 ? hostPort.substring(0, colon) : hostPort;
    }

    /**
     * 主机名是否落在「内网可达」的地址族。
     *
     * <p><b>⚠ 已不是 CORS 判据</b>（2026-11-02）。CORS 现在按 {@link #corsAllowList()}
     * 的策略走，**默认完全不拦**，不再靠猜网段。
     *
     * <p>为什么删掉"猜网段"这条路：部署形态太多 —— 局域网、Tailscale、ZeroTier、
     * frp 反代、Cloudflare Tunnel、公网域名，枚举必然漏（用户就是被
     * "Tailscale 的 100.x 不属于 RFC1918" 卡住的）。网络边界由部署者声明，
     * 不该由代码猜。
     *
     * <p>这里保留给"需要判断某个地址是不是内网"的场景（例如 SSRF 校验），
     * 不参与 Origin 白名单。调用方只应关心"这个地址能否从公网直达"。
     */
    private static boolean isPrivateHost(String host) {
        String h = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")) return true;
        if (h.endsWith(".ts.net") || h.endsWith(".tailscale.net")) return true;
        if (h.equals("appassets.androidplatform.net")) return true;
        if (h.endsWith(".androidplatform.net")) return true;
        String[] p = h.split("\\.");
        if (p.length != 4) return false;
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                n[i] = Integer.parseInt(p[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (n[i] < 0 || n[i] > 255) return false;
        }
        // 10/8、192.168/16、172.16/12、169.254/16（链路本地，直连时常见）
        if (n[0] == 10) return true;
        if (n[0] == 192 && n[1] == 168) return true;
        if (n[0] == 172 && n[1] >= 16 && n[1] <= 31) return true;
        if (n[0] == 169 && n[1] == 254) return true;
        // 100.64/10（CGNAT）：Tailscale / ZeroTier / 运营商级 NAT
        if (n[0] == 100 && n[1] >= 64 && n[1] <= 127) return true;
        return false;
    }

    /** 按来源重算一次 CORS 头（媒体/图片/jar 这些分支自己 set 头会覆盖全局策略）。 */
    private static void applyCors(HttpExchange ex) {
        String allow = corsAllowedOrigin(ex.getRequestHeaders().getFirst("Origin"));
        if (allow == null) ex.getResponseHeaders().remove("Access-Control-Allow-Origin");
        else ex.getResponseHeaders().set("Access-Control-Allow-Origin", allow);
    }

    // ---------------------------------------------------------------- 限流

    /**
     * 固定窗口计数：key = 桶名|IP，value = {窗口起点毫秒, 次数}。
     *
     * <p>为什么不用令牌桶：这里要挡的是"被刷"，不是给单个客户端做平滑；
     * 固定窗口的实现只有两个数，出问题时也能一眼从日志算出配额。
     */
    private static final ConcurrentHashMap<String, long[]> RATE_BUCKETS = new ConcurrentHashMap<>();

    /** policy.json 没配时的默认值：一次播放的 Range 请求通常个位数，给足余量。 */
    private static int rateLimitDefault(String bucket) {
        return bucket.equals("parse") ? 30 : 240;
    }

    /** 0 或负数 = 关闭该桶限流（自建环境不需要时可在 policy.json 关掉）。 */
    private static int rateLimitFor(String bucket) {
        try {
            JSONObject rl = loadPolicy().optJSONObject("rateLimit");
            if (rl == null) return rateLimitDefault(bucket);
            int v = rl.optInt(bucket, rateLimitDefault(bucket));
            return v;
        } catch (Throwable t) {
            return rateLimitDefault(bucket);
        }
    }

    private static long rateWindowMs() {
        try {
            JSONObject rl = loadPolicy().optJSONObject("rateLimit");
            int sec = rl == null ? 10 : rl.optInt("windowSec", 10);
            return Math.max(1, sec) * 1000L;
        } catch (Throwable t) {
            return 10_000L;
        }
    }

    /**
     * 调用方 IP。
     *
     * <p>默认只认 socket 地址：X-Forwarded-For 谁都能伪造，直接信等于把限流交给攻击者。
     * 部署在 nginx 后面（Docker compose 的默认形态）时可在 policy.json 打开
     * {@code trustProxy:true}，此时取 XFF 的**最后一跳**——那是 nginx 亲眼看得到的地址；
     * 取第一跳会拿到客户端自己填的值。
     */
    private static String clientIp(HttpExchange ex) {
        try {
            if (loadPolicy().optBoolean("trustProxy", false)) {
                String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
                if (xff != null && !xff.trim().isEmpty()) {
                    String[] parts = xff.split(",");
                    String last = parts[parts.length - 1].trim();
                    if (!last.isEmpty()) return last;
                }
                String real = ex.getRequestHeaders().getFirst("X-Real-IP");
                if (real != null && !real.trim().isEmpty()) return real.trim();
            }
            return ex.getRemoteAddress().getAddress().getHostAddress();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 超过配额返回 true。窗口满时顺带清理过期条目，避免长期运行堆无限涨。 */
    private static boolean rateLimited(String ip, String bucket, int limit, long windowMs) {
        long now = System.currentTimeMillis();
        String key = bucket + "|" + ip;
        long[] cell = RATE_BUCKETS.computeIfAbsent(key, k -> new long[]{now, 0});
        synchronized (cell) {
            if (now - cell[0] >= windowMs) {
                cell[0] = now;
                cell[1] = 0;
            }
            cell[1]++;
            if (cell[1] > limit) return true;
        }
        if (RATE_BUCKETS.size() > 4096) {
            for (Map.Entry<String, long[]> e : RATE_BUCKETS.entrySet()) {
                long[] v = e.getValue();
                boolean stale;
                synchronized (v) {
                    stale = now - v[0] >= windowMs;
                }
                if (stale) RATE_BUCKETS.remove(e.getKey(), v);
            }
        }
        return false;
    }

    /**
     * 期望的写操作令牌。**环境变量优先于 policy.json**。
     *
     * <p>为什么要支持环境变量（2026-10-30）：容器化部署的惯例是"配置从
     * 环境注入"，改一个密钥不该要求 `docker exec` 进容器写文件再重启。
     * 与本文件里 `MEOW_DANMAKU_API` / `MEOW_JS_RUNTIME` 同一套优先级：
     * 环境变量非空则用它，否则回落 policy.json。
     *
     * <p>两处都返回空串 = 鉴权关闭（默认）。这是刻意的默认值：
     * 只监听 127.0.0.1 的单机自用不需要令牌，设了反而给自己添麻烦。
     */
    private static String authTokenExpected() {
        String env = System.getenv("MEOW_AUTH_TOKEN");
        if (env != null && !env.trim().isEmpty()) return env.trim();
        return loadPolicy().optString("authToken", "");
    }

    /** 哪些写操作需要 token。GET/HEAD 永不拦。 */
    private static boolean writeRequiresAuth(String method, String path) {
        if (authTokenExpected().isEmpty()) return false;
        String m = method == null ? "" : method.toUpperCase();
        if (m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS")) return false;
        return path.startsWith("/api/state/")
                || path.equals("/api/config/import")
                || path.equals("/api/config/backup")
                || path.equals("/api/config/history")
                || path.equals("/api/config/site/remove")
                || path.equals("/api/config/packs/remove")
                || path.equals("/api/lives")
                || path.equals("/api/policy")
                || path.equals("/api/webdav")
                || path.startsWith("/api/pan/")
                || path.startsWith("/api/library")
                || path.startsWith("/api/cache")
                || path.startsWith("/api/health/")
                || path.startsWith("/api/transcode")
                /*
                 * 下面这几个原来漏了（2026-10-30 安全审计 H15，实测都能匿名成功）：
                 * 清日志 / 清海报缓存 / 清刮削缓存 / 清搜索缓存都是写操作；
                 * /api/llm/relay 会带着用户的 apiKey 往任意 URL 发请求；
                 * /api/cast 能对内网任意地址发 SOAP。
                 */
                || path.equals("/api/llm/relay")
                || path.equals("/api/cast")
                || path.equals("/api/logs")
                || path.equals("/api/_clientlog")
                || path.equals("/api/posters")
                || path.equals("/api/scrape")
                || path.startsWith("/api/source/")
                || path.equals("/api/egress/scan")
                || path.equals("/api/egress/audit")
                || path.equals("/api/search/cache");
    }

    /**
     * 这个跨源来源能不能对这个后端发起写请求。
     *
     * <p><b>为什么需要它</b>（2026-10-30 安全审计 H2）：所有写端点都接受
     * `text/plain` 且不校验 Origin，于是用户只要用浏览器打开一个恶意页面，
     * 那个页面就能 `POST /api/policy {"corsAllowAny":true}` 打开 CORS、
     * 改片库、写收藏 —— 全是**盲写**，不需要读响应。更糟的是
     * `/api/cache/export-to` 只判"远端是回环"，而 CSRF 请求的远端**正是**
     * 127.0.0.1，那道门形同虚设（实测能在本机任意目录建文件）。
     *
     * <p>判据不是"伪造 Origin"（伪造不了，浏览器只会填自己的），而是
     * **所有跨源页面发起的写请求**：它们的 Origin 一定不在这里。
     * 本机脚本 / curl / 应用自身都不带 Origin，直接放行。
     */
    private static boolean originAllowed(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.trim().isEmpty()) return true;   // 非浏览器
        String o = origin.trim().toLowerCase();
        // 默认策略是"完全不拦"（MEOW_CORS 未设置或为 *），直接放行。
        if (corsAllowList() == null) return true;
        /*
         * 配了白名单时才逐条判。判据与 CORS 下发共用同一个函数 ——
         * 两份手抄白名单必然漂移（2026-11-02：写门禁连 192.168 都没放行，
         * 局域网/隧道部署时首页第一个 POST 就 403，整页空白）。
         *
         * 注意 CORS 只防"浏览器里的第三方页面"；能直连端口的人本来就能 curl，
         * 真正的访问控制是网络边界与本函数之外的 MEOW_AUTH_TOKEN。
         */
        return corsAllowedOrigin(o) != null;
    }

    private static boolean authTokenMatches(HttpExchange ex) throws IOException {
        String expect = authTokenExpected();
        if (expect.isEmpty()) return true;
        String got = ex.getRequestHeaders().getFirst("X-Meow-Token");
        if (got == null || got.isEmpty()) {
            Map<String, String> q = query(ex);
            got = q.getOrDefault("token", "");
        }
        // 定长比较，避免用长度差做侧信道（本地威胁模型下意义有限，但不费事）
        if (got.length() != expect.length()) return false;
        int diff = 0;
        for (int i = 0; i < expect.length(); i++) diff |= expect.charAt(i) ^ got.charAt(i);
        return diff == 0;
    }

    // ---------------------------------------------------------------- routing

    /** 投屏局域网旁路（白名单 + ct 令牌），首次要 base 时才启动。 */
    private static volatile HttpServer castLanServer;
    private static volatile int castLanPort;

    private static synchronized void startCastLan() throws IOException {
        if (castLanServer != null) return;
        HttpServer s = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 16);
        s.start(new HttpServer.Handler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                ApiServer.handleLan(exchange);
            }
        }, 8);
        castLanServer = s;
        castLanPort = s.getPort();
        core.CastLan.setPort(castLanPort);
        System.out.println("[cast] lan listener on 0.0.0.0:" + castLanPort);
    }

    /**
     * 局域网投屏监听的入口。
     *
     * <p>先做路径白名单与 {@code ct} 令牌，再复用同一套 {@link #handle}
     * （Range / EXT-X-KEY 改写 / CORS 都在里面）。
     * 主监听仍可保持 127.0.0.1，不必为了投屏把整个 API 暴露到局域网。
     */
    public static void handleLan(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if ("/api/cast/health".equals(path)) {
            sendJson(ex, 200, "{\"ok\":true}");
            return;
        }
        if (!core.CastLan.allowed(path)) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        String ct = query(ex).get("ct");
        if (!core.CastLan.tokenOk(ct)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"bad cast token\"}");
            return;
        }
        handle(ex);
    }

    /**
     * 请求入口：包一层请求级链路（rid/状态码/耗时）。
     *
     * <p>为什么用包装而不是在每个 return 前记录：{@code handleInner} 里有几十处
     * 提前 return，漏一处就丢一条现场；wrapper 的 finally 天然覆盖全部路径。
     *
     * <p>status 由 {@code sendText/sendBytes/sendError} 回填（{@code HttpExchange}
     * 没有 getResponseCode，只能在写响应的地方记）。正常路径默认 200。
     */
    private static void handle(HttpExchange ex) throws IOException {
        long traceT0 = System.currentTimeMillis();
        String tracePath = ex.getRequestURI().getPath();
        String traceMethod = ex.getRequestMethod();
        String traceId = "";
        String traceScene = "";
        String traceGoal = "";
        try {
            traceId = ex.getRequestHeaders().getFirst(core.Trace.HEADER);
            traceScene = ex.getRequestHeaders().getFirst("X-Meow-Scene");
            traceGoal = ex.getRequestHeaders().getFirst("X-Meow-Goal");
        } catch (Throwable ignored) {
        }
        core.Trace.begin(traceId, traceScene, traceGoal, tracePath);
        try {
            handleInner(ex);
        } finally {
            core.Trace.finish(traceT0, traceMethod, tracePath);
        }
    }

    private static void handleInner(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        // CORS 收紧（docs/25 S3）。默认白名单只放三类来源：
        //   1) 同源/无 Origin（curl、TV、同源页面）——不需要 CORS 头；
        //   2) 本机开发：localhost / 127.0.0.1 任意端口（vite dev 用）；
        //   3) 桌面壳：tauri:// 与 tauri.localhost。
        // 其余来源一律**不下发** Allow-Origin，浏览器自然拦掉——恶意网页
        // 没法再借用户浏览器读写 localhost 后端。局域网 Web 部署如果要跨端口
        // 访问，在 policy.json 的 corsOrigins 里显式加，或 corsAllowAny=true。
        String origin = ex.getRequestHeaders().getFirst("Origin");
        String allowOrigin = corsAllowedOrigin(origin);
        if (allowOrigin != null) {
            h.add("Access-Control-Allow-Origin", allowOrigin);
            if (!"*".equals(allowOrigin)) h.add("Vary", "Origin");
        }
        // DELETE 必须在这里列出来：浏览器对 DELETE 一定先发预检，不在列表里
        // 收藏删除会被 CORS 挡在预检阶段（请求根本到不了后端）。
        h.add("Access-Control-Allow-Methods", "GET,POST,DELETE,OPTIONS");
        h.add("Access-Control-Allow-Headers", "Content-Type,Range,X-Meow-Token,X-Meow-Trace,X-Meow-Scene,X-Meow-Goal");
        h.add("Access-Control-Expose-Headers",
                "Content-Length,Content-Range,Accept-Ranges,"
                        + "X-Danmaku-Source,X-Danmaku-Count,X-Danmaku-Total,X-Danmaku-Empty,"
                        + "X-Danmaku-Empty-Kind,X-Danmaku-Reason,X-Danmaku-Params");

        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        /*
         * iOS 局域网调试闸门（只 iOS）。
         *
         * 默认关闭时网关只绑回环，这里再兜一层：万一系统还留着旧的 0.0.0.0 监听，
         * 非回环请求也不能偷偷读数据。打开后所有非回环请求（含 GET）都要令牌；
         * OPTIONS 放行 —— 浏览器预检不带 X-Meow-Token，拦了正常请求也发不出去。
         */
        if (IS_IOS && !"OPTIONS".equalsIgnoreCase(method) && !isLoopbackRequest(ex)) {
            if (!LAN_DEBUG_ENABLED) {
                sendJson(ex, 403, "{\"code\":-1,\"msg\":\"lan debug disabled\"}");
                return;
            }
            if (!lanTokenMatches(ex)) {
                sendJson(ex, 401, "{\"code\":-1,\"msg\":\"bad lan token\"}");
                return;
            }
        }
        // 看门狗自探活：写在 [req] 之前，否则每 15 秒刷一行日志淹掉真问题
        if ("/api/_hb".equals(path)) {
            byte[] hb = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, hb.length);
            ex.getResponseBody().write(hb);
            ex.close();
            return;
        }
        /*
         * 客户端日志上送（iOS 真机排障，2026-11-24）。
         *
         * <p>为什么需要：WKWebView 里的 JS 异常（比如懒加载 chunk 失败导致
         * 「点底栏没反应」）只进 Safari 控制台，端上根本拿不到；真机只能靠
         * PC 远程读 /api/logs。页面把错误 POST 到这里，日志页就能看到 [web] 行。
         *
         * <p>不写 stdout、不进访问日志；正文截断 600 字，坏 JSON 直接忽略。
         * 服务端限流 120 条/分钟（按 IP）：前端自己也限 20 条/分钟，但那只是
         * 客户端自律——没限流时任何人都能拿它把 2000 条缓冲刷满。
         */
        if ("/api/_clientlog".equals(path)) {
            if (rateLimited(clientIp(ex), "clientlog", 120, 60_000L)) {
                sendJson(ex, 429, "{\"code\":-1,\"msg\":\"too many client logs\"}");
                return;
            }
            try {
                String body = read(ex.getRequestBody());
                JSONObject in = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body);
                String level = in.optString("level", "info");
                String tag = in.optString("tag", "web");
                String text = in.optString("text", "");
                if (text.length() > 600) text = text.substring(0, 600);
                if (!text.isEmpty()) {
                    if ("error".equals(level)) core.LogBuffer.error(tag, text);
                    else if ("warn".equals(level)) core.LogBuffer.warn(tag, text);
                    else core.LogBuffer.info(tag, text);
                }
            } catch (Throwable ignored) {
                // 客户端日志永远不能影响主流程
            }
            byte[] ok = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
            return;
        }
        /*
         * 链路 / 指标 / 诊断包：必须排在站点分派之前。
         * 不在这里写死的话 `/api/trace` 会被 `/api/{site}/{action}` 当成
         * 站点名去加载类，回 404 或"该源在当前构建不可用"（AGENTS §4.3）。
         */
        if (path.equals("/api/trace") || path.equals("/api/trace/ingest")
                || path.equals("/api/metrics") || path.equals("/api/diagnostics/bundle")
                || path.equals("/api/diagnostics/client")) {
            routes.TraceRoutes.handle(ex);
            return;
        }
        if (!core.Trace.currentTraceId().isEmpty()) {
            h.add("X-Meow-Trace", core.Trace.currentTraceId());
        }
        // 访问日志：TV/PC 排查"配了地址但没反应"时，先看这里有没有请求进来。
        // 只打路径不打 query（弹幕/代理的 query 里有长 URL，会淹没日志）。
        // ★ 2026-11-27：stdout 与环形缓冲用同一条判据——分片/健康检查/进度同步
        //   这些高频请求不再打。原来每个分片都打一行，而 compose 的 json-file
        //   没有轮转（没配 max-size），长片看几天就能把盘吃满。
        boolean noisy = routes.LogRoutes.isNoisyPath(path);
        if (!noisy) {
            System.out.println("[req] " + method + " " + path);
            core.LogBuffer.info("req", method + " " + core.LogBuffer.scrub(path));
        }
        if ("OPTIONS".equalsIgnoreCase(method)) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        // 代理与解析端点的 query 完全由调用方给，等于半个开放正向代理；
        // 被刷时先耗尽的是源站配额和我们的线程池，所以在路由前就挡住。
        if (path.equals("/api/parse") || path.startsWith("/api/proxy/")) {
            boolean isParse = path.equals("/api/parse");
            int limit = rateLimitFor(isParse ? "parse" : "proxy");
            if (limit > 0 && rateLimited(clientIp(ex), isParse ? "parse" : "proxy", limit, rateWindowMs())) {
                sendJson(ex, 429, "{\"code\":-1,\"msg\":\"too many requests\"}");
                return;
            }
        }

        // 写操作鉴权（docs/25 S2）。默认 authToken 为空 = 关闭，保持既有部署
        // 可用；在 policy.json 里设 authToken 之后，所有写端点都要求
        // X-Meow-Token（或 ?token=）。GET 一律不拦——进度读取在每次播放都会
        // 发生，给它加 key 只会让人把 token 写进 URL 日志里。
        if (writeRequiresAuth(method, path) && !authTokenMatches(ex)) {
            sendJson(ex, 401, "{\"code\":-1,\"msg\":\"unauthorized: X-Meow-Token required\"}");
            return;
        }

        /*
         * 跨源写请求一律拒绝（2026-10-30 安全审计 H2）。
         *
         * 上面那条令牌检查在**没配 token 时直接放行**，所以默认部署（token 为空）
         * 对 CSRF 完全无防护：恶意页面可以盲写 policy/片库/收藏，
         * 还能借本机回环身份触发 `/api/cache/export-to` 在任意目录写文件。
         *
         * 这条对所有写方法生效，与 token 是否配置无关 —— 它挡的是
         * "浏览器里的第三方页面"，不是"没带令牌的合法客户端"。
         */
        String httpMethod = method == null ? "" : method.toUpperCase();
        boolean isWrite = !(httpMethod.equals("GET") || httpMethod.equals("HEAD")
                || httpMethod.equals("OPTIONS"));
        if (isWrite && !originAllowed(ex)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"cross-origin write blocked\"}");
            return;
        }

        final long reqT0 = System.currentTimeMillis();
        try {
            if ("/api/health".equals(path)) {
                sendJson(ex, 200, healthJson());
                return;
            }
            /*
             * `/api/_shell/*` 是 fnOS meowd 自己的壳端点，不是 spider 站点。
             * 非 fpk 后端没有这个壳；前端检测 fpk 时会探一次 `/api/_shell/info`，
             * 不显式挡掉就会落到 `/api/{site}/{action}`，把 `_shell` 当成源调用
             * （写 trace、标 unsupported；旧版还会被 GuardBreaker 误熔断）。
             */
            if (path.startsWith("/api/_shell/")) {
                sendJson(ex, 404, "{\"ok\":false,\"msg\":\"shell endpoint not available\"}");
                return;
            }
            /*
             * 运行时状态（设置页「运行时」分区）：地址 / 是否活着 / 支不支持 .py。
             * 与 /api/health 分开 —— health 必须毫秒级，这里会做一次最长 800ms 的探测。
             * 必须显式注册：否则会被下面的站点分派当成 site="runtime"。
             */
            if ("/api/runtime/status".equals(path)) {
                /*
                 * `?probe=1`：跳过 15 秒探活缓存，强制重探（不动熔断计数）。
                 *
                 * 为什么需要（2026-11-27 真机）：iOS 切后台时 node 的监听会被
                 * 系统回收，缓存里很可能留着挂起期间测出来的 false —— 切回端内
                 * 后端后设置页一直显示「Node 不可用」，点「重新检测」拿到的还是
                 * 同一个假值。设置页是低频入口，多探一次不值得省。
                 */
                String q = ex.getRequestURI().getRawQuery();
                if (q != null && q.contains("probe=1")) rtProbeAt.set(0L);
                sendJson(ex, 200, runtimeStatusJson());
                return;
            }
            // 健康度：主动探活 + 手动降权 + 明细。
            // 三条都必须显式注册：否则 /api/health/probe 会被下面的站点分派
            // 当成 site="health"、action="probe" 去加载一个不存在的 spider，
            // 报出 "cannot load spider health" 这种把人带偏的错误。
            if ("/api/health/probe".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, probeSites(body));
                return;
            }
            if ("/api/health/degrade".equals(path)) {
                handleHealthDegrade(ex);
                return;
            }
            if ("/api/health/state".equals(path)) {
                sendJson(ex, 200, healthStateJson());
                return;
            }
            /*
             * 重置源健康（清掉跳过/降档/降级标记）。
             *
             * ★ 必须放在 `/api/health/` 前缀兜底之前 —— 否则会被那条
             *   404 分支吃掉（路由顺序敏感，见 AGENTS §4.3）。
             *
             * 为什么需要它：失效剔除和超时拉黑的 TTL 是 10 分钟，
             * 期间用户即使修好了源站也看不到效果。有个"立即重来"的入口，
             * 排查时不用重启后端。
             */
            if ("/api/health/reset".equals(path)) {
                routes.HealthRoutes.resetAll();
                sendJson(ex, 200, "{\"ok\":true}");
                return;
            }
            /*
             * 出站体检（2026-12-03 飞牛论坛反馈）。
             *
             * 用户那边的"源返回空/直播黑屏"最终查明是 fnOS 防火墙拦了**出站**
             * 端口：放行几个端口后同一批源立刻可用。应用要能把这件事提前指出来，
             * 而不是让用户对着"返回空数据"猜。
             *
             * GET  /api/egress          → 运行时失败画像（host:port + 分类）
             * POST /api/egress/audit    → 从当前配置提取目标端口并 TCP 探活
             *
             * 必须显式注册：否则会被下面的站点分派当成 site="egress"。
             */
            if ("/api/egress".equals(path)) {
                sendJson(ex, 200, egressReportJson());
                return;
            }
            if ("/api/egress/audit".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, egressAuditJson(body));
                return;
            }
            /*
             * 深度扫描：逐站触发 home（可选 detail），同时观测本进程真实出站连接。
             *
             * 与 /api/egress/audit 的区别：audit 只探"配置里写了什么"，秒级；
             * scan 真跑站点，慢（每站最多 8s），但能覆盖 ext/池子/jar 里
             * 配置层看不到的地址。必须由用户手动触发，不放进导入流程。
             */
            if ("/api/egress/scan".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                sendJson(ex, 200, egressScanJson(read(ex.getRequestBody())));
                return;
            }
            if ("/api/egress/observe".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                long ms = 3000L;
                try {
                    JSONObject in = new JSONObject(read(ex.getRequestBody()));
                    ms = in.optLong("durationMs", 3000L);
                } catch (Throwable ignored) {
                }
                sendJson(ex, 200, core.EgressObserver.observe(ms).toString());
                return;
            }
            /*
             * 源生命周期：刷新实例 / 检查上游配置。
             *
             * 这两件事解决的是另一类问题：ext 指向的域名池会轮换、上游源包会更新，
             * 但 Spider 实例按站点缓存且 init 只跑一次（见 instance()），
             * 不重启就永远用旧 base。刷新接口只清缓存，不动配置文件。
             */
            if ("/api/source/refresh".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                sendJson(ex, 200, sourceRefreshJson());
                return;
            }
            if ("/api/source/check-update".equals(path)) {
                sendJson(ex, 200, sourceCheckUpdateJson());
                return;
            }
            /*
             * 搜索结果缓存：GET 看统计，DELETE 清空。
             *
             * 清空的需求很实际：缓存 TTL 是有结果的 2 小时，
             * 用户在别处修了源、或者只是想立刻看全量，需要能主动丢弃。
             */
            if ("/api/search/cache".equals(path)) {
                if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                    int n = SEARCH_CACHE.clear();
                    core.LogBuffer.info("search", "手动清空结果缓存 " + n + " 条");
                    sendJson(ex, 200, "{\"ok\":true,\"cleared\":" + n + "}");
                } else {
                    sendJson(ex, 200, SEARCH_CACHE.statsJson());
                }
                return;
            }
            if (path.startsWith("/api/health/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown health endpoint\"}");
                return;
            }
            if ("/api/sites".equals(path)) {
                /*
                 * includePending=1：把「配置里有、但本构建加载不了」的站点也列出来
                 * （带 unsupported 原因）。默认不带 —— TV 端按这份表导入本地执行层，
                 * 塞进不可实现的站只会在那边变成幽灵项（issue #9 的约定）。
                 */
                boolean includePending = "1".equals(query(ex).get("includePending"));
                sendJson(ex, 200, sitesJson(includePending));
                return;
            }
            if ("/api/sites/pending".equals(path)) {
                sendJson(ex, 200, pendingSitesJson().toString());
                return;
            }
            if ("/api/config".equals(path)) {
                sendJson(ex, 200, configJson());
                return;
            }
            // 显式注册必须排在前面的逐条 equals 表里：否则 /api/config/import 会落到
            // 下面的站点分派，被当成 site="config"、action="import" 去调一个不存在的类。
            if ("/api/config/import".equals(path)) {
                handleConfigImport(ex);
                return;
            }
            /*
             * 多仓探测：给一个索引地址，列出里面每个仓**能不能用**。
             *
             * 为什么要单独一个端点而不是让前端逐个 import：导入是有副作用的
             * （会覆盖本地配置），用户还没决定用哪个仓之前不能碰现有配置。
             * 这里只发 GET、只读，返回每个仓的可达性与站点构成，
             * 前端据此让用户挑一个，再调 /api/config/import 带 url 导入。
             *
             * 与 import 一样必须写在逐条 equals 表里：否则会落到
             * /api/{site}/{action} 被当成 site="config" 去加载类。
             */
            if ("/api/config/depot".equals(path)) {
                handleConfigDepot(ex);
                return;
            }
            /*
             * 后端主机自己看到的局域网网段（2026-12-07 用户报障）。
             *
             * <p>PC 的「扫描局域网」只靠页面推断网段：Tauri 的页面 origin 是
             * `tauri.localhost`，localStorage 里通常是回环地址，于是永远只能兜底
             * 扫 192.168.1 / 192.168.0。家里是 192.168.31.x / 10.x 的用户扫描
             * 永远为零结果，只能靠手填地址。
             *
             * <p>后端跑在哪一侧，它的网卡就是那一侧的真实网段：PC 插件模式是 PC
             * 自己，外部后端模式是那台 NAS/盒子 —— 两种都是"要找的设备所在的网"。
             * 这里只报私有网段、且前缀 ≥24（Docker/VPN 的 /16 会被跳过），只读。
             */
            if ("/api/net/lan".equals(path)) {
                sendJson(ex, 200, lanSubnetsJson().toString());
                return;
            }

            /*
             * 服务端代扫局域网（2026-12-07 用户报"偶尔漏扫"）。
             *
             * <p>浏览器里 80 并发 fetch 会把 WebView 的网络栈打满：同一次扫描
             * 4 个后端随机只出 1~3 个（实测 6 次：1/2/3 个不等），过几十秒才恢复。
             * 后端用 **socket connect** 扫（每目标 600ms、64 并发），没有 CORS /
             * 连接池限制，508 个目标几秒内稳定出全。命中后由后端补一次
             * /api/health 拿版本与站点数，前端只管展示。
             *
             * <p>谁扫谁的网：后端跑在哪一侧，扫的就是那一侧的局域网 ——
             * PC 插件模式扫 PC 所在网，外部后端模式扫 NAS 所在网，都正确。
             * 老后端没有这个端点 → 前端 404 后退回浏览器扫描。
             */
            if ("/api/net/scan".equals(path)) {
                sendJson(ex, 200, netScanJson().toString());
                return;
            }
            /*
             * 导入历史（最近成功导入过的配置地址）。
             *
             * <p>为什么落盘：输入框里只有"最后粘贴的那一条"，多仓切仓/换源之后
             * 想回到上一条地址就得重新找。历史文件重启后仍在，前端用一个
             * 历史按钮回填，不必再翻聊天记录。
             */
            if ("/api/config/history".equals(path)) {
                // DELETE ?url=... = 删除一条历史记录（2026-12-07 用户反馈）。
                // 只动 config.import.history.json，不碰当前配置/备份。
                if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                    Map<String, String> hq = query(ex);
                    sendJson(ex, 200, importHistoryRemove(hq.get("url")));
                    return;
                }
                sendJson(ex, 200, importHistoryJson());
                return;
            }
            /*
             * 配置备份：查 / 恢复。与 /api/config/import 同一族。
             *
             * DELETE = 丢弃备份（用户确认新配置没问题了）；
             * POST   = 用备份覆盖回来（撤销上一次导入）。
             */
            if ("/api/config/backup".equals(path)) {
                String m = ex.getRequestMethod();
                if ("DELETE".equalsIgnoreCase(m)) {
                    boolean gone = false;
                    try {
                        gone = java.nio.file.Files.deleteIfExists(
                                core.DataPaths.file(CONFIG_BACKUP).toPath());
                    } catch (Exception ignored) {
                    }
                    sendJson(ex, 200, new JSONObject().put("ok", true)
                            .put("removed", gone)
                            .put("backup", configBackupInfo()).toString());
                    return;
                }
                if ("POST".equalsIgnoreCase(m)) {
                    if (!configBackupInfo().optBoolean("exists")) {
                        sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有可恢复的备份\"}");
                        return;
                    }
                    boolean ok = restoreConfigBackup();
                    sendJson(ex, ok ? 200 : 500, new JSONObject().put("ok", ok)
                            .put("sites", siteCount())
                            .put("backup", configBackupInfo()).toString());
                    return;
                }
                sendJson(ex, 200, new JSONObject().put("ok", true)
                        .put("backup", configBackupInfo()).toString());
                return;
            }
            /*
             * 从当前配置里移除一个站点（issue #22）。
             *
             * 只删 config.sites.json 里真实存在的 key；内置站不在配置里，删不到。
             * 先备份（与导入同一层 .bak），删完重建站点表。
             */
            if ("/api/config/site/remove".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
                    return;
                }
                String key;
                try {
                    JSONObject in = new JSONObject(read(ex.getRequestBody()));
                    key = in.optString("key", "").trim();
                } catch (Exception e) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
                    return;
                }
                if (key.isEmpty()) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing key\"}");
                    return;
                }
                int removed = removeConfigSite(key);
                if (removed <= 0) {
                    sendJson(ex, 404, "{\"code\":-1,\"msg\":\"配置里没有这个站（内置站不能删）\"}");
                    return;
                }
                sendJson(ex, 200, new JSONObject().put("ok", true)
                        .put("removed", removed).put("sites", siteCount()).toString());
                return;
            }
            if ("/api/config/packs".equals(path)) {
                sendJson(ex, 200, packsJson().toString());
                return;
            }
            if ("/api/config/packs/remove".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
                    return;
                }
                String id;
                try {
                    JSONObject in = new JSONObject(read(ex.getRequestBody()));
                    id = in.optString("id", "").trim();
                } catch (Exception e) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
                    return;
                }
                if (id.isEmpty()) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing id\"}");
                    return;
                }
                JSONObject r = removeConfigPack(id);
                if (r == null) {
                    sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有这个追加包（基础包不能卸载）\"}");
                    return;
                }
                sendJson(ex, 200, r.toString());
                return;
            }
            if ("/api/config/export".equals(path)) {
                String pack = query(ex).getOrDefault("pack", "");
                JSONObject out = exportConfigJson(pack);
                if (out == null) {
                    sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有这个包\"}");
                    return;
                }
                sendJson(ex, 200, out.toString());
                return;
            }
            // CatVod 出口：Fongmi / motao123-webtv / TVBox 直接把这个地址填进"配置地址"。
            // 与 /api/config 并存——那份是给自家前端的能力协商，形状不同不要合并。
            if ("/config.json".equals(path)) {
                sendJson(ex, 200, catVodConfigJson(ex));
                return;
            }
            if ("/spider-latest.jar".equals(path)) {
                handleSpiderJar(ex);
                return;
            }
            if ("/api/_debug/lan".equals(path)) {
                handleLanDebug(ex);
                return;
            }
            if ("/api/policy".equals(path)) {
                handlePolicy(ex);
                return;
            }
            if ("/api/dns/resolve".equals(path)) {
                handleDnsResolve(ex);
                return;
            }
            if ("/api/net".equals(path)) {
                handleNet(ex);
                return;
            }
            if ("/api/search".equals(path)) {
                String body = read(ex.getRequestBody());
                /*
                 * 带 `async:true` → 建后台任务立刻返回 taskId，前端再轮询快照。
                 * 不带则走原来的同步路径（老客户端/自动化脚本继续可用）。
                 *
                 * ★ 为什么需要异步：请求线程池只有 12 个（POOL），一次同步搜索
                 *   要占住一个线程 2~20 秒。实测 12 个并发搜索就把池占满，
                 *   `/api/health` 从毫秒级涨到 9.1 秒 —— 表现是"整个应用卡死"。
                 */
                if (body != null && body.contains("\"async\"")) {
                    JSONObject rq;
                    try {
                        rq = new JSONObject(body);
                    } catch (Exception e) {
                        rq = new JSONObject();
                    }
                    if (rq.optBoolean("async", false)) {
                        sendJson(ex, 200, startSearchTask(body));
                        return;
                    }
                }
                // 同步聚合：记一次真实耗时（health 的 lastSearchMs）
                {
                    long t0 = System.currentTimeMillis();
                    String out = searchAll(body);
                    LAST_SEARCH_MS = System.currentTimeMillis() - t0;
                    sendJson(ex, 200, out);
                }
                return;
            }
            // 停止搜索（用户点「停止搜索」）。
            // 只置任务上的取消标志，聚合循环在站点间隙看到就收尾；
            // 已产出的结果保留在快照里，前端停止轮询后还能看到。
            if ("/api/search/cancel".equals(path)) {
                String body = read(ex.getRequestBody());
                String id = "";
                try {
                    id = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body)
                            .optString("taskId", "");
                } catch (Throwable ignored) {
                }
                SearchTask t = id.isEmpty() ? null : SEARCH_TASKS.get(id);
                if (t != null) t.cancelled = true;
                sendJson(ex, 200, "{\"ok\":" + (t != null) + "}");
                return;
            }
            // 轮询搜索进度 / 取部分结果。路径必须在 /api/{site}/{action} 兜底之前，
            // 否则会被当成 site="search"、action="<taskId>" 去调站点类。
            if (path.startsWith("/api/search/task/")) {
                String id = path.substring("/api/search/task/".length());
                SearchTask t = SEARCH_TASKS.get(id);
                if (t == null) {
                    sendJson(ex, 404, "{\"code\":-1,\"msg\":\"task not found\"}");
                } else {
                    sendJson(ex, 200, taskJson(t, true));
                }
                return;
            }
            // 解析器端点。type 1 是"调外部 jx 接口拿 JSON"，type 4 是"并行跑所有
            // type 1 取最先成功的"——两者都不需要浏览器，所以能在这里同步完成。
            // type 0（WebView 嗅探）/ 2 / 3 需要浏览器或站点类实现，明确报不支持。
            if ("/api/parse".equals(path)) {
                handleParse(ex);
                return;
            }
            /*
             * 直播源（config.lives 表）的增删查。
             *
             * 为什么不搭 /api/config/import 的车：直播源的生命周期和点播站点
             * 完全不同（m3u 每天变，站点几个月不动），依赖也不同（不需要 jar
             * 里有对应类、不需要 rebuildSites，只要能把列表解析成频道）。
             * 混在整份配置导入里，用户想加一条源就得先找到一份带 lives 的
             * 完整配置，代价是整张站点表被换掉。
             *
             * 顺序放 /api/live 前面只是习惯；两者路径不同，不会互相吞掉。
             */
            if ("/api/lives".equals(path)) {
                handleLives(ex);
                return;
            }
            // 直播聚合：并发问所有站点要 liveContent，外加 config.lives 里的直连播放列表
            if ("/api/live".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, liveAll(body));
                return;
            }
            // 解析一条 IPTV 播放列表（m3u / txt）。生态里直播绝大多数是这种分发方式，
            // 而不是 spider 的 liveContent（实测我们 jar 里 72 个类**零个**实现它）。
        /*
         * 豆瓣演职员 + 评分（2026-11-30）：详情页演员头卡用。
         *
         * 为什么放宿主：CatVod 契约的 vod_actor 只有名字串、没有头像；
         * 豆瓣上游 /movie/{id} 才有 actors[].avatar。宿主代理一次，
         * 只影响豆瓣源，其他源（CMS/jar）完全不受影响。
         * 必须排在站点分派之前，否则会被当成 site=douban 调类。
         */
        if ("/api/douban/credits".equals(path)) {
            handleDoubanCredits(ex);
            return;
        }
            if ("/api/live/playlist".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, livePlaylist(body));
                return;
            }
            if ("/api/proxy/danmaku/search".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { handleDanmakuSearch(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.search", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku/list".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { handleDanmakuList(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.fetch", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku/xml".equals(path)) {
                handleDanmakuXml(ex);
                return;
            }
            /*
             * 弹幕预取（2026-11-02）：片尾前把下一集的弹幕先抓好，切集时 0ms。
             *
             * 必须排在 `/api/proxy/danmaku` 的精确匹配**之后**（它俩并列不是前缀关系，
             * 顺序无所谓），但要排在所有 startsWith 兜底之前 —— 否则会被
             * 站点分派当成 site=proxy 去调类（见 §4.3 的路由顺序纪律）。
             */
            if ("/api/proxy/danmaku/prefetch".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { handleDanmakuPrefetch(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.fetch", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku".equals(path)) {
                handleDanmaku(ex);
                return;
            }
            if ("/api/cat/proxy".equals(path)) {
                handleCatProxy(ex);
                return;
            }
            if ("/api/proxy/test".equals(path)) {
                handleProxyTest(ex);
                return;
            }
            if ("/api/proxy/stream".equals(path)) {
                /*
                 * 分片代理必须开闸：一个慢分片会把 handleStream 的线程占住最长
                 * 一分钟（connect 12s + 首字节护栏 20s + 正文 read 30s）。槽满
                 * 时先等 500ms 吸收瞬时突发（hls 超时重试是 0 延迟的，一次慢片
                 * 会瞬间叠好几个请求），仍拿不到才回 503 让播放器退避。
                 */
                boolean slotOk;
                try {
                    slotOk = STREAM_SLOTS.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    slotOk = false;
                }
                if (!slotOk) {
                    /*
                     * 2026-11-24：这里以前静默回 503，用户只看到"进不去播放页"、
                     * 后台日志一片干净。现在记一条（节流 10 秒）并给 Retry-After，
                     * 让播放器/前端知道该退避重试而不是报错。
                     */
                    long now = System.currentTimeMillis();
                    if (now - STREAM_BUSY_LOGGED_AT > 10_000) {
                        STREAM_BUSY_LOGGED_AT = now;
                        core.LogBuffer.warn("stream", "分片代理繁忙（槽已满），回 503 让播放器退避");
                    }
                    ex.getResponseHeaders().set("Retry-After", "1");
                    sendText(ex, 503,
                            "{\"code\":-1,\"busy\":true,\"msg\":\"分片代理繁忙，请重试\"}",
                            "application/json; charset=utf-8");
                    return;
                }
                long streamT0 = System.currentTimeMillis();
                try {
                    handleStream(ex);
                } finally {
                    STREAM_SLOTS.release();
                    int st = core.Trace.status();
                    core.Trace.count("stream.proxy", st < 400,
                            System.currentTimeMillis() - streamT0,
                            st >= 400 ? "HTTP_" + st : null);
                }
                return;
            }
            if ("/api/proxy/prefetch".equals(path)) {
                handleFragPrefetch(ex);
                return;
            }
            if ("/api/proxy/image".equals(path)) {
                long imageT0 = System.currentTimeMillis();
                try {
                    handleImage(ex);
                } finally {
                    int st = core.Trace.status();
                    core.Trace.count("poster.fetch", st < 400,
                            System.currentTimeMillis() - imageT0,
                            st >= 400 ? "HTTP_" + st : null);
                }
                return;
            }
            /*
             * 网盘扫码登录（PC/Web：Android 壳的扫码弹窗在 jar 里，JVM 弹不出来）。
             * 必须排在站点分派之前，否则 /api/pan/* 会被当成 site=pan 去加载类。
             */
            if ("/api/pan/status".equals(path)) {
                routes.PanRoutes.handleStatus(ex);
                return;
            }
            if ("/api/pan/qrcode".equals(path)) {
                routes.PanRoutes.handleQrCreate(ex);
                return;
            }
            if ("/api/pan/qrcode/poll".equals(path)) {
                routes.PanRoutes.handleQrPoll(ex);
                return;
            }
            if ("/api/pan/cookie".equals(path)) {
                routes.PanRoutes.handleCookie(ex);
                return;
            }
            // 账号密码登录（123 云盘）：服务端直连 login.123pan.com 换 Token
            if ("/api/pan/login".equals(path)) {
                routes.PanRoutes.handleLogin(ex);
                return;
            }
            if ("/api/webdav".equals(path)) {
                routes.LibraryRoutes.handleWebdav(ex);
                return;
            }
            // 本地 / NAS 片库。独立于 /api/proxy/*：那条通道接受任意 URL，
            // 片库只访问配置里声明过的那个根，路径由服务端拼接（见 core.Library）。
            if ("/api/library".equals(path)) {
                routes.LibraryRoutes.handleLibrary(ex);
                return;
            }
            if ("/api/library/stream".equals(path)) {
                routes.LibraryRoutes.handleLibraryStream(ex);
                return;
            }
            if (path.startsWith("/api/library/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown library endpoint\"}");
                return;
            }
            // 离线缓存：断网可看的关键一环（分片落盘 + 本地清单）
            //
            // 三个子路径必须排在下面的 /api/cache/ 兜底**之前**：兜底的
            // handleCacheFile 把剩余段当成 "{id}/{file}"，`/api/cache/batch`
            // 会被它解析成 id="batch" 且没有文件名，回 404——
            // 前端会看到"批量下载接口不存在"这种假故障。
            if ("/api/cache/batch".equals(path)) {
                routes.CacheRoutes.handleCacheBatch(ex);
                return;
            }
            if ("/api/cache/status".equals(path)) {
                routes.CacheRoutes.handleCacheStatus(ex);
                return;
            }
            if ("/api/cache/tasks".equals(path)) {
                routes.CacheRoutes.handleCacheTasks(ex);
                return;
            }
            if ("/api/cache/resume".equals(path)) {
                routes.CacheRoutes.handleCacheResume(ex);
                return;
            }
            // 导出到本机/U盘：把一集缓存回流成单个文件。
            // 必须排在 "/api/cache/" 前缀分支之前，否则会被 handleCacheFile
            // 当成「id=export、文件名缺失」回 404（与 batch 同一个坑）。
            if ("/api/cache/export".equals(path)) {
                routes.CacheRoutes.handleCacheExport(ex);
                return;
            }
            // PC 端本机直存：后端与客户端同机，直接把合并后的文件写到目标路径，
            // 不走「下载一遍再保存」的弯路（也避免浏览器/WebView 落盘能力差异）。
            if ("/api/cache/export-to".equals(path)) {
                routes.CacheRoutes.handleCacheExportTo(ex);
                return;
            }
            if ("/api/cache".equals(path)) {
                routes.CacheRoutes.handleCache(ex);
                return;
            }
            /*
             * 缓存任务控制 / 按剧聚合 / 本地海报。
             *
             * ★ 三条都必须排在 `/api/cache/` 前缀兜底**之前** —— 否则会被
             *   handleCacheFile 当成"取某个 id 的文件"（AGENTS §4.3）。
             */
            if ("/api/cache/control".equals(path)) {
                routes.CacheRoutes.handleCacheControl(ex);
                return;
            }
            if ("/api/cache/grouped".equals(path)) {
                sendJson(ex, 200, new JSONObject()
                        .put("ok", true)
                        .put("items", core.VideoCache.grouped())
                        .put("totalBytes", core.VideoCache.totalBytes())
                        .toString());
                return;
            }
            if ("/api/cache/poster".equals(path)) {
                routes.CacheRoutes.handleCachePoster(ex);
                return;
            }
            if (path.startsWith("/api/cache/")) {
                routes.CacheRoutes.handleCacheFile(ex);
                return;
            }
            // 运行日志：网页「日志」页签读这里。
            // 必须写在显式路由表里——落到 /api/{site}/{action} 兜底会被
            // 当成站点名 logs 去加载类，报 ClassNotFoundException（信息误导人）。
            /*
             * 端内 jvm.log 的尾巴。为什么必须有这个端点：iOS 上 JVM 一旦 fatal
             * （SIGSEGV/SIGABRT），整个进程死，内存里的 LogBuffer 一起没了 ——
             * 崩溃现场只剩 Documents/jvm.log（JvmBridge 启动前把 stdout/stderr
             * 都 dup2 到它，还装了信号处理器写"FATAL signal N"）。
             * 之前每次"一搜索就闪退"都只能让用户从「文件」App 手动取，慢且容易截断。
             */
            if ("/api/debug/jvm-log".equals(path)) {
                handleJvmLog(ex);
                return;
            }
            /*
             * 搜索面包屑（2026-12-14「一搜索就闪退」）：进程被原生信号/系统直接
             * 收走时 jvm.log 只会截断，唯一剩下的证据是 fsync 到盘上的最后几行。
             * 这个端点让排障不用再从「文件」App 手动取文件。
             */
            if ("/api/debug/trace".equals(path)) {
                String text = core.SearchTrace.tail(262144);
                sendJson(ex, 200, new JSONObject()
                        .put("ok", true)
                        .put("text", text)
                        .put("verbose", core.SearchTrace.verbose())
                        .put("stackKB", SEARCH_STACK_BYTES / 1024L)
                        .put("xss", System.getProperty("java.vm.name", "") + " "
                                + System.getProperty("meow.stackKB", "512"))
                        .toString());
                return;
            }
            if ("/api/logs".equals(path)) {
                routes.LogRoutes.handle(ex);
                return;
            }
            /*
             * 加密源崩溃熔断（2026-12-14）：一个源把进程干掉，只禁用这一个源。
             * GET  → {"sites":[{site,count,lastAction,at,blocked}],"blocked":N}
             * POST → {"site":"X","clear":true} 解禁单个；{"all":true} 全解禁。
             * 真机排障时不用再改配置重启：崩过一次的源会被自动标 blocked，
             * 这里能看到是谁，也能一键放它再试一轮。
             */
            if ("/api/debug/guard-breaker".equals(path)) {
                String body = read(ex.getRequestBody());
                JSONObject r = new JSONObject();
                if (body != null && !body.trim().isEmpty()) {
                    JSONObject in;
                    try {
                        in = new JSONObject(body);
                    } catch (Exception e) {
                        in = new JSONObject();
                    }
                    if (in.optBoolean("all", false)) {
                        r.put("cleared", core.GuardBreaker.clearAll());
                    } else {
                        String s = in.optString("site", "");
                        r.put("site", s);
                        r.put("cleared", core.GuardBreaker.clear(s));
                    }
                }
                r.put("state", core.GuardBreaker.snapshot());
                sendJson(ex, 200, r.toString());
                return;
            }
            // 模型转发（可选）：纯 Web 没有壳可代发请求，而厂商不返回 CORS 头，
            // 浏览器直连必被挡。这里只转发不编排，默认关闭（policy.llmRelay.enabled）。
            // ★ 必须在站点分派之前显式注册：落到 /api/{site}/{action} 会被当成
            //   site="llm" 去加载类，报 ClassNotFoundException。
            if ("/api/llm/relay".equals(path)) {
                routes.LlmRelay.handle(ex, loadPolicy());
                return;
            }
            // 刮削：按片名补海报/年份/豆瓣 id
            if ("/api/scrape".equals(path)) {
                handleScrape(ex);
                return;
            }
            // 海报磁盘缓存：统计 / 清空（设置页"数据与维护"用）
            if ("/api/posters".equals(path)) {
                if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 200, new JSONObject()
                            .put("ok", core.PosterStore.clear()).toString());
                } else {
                    sendJson(ex, 200, core.PosterStore.stats().toString());
                }
                return;
            }
            // 投屏旁路基地址：第一次调用时启动局域网监听（白名单 + ct 令牌）
            if ("/api/cast/base".equals(path)) {
                try {
                    startCastLan();
                    // peer=接收端地址：多网卡时优先选与它同 /24 的网卡
                    String peer = trimToEmpty(query(ex).get("peer"));
                    sendJson(ex, 200, core.CastLan.info(peer).toString());
                } catch (Exception e) {
                    sendJson(ex, 500, "{\"ok\":false,\"msg\":\"投屏局域网监听启动失败\"}");
                }
                return;
            }
            // 投屏接收端（B 类）：开关 / 状态 / 会话 / 遥控 / 进度
            if ("/api/cast/receiver".equals(path)) {
                if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    String body = read(ex.getRequestBody());
                    JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    if (in.has("name")) core.CastReceiver.get().setDeviceName(in.optString("name", ""));
                    if (in.has("enabled")) {
                        if (in.optBoolean("enabled", false)) core.CastReceiver.get().start();
                        else core.CastReceiver.get().stop();
                    }
                    sendJson(ex, 200, core.CastReceiver.get().info().toString());
                } else {
                    sendJson(ex, 200, core.CastReceiver.get().info().toString());
                }
                return;
            }
            if ("/api/cast/receiver/pending".equals(path)) {
                sendJson(ex, 200, core.CastReceiver.get().pending().toString());
                return;
            }
            if ("/api/cast/session".equals(path)) {
                if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                    core.CastReceiver.get().handleStatus(ex);
                } else {
                    core.CastReceiver.get().handleSession(ex);
                }
                return;
            }
            if ("/api/cast/command".equals(path)) {
                core.CastReceiver.get().handleCommand(ex);
                return;
            }
            if ("/api/cast/progress".equals(path)) {
                core.CastReceiver.get().handleProgress(ex);
                return;
            }
            // 投屏：DLNA 发现渲染器 + AVTransport 控制
            if ("/api/cast".equals(path)) {
                handleCast(ex);
                return;
            }
            /*
             * 线路预检（#16）：候选线路先 GET Range: bytes=0-1，2 秒内判死活。
             * 死链不再让播放器白等 12–45 秒看门狗。
             *
             * 必须显式注册（/api/line/* 否则会被站点分派当成 site="line"）。
             */
            if ("/api/line/probe".equals(path)) {
                handleLineProbe(ex);
                return;
            }
            // 按需转码：浏览器放不了的格式（MKV/HEVC）现转 HLS，不动源文件
            if ("/api/transcode".equals(path)) {
                handleTranscode(ex);
                return;
            }
            if (path.startsWith("/api/transcode/")) {
                handleTranscodeFile(ex);
                return;
            }
            // 出口 C：三端共享状态。同样必须显式注册——否则 /api/state/progress
            // 会被下面的站点分派当成 site="state"、action="progress"。
            if ("/api/state/progress".equals(path)) {
                routes.StateRoutes.handleStateProgress(ex);
                return;
            }
            if ("/api/state/favorites".equals(path)) {
                routes.StateRoutes.handleStateFavorites(ex);
                return;
            }
            if ("/api/state/prefs".equals(path)) {
                routes.StateRoutes.handleStatePrefs(ex);
                return;
            }
            // 播放器诊断事件（缓冲空洞/卡死/token 过期）：JSONL 落盘 + 聚合查询
            if ("/api/state/player-events".equals(path)) {
                routes.StateRoutes.handlePlayerEvents(ex);
                return;
            }
            // /api/state 是保留前缀：拼错的子路径必须在这里 404，否则会掉进
            // 下面的站点兜底被当成 site="state"，报出 "cannot load spider state:
            // ClassNotFoundException" 这种误导人的 500（实测）。
            if (path.startsWith("/api/state/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown state endpoint\"}");
                return;
            }
            // 这不是普通代理，是 jar 内 Proxy 类探测本地宿主的握手端点：
            // Proxy 的私有静态字段 a（端口）默认 -1，首次 getPort() 时遍历 9978-9999
            // 请求 {origin}/proxy?do=ck，只有正文恰为 "ok" 才把端口记成真实值。
            // 探不到就停在 -1，Hxq/Bili 的 play 便产出 http://127.0.0.1:-1/proxy?do=xxx。
            // 路径是 /proxy 而非 /api/proxy，且必须排在下面的 /api/proxy/ 兜底之前。
            if ("/proxy".equals(path)) {
                handleJarProxy(ex);
                return;
            }
            if (path.startsWith("/api/proxy/")) {
                sendJson(ex, 501, "{\"code\":-1,\"msg\":\"proxy not implemented\"}");
                return;
            }
            if (path.startsWith("/api/")) {
                String[] seg = path.split("/");
                if (seg.length >= 4) {
                    String site = URLDecoder.decode(seg[2], "UTF-8");
                    String action = seg[3];
                    /*
                     * ★ query 参数必须并进请求体。
                     *
                     * 踩过（2026-11-23，aiwex 全站搜索/详情全空）：前端和自动化脚本都是
                     * `GET /api/xxx/search?wd=庆余年`、`?id=...`，而这里原来只读 body，
                     * query 被整段丢掉 —— spider 收到 `wd=""`、`id=""`，Guard 系直接返回空，
                     * 表现成"首页正常、搜索恒空、详情空骨架、play NPE"。
                     * body 里已有的字段优先（POST JSON 仍然可覆盖 query）。
                     */
                    String body = read(ex.getRequestBody());
                    JSONObject merged;
                    try {
                        merged = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    } catch (Exception e) {
                        merged = new JSONObject();
                    }
                    for (Map.Entry<String, String> qe : query(ex).entrySet()) {
                        if (!merged.has(qe.getKey())) merged.put(qe.getKey(), qe.getValue());
                    }
                    sendJson(ex, 200, call(site, action, merged.toString()));
                    return;
                }
            }
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
        } catch (Throwable t) {
            /*
             * ★ 2026-11-27：未捕获异常必须同时进环形缓冲。
             *
             * 踩过（日志审计实测）：GET /api/AppRJ/home 回 500，stderr 里有一整套
             * 堆栈，而网页「日志」面板里只有一条 `info req GET /api/AppRJ/home` ——
             * 用户看见"服务器错误"，日志里一个字都没有，只能 ssh 看 stdout。
             * 现在：面板记 error（path + 剥壳后的原因 + 前 8 行堆栈），stdout 只留
             * 一行摘要（完整堆栈的噪音不再刷 docker 日志）。
             */
            Throwable root = unwrap(t);
            // 消息只取第一行：VerifyError 的 getMessage 带整段 "Exception Details:
            // Location…"（实测 620B/条），直接拼会把一条错误撑成半屏
            core.LogBuffer.error("api", path + " → " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : " — " + firstLine(root.getMessage())), t);
            System.err.println("[api] " + path + " failed: " + t);
            /*
             * 回给前端的必须是**剥掉反射包装之后**的那句原因。
             *
             * 踩过（2026-11-23 加密源）：详情接口只回 "java.lang.reflect.InvocationTargetException"，
             * 而日志里才有 "瓜子业务错误 code=300" —— 用户和客服都看不出是源站拒了。
             */
            String reason = friendlySourceError(root);
            sendJson(ex, 500, "{\"code\":-1,\"msg\":" + JSONObject.quote(reason) + "}");
        } finally {
            /*
             * 慢请求留痕。
             *
             * 面板里拿不到状态码（响应已经写出去了），但"这次请求没在毫秒级返回"
             * 本身就是排查线索：实测搜索打满线程池时 /api/health 从 1ms 涨到 9.1s，
             * 用户看到的是"整个应用卡死"，而日志里什么都没有。
             */
            long cost = System.currentTimeMillis() - reqT0;
            if (!noisy && cost >= 3000) {
                core.LogBuffer.warn("req", method + " " + path + " " + cost + "ms（慢请求）");
            }
        }
    }

    // ---------------------------------------------------------------- health

    /**
     * 健康检查。
     *
     * <p>v1 只回 {@code {"ok":true}}，对 Docker HEALTHCHECK 和前端能力协商都没用。
     * 这里返回真实状态，前端据此决定降级（docs/26 §4.1、§9.2）。
     *
     * <p>判定 {@code ok} 的条件：HTTP 服务活着 且 spider jar 已加载 且 站点表非空。
     * 单个源站失效不影响 {@code ok}——那是健康状态机的事（阶段 4）。
     */
    /** 启动后不会变化的后端宿主信息：只算一次，保证 /api/health 仍是毫秒级。 */
    private static volatile JSONObject BACKEND_ENV_CACHE = null;

    /**
     * 后端宿主环境（诊断中心「本机环境」用）。
     *
     * <p>字段都来自系统属性/启动期一次读取，不探测网络、不启动子进程。
     * 取不到的字段直接省略，前端按「后端未提供」展示，不能猜。
     */
    private static JSONObject backendEnvInfo() {
        JSONObject cached = BACKEND_ENV_CACHE;
        if (cached != null) return cached;
        JSONObject e = new JSONObject();
        try {
            String vm = sysProp("java.vm.name");
            String vendor = sysProp("java.vendor");
            /*
             * 不能只靠 Class.forName("android.os.Build$VERSION") 判断是否 Android：
             * PC 插件 fat jar / 依赖里可能带 android 桩类，桌面 HotSpot 也能反射成功，
             * 把 Windows 误报成「Android 14」。必须以运行时本身为准（Dalvik/ART 或 The Android Project）。
             */
            boolean android = isAndroidRuntime(vm, vendor);
            String androidRelease = android ? androidVersionRelease() : "";
            String osName = sysProp("os.name");
            if (android) {
                e.put("os", "Android");
                e.put("osRelease", androidRelease);
            } else if (!osName.isEmpty()) {
                e.put("os", osName);
                String pretty = readLinuxOsPrettyName();
                if (!pretty.isEmpty()) e.put("osRelease", pretty);
            }
            String kernel = sysProp("os.version");
            if (!kernel.isEmpty()) e.put("kernel", kernel);
            String arch = sysProp("os.arch");
            if (!arch.isEmpty()) e.put("arch", arch);
            String bits = sysProp("sun.arch.data.model");
            if (bits.isEmpty() && android) bits = is32BitAndroid() ? "32" : "64";
            if (!bits.isEmpty()) e.put("bits", bits);
            String javaVer = sysProp("java.version");
            if (javaVer.isEmpty() || "0".equals(javaVer)) javaVer = sysProp("java.vm.version");
            if (!javaVer.isEmpty()) e.put("java", javaVer);
            if (!vendor.isEmpty()) e.put("javaVendor", vendor);
            if (!vm.isEmpty()) e.put("vm", vm);
            e.put("deploy", android ? "embedded" : detectDeployKind());
        } catch (Throwable ignored) {
            /* 字段不全不影响 health 主体 */
        }
        BACKEND_ENV_CACHE = e;
        return e;
    }

    /** 运行时是不是 Android（Dalvik / ART / The Android Project）。 */
    private static boolean isAndroidRuntime(String vmName, String vendor) {
        String vm = String.valueOf(vmName == null ? "" : vmName).toLowerCase();
        String vd = String.valueOf(vendor == null ? "" : vendor).toLowerCase();
        return vm.contains("dalvik") || vm.equals("art") || vm.startsWith("art ")
                || vd.contains("android");
    }

    /** Android 系统发行版本（Build.VERSION.RELEASE）；非 Android 返回空串。 */
    private static String androidVersionRelease() {
        try {
            Class<?> c = Class.forName("android.os.Build$VERSION");
            Object v = c.getField("RELEASE").get(null);
            return v == null ? "" : String.valueOf(v).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Linux 发行版名（/etc/os-release 的 PRETTY_NAME）；没有文件返回空串。 */
    private static String readLinuxOsPrettyName() {
        java.io.File f = new java.io.File("/etc/os-release");
        if (!f.isFile()) return "";
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("PRETTY_NAME=")) {
                    String v = line.substring("PRETTY_NAME=".length()).trim();
                    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                        v = v.substring(1, v.length() - 1);
                    }
                    return v.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * 后端部署形态：docker / kubernetes / container / host。
     *
     * <p>只看 {@code /.dockerenv} 会把 k3s/containerd 容器误报成「宿主机」，
     * 这里同时看 Kubernetes 注入的环境变量、podman 标记和 1 号进程 cgroup。
     */
    private static String detectDeployKind() {
        try {
            if (new java.io.File("/.dockerenv").exists()) return "docker";
            String k8s = System.getenv("KUBERNETES_SERVICE_HOST");
            if (k8s != null && !k8s.trim().isEmpty()) return "kubernetes";
            if (new java.io.File("/run/.containerenv").exists()) return "container";
            String cg = readSmallTextFile("/proc/1/cgroup").toLowerCase();
            if (cg.contains("kubepods")) return "kubernetes";
            if (cg.contains("docker")) return "docker";
            if (cg.contains("containerd") || cg.contains("podman") || cg.contains("libpod")) {
                return "container";
            }
        } catch (Throwable ignored) {
        }
        return "host";
    }

    private static String readSmallTextFile(String path) {
        java.io.File f = new java.io.File(path);
        if (!f.isFile() || f.length() > 64 * 1024) return "";
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 4096) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String healthJson() {
        JSONObject o = new JSONObject();
        try {
            boolean spiderJar = spiderJarPresent();
            boolean configLoaded = siteCount() > 0;

            JSONArray caps = new JSONArray();
            if (danmakuApiConfigured()) caps.put("danmakuExternal");
            caps.put("danmaku");
            caps.put("search");
            caps.put("proxy");
            caps.put("webdav");
            caps.put("dns");
            caps.put("state");
            caps.put("parse");
            /*
             * 能不能解加密源包（2026-12-13）：iOS 恒 false，前端据此把
             * 「本端不支持」和「源包坏了」分开说 —— 不然用户会一直重导。
             */
            if (core.Jars.guardSupported()) caps.put("guard");
            // 尚未实现的能力：live / multiDepot（前端据此隐藏 UI，别虚报）

            /*
             * ok 的判据不能只看 jar。
             *
             * 踩过（不内置 jar 的形态）：没有 spider.jar 但注册了原生源时，
             * 后端明明能出榜单/详情，health 却回 ok=false —— 前端据此把整个
             * 后端当成"没起来"，首页直接报错。原生源就是为了"没 jar 也能用"
             * 而存在的，所以它必须能把 ok 抬起来。
             */
            boolean hasNative = sources.NativeSources.size() > 0;
            o.put("ok", (spiderJar || hasNative) && configLoaded);
            o.put("nativeSources", sources.NativeSources.size());
            o.put("version", VERSION);
            o.put("capabilities", caps);
            o.put("env", backendEnvInfo());
            /*
             * Docker 提示用：Java 的代理在 policy.json，drpy/pyrt 是独立容器，
             * 只能读 .env 注入的 HTTP_PROXY/ALL_PROXY。前端据此提示"还差一层"。
             */
            o.put("docker", new java.io.File("/.dockerenv").exists());
            o.put("proxyEnv", core.Outbound.envConfigured());
            o.put("sites", siteCount());
            /*
             * configured vs implemented（issue #9 P2）：
             * 前端原来只能从导入结果的 "100/1" 猜"配置里有几条、真正能用几条"。
             * 这两个数字放在 health 里，随时能回答"为什么只剩这一个站"。
             */
            o.put("configuredSites", configuredSiteCount());
            o.put("implementedSites", siteCount());
            o.put("ext", implementedExtCount());
            o.put("spiderJar", spiderJar);
            /*
             * 源 jar 装载失败的原因（导入配置换了 spider 地址但下载失败时，会回退
             * 保留旧 jar；站点指向新配置 → 类找不到 → 搜索/播放报"缺少依赖类"）。
             * 空串 = 正常。只读字段，不改变 ok 判定与加载行为（2026-12-02 加）。
             */
            o.put("spiderError", core.Jars.lastError());
            o.put("configLoaded", configLoaded);
            o.put("danmakuApi", danmakuApiConfigured() ? "configured" : "builtin");
            /*
             * 鉴权是否开启 + 来源。只暴露布尔与来源名，**绝不回显令牌本身**。
             *
             * 为什么需要暴露：容器部署时令牌从环境变量注入，用户改完 compose
             * 重启后没有办法确认"到底生效了没" —— 前端只看得到写操作被拒，
             * 分不清是没生效还是令牌填错了。给个来源就能一眼分清。
             */
            String tok = authTokenExpected();
            o.put("authRequired", !tok.isEmpty());
            o.put("authSource", tok.isEmpty() ? "none"
                    : (System.getenv("MEOW_AUTH_TOKEN") != null
                       && !System.getenv("MEOW_AUTH_TOKEN").trim().isEmpty()) ? "env" : "policy");
            JSONArray disabled = new JSONArray();
            for (Map.Entry<String, routes.HealthRoutes.SiteHealth> e : routes.HealthRoutes.all().entrySet()) {
                // 手动禁用单独列：前端要能画"已停用"徽标并在设置页给出恢复按钮。
                if (e.getValue().disabled) disabled.put(e.getKey());
            }
            o.put("disabled", disabled);
            o.put("disabledCount", disabled.length());
            /*
             * 每条外部 jar 的装载结果（issue #14 P1）：md5Ok / encrypted / error。
             * 排查"站点很少、点开就报错"时，这一块直接回答"jar 到底装上没有"，
             * 不用让用户去翻日志。
             */
            JSONArray jars = jarsJsonSafe();
            if (jars.length() > 0) {
                o.put("jars", jars);
                int bad = 0;
                for (int i = 0; i < jars.length(); i++) {
                    JSONObject j = jars.optJSONObject(i);
                    if (j != null && !j.optBoolean("ok")) bad++;
                }
                o.put("jarFailedCount", bad);
            }
            if (core.Jars.hasEncrypted()) o.put("jarEncrypted", core.Jars.encryptedReason());
            /*
             * degraded / unsupported 交给 HealthRoutes.putSummary 拼：那边会把
             * "环境不支持"（drpy 没接运行时、ext 为空）从"源站反复失败"里分出来。
             * 这里自己拼过一次，结果 222 个 drpy 源全进了 degraded，
             * 一个配错的表就让 /api/health 报"244/270 降级"，看着像全线崩溃。
             */
            routes.HealthRoutes.putSummary(o);
            o.put("dataDir", core.DataPaths.root().toAbsolutePath().toString());
            /*
             * 服务器当前时间（毫秒）。
             *
             * 前端拿它和自己 Date.now() 相减判时钟偏移。**这不是锦上添花的字段**：
             * 一批源（Jpys / Gulu / AppRJ / Gz360 / AppDrama2 / MiSou）在请求里带
             * `System.currentTimeMillis()` 生成的签名或协议时间戳，服务端会拒掉偏差
             * 过大的请求，表现是"搜索静默返回空、不报错"。
             *
             * 实测（MuMu 模拟器不跑 NTP，设备时间落后宿主 9h53m）：
             *   docker/PC（用宿主时间）Jpys n=8、Gulu n=3
             *   TV 内置网关（用设备时间）Jpys n=0、Gulu n=0，日志里
             *   `Jpys: JSONException — No value for data`
             * 真机上用户改错时间、时区设错是同一类故障，所以壳里也要能看出来。
             */
            o.put("now", System.currentTimeMillis());
            long started = STARTED_AT;
            o.put("uptime", started > 0 ? (System.currentTimeMillis() - started) / 1000 : 0);
            /*
             * 堆/并发诊断。
             *
             * 排查"同配置同版本，投影仪必崩、MuMu 正常"时，唯一能直接看出差别的
             * 三个量就是：堆上限、按堆算出的并发、实际用的并发。没有它们，
             * 只能靠改代码 + 重打包反复猜。
             */
            o.put("heapMaxMB", Runtime.getRuntime().maxMemory() / (1024 * 1024));
            o.put("dalvikHeapLimitMB", dalvikHeapLimitMB());
            o.put("searchConcurrency", searchConcurrencyHook);
            // 堆诊断（2026-11-05）：排查 32 位聚合搜索时到底有多压迫
            try {
                Runtime rt = Runtime.getRuntime();
                long used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                if (used > heapPeakMB) heapPeakMB = used;
                o.put("heapUsedMB", used);
                o.put("heapPeakMB", heapPeakMB);
                // 已提交堆（不是上限）：排查"private 涨到 800MB 但 used 只有 100MB"
                o.put("heapCommittedMB", rt.totalMemory() / (1024 * 1024));
                /*
                 * 线程数：Thread.activeCount 是当前线程组的近似值，但足够做
                 * "抓 20 集后有没有多出 60 个线程"的冒烟断言；精确值需要
                 * ThreadMXBean（Android 上不一定有），这里不做平台分支。
                 */
                o.put("threads", Thread.activeCount());
                // 弹幕内存缓存：条数 + 字符数（UTF-16 下约 2 字节/字符）
                o.put("danmakuMemCacheEntries", DANMAKU_CACHE.size());
                o.put("danmakuMemCacheChars", DANMAKU_CACHE.chars());
            } catch (Throwable ignored) {
            }
            o.put("searchConcurrencyCapped", searchConcurrencyCapped);
            /*
             * 线程池水位 + 上次搜索耗时（2026-11-27，AI/日志排障用）。
             *
             * <p>为什么需要："点什么都慢"最常见的原因就是**请求池被占满**
             * （实测：12 个并发搜索之后 /api/health 从 1ms 涨到 9.1s，
             * 用户看到的是"整个应用卡死"）。之前只有一条"慢请求 warn"间接证据，
             * AI 无法回答"池子满没满"；这里直接给活跃/排队数。
             *
             * <p>为什么不在 health 里做重活：这几个 getter 都是读原子计数，
             * 不影响 health 的毫秒级承诺。
             */
            try {
                if (POOL instanceof java.util.concurrent.ThreadPoolExecutor) {
                    java.util.concurrent.ThreadPoolExecutor p =
                            (java.util.concurrent.ThreadPoolExecutor) POOL;
                    o.put("poolActive", p.getActiveCount());
                    o.put("poolQueue", p.getQueue().size());
                    o.put("poolSize", p.getPoolSize());
                    o.put("poolMax", p.getMaximumPoolSize());
                }
                java.util.concurrent.ThreadPoolExecutor sp = SEARCH_POOL;
                o.put("searchActive", sp.getActiveCount());
                o.put("searchQueue", sp.getQueue().size());
                o.put("searchPoolMax", sp.getMaximumPoolSize());
                o.put("searchPoolCore", sp.getCorePoolSize());
                o.put("fanoutActive", SITE_TIMEOUT_POOL.getActiveCount());
                o.put("lastSearchMs", LAST_SEARCH_MS);
                /*
                 * 搜索池真实水位（2026-12-01）：active 只说明线程在忙，
                 * 看不出"任务都堵在闸门上"或"慢闸门许可耗尽"。
                 */
                int inflight = SEARCH_INFLIGHT.get();
                int running = SEARCH_RUNNING.get();
                o.put("searchInflight", inflight);
                o.put("searchRunning", running);
                o.put("searchGateWait", Math.max(0, inflight - running));
                o.put("searchSlowGatePermits", SEARCH_SLOW_GATE.availablePermits());
                o.put("searchTimeouts", SEARCH_TIMEOUTS.get());
                o.put("searchRounds", SEARCH_ROUNDS.get());
                o.put("searchSlowEmptySkipped", SEARCH_SLOW_EMPTY_SKIPPED.get());
            } catch (Throwable ignored) {
                // 池子拿不到就少这几个字段，不让 health 失败
            }
            /*
             * 脚本运行时熔断状态。运维排查"为什么脚本源秒失败"时，
             * 这里能直接看到是熔断开了（容器挂了）还是源站本身没内容。
             */
            o.put("jsRuntimeBreaker", scriptRuntimeBreakerOpen() ? "open" : "closed");
            // null=还没探测过；不发网络请求（health 必须毫秒级）
            o.put("jsRuntimePy", rtPyCap == null ? "unknown" : ((Boolean) rtPyCap ? "yes" : "no"));
            o.put("jsRuntimeFails", scriptRuntimeFails.get());
            /*
             * 独立 Python 引擎地址（2026-11-28 中期分层）：非空 = .py 源直连它，
             * 空 = 回落 jsRuntime（pyrt 单地址 / iOS 端内单地址）。
             * 排障时一眼看出这台机器是"分开配"还是"单地址兼容"。
             */
            String pyAddr = pyRuntimeAddr();
            String pyState = "";
            try {
                org.json.JSONObject pr = loadPolicy().optJSONObject("pyRuntime");
                if (pr != null) pyState = pr.optString("state", "");
            } catch (Throwable ignored) {
                /* policy 读失败按"没状态"处理 */
            }
            /*
             * 显示值跟实际路由走（2026-12-13 用户报障）：iOS 壳只写 jsRuntime
             * 一个键、pyrt 启动结果写在 policy.pyRuntime，这里直接回
             * `pyRuntimeAddr` 就是空串 —— 同一时刻 /api/policy 说 pyrt running，
             * 两个接口互相矛盾，排查时不知道该信谁。独立键为空但 pyrt 活着，
             * 说明 .py 走的就是 jsRuntime 那个地址，如实填上。
             */
            if (pyAddr.isEmpty() && "running".equals(pyState)) {
                try {
                    String jsr = loadPolicy().optString("jsRuntime", "").trim();
                    if (!jsr.isEmpty()) pyAddr = jsr;
                } catch (Throwable ignored) {
                    /* policy 读失败保持空串 */
                }
            }
            o.put("pyRuntimeAddr", pyAddr);
            o.put("pyRuntimeState", pyState);
            /*
             * 进程内存（iOS 壳由 MemoryProbe 每 30s 写 gateway/mem.json）。
             * iOS 没有 /proc，Java 侧拿不到本进程 RSS；这两个数是判断
             * “切后台回来进程没了”到底是不是内存压力的唯一依据。
             * 文件不存在时整组字段不出现（Web/PC/TV 不受影响）。
             */
            try {
                String mem = core.DataPaths.read("mem.json");
                if (mem != null && !mem.trim().isEmpty()) {
                    org.json.JSONObject m = new org.json.JSONObject(mem);
                    o.put("rssMB", m.optInt("rssMB", -1));
                    o.put("memAvailMB", m.optInt("availMB", -1));
                    o.put("memAt", m.optLong("at", 0));
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            // 兜底也要能编译：android-json 的 put 抛受检异常
            try {
                o = new JSONObject();
                o.put("ok", true);
                o.put("version", VERSION);
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 上一次聚合搜索实际使用的并发数（0 = 还没搜过）。
     *
     * <p>只用于 {@code /api/health} 诊断。写成 volatile 单值而不是 Map：
     * 这是给人看的，不是给逻辑用的。
     */
    /** 进程内 Java 堆使用峰值（MB），/api/health 采样更新。 */
    private static volatile long heapPeakMB = 0;

    private static volatile int searchConcurrencyHook = 0;

    /**
     * 上一轮搜索的并发是否被设备能力压低了（用户设置高于实际上限）。
     *
     * <p>给设置页提示用：32 位设备上用户选 24 实际只会跑 6，
     * 界面必须能告诉用户"本机内存受限，实际最多 N 路"，
     * 而不是让用户以为设置没生效。
     */
    private static volatile boolean searchConcurrencyCapped = false;

    /**
     * 上一次聚合搜索的实际耗时（毫秒，0=还没搜过）。
     *
     * <p>给 {@code /api/health} 的 {@code lastSearchMs} 用：用户问"为什么点搜索
     * 很久没反应"，AI 不必再猜——这是上一轮真实耗时。写在两处调用点上（同步/
     * 异步）而不是塞进 searchAll 内部：那个方法返回点太多，用 try/finally 包一层
     * 反而是更大的改动面。
     */
    private static volatile long LAST_SEARCH_MS = 0;

    /**
     * 当前进程是不是 32 位。
     *
     * <p><b>为什么这个判断决定要不要额外压并发</b>：32 位 Android 的
     * region space 上限 256MB 且不可增长，ART 的并发拷贝 GC 在
     * 堆压迫下会命中 `LogHeapCorruption`（实测投影仪必崩、MuMu 64 位从不复现）。
     * 判据用 {@code sun.arch.data.model}：ART 与 HotSpot 都提供这个属性，
     * 比解析 {@code os.arch} 字符串可靠（后者在 x86 上可能是 i386/i686/amd64）。
     *
     * <p>取不到时返回 false —— 宁可不压（PC 插件跑 JVM，本来内存就充裕），
     * 也不要因为读不到属性就把并发砍半。
     */
    /** 读取系统属性：Android 走 SystemProperties，JVM 退回 -D。 */
    private static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Object v = c.getMethod("get", String.class).invoke(null, key);
            String s = v == null ? "" : String.valueOf(v);
            if (!s.isEmpty() && !"null".equals(s)) return s;
        } catch (Throwable ignored) {
        }
        return System.getProperty(key, "");
    }

    private static boolean boolProp(String key) {
        String v = sysProp(key);
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /** Android 上可靠的位数判定（ART 取不到 sun.arch.data.model）。 */
    private static boolean is32BitAndroid() {
        // 首选 Build.SUPPORTED_64_BIT_ABIS：公开字段，反射不受 hidden-API 限制
        try {
            Class<?> b = Class.forName("android.os.Build");
            String[] abis = (String[]) b.getField("SUPPORTED_64_BIT_ABIS").get(null);
            if (abis != null && abis.length == 0) return true;
        } catch (Throwable ignored) {
        }
        // 兜底：Process.is64Bit()
        try {
            Class<?> c = Class.forName("android.os.Process");
            Object r = c.getMethod("is64Bit").invoke(null);
            return r instanceof Boolean && !((Boolean) r);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 系统声明的 Dalvik 堆上限（MB）；读不到返回 0。
     *
     * <p><b>为什么要单独读它</b>：{@code Runtime.maxMemory()} 在
     * {@code android:largeHeap="true"} 下返回的是 **large-heap 上限**，
     * 而 GC 实际按 {@code dalvik.vm.heapgrowthlimit} 起步增长。
     * 两者差一个量级时（实测投影仪 growth=192MB、largeHeap=512MB），
     * 按 maxMemory 估算"能吃多少"会系统性高估 —— 这正是
     * 44 站搜索在 32 位 ART 上把 region space 撑爆的原因。
     *
     * <p>Android 上走 {@code SystemProperties}（隐藏 API，只能反射）；
     * JVM 上必然取不到，返回 0，调用方按"没有这类限制"处理。
     */
    /**
     * GC 闸门阈值（字节）。0 = 关（JVM / 64 位 / 未配置）。
     *
     * <p>TV 端 32 位由 {@code GatewayServer} 在 `Class.forName("ApiServer")` 之前
     * 设成 2MB（见那里的注释）。这里必须是 static final：一个进程只读一次。
     */
    private static final long GC_GATE_BYTES = resolveGcGateBytes();
    /** 上次闸门 GC 时的累计分配量（-1 = 还没初始化）。 */
    private static long gcGateLastAlloc = -1L;

    private static long resolveGcGateBytes() {
        try {
            String v = System.getProperty("meow.gcgate");
            if (v != null && !v.trim().isEmpty()) {
                long mb = Long.parseLong(v.trim());
                return Math.max(0L, mb) * 1024L * 1024L;
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    /** 累计分配字节（`art.gc.bytes-allocated`）；JVM / 旧系统取不到返回 -1。 */
    private static long bytesAllocatedNow() {
        try {
            Class<?> d = Class.forName("android.os.Debug");
            Object v = d.getMethod("getRuntimeStat", String.class)
                    .invoke(null, "art.gc.bytes-allocated");
            return v == null ? -1L : Long.parseLong(String.valueOf(v).trim());
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 到量就在**当前线程**做一次完整 GC。
     *
     * <p>为什么这样做能救命：ART 自己触发的是**并发** GC，标记阶段和 mutator
     * 同时跑，这台机器的 32 位实现会撞出 `LogHeapCorruption`；而显式
     * `System.gc()` 是阻塞式、独占的，且在"两个站点之间"这个对象图相对干净的
     * 时刻执行（串行模式下就一个搜索线程）。实测 boot 期那次显式 GC 从未崩过。
     */
    private static void gcGateTick() {
        if (GC_GATE_BYTES <= 0) return;
        long now = bytesAllocatedNow();
        if (now < 0) return;
        if (gcGateLastAlloc < 0) {
            gcGateLastAlloc = now;
            return;
        }
        if (now - gcGateLastAlloc < GC_GATE_BYTES) return;
        try {
            Runtime.getRuntime().gc();
        } catch (Throwable ignored) {
        }
        gcGateLastAlloc = bytesAllocatedNow();
    }

    private static long dalvikHeapLimitMB() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class)
                    .invoke(null, "dalvik.vm.heapgrowthlimit");
            String s = v == null ? "" : v.toString().trim();
            if (s.isEmpty()) return 0L;
            long mb;
            if (s.endsWith("m") || s.endsWith("M")) {
                mb = Long.parseLong(s.substring(0, s.length() - 1));
            } else if (s.endsWith("g") || s.endsWith("G")) {
                mb = Long.parseLong(s.substring(0, s.length() - 1)) * 1024L;
            } else {
                mb = Long.parseLong(s) / (1024L * 1024L);
            }
            return mb;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * spider jar 是否真的在。
     *
     * <p>不能再用 {@code com.github.catvod.crawler.Spider} 判断：源码里有一份
     * 给 JVM 宿主编译用的空实现桩，它恒能被类路径加载，导致空壳的
     * {@code /api/health} 一直谎报 {@code spiderJar=true}。
     *
     * <p>改用真实 jar 才有的站点类（完整内置 jar 实测含 Proxy/Bili）。
     * 两者都找不到就是没有可用的 spider 实现。
     */
    private static boolean spiderJarPresent() {
        return spiderClassPresent("Proxy") || spiderClassPresent("Bili");
    }

    /**
     * 这个站点自己的 jar 类能不能加载 —— "这台机器到底装没装这个源"的判据。
     *
     * <p>{@link #spiderJarPresent()} 也用真实站点类（Proxy/Bili）判断，
     * 不能再问 {@code com.github.catvod.crawler.Spider}：源码里有一份给 JVM
     * 编译用的空实现桩，问它恒为 true，空壳会被误判成“有 jar”。
     * 判断"某站点有没有实现"必须按站点类名问（与 {@code createInstance} 一致，
     * 多实例 key 形如 {@code Bili#2} 时要先去掉 {@code #n}）。
     */
    private static boolean spiderClassPresent(String site) {
        String k = site == null ? "" : site;
        int hash = k.indexOf('#');
        if (hash > 0) k = k.substring(0, hash);
        if (k.isEmpty()) return false;

        /*
         * 「jar 里有没有这个类」必须缓存 —— 尤其是**未命中**。
         *
         * 未命中时 Jars 会逐个 jar 扫 zip 目录（Class.forName 失败不缓存），
         * 桌面 JIT 下几毫秒，iOS 的 Zero 解释执行下一次几十到几百毫秒。
         * /api/health 与 /api/sites 对**每个站点**都要问一次；导入 41 站之后
         * 基线里那 44 个名字全变成未命中，一次 health 就能扫上百次 ——
         * 网关像挂了：客户端请求超时，服务端日志只有一行 [req]（2026-11-24 真机）。
         *
         * 失效判据是 jar 代次（core.Jars.reload 与 rebuildSites 都会 +1）。
         */
        int gen = core.Jars.generation();
        long[] memo = SPIDER_CLASS_MEMO.get(k);
        if (memo != null && memo[0] == gen) return memo[1] == 1L;
        boolean ok;
        try {
            Class<?> c = null;
            if (core.Jars.isJvmHost()) {
                c = core.Jars.loadForSite(k, "com.github.catvod.spider." + k);
            }
            if (c == null) c = platform.Bridge.loadClass("com.github.catvod.spider." + k);
            ok = c != null;
        } catch (Throwable t) {
            ok = false;
        }
        SPIDER_CLASS_MEMO.put(k, new long[]{gen, ok ? 1L : 0L});
        return ok;
    }

    /** 站点类名存在性缓存：key → {jar 代次, 1 存在 / 0 不存在}。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> SPIDER_CLASS_MEMO =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 是否配置了外部弹幕 API（policy.json 的 danmakuApi 或 MEOW_DANMAKU_API）。 */
    private static boolean danmakuApiConfigured() {
        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) return true;
        String p = loadPolicy().optString("danmakuApi", "");
        return !p.trim().isEmpty();
    }

    // ---------------------------------------------------------------- spider

    /**
     * 取（必要时创建）站点实例。
     *
     * <p><b>★ 不能用 computeIfAbsent 包住"类加载 + 实例化 + init"</b>。
     *
     * <p>踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a）：聚合搜索跑几次后
     * 进程被 SIGABRT 杀掉，dropbox 里的原生崩溃堆栈是——
     * <pre>
     *   signal 6 (SIGABRT), Abort message:
     *     'file_utils.cc:113] ... /dev/ashmem/dalvik-main space (region space) (deleted)'
     *   art::gc::Verification::LogHeapCorruption
     *   art::gc::collector::ConcurrentCopying::MarkNonMoving
     * </pre>
     * 也就是 ART 的并发 GC 在标记阶段检测到堆损坏后主动 abort。
     *
     * <p>根因：`ConcurrentHashMap.computeIfAbsent` 会在**持有桶锁**时执行 lambda，
     * 而这里 lambda 里做的是 DexClassLoader 加载类、反射 newInstance、再调
     * spider 的 `init()` —— 后者是第三方代码，可能触发 `<clinit>` 和大量分配。
     * 在 region-space GC 并发标记期间持锁跑这些，与 GC 的读屏障冲突，
     * 表现为堆损坏。MuMu（Android 15 / x86_64）用的是更新的 GC 实现，没暴露。
     *
     * <p>改成"锁外构建、锁内 double-check 放入"：重量级操作不持任何 GC 相关锁。
     */
    private static Object instance(String site) {
        Object hit = CACHE.get(site);
        if (hit != null) return hit;
        /*
         * 同一站点的并发创建要串行化（spider 的 <clinit> 不能并发跑）。
         * 用一个按站点分段的锁，而不是 CACHE 自身的桶锁。
         */
        synchronized (INSTANCE_LOCKS.computeIfAbsent(site, k -> new Object())) {
            Object again = CACHE.get(site);
            if (again != null) return again;
            Object created = createInstance(site);
            CACHE.put(site, created);
            return created;
        }
    }

    /**
     * 预热一个站点：把「类加载 + 实例化 + init」提前到启动期完成。
     *
     * <p>给 TV 端网关的启动预热用（见 GatewayServer.warmupSpiders）。
     * 单独开公开方法而不是让那边反射调 instance()：instance 是私有的，
     * 而「预热」本身就是个值得有名字的语义 —— 搜索路径和预热路径
     * 走同一个缓存与锁，预热完的站点在搜索时直接命中。
     *
     * <p>失败不抛：预热失败只是回到懒加载，不该让启动流程报错。
     *
     * @return true = 本次创建成功；false = 已存在或创建失败
     */
    /**
     * 预热要用的站点 key 列表（与搜索同一个命名空间）。
     *
     * <p>单独开一个方法而不是让 TV 侧读 LocalSites：LocalSites 是端上表，
     * key 与 SITES 未必一致，用错会预热出一批 ext 为空的实例并缓存下来，
     * 之后搜索命中缓存但跑不起来——比不预热更难排查。
     *
     * <p>只返回能执行的站：drpy 类源在没有 JS 运行时的情况下必然失败，
     * 预热它们只是白白消耗堆。
     */
    public static java.util.List<String> siteKeysForWarmup() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            // 与 /api/sites 同源过滤：空壳没有 jar，不该拿 44 个默认名去预热
            // （TV 实测 warmup ok=0 fail=44，白白消耗堆）。
            // 原生源（豆瓣）不需要 jar 类预热，跳过——它的 home 会走网络，
            // 放进 warmup 只会多一条 fail。
            for (String k : implementedSiteKeys()) {
                if (sources.NativeSources.get(k) != null) continue;
                // 内置红果源走 Node 门面，没有 jar 类可预热；预热只会把它误标成 unsupported（TV 实测）
                if (isBuiltinCmsSite(k)) continue;
                if (routes.HealthRoutes.isSkipped(k)) continue;
                out.add(k);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 预热专用的单线程池。
     *
     * <p>用**一个**线程而不是每站新建：WARMUP 是串行跑的，某个源的 init 卡住时
     * 后续站点排队等就行，不需要并发。用单线程池的好处是"卡住的那个继续在池线程里
     * 跑完"，不会像 `new Thread` 那样每卡一次就永久漏一个线程
     * （实测这种泄漏在 32 位进程里会累积成 GC 压力）。
     */
    private static final ExecutorService WARMUP_ONE =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(null, r, "meow-warmup1", 512L * 1024L);
                t.setDaemon(true);
                return t;
            });

    public static boolean warmInstance(String site) {
        /*
         * 不检查 SITES.containsKey：前置预热的目标就是"把类加载提前"，
         * 而 LocalSites（端上站点表）与 SITES（API 站点表）来自两份数据，
         * 名字未必严格一致。检查会导致"看着跑了、其实全被跳过"，
         * 而这正是预热失效时最难发现的一种表现（不报错、只是没效果）。
         */
        if (site == null || site.isEmpty()) return false;
        if (CACHE.containsKey(site)) return false;
        if (isBuiltinCmsSite(site)) return false;
        try {
            /*
             * ★ 预热也要有超时，否则一个慢源就把整轮预热卡死。
             *
             * 实测（极米 Z6X Pro）：Jianpian 的 init 会卡 40 秒以上
             * （它在新浪微博的接口上轮询），预热线程停在第 15 个站不再前进，
             * 后面 29 个类永远不会被加载 —— 预热形同虚设。
             *
             * 3 秒足够覆盖正常源的 init（实测其余 43 个都在 1 秒内完成），
             * 超时就让它在搜索时懒加载：那一个站慢，不该拖累整体预热。
             */
            java.util.concurrent.Future<Object> f = WARMUP_ONE.submit(() -> instance(site));
            try {
                return f.get(3_000L, java.util.concurrent.TimeUnit.MILLISECONDS) != null;
            } catch (java.util.concurrent.TimeoutException te) {
                // 不 cancel：让它继续在预热线程里跑完，下一次预热/搜索直接命中
                return false;
            } catch (Throwable t) {
                /*
                 * 预热期就把"跑不起来的源"记进健康表：
                 * 冷启动后 /api/sites 立刻能看到 unsupported + 原因，
                 * 用户不用先点一次撞 500 才知道这个源在本构建里跑不了。
                 */
                try {
                    recordHealth(site, false, 0L, loadFailureChain(site, t));
                } catch (Throwable ignored) {
                }
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /** 上一轮搜索的池；新一轮开始时关掉它（见 searchAll 里的自愈注释）。 */
    /**
     * 进程级共享搜索池（线程永久复用，对齐上游 Fongmi 的 Task.largeExecutor）。
     *
     * <p><b>core 必须等于 max</b>：ThreadPoolExecutor 在"线程数达到 core"之后
     * 会让任务先进无界队列，队列不满就不继续扩容 —— core 写小数会让池
     * 永远只有那么多线程（踩过：core=2 把 docker 的 12 并发压成 2）。
     *
     * <p>并发上限由 sharedSearchPool 按本轮 effThreads 动态设置 core/max，
     * 配合 allowCoreThreadTimeOut 让闲置线程可回收，同时保证线程对象在
     * 连续搜索之间复用。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SEARCH_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    4, 32, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    /*
                     * ★ 有界队列（对齐上游影视仓的 128）。
                     *
                     * 我们原来用无界队列：270 个源一次 submit 全部塞进队列，
                     * 收尾时 drainTo 只能清掉"还没被取走的"，而工作线程会
                     * 持续从队头取任务、再发起新的慢请求 —— 越积越深。
                     *
                     * 有界 + AbortPolicy 之后：超出容量的任务立刻被拒
                     * （`catch (RejectedExecutionException) { continue; }`），
                     * 队列深度永远不会超过 128，收尾一次就能清空。
                     *
                     * 数量取 128 而不是更小：12 个并发槽时，128 ≈ 10 轮的
                     * 缓冲，足够让健康分排序生效（好源在前，先进队列）。
                     */
                    new java.util.concurrent.LinkedBlockingQueue<>(128),
                    r -> {
                        Thread t = new Thread(null, r, "meow-search", SEARCH_STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static {
        SEARCH_POOL.allowCoreThreadTimeOut(true);
    }

    /*
     * 搜索池可观测性（2026-12-01）。
     *
     * <p>「搜索卡死但没有任何异常」只能靠线程水位看出来：旧 health 只有
     * searchActive/queue，看不到"提交后在闸门上等"和"慢闸门许可耗尽"。
     * 这几个原子计数只在 worker 进入/拿到许可/超时时加减，开销可忽略。
     */
    /** 已进入 worker、还没结束的任务（含在闸门上等待的）。 */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_INFLIGHT =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 已拿到闸门、真正在跑 spider 的任务。 */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_RUNNING =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 单源等待超过预算、被放弃的累计次数（进程生命周期）。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_TIMEOUTS =
            new java.util.concurrent.atomic.AtomicLong();
    /** 完成的聚合搜索轮数。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_ROUNDS =
            new java.util.concurrent.atomic.AtomicLong();
    /** 被慢空退避跳过的源次数（累计）。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_SLOW_EMPTY_SKIPPED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 把共享池的并发对齐到本轮 effThreads（core = max = want）。 */
    private static java.util.concurrent.ExecutorService sharedSearchPool(int effThreads) {
        try {
            int want = Math.max(2, Math.min(32, effThreads));
            if (SEARCH_POOL.isShutdown()) {
                return Executors.newFixedThreadPool(want, r -> {
                    Thread th = new Thread(null, r, "meow-search", SEARCH_STACK_BYTES);
                    th.setDaemon(true);
                    return th;
                });
            }
            /*
             * 池初始 core=4 / max=32，而 want 最大只到 32。旧分支只有
             * want > max 才顺手升 core，于是 want=20 时只把 max 降到 20，
             * core 仍停在 4；任务先进 128 长度的队列，队列没满就不会
             * 扩容，实际永远只有 4 个 worker（health 的
             * searchConcurrency=20 只是展示值，真并发被静默压成 4）。
             * 这里显式把 core 对齐到 want：升的时候先升 max 再升 core，
             * 降的时候先降 core 再降 max，避免 core > max 抛 IAE。
             */
            if (SEARCH_POOL.getMaximumPoolSize() < want) {
                SEARCH_POOL.setMaximumPoolSize(want);
            }
            if (SEARCH_POOL.getCorePoolSize() < want) {
                SEARCH_POOL.setCorePoolSize(want);
            }
            if (SEARCH_POOL.getCorePoolSize() > want) {
                SEARCH_POOL.setCorePoolSize(want);
            }
            if (SEARCH_POOL.getMaximumPoolSize() > want) {
                SEARCH_POOL.setMaximumPoolSize(want);
            }
            return SEARCH_POOL;
        } catch (Throwable t) {
            return Executors.newFixedThreadPool(Math.max(2, effThreads), r -> {
                Thread th = new Thread(null, r, "meow-search", SEARCH_STACK_BYTES);
                th.setDaemon(true);
                return th;
            });
        }
    }

    /**
     * 搜索代号（epoch）—— 用于作废旧轮结果。
     *
     * <p>对齐上游做法（Fongmi 的 `ViewModelSearchRunner.epoch` /
     * 影视仓的 `searchEpoch`）：每轮开始时自增，迟到的旧轮结果直接丢弃，
     * 不污染新一轮、也不和新一轮抢着写同一个聚合表。
     *
     * <p><b>注意它能做什么、不能做什么</b>：只能让旧轮的**结果**作废并让
     * 聚合循环尽快退出；<b>不能中断已经在跑的 spider / HTTP 请求</b>
     * （Java Socket 读不响应 Thread.interrupt）。中断靠的是缩短单源超时
     * —— 见 callScriptRuntime 的熔断机制。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_EPOCH =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 保护"新一轮作废旧轮 + 清队列"的原子性，避免旧轮收尾把新一轮任务 drain 掉。 */
    private static final Object SEARCH_ROUND_LOCK = new Object();
    /** 最近一轮提交到共享池的外层 Future，新一轮开始时优先取消它们以尽快释放池线程/闸门。 */
    private static volatile java.util.List<java.util.concurrent.Future<String>> CURRENT_SEARCH_FUTURES =
            java.util.Collections.emptyList();

    private static void cancelSearchFutures(java.util.List<java.util.concurrent.Future<String>> list) {
        if (list == null) return;
        java.util.List<java.util.concurrent.Future<String>> snap;
        synchronized (list) {
            snap = new ArrayList<>(list);
        }
        for (java.util.concurrent.Future<String> f : snap) {
            if (f != null && !f.isDone()) {
                try {
                    f.cancel(true);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 按站点分段的创建锁；只包住"建实例"这一段。 */
    private static final Map<String, Object> INSTANCE_LOCKS = new ConcurrentHashMap<>();

    /**
     * 给 spider 自己的 {@code Init} 单例塞一个 Application。
     *
     * <p>踩过（2026-11-23「干饭源全是空」）：AppDrama2 系列（干饭/行动/再来/一碗）
     * 在 init 里走 {@code Init.context().getContentResolver()} 读设备标识 —— JVM 宿主
     * 从不初始化这个单例，于是 init 内部 NPE（它自己吞掉，不冒到调用方），domain
     * 字段留空，home/search 恒返回空结构。**源站是好的**（直调同一份 jar 能拿到
     * 9 个分类和搜索结果），所以症状看起来像"这个源失效了"。
     *
     * <p>★ 必须用**站点类自己的 ClassLoader** 去找 Init：外部 jar 里的 AppDrama2 由
     * Jars 的 URLClassLoader 加载，Init 也在同一个 jar 里；而
     * {@code crawler.Spider} 桩里那段 seed 用 {@code Class.forName}（App loader），
     * 看不到 jar 内的 Init，只会静默失败 —— 这就是桩的 seed 没兜住的原因。
     *
     * <p>Android 上这一步已由壳（TV 的 {@code LocalSpiderHost.seedJarInit}）做过，
     * 这里判空跳过；jar 里没有 Init 的包同样直接返回。
     */
    private static void seedSpiderInit(Class<?> siteClass) {
        try {
            ClassLoader cl = siteClass.getClassLoader();
            Class<?> ic = cl.loadClass("com.github.catvod.spider.Init");
            Object inst = ic.getMethod("get").invoke(null);
            if (inst == null) return;
            /*
             * 字段名不能写死 c：肥猫系的 Init 是 c，别的包里可能是混淆名。
             * 按**类型**（android.app.Application）找；找不到说明这个包不需要注入。
             * 类型用字符串比，避免 shared 被 TV 单独编译时依赖 android stub。
             */
            java.lang.reflect.Field f = null;
            for (java.lang.reflect.Field cand : ic.getDeclaredFields()) {
                if ("android.app.Application".equals(cand.getType().getName())) {
                    f = cand;
                    break;
                }
            }
            if (f == null) return;
            f.setAccessible(true);
            if (f.get(inst) != null) return;
            /*
             * ★ 优先塞真实 Application（2026-12-01 极米投影仪实测）。
             *
             * 原实现无条件 new 一个 android.app.Application：它在 JVM 上是
             * stub，getPackageName() 返回占位串；但在 Android 上这个实例
             * 没有 attachBaseContext，内部 mBase == null —— 肥猫系
             * Init.context().getPackageName() 直接 NPE：
             *   Attempt to invoke virtual method 'String
             *   android.content.Context.getPackageName()' on a null object reference
             * 后端日志里表现为 /api/App99/detail、/api/AppRJ/detail 等一律 500。
             *
             * 真实 Context 由 platform.Bridge 注入（TV 是 appCtx，JVM 无则 null），
             * 这里只写字段、不调 Init.init()，所以不会触发 2026-11-23 那个
             * 「普通 jar 提前 init → searchContent JSONException」的回归。
             */
            Object app = null;
            try {
                app = platform.Bridge.context();
            } catch (Throwable ignored) {
            }
            if (app == null || !f.getType().isInstance(app)) {
                // Application 也走反射：直接 new 会让 ApiServer 编译期依赖 android stub
                // （见上面 init 调用处同一理由）。
                app = cl.loadClass("android.app.Application")
                        .getDeclaredConstructor().newInstance();
            }
            f.set(inst, app);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Android 端：在**实例化站点之前**给 jar 内的 {@code Init} 注入真实 Context。
     *
     * <p>踩过（2026-11-23，aiwex 加密源）：{{@code *}Guard} 系列在构造时就触发
     * {@code DexNative.<clinit>} —— 它用 {@code Init.context()} 拿 Application →
     * {@code getCacheDir()}，再把 jar 内 {@code assets/wexguard_v8.so} 落到缓存并
     * {@code System.load}，最后由这个 native 库解密 {@code wexshinidie.guard}。
     * 拿不到 Application 就 {@code ExceptionInInitializerError}，之后所有 Guard
     * 一律 {@code NoClassDefFoundError: DexNative}（看着像"缺类"，其实是静态初始化失败）。
     *
     * <p>为什么不能复用 {@link #seedSpiderInit(Class)}：那个在**构造之后**才执行，
     * 且字段名写死 {@code c}、还反射 new 一个 Application 空实例。加密 jar 的三个
     * 字段全是混淆名（{@code oOoOoOoOoOoOoO0o} 等），必然 {@code NoSuchFieldException}，
     * 注入静默失败。
     *
     * <p>优先调公开静态 {@code Init.init(Context)}：它内部同时设置 Application 与
     * {@code DexNative.getLoader(ctx)}（loader 由 {@code Init.<init>} 自动指向 jar 的
     * ClassLoader）。只在有真实平台 Context 时执行；JVM 端 {@code Bridge.context()}
     * 为 null 直接跳过（JVM 也加载不了 Android .so，见 issue #10）。
     */
    private static void seedJarInitBeforeInstance(Class<?> siteClass) {
        // 加密 Guard 壳解出来的 payload 没有壳的 Init，走 InitOrigin.init + 远程配置。
        if (core.Jars.initGuardPayload(siteClass)) return;
        try {
            Object ctx = platform.Bridge.context();
            if (ctx == null) return;
            Class<?> ctxCls = Class.forName("android.content.Context");
            if (!ctxCls.isInstance(ctx)) return;
            Class<?> ic = siteClass.getClassLoader().loadClass("com.github.catvod.spider.Init");
            try {
                if (ic.getMethod("context").invoke(null) != null) return;   // 已注入过
            } catch (Throwable ignored) {
            }
            ic.getMethod("init", ctxCls).invoke(null, ctx);
            /*
             * exec 模式下第一次 getLoader 可能拿不到（Go 代理刚起来）：loader 为空时
             * 再给一次机会。仍为空就交给 createInstance 的 jarInitReady 拦住，
             * 绝不让 native 拿到 null 去 abort 进程。
             */
            try {
                if (ic.getMethod("loader").invoke(null) == null) {
                    Thread.sleep(800);
                    ic.getMethod("init", ctxCls).invoke(null, ctx);
                }
            } catch (NoSuchMethodException ignored) {
            }
            Object loaderAfter = null;
            try {
                loaderAfter = ic.getMethod("loader").invoke(null);
            } catch (NoSuchMethodException ignored) {
            }
            platform.Bridge.log("[spider] seed jar Init <- Context ok=" + (loaderAfter != null)
                    + " ctx=" + ctx.getClass().getName());
        } catch (Throwable t) {
            // 普通 jar 没有 Init；加密 jar 的 .so 也可能因架构/宿主校验失败。
            // 真正原因会在 newInstance 处以 NoClassDefFoundError 呈现，这里只留一行。
            platform.Bridge.log("[spider] seed jar Init skipped: " + t.getClass().getSimpleName());
        }
    }

    /**
     * JVM 端的 spider 类别名：jar 里同名类在纯 JVM 下用不了时的替代实现。
     *
     * <p>踩过（2026-11-23）：jar 内的 {@code AppDrama} 无论给哪组 ext，init 都抛
     * {@code NullPointerException: String.getBytes(Charset) because "<parameter2>" is null}
     * —— 与 ext 无关，是类本身只按 Android 环境写的（6 组 ext 实测全空）。
     * 而 {@code AppDrama2} 与它**ext 字段完全一致、底层协议相同**：用肥猫仓
     * （sun.json 解开后）的 4 组新 ext 实测，3 组 home+search 正常、橘汁 search 正常。
     *
     * <p>因此把 {@code csp_AppDrama} 的站点在 JVM 上交给 {@code AppDrama2}。
     * 别名目标不存在时（老 jar 没有 AppDrama2）自动回退原类，不会把站点弄坏。
     *
     * <p>★ 换 jar 后要复核：若新 jar 的 AppDrama 自身能跑，删掉这条别名。
     */
    private static final Map<String, String> SPIDER_CLASS_ALIAS = new java.util.HashMap<>();

    static {
        SPIDER_CLASS_ALIAS.put("AppDrama", "AppDrama2");
    }

    /** 按站点取类：JVM 先走该站点所属包的 loader，再回退平台钩子。 */
    private static Class<?> loadClassForSite(String site, String fqcn) throws ClassNotFoundException {
        if (core.Jars.isJvmHost()) {
            Class<?> c = core.Jars.loadForSite(site, fqcn);
            if (c != null) return c;
        }
        /*
         * Android/TV 必须带 site 问平台：只给类名的话，两个包的同名类
         * 只能全局先命中，后导入的包会顶掉前一个；站点级 jar 也会被
         * 当成“扫全部 jar”。平台没装站点钩子时 Bridge 自动回退。
         */
        return platform.Bridge.loadClassForSite(site, fqcn);
    }

    /** 加载站点类；命中别名且别名类存在时用别名（见 {@link #SPIDER_CLASS_ALIAS}）。 */
    private static Class<?> loadSpiderClass(String site, String cls) throws ClassNotFoundException {
        String alias = SPIDER_CLASS_ALIAS.get(cls);
        if (alias != null) {
            try {
                return loadClassForSite(site, "com.github.catvod.spider." + alias);
            } catch (Throwable ignored) {
            }
        }
        return loadClassForSite(site, "com.github.catvod.spider." + cls);
    }

    private static Object createInstance(String k) {
        {
            try {
                // 多实例：key 形如 "AppDrama2#2"，用 EXT 里对应那组 ext 初始化同一个类。
                // 原 config 里同一 spider 会注册成「干饭」「再来」「一碗」等多个站点。
                String cls = k;
                int hash = k.indexOf('#');
                if (hash > 0) cls = k.substring(0, hash);
                // 走平台钩子：JVM 是 Class.forName（spider 在类路径里），
                // Android 是 DexClassLoader（spider 在 codeCacheDir 的 classes.dex 里）。
                Class<?> c = loadSpiderClass(k, cls);
                /*
                 * ★ 必须在 newInstance() 之前注入 Context（2026-11-23 aiwex 实测）。
                 * 加密类 jar 的 Guard 在构造时就触发 DexNative.<clinit>：它要
                 * Init.context() 才能把 jar 内 assets/wexguard_*.so 落到缓存并
                 * System.load；注入晚了（原 seedSpiderInit 在构造之后）会永久
                 * ExceptionInInitializerError，之后所有 Guard 都报
                 * NoClassDefFoundError: DexNative（看着像缺类）。
                 */
                /*
                 * ★ 只对 Guard 系加密 jar 预注入 Init。
                 *
                 * 普通 jar（肥猫/AppRJ…）的 Init 是它们自己的宿主桥，提前 init 会让
                 * 之后的 searchContent 抛 JSONException（2026-11-23 实测回归）。
                 * Guard 系（类名以 Guard 结尾）才需要这个 Application 注入，
                 * 否则 DexNative.<clinit> 直接失败。
                 */
                if (cls.endsWith("Guard")) {
                    seedJarInitBeforeInstance(c);
                }
                /*
                 * ★ loader 没就绪时**绝不能** newInstance。
                 *
                 * 踩过（2026-11-23 .77，targetSdk 28 的 exec 模式）：Init.init 里
                 * DexNative.getLoader 没拿到代理时返回 null，紧接着 BaseSpiderGuard.<init>
                 * 调 Init.getSpider → native 里对 null 调 CallObjectMethodV →
                 * **JNI abort，整个进程 SIGABRT**（不是异常，宿主拦不住）。
                 */
                if (!jarInitReady(c)) {
                    throw new RuntimeException("jar 初始化未完成（Init.loader 为空）");
                }
                /*
                 * JVM 侧同样要放在构造前：MiSou / PanSou 这类在 <init> 里就读 Init.context()，
                 * 构造后再 seed 已经晚了（构造函数里的 NPE 被吞，之后所有调用都拿空结果）。
                 * 构造后再调一次是幂等的。
                 */
                seedSpiderInit(c);
                Object o = c.getDeclaredConstructor().newInstance();
                /*
                 * ★ TVBox 契约：Spider.siteKey 由宿主注入，取值是**配置里的 key**
                 * （如 "玩偶" / "WexAiDuBoKu"），不是类名。
                 *
                 * 踩过（2026-11-23 aiwex Guard 系）：不设 siteKey 时 search 恒返回空、
                 * detail 只回空骨架 —— 这类 jar 按 siteKey 找自己的配置/凭据分区
                 * （catvod 的 Net/NetStore 也是按 siteKey 存 cookie）。
                 * 影视仓能搜能播，靠的就是这一步。
                 */
                String cfgKey = configKeyFor(cls);
                setSiteKey(o, cfgKey.isEmpty() ? k : cfgKey);
                seedSpiderInit(c);
                try {
                    // Context 用反射拿而不是直接引用：写成 new android.content.Context()
                    // 会让整个类依赖 android stub 参与编译，只编译 ApiServer/SpiderHost
                    // （不把 src/android 一起交给 javac）时直接报"程序包android.content不存在"。
                    //
                    // ★ 参数类型必须查 **android.content.Context**，不能用实例的 getClass()：
                    //   Android 上注入的是 Application（Context 的子类），而 spider 声明的是
                    //   init(Context, String)。用 Application.class 去 getMethod 找不到方法，
                    //   异常被下面的 catch 吞掉 → 所有站点静默不 init（ext 全部失效）。
                    Object ctx = platform.Bridge.context();
                    Class<?> ctxCls = Class.forName("android.content.Context");
                    if (ctx == null) ctx = ctxCls.getDeclaredConstructor().newInstance();
                    /*
                     * ext 用 getOrDefault(""), 不要传 null：实测（2026-11-23 .77）
                     * 传 null 会让 Guard 的启动链跳过 Go 代理，DexNative.getLoader
                     * 转去扫 127.0.0.1:9560-9566（每个 15s 超时）最后整体失败。
                     */
                    c.getMethod("init", ctxCls, String.class)
                            .invoke(o, ctx, EXT.getOrDefault(k, ""));
                } catch (NoSuchMethodException ignored) {
                }
                return o;
            } catch (Exception e) {
                throw new RuntimeException("cannot load spider " + k + ": " + e, e);
            }
        }
    }

    /**
     * jar 内 {@code Init.loader()} 是否可用。
     *
     * <p>不可用时 {@code BaseSpiderGuard.<init>} 会调 {@code Init.getSpider} →
     * native 对 null 调 CallObjectMethodV → <b>JNI abort（SIGABRT，进程直接死）</b>，
     * 宿主拦不住。所以这里先判一次，没就绪就当"该源不可用"返回。
     *
     * <p>普通 jar 没有 Init / 没有 loader()：视为就绪，保持原行为。
     */
    private static boolean jarInitReady(Class<?> siteClass) {
        try {
            Class<?> ic = siteClass.getClassLoader().loadClass("com.github.catvod.spider.Init");
            try {
                return ic.getMethod("loader").invoke(null) != null;
            } catch (NoSuchMethodException e) {
                return true;
            }
        } catch (ClassNotFoundException e) {
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 该类名在配置里对应的原始 key（TVBox 的 siteKey，如 "玩偶" / "WexAiDuBoKu"）。 */
    private static String configKeyFor(String cls) {
        try {
            JSONArray arr = loadConfigSites().optJSONArray("sites");
            if (arr == null) return "";
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                if (("csp_" + cls).equals(s.optString("api", ""))) {
                    return s.optString("key", "");
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 把站点 key 注入 {@code Spider.siteKey}（TVBox 契约，见 createInstance）。 */
    private static void setSiteKey(Object spider, String key) {
        if (spider == null || key == null || key.isEmpty()) return;
        try {
            java.lang.reflect.Field f = spider.getClass().getField("siteKey");
            f.set(spider, key);
        } catch (Throwable ignored) {
            // 老 jar 没有这个字段：不影响其它站点
        }
    }

    /**
     * 站点调用的统一入口：设置站点上下文（按包取表/取类），结束清理。
     * 具体分派在 {@link #callInner}，保持原实现不变。
     */
    private static String call(String site, String action, String body) throws Exception {
        /*
         * 加密 Guard 源崩溃熔断：只有 Guard 源参与判定和计数。
         *
         * 普通 jar / drpy / 原生源（肥猫 AppDrama2、豆瓣、_shell）调用失败不该
         * 被「当前设备已崩溃 N 次」挡掉；见 core.Jars.isGuardSite 的说明。
         */
        boolean guardSite = core.Jars.isGuardSite(site);
        if (guardSite && core.GuardBreaker.blocked(site)) {
            throw new java.io.IOException("该源在当前设备已崩溃 " + core.GuardBreaker.count(site)
                    + " 次，已自动禁用；恢复：设置 → 诊断中心 → 体检 → 熔断 → 点「解禁」"
                    + "（POST /api/debug/guard-breaker {\"site\":\"" + site
                    + "\",\"clear\":true}）");
        }
        core.SiteCtx.set(site, packOf(site));
        /*
         * 面包屑（2026-12-14「一搜索就闪退」）：进程被原生信号/系统收走时
         * jvm.log 只会截断，这里是唯一能证明「最后跑到哪个站点哪一步」的证据。
         * 默认只在进入/异常两处写盘，{@code -Dmeow.trace=2} 时连正常返回也写。
         *
         * ★ Guard 源额外写一对 gcall / gcall-ok / gcall-throw 专供 GuardBreaker：
         *   成功返回必须无条件写 gcall-ok（不能受 verbose 限制）。否则默认
         *   trace=1 下正常关闭会留下未配对 call，下次启动被当成崩溃（2026-12-17）。
         */
        core.SearchTrace.mark("call " + site + "." + action);
        if (guardSite) core.SearchTrace.mark("gcall " + site + "." + action);
        try {
            String out = callInner(site, action, body);
            if (core.SearchTrace.verbose()) core.SearchTrace.mark("call-ok " + site + "." + action);
            if (guardSite) core.SearchTrace.mark("gcall-ok " + site + "." + action);
            return out;
        } catch (Throwable t) {
            core.SearchTrace.mark("call-throw " + site + "." + action + " " + t);
            if (guardSite) core.SearchTrace.mark("gcall-throw " + site + "." + action + " " + t);
            if (t instanceof Exception) throw (Exception) t;
            throw (Error) t;
        } finally {
            core.SiteCtx.clear();
        }
    }

    private static String callInner(String site, String action, String body) throws Exception {
        long t0 = System.currentTimeMillis();
        try {
            /*
             * 原生源（sources/*）：宿主自己实现、**不依赖 spider.jar** 的站点。
             *
             * ★ 必须排在 js / jar 两个分支之前，而且判据只看站点名。
             *   理由：同一个站点名只能有一个实现者。放后面的话，"Douban" 会先走
             *   jar 的 csp_Douban（它没有 detailContent，详情页永远空），
             *   或者没有 jar 时直接 ClassNotFoundException → 前端 500。
             *
             * 返回 null = 本源不实现这个 action（目前只有 search）。
             * 这时：有 jar 继续往下交给 jar（豆瓣的 jar 实现只有搜索可用）；
             * 没有 jar 就给空结构——不能让它变成 500，否则搜索结果里
             * 这个站点会显示成"出错"而不是"没结果"。
             */
            sources.NativeSource ns = sources.NativeSources.get(site);
            if (ns != null) {
                String out = sources.NativeSources.invoke(ns, action, body);
                /*
                 * ★ 判据不能用 spiderJarPresent()。
                 *
                 * 踩过（本轮实测）：`server/host/src/com/github/catvod/crawler/Spider.java`
                 * 是给 JVM 宿主编译用的**空实现桩**，它让 spiderJarPresent() 恒为 true ——
                 * 于是"没装 jar"也会被判成有 jar，search 落到 instance() 抛
                 * ClassNotFoundException，前端拿到 500。
                 * 真正该问的是"这个站点自己的类在不在"。
                 */
                if (out == null && !spiderClassPresent(site)) {
                    out = emptyFallback(action, "");
                }
                if (out != null) {
                    long cost = System.currentTimeMillis() - t0;
                    boolean ok = !isErrorPayload(out);
                    int count = 0;
                    try {
                        JSONArray list = new JSONObject(out).optJSONArray("list");
                        if (list != null) count = list.length();
                    } catch (Throwable ignored) {
                    }
                    // 与 jar 分支同一本健康账：原生源挂了也该被降档/标记
                    routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
                    return out;
                }
            }
            /*
             * 苹果CMS 直连（采集站）：配置里的 api 是一个 http 地址，
             * 既不是类名（csp_）也不是脚本（.js / py:），走这里。
             *
             * ★ 必须排在 isScriptApi 与 instance() 之前：这类站点以前能导入
             *   （导入报告还写着"苹果CMS直连"），但 call() 没有 http 分支 →
             *   落到 jar 分支撞 ClassNotFoundException，每个站烧满超时还污染健康分。
             *
             * ★ #13（2026-11-24）：**脚本地址也是 http 开头**，必须先排除。
             *   drpy 站的标准形态是 `"api":"http://…/drpy2.min.js"`；原来只看
             *   startsWith("http")，整类 drpy 源被当采集接口 GET，服务器返回
             *   HTML → 记"非 JSON" → 该站永远空。判据与下面的 js 分支同源
             *   （isScriptApi），不要各写一套。
             */
            // 加密 Guard 源：交给独立 companion 进程（宿主内直接跑会被自身 HTTP 栈打断）。
            // 放在原生源之后，保证 Douban 这类 NativeSource 优先。
            // ext 必须一起带过去：Guard 的 init(Context, String) 很多要拿它当配置
            // （WoGG 传空串会在 init 里 new JSONObject("") 抛异常，站点恒空）。
            String guardOut = core.Jars.forwardGuard(site, action, body,
                    EXT.getOrDefault(site, ""));
            if (guardOut != null) return guardOut;

            String directApi = API.get(site);
            boolean builtinCms = false;
            if ((directApi == null || directApi.isEmpty()) && isBuiltinCmsSite(site)) {
                // 内置源（红果）：动态解析到 Node 运行时上的 /hongguo/cms 门面
                directApi = builtinCmsBase(site);
                builtinCms = true;
            }
            if (builtinCms && (directApi == null || directApi.isEmpty())) {
                String msg = "红果短剧需要 Node 运行时（drpy 插件 / 端内 Node 模块未启动）；请到 设置→本机插件 检查";
                routes.HealthRoutes.record(site, false, msg, System.currentTimeMillis() - t0, 0);
                return new JSONObject().put("code", -1).put("msg", msg).toString();
            }
            if (directApi != null && directApi.startsWith("http") && !isScriptApi(directApi)) {
                String out = sources.CmsSource.invoke(directApi, action, body,
                        builtinCms ? BUILTIN_CMS_READ_MS : 0);
                if (out == null) out = emptyFallback(action, "");
                long cost = System.currentTimeMillis() - t0;
                boolean ok = !isErrorPayload(out);
                int count = 0;
                try {
                    JSONArray list = new JSONObject(out).optJSONArray("list");
                    if (list != null) count = list.length();
                } catch (Throwable ignored) {
                }
                // 采集站内容每天在变，「这个词没搜到」是正常业务结果，不是源故障
                routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
                return out;
            }
            // 非 jar 型源：交给外部运行时（drpy 的 .js 走 Node 服务）。
            // 放在 instance() 之前，否则会先撞 ClassNotFoundException。
            String jsApi = API.get(site);
            if (jsApi != null && isScriptApi(jsApi)) {
                String out = callScriptRuntime(site, jsApi, action, body);
                long cost = System.currentTimeMillis() - t0;
                boolean ok = !isErrorPayload(out);
                /*
                 * ★ "这次到底有没有产出"要单独判，不能用 ok。
                 *
                 * 踩过（2026-10-30 OECT 实测）：drpy 任务超时后返回**空 body**，
                 * `callScriptRuntime` 走 `emptyFallback` 把它兜底成 `{"list":[]}` ——
                 * 结构合法、`code` 字段都没有，`isErrorPayload` 判成成功。
                 * 于是"慢且失败"的源在健康表里被记成一次成功，
                 * 永远不会降档，每轮照样烧 6 秒。
                 *
                 * hasPayload 看的是"有没有真的拿到条目"，与结构合法性无关。
                 */
                boolean hasPayload = hasRealPayload(action, out);
                /*
                 * 驱动熔断。
                 *
                 * ★ 判据必须包含"跑满了超时"，不能只看返回文本或 ok 标志。
                 *
                 * 踩过（OECT 实测）：`slow drpy_js_* 8012ms` 证明这些源确实
                 * 卡满了 8 秒超时，但 `callScriptRuntime` 超时后会走
                 * `emptyFallback` 把空 body 兜底成 `{"list":[]}` ——
                 * 那是个**结构合法的空结果**，`isErrorPayload` 判为成功，
                 * 文本里也没有任何 "timeout" 字样。
                 * 只按文本/ok 判断的话 fails 永远是 0、熔断永远不触发，
                 * 227 个源每轮都各等 8 秒。
                 *
                 * 耗时是唯一可靠信号：容器正常时这些源 1~2 秒就回，
                 * 跑到接近超时上限的唯一解释就是运行时在卡。
                 */
                boolean timedOut = cost >= SCRIPT_RUNTIME_TIMEOUT_MS - 500L;
                boolean runtimeFault = timedOut || (!ok && looksLikeRuntimeFault(out));
                /*
                 * 只把"撞满超时"的源记为慢源。
                 *
                 * ★ 曾经试过把"失败且耗时过半"也算进来，**已回滚**。
                 * 原因（2026-10-30 OECT 实测）：drpy 侧任务超时对齐到 6 秒后，
                 * 几乎每个失败源都满足 `cost >= 4s`，于是全被打进 1 秒档；
                 * 而 drpy 处理一个源本来就要 2~6 秒 —— 1 秒必然不够，
                 * 结果是**全部失败**：`timedOut` 从 194 涨到 670，
                 * 搜索结果从 28~34 条掉到 15 条再掉到 0 条。
                 *
                 * 教训：快速试的超时必须是"比正常路径短、但仍够跑完"的值。
                 * 要治 drpy 的慢，只能在 drpy 侧或它的队列上做，不能靠压超时。
                 *
                 * ★ 判据必须跟着 SCRIPT_RUNTIME_FAST_TIMEOUT_MS 走，不能写死 7.5 秒。
                 * 踩过（2026-10-30 OECT 实测）：drpy 任务超时是 6 秒，所以源失败
                 * 在 6.0s 就返回，永远到不了 `8s - 500ms` 的门槛 →
                 * `markScriptSiteSlow` 一次都不触发 → 近百个源每轮各烧 6 秒。
                 *
                 * ★ 只对**失败**的源降档，成功的不动。
                 * 慢但能出结果的源（实测有 5 秒返回十几条的）是资产，
                 * 把它压到 3 秒会直接砍掉结果 —— 那是上一轮 1 秒档翻车的同一个坑。
                 *
                 * 判据用 hasPayload 而不是 ok：ok 只反映"结构不报错"，
                 * 而 drpy 超时被 emptyFallback 兜成 `{"list":[]}` 时 ok=true。
                 */
                boolean slowFail = !hasPayload && cost >= SCRIPT_RUNTIME_FAST_TIMEOUT_MS;
                if (timedOut || slowFail) markScriptSiteSlow(site);
                recordScriptRuntime(!runtimeFault);
                // ★ 错误信息要传进去：`jsRuntime 未配置` 这类要能归到 unsupported，
                //   否则会被当成源站失败累计 streak（见 HealthRoutes.classify）
                recordHealth(site, ok, cost, ok ? null : firstLine(out));
                return out;
            }
            Object o;
            try {
                o = instance(site);
            } catch (Throwable t) {
                /*
                 * ★ 实例化失败不能冒到 HTTP 层变成 500。
                 *
                 * 踩过（2026-11-11 用户报「好多源也是 500」）：实测 171 个源里
                 * 66 个 500，其中 58 个是 jar 里的源类依赖了当前构建没有的类
                 * （`com.github.catvod.spider.DexNative`、Sardine…）。500 一路
                 * 冒到最外层 dispatcher，**没有经过 recordHealth** ——
                 * 于是这些源永远不会被标 unsupported，每次点都再 500 一次，
                 * 前端也只能显示"服务器错误"，看不出是"这个源在本构建里根本跑不了"。
                 *
                 * 现在：记健康（classify 会把 "cannot load spider" 归到
                 * unsupported，自动从聚合搜索里摘掉）+ 回一句能看懂的话。
                 */
                String chain = loadFailureChain(site, t);
                recordHealth(site, false, System.currentTimeMillis() - t0, chain);
                // 导入期已经算出的「未生效原因」优先：加密壳/jar 未装载这类整批原因
                // 比"缺少类 X"更能指导用户（issue #10：不要把内部类名甩给用户）
                String known = unsupportedOf(site);
                String friendly = known != null && !known.isEmpty()
                        ? known : friendlySourceError(unwrap(t));
                // 运行期失败也要进「未生效」分组（issue #10 第 3 项）：
                // 类存在但 clinit/构造失败的站，导入期看不出来，只能在这里记住。
                if (known == null || known.isEmpty()) markUnsupported(site, friendly);
                core.LogBuffer.warn("api", site + " 实例化失败：" + describeError(t)
                        + "（缺失类：" + missingClassOf(t) + "）");
                return new JSONObject().put("code", -1)
                        .put("msg", friendly)
                        .toString();
            }
            JSONObject b = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            String raw = callRaw(o, action, b, site);
            String out = emptyFallback(action, raw);
            boolean empty = raw == null || raw.trim().isEmpty();
            boolean ok = !empty && !isErrorPayload(out);
            long cost = System.currentTimeMillis() - t0;
            /*
             * 空结构（{"list":[]}）仍记成功，这是有意的：搜一个冷门词返回空是
             * 源站正常行为，记失败会让热门词也跟着被拖累。
             */
            int count = 0;
            try {
                JSONArray list = new JSONObject(out).optJSONArray("list");
                if (list != null) count = list.length();
            } catch (Throwable ignored) {
            }
            // 带 count：健康分要奖励"能给出结果"的源（见 HealthRoutes.score）
            routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
            /*
             * 成功一次就把「未生效原因」摘掉。
             *
             * ★ 实测（2026-12-01 .76）：导入瞬间 jar 还没装载，Czsapp 被记了
             * 「缺少类」；之后 jar 就绪、站点正常返回分类，「未生效」里却还挂着
             * 它 —— 那是导入时的快照，不是现状。让成功覆盖旧结论，列表才会自愈。
             */
            if (ok) SITE_UNSUPPORTED.remove(site);
            /*
             * 但**慢到离谱的空结果**要单独标记。
             *
             * 实测 Jiaozi：首轮 30.8s、之后 0.2s，而它返回的是 {"list":[]}。
             * 按上面那条它被记成"成功"，`ok=141 fail=0 degraded=false` ——
             * 于是一个每次都可能卡 30 秒的源，永远不会被任何机制标记，
             * 聚合搜索每一轮都要为它等满收尾预算（实测 4.2~5.0s vs 最快 0.9s）。
             *
             * 处理方式不是降级（它确实连得上、也确实没结果），而是把
             * 历史耗时记下来 —— 收尾预算按最慢源算，超预算就先返回，
             * 让它自然落到长尾里。见 searchAll 的 waitBudget。
             */
            if (ok && cost >= 5_000L && isEmptyList(out)) {
                core.LogBuffer.warn("search", "slow-empty " + site + " " + cost + "ms");
            }
            return out;
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - t0;
            recordHealth(site, false, cost, describeError(e));
            throw e;
        }
    }

    /**
     * 异常 → 可分类的一行描述。
     *
     * <p>不能只写类名：`InvocationTargetException` 本身不说明任何事，
     * 真实原因在 cause 链里（`HealthRoutes.classify` 也依赖这些字样）。
     * 实测踩过：TV 上几十条一模一样的 "InvocationTargetException"，
     * 既不知道哪个源、也不知道为什么，等于没记。
     */
    private static String describeError(Throwable t) {
        Throwable root = unwrap(t);
        String m = root.getMessage();
        String s = root.getClass().getSimpleName() + (m == null ? "" : " — " + firstLine(m));
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    /**
     * 异常 → 用户能看懂的一句原因（issue #18）。
     *
     * <p>只剥壳不够：`InvocationTargetException` 剥完常常是
     * `NullPointerException` 且 message 为 null，用户看到的还是纯类名。
     * 这里按根因类别翻译成中文，类名与堆栈只进日志。
     */
    private static String friendlySourceError(Throwable t) {
        /*
         * 必须沿 cause 链找"真正的根因类别"：实例化失败被包成
         * RuntimeException("cannot load spider …", ClassNotFoundException)，
         * 只剥反射壳会停在 RuntimeException 上，用户又看到一句带内部类名的英文。
         */
        Throwable c = t;
        Throwable deepest = t;
        int depth = 0;
        while (c != null && depth++ < 8) {
            String r = classifySourceError(c);
            if (r != null) return r;
            if (c.getMessage() != null && !c.getMessage().trim().isEmpty()) deepest = c;
            c = c.getCause();
        }
        // 取最内层有 message 的那层：外层常常只是 "cannot load spider …" 包装
        Throwable root = deepest.getMessage() == null ? unwrap(t) : deepest;
        if (root == null) return "源站异常（未知原因）";
        String msg = root.getMessage() == null ? "" : firstLine(root.getMessage()).trim();
        // 源站业务错误（如「瓜子业务错误 code=300」）本身已经可读：原样透出
        if (!msg.isEmpty() && (msg.contains("业务错误") || msg.contains("接口请求失败")
                || msg.contains("未登录") || msg.contains("Cookie"))) {
            return msg.length() > 120 ? msg.substring(0, 120) + "…" : msg;
        }
        if (msg.isEmpty()) return "源站异常（未知原因）";
        String s = msg.length() > 120 ? msg.substring(0, 120) + "…" : msg;
        return "源站异常：" + s;
    }

    /** 已知根因 → 一句人话；不认识返回 null（继续沿 cause 链找）。 */
    private static String classifySourceError(Throwable root) {
        if (root instanceof NoClassDefFoundError || root instanceof ClassNotFoundException) {
            return "该源缺少依赖类，本构建不支持（需要对应源包 / jar）";
        }
        if (root instanceof UnsatisfiedLinkError) {
            return "该源依赖的原生库不被本设备支持";
        }
        if (root instanceof NullPointerException) {
            return "该源初始化失败（缺少宿主上下文或配置为空）";
        }
        if (root instanceof org.json.JSONException) {
            return "源站返回的数据格式异常";
        }
        if (root instanceof java.net.SocketTimeoutException
                || root instanceof java.util.concurrent.TimeoutException) {
            return "源站超时，请稍后重试";
        }
        if (root instanceof java.net.UnknownHostException
                || root instanceof java.net.ConnectException) {
            return "源站连不上（域名解析或连接失败）";
        }
        if (root instanceof OutOfMemoryError) return "内容过大，后端内存不足";
        return null;
    }

    /**
     * 站点实例化失败 → 一行可分类的描述。
     *
     * <p>前缀 `cannot load spider` 是给 {@code HealthRoutes.classify} 看的：
     * 它把这个字样归到 unsupported（环境不支持），而不是当成源站故障累计。
     */
    private static String loadFailureChain(String site, Throwable t) {
        return "cannot load spider " + site + ": " + describeError(t);
    }

    /**
     * 从异常链里抠出"缺的是哪个类"，抠不到返回空串。
     *
     * <p>2026-11-11 实测：171 个源里 58 个是 jar 依赖了当前构建没有的类
     * （`com.github.catvod.spider.DexNative`、`com.thegrizzlylabs.sardineandroid.Sardine`）。
     * 用户看到的必须是一句能行动的话（"缺少 X"），而不是 500。
     */
    private static String missingClassOf(Throwable t) {
        Throwable c = t;
        int depth = 0;
        while (c != null && depth++ < 8) {
            String m = c.getMessage();
            if (m != null) {
                int i = m.indexOf("Failed resolution of: L");
                if (i >= 0) {
                    String s = m.substring(i + "Failed resolution of: L".length());
                    int j = s.indexOf(';');
                    if (j > 0) return s.substring(0, j).replace('/', '.');
                }
                int q = m.indexOf("Didn't find class \"");
                if (q >= 0) {
                    String s = m.substring(q + "Didn't find class \"".length());
                    int j = s.indexOf('"');
                    if (j > 0) return s.substring(0, j);
                }
                if (c instanceof NoClassDefFoundError) {
                    String s = m.trim();
                    // NoClassDefFoundError 的消息就是类名（可能带 "Failed resolution of:"）
                    if (s.startsWith("com.") || s.startsWith("android.")
                            || s.startsWith("kotlin.") || s.startsWith("org.")) {
                        int sp = s.indexOf(' ');
                        return sp > 0 ? s.substring(0, sp) : s;
                    }
                }
            }
            c = c.getCause();
        }
        return "";
    }

    /** 取多行文本的第一行（压栈信息不该进健康表）。 */
    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String t = i < 0 ? s : s.substring(0, i);
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    // ---------------------------------------------------------------- 源健康

    /**
     * 单个源的健康状态。
     *
     * <p>判定用**连续失败数**而不是成功率：源站经常"抽风三分钟"，用累计成功率
     * 会把偶发恢复的源永久标灰；连续 3 次失败才降级，任意一次成功立即恢复。
     *
     * <p>只放在内存里、只在状态**翻转**时落盘：健康是过程数据，每次调用都写盘
     * 会让一次搜索产生几十次 IO，收益却只有"重启不丢"这一点点。
     */


    /** 自动降级的源在聚合里被跳过的时间窗；过了窗口给一次自愈机会。 */
    /**
     * 主动探活的单站超时。
     *
     * <p>比搜索的总预算短得多：探活回答的是"这个源现在还能不能用"，
     * 8 秒还不回话的源对交互式搜索已经没有意义，再等只会让探活整页转圈。
     */
    private static final long PROBE_SITE_TIMEOUT_MS = routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS;

    private static routes.HealthRoutes.SiteHealth healthOf(String site) {
        return routes.HealthRoutes.healthOf(site);
    }

    private static void recordHealth(String site, boolean success, long costMs, String error) {
        // ★ 必须走带 costMs 的重载：那个重载才做错误分类（unsupported / timeout / dns / tls）。
        //   早先这里调的是 3 参版本，导致 costMs 与 error 全被丢掉 ——
        //   表现就是 jsRuntime 未配置这类环境问题仍然按"源站失败"累计 streak。
        routes.HealthRoutes.record(site, success, error, costMs);
    }

    private static boolean isSiteSkipped(String site) {
        return routes.HealthRoutes.isSkipped(site);
    }

    private static void setSiteDisabled(String site, boolean disabled) {
        routes.HealthRoutes.setDisabled(site, disabled);
    }

    private static String healthStateJson() {
        return routes.HealthRoutes.stateJson();
    }

    private static File healthFile() {
        return core.DataPaths.file("site-health.json");
    }

    private static synchronized void saveHealthQuietly() {
        routes.HealthRoutes.saveQuietly();
    }

    /** 启动时读回，避免重启后所有灰源又变亮（用户会以为"好了"）。 */
    private static void loadHealth() {
        routes.HealthRoutes.load();
    }

    /**
     * `POST /api/health/probe` —— 主动探活。
     *
     * <p>body（都可省略）：{@code {"sites":["A","B"]}} 只探指定的站，
     * 省略则探整张站点表。返回 {@code {"results":[{site,ok,ms,error}],"probed":n}}。
     *
     * <p><b>为什么用 home 而不是 search</b>：home 不带关键词，多数源走的是
     * 首页固定接口，比 search 少一次站内查询、也不会被搜索限流打到。
     * 代价是 home 覆盖度不如 search——个别源没实现 homeContent 会返回空结构，
     * 这里按失败记（与 recordHealth 的"空即失败"口径一致）。
     *
     * <p>结果直接写回 site-health.json：探活的价值就是让健康表反映"现在"，
     * 只回给前端而不落盘的话，用户探完看列表还是旧状态。
     */
    private static String probeSites(String body) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        JSONArray reqSites = req.optJSONArray("sites");
        List<String> targets = new ArrayList<>();
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) {
                String s = reqSites.optString(i, "");
                if (!s.isEmpty()) targets.add(s);
            }
        } else {
            synchronized (SITES) {
                targets.addAll(SITES.keySet());
            }
        }

        java.util.concurrent.CompletionService<JSONObject> done =
                new java.util.concurrent.ExecutorCompletionService<>(FANOUT);
        // 探活并发上限。FANOUT 是 cached 池，不限并发的话 270 个站会同时
        // 起 270 个探测线程（每个还要再套一层超时线程），在 TV/小机器上直接 OOM。
        // 24 是"一屏几十个源能在 8 秒内探完"与"线程数可控"的折中。
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(24);
        List<java.util.concurrent.Future<JSONObject>> futures = new ArrayList<>();
        for (String site : targets) {
            futures.add(done.submit(() -> {
                try {
                    gate.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new JSONObject().put("site", site).put("ok", false)
                            .put("ms", 0).put("error", "interrupted");
                }
                try {
                    return probeOne(site);
                } finally {
                    gate.release();
                }
            }));
        }
        JSONArray results = new JSONArray();
        // 没有总预算之外的第二道超时：单站已经被 routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS 卡住，
        // 池是 cached 的，最坏情况是 N 个线程各等 8 秒后一起回来。
        for (int i = 0; i < futures.size(); i++) {
            try {
                results.put(done.take().get());
            } catch (Exception ignored) {
            }
        }
        return new JSONObject().put("ok", true)
                .put("probed", results.length())
                .put("results", results)
                .toString();
    }

    /** 探一个站。所有异常都折成 ok=false，不让单站拖垮整批。 */
    private static JSONObject probeOne(String site) {
        JSONObject r = new JSONObject();
        long t0 = System.currentTimeMillis();
        String error = "";
        boolean okFlag = false;
        try {
            // 单独起线程 + Future.get(timeout)：spider 内部没有统一超时约束
            // （搜索那边也是这么处理的），不套一层的话卡在 socket 读上的源
            // 会让整批探活永远不返回。
            java.util.concurrent.FutureTask<String> ft =
                    new java.util.concurrent.FutureTask<>(() -> call(site, "home", "{}"));
            Thread th = new Thread(ft, "probe-" + site);
            th.setDaemon(true);
            th.start();
            String out = ft.get(routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            okFlag = out != null && !out.trim().isEmpty() && !isErrorPayload(out);
            if (!okFlag) error = "empty or error payload";
        } catch (java.util.concurrent.TimeoutException te) {
            error = "timeout";
            // 超时也要让健康表知道：call() 自己还没返回，recordHealth 不会记这笔
            recordHealth(site, false, routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS, "timeout");
        } catch (java.util.concurrent.ExecutionException ee) {
            // FutureTask.get() 把 call() 抛的异常包一层，展开才有诊断价值：
            // 只回 "ExecutionException" 的话，前端的源列表里每个坏源都长得一样。
            // 继续往下剥 shell：反射调用失败会套 InvocationTargetException，
            // 真正的原因（NPE / 连接超时）在再下一层。
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            int guard = 0;
            while (cause.getCause() != null && guard++ < 5
                    && (cause instanceof java.lang.reflect.InvocationTargetException
                    || cause instanceof RuntimeException)) {
                cause = cause.getCause();
            }
            error = cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        } catch (Exception e) {
            error = e.getClass().getSimpleName();
        }
        long ms = System.currentTimeMillis() - t0;
        try {
            r.put("site", site);
            r.put("ok", okFlag);
            r.put("ms", ms);
            r.put("error", okFlag ? "" : error);
        } catch (Exception ignored) {
        }
        return r;
    }

    /**
     * `POST /api/health/degrade` —— 手动降权 / 恢复。
     *
     * <p>body：{@code {"site":"AppQi","disabled":true}}；也接受
     * {@code {"sites":["A","B"],"disabled":true}} 批量。返回
     * {@code {"ok":true,"updated":["A"],"unknown":["X"],"state":{...healthState}}。
     *
     * <p>{@code disabled=false} 同时清掉自动降级状态：用户点"恢复"要的是
     * "立刻再试一次"，而不是"解除锁定后再等 30 分钟窗口过去"。
     */
    private static void handleHealthDegrade(HttpExchange ex) throws Exception {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, new JSONObject().put("code", -1)
                    .put("msg", "bad json: " + e).toString());
            return;
        }
        boolean disabled = in.optBoolean("disabled", false);
        List<String> sites = new ArrayList<>();
        String one = trimToEmpty(in.optString("site", ""));
        if (!one.isEmpty()) sites.add(one);
        JSONArray arr = in.optJSONArray("sites");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = trimToEmpty(arr.optString(i, ""));
                if (!s.isEmpty() && !sites.contains(s)) sites.add(s);
            }
        }
        if (sites.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"site or sites required\"}");
            return;
        }
        JSONArray updated = new JSONArray();
        JSONArray unknown = new JSONArray();
        for (String s : sites) {
            // 只接受站点表里真实存在的 key：拼错的 key 会被写进 site-health.json
            // 变成一条永远没人读的垃圾记录，且前端会以为"设置成功了"。
            boolean known;
            synchronized (SITES) {
                known = SITES.containsKey(s);
            }
            if (!known) {
                unknown.put(s);
                continue;
            }
            setSiteDisabled(s, disabled);
            updated.put(s);
        }
        sendJson(ex, 200, new JSONObject().put("ok", true)
                .put("disabled", disabled)
                .put("updated", updated)
                .put("unknown", unknown)
                .put("state", new JSONObject(healthStateJson())).toString());
    }

    /** 直播聚合的总预算：和搜索一样，不能让一个卡死的源拖住整个页面。 */
    private static final long LIVE_TOTAL_TIMEOUT_MS = 12_000;

    /**
     * `POST /api/live` —— 聚合所有站点的直播频道。
     *
     * <p>返回：
     * <pre>
     * {
     *   "groups":  [{"site":"Xxx","site_name":"…","group":"央视","channels":[{"name":"CCTV1","urls":["…"]}]}],
     *   "playlists": [{"name":"…","count":42}],
     *   "tried": 55, "failed": 12
     * }
     * </pre>
     *
     * <p>`channels[].urls` 里可能带 `$备用名` 后缀——这是 CatVod 的写法，
     * 原样透传，前端按 `$` 拆成"同一频道的多条线路"。
     *
     * <p>只调 `liveContent`，**不解析 m3u 播放列表**：播放列表是
     * `config.lives` 里的直连地址，属于另一条链路（Phase 2），
     * 混进来会让这个端点的语义变模糊。
     */
    private static String liveAll(String body) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        JSONArray reqSites = req.optJSONArray("sites");
        List<String> targets = new ArrayList<>();
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) targets.add(reqSites.optString(i, ""));
        } else {
            synchronized (SITES) {
                targets.addAll(SITES.keySet());
            }
            List<String> alive = new ArrayList<>();
            for (String s : targets) {
                // 与搜索共用同一判定（手动停用 / 环境不支持）。见 HealthRoutes.isSkipped。
                if (!isSiteSkipped(s)) alive.add(s);
            }
            if (!alive.isEmpty()) targets = alive;
        }
        String url5 = req.optString("url", ""); // 部分源用 lives 表的地址
        String liveUrl = url5;
        if (liveUrl.isEmpty()) {
            JSONArray lives = livesWithBuiltin();
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l != null && !l.optString("url", "").isEmpty()) {
                    liveUrl = l.optString("url", "");
                    break;
                }
            }
        }

        JSONArray groups = new JSONArray();
        final String arg = liveUrl;
        java.util.concurrent.CompletionService<String> done =
                new java.util.concurrent.ExecutorCompletionService<>(FANOUT);
        Map<java.util.concurrent.Future<String>, String> owner = new HashMap<>();
        for (String site : targets) {
            java.util.concurrent.Future<String> f = done.submit(() -> {
                try {
                    return call(site, "live", new JSONObject().put("url", arg).toString());
                } catch (Throwable t) {
                    return "";
                }
            });
            owner.put(f, site);
        }
        long deadline = System.currentTimeMillis() + LIVE_TOTAL_TIMEOUT_MS;
        int remaining = owner.size();
        int failed = 0;
        while (remaining-- > 0) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            java.util.concurrent.Future<String> f;
            try {
                f = done.poll(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            String site = owner.get(f);
            String raw;
            try {
                raw = f.get();
            } catch (Exception e) {
                failed++;
                continue;
            }
            if (raw == null || raw.trim().isEmpty() || "[]".equals(raw.trim())) {
                failed++;
                continue;
            }
            try {
                JSONArray arr = new JSONArray(raw);
                String siteName = SITES.getOrDefault(site, site);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject g = arr.optJSONObject(i);
                    if (g == null) continue;
                    JSONArray channels = g.optJSONArray("channel");
                    if (channels == null) channels = g.optJSONArray("channels");
                    if (channels == null || channels.length() == 0) continue;
                    groups.put(new JSONObject()
                            .put("site", site)
                            .put("site_name", siteName)
                            .put("group", g.optString("name", g.optString("group", "未分组")))
                            .put("channels", channels));
                }
            } catch (Exception ignore) {
                failed++;
            }
        }
        JSONObject out = new JSONObject();
        out.put("groups", groups);
        out.put("tried", targets.size());
        out.put("failed", failed);
        // config.lives 的直连播放列表：生态里直播的主力形态，前端据此列出可点的列表
        JSONArray playlists = new JSONArray();
        JSONArray lives = livesWithBuiltin();
        for (int i = 0; i < lives.length(); i++) {
            JSONObject l = lives.optJSONObject(i);
            if (l == null) continue;
            String u = l.optString("url", "");
            if (u.isEmpty()) continue;
            playlists.put(new JSONObject()
                    .put("name", l.optString("name", "直播源 " + (i + 1)))
                    .put("url", u));
        }
        out.put("playlists", playlists);
        return out.toString();
    }

    /**
     * `/api/lives` —— 直播源（{@code config.lives} 表）的增删查。
     *
     * <pre>
     * GET              → {ok, lives:[{name,url}]}
     * POST  {name,url,verify?} → 添加（同 url 已存在时只更新名字）
     * DELETE {url}     → 删除该 url 的全部条目
     * </pre>
     *
     * <p>只动 lives 表，**不碰 sites**。这正是它存在的意义：原来想加一条
     * 直播源，唯一的路是导入一份带 lives 的完整配置，代价是整张站点表被换掉。
     *
     * <p>{@code verify:true} 时先真拉一遍再写；失败就不写并回原因。默认不校验 ——
     * "现在打不开"不等于"以后都打不开"（源站临时维护很常见），强制校验会把
     * 用户挡在门外，而直播源本来就该允许先存着。
     */
    // ---------------------------------------------------------------- 出站体检

    /** 最近一次出站体检结果（GET /api/egress 回给 UI，省得前端自己存）。 */
    private static volatile JSONObject lastEgressAudit;

    /**
     * 从当前配置里提取需要探活的目标：站点 api（http/https）+ 直播源 url。
     *
     * <p>只收**配置里写明的 URL**：
     * <ul>
     *   <li>jar 站的 api 是 {@code csp_Xxx}，真实域名在 jar 里，这里看不到 ——
     *       这类站的失败靠 {@link core.EgressStats} 的运行时画像补；</li>
     *   <li>不解析 ext 里的子 URL：形状太杂（对象/数组/转义），v1 不做猜测。</li>
     * </ul>
     */
    private static JSONArray egressTargets(boolean resolvePools) {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        JSONArray extPoolSites = new JSONArray();
        try {
            JSONObject cfg = loadConfigSites();
            JSONArray sites = cfg.optJSONArray("sites");
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null) continue;
                    String api = s.optString("api", "").trim();
                    String name = s.optString("name", s.optString("key", ""));
                    String key = s.optString("key", name);
                    addEgressTarget(map, api, "站点 " + name, "api", key);
                    /*
                     * ext 是站点初始化参数，形状很杂：字符串、JSON 对象、数组。
                     * 肥猫系的真实 API 地址就在 ext 指向的域名池里（2026-12-03
                     * 解包确认：jar 里只有路径，host 由池子第一行下发）。
                     * 递归取 http(s)，只用于探活，不解释业务含义。
                     */
                    java.util.List<String> extUrls = new java.util.ArrayList<>();
                    collectHttpUrls(s.opt("ext"), extUrls, 0);
                    for (String u : extUrls) {
                        if (isMediaUrl(u)) continue;
                        addEgressTarget(map, u, "ext 站点 " + name, "ext", key);
                        if (resolvePools) extPoolSites.put(new JSONObject()
                                .put("url", u).put("site", key).put("name", name));
                    }
                }
            }
            JSONArray lives = livesWithBuiltin();
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l == null) continue;
                addEgressTarget(map, l.optString("url", ""), "直播 " + l.optString("name", ""), "live", "");
            }
            // jar 站（csp_*）的真实域名藏在 spider jar 里，配置上看不到——
            // 肥猫这类配置导入后探活几乎为空（2026-12-03 用户追问"怎么只有 4 个"）。
            addSpiderJarTargets(map);
            if (resolvePools) resolveExtPools(extPoolSites, map);
        } catch (Throwable t) {
            System.out.println("[egress] targets failed: " + t);
        }
        JSONArray out = new JSONArray();
        for (JSONObject o : map.values()) out.put(o);
        return out;
    }

    /**
     * 从 ext 里递归提取 http(s) URL。
     *
     * <p>不解析语义、不猜字段名：ext 在猫窝眼里一直是黑盒，这里只做"找地址"。
     * 深度限制 3 层，防异常 JSON 递归；网盘分享链接跳过（它们不是源 API，
     * 拿去探活只会制造噪声）。
     */
    private static void collectHttpUrls(Object v, java.util.List<String> out, int depth) {
        if (v == null || depth > 3 || out.size() >= 24) return;
        if (v instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("https?://[^\\s\"'<>|\\\\]+")
                    .matcher((String) v);
            while (m.find() && out.size() < 24) {
                String u = m.group().replaceAll("[,.;)\\]}]+$", "");
                if (isShareLink(u)) continue;
                if (!out.contains(u)) out.add(u);
            }
            return;
        }
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext() && out.size() < 24) collectHttpUrls(o.opt(it.next()), out, depth + 1);
            return;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length() && out.size() < 24; i++) {
                collectHttpUrls(a.opt(i), out, depth + 1);
            }
        }
    }

    private static boolean isShareLink(String url) {
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
        return u.contains("pan.quark.cn/s/") || u.contains("pan.baidu.com/s/")
                || u.contains("aliyundrive.com/s/") || u.contains("alipan.com/s/");
    }

    /**
     * 解析 ext 指向的域名池：GET 一次，取第一行当 base。
     *
     * <p>为什么值得发这一次请求：肥猫的 ext 是
     * {@code https://.../lyjszx.txt|key}，池子第一行才是真正的
     * {@code http://43.248.117.94:7788}。不解析池子，出站检测永远只能看到
     * 443/80，看不到用户实际要放行的非常规端口（2026-12-03 .34 实测）。
     *
     * <p>只对 ext 里的 URL 发 GET，最多 12 个、并发 4、单个 2.5s，结果缓存 5 分钟。
     */
    private static void resolveExtPools(JSONArray poolSites, Map<String, JSONObject> map) {
        if (poolSites == null || poolSites.length() == 0) return;
        java.util.LinkedHashMap<String, String> uniq = new java.util.LinkedHashMap<>();
        for (int i = 0; i < poolSites.length() && uniq.size() < 12; i++) {
            JSONObject o = poolSites.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            if (u.isEmpty() || uniq.containsKey(u)) continue;
            if (isMediaUrl(u)) continue;
            uniq.put(u, o.optString("site", ""));
        }
        if (uniq.isEmpty()) return;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.min(4, uniq.size()));
        try {
            java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
            for (Map.Entry<String, String> e : uniq.entrySet()) {
                fs.add(pool.submit(() -> {
                    JSONObject r = resolvePoolBase(e.getKey());
                    if (r != null) {
                        POOL_SITE.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
                        synchronized (map) {
                            addEgressTarget(map, r.optString("base", ""),
                                    "池解析 " + e.getValue(), "pool", e.getValue());
                        }
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                try {
                    f.get(4, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean isMediaUrl(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".png") || u.endsWith(".jpg") || u.endsWith(".jpeg")
                || u.endsWith(".webp") || u.endsWith(".gif") || u.endsWith(".svg")
                || u.endsWith(".mp4") || u.endsWith(".m3u8");
    }

    private static final Map<String, long[]> POOL_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, JSONObject> POOL_RESOLVED = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> POOL_SITE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 池子 GET → 第一行 → host:port。失败返回 null，缓存 60s 防连点。 */
    private static JSONObject resolvePoolBase(String url) {
        long now = System.currentTimeMillis();
        long[] cached = POOL_CACHE.get(url);
        JSONObject hit = POOL_RESOLVED.get(url);
        if (cached != null && now - cached[0] < cached[1]) return hit;
        JSONObject out = null;
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL(url);
            if (!"http".equalsIgnoreCase(u.getProtocol()) && !"https".equalsIgnoreCase(u.getProtocol())) {
                return null;
            }
            if (u.getHost() != null && ("127.0.0.1".equals(u.getHost()) || "localhost".equalsIgnoreCase(u.getHost()))) {
                return null;
            }
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setRequestProperty("User-Agent", "meow-egress/1");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            byte[] buf = new byte[4096];
            int n = 0;
            try (java.io.InputStream in = c.getInputStream()) {
                int off = 0;
                while (off < buf.length) {
                    int r = in.read(buf, off, buf.length - off);
                    if (r < 0) break;
                    off += r;
                }
                n = off;
            }
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            String first = "";
            for (String line : text.split("\\r?\\n")) {
                String s = line.trim().replaceAll("^[\"'`]+|[\"'`]+$", "");
                if (!s.isEmpty()) {
                    first = s;
                    break;
                }
            }
            if (first.isEmpty()) return null;
            if (!first.startsWith("http://") && !first.startsWith("https://")) first = "http://" + first;
            String[] hp = core.EgressStats.hostPort(first);
            if (hp == null) return null;
            out = new JSONObject()
                    .put("url", url)
                    .put("base", first)
                    .put("host", hp[0])
                    .put("port", Integer.parseInt(hp[1]))
                    .put("at", now);
            POOL_RESOLVED.put(url, out);
        } catch (Throwable ignored) {
            out = null;
        } finally {
            if (c != null) c.disconnect();
        }
        POOL_CACHE.put(url, new long[]{now, out == null ? 60_000L : 300_000L});
        return out;
    }

    /**
     * 扫 spider jar 字节里的 URL 常量，把 jar 站真正要连的 host:port 提出来。
     *
     * <p>类文件的字符串常量是原文存储，正则扫就能拿到；提取结果只用于探活与
     * 提示，不会改变站点行为。budget 限制单次提取总数，防止极端包把探活拖爆。
     */
    private static void addSpiderJarTargets(Map<String, JSONObject> map) {
        java.nio.file.Path jarDir = core.DataPaths.dir("jars");
        java.util.ArrayList<java.io.File> jarList = new java.util.ArrayList<>();
        if (jarDir != null) {
            java.io.File[] all = jarDir.toFile().listFiles();
            if (all != null) {
                for (java.io.File f : all) {
                    // spider jar 两种形态都要扫：dex 原包（字符串在 classes.dex 里）、
                    // Dex2Jvm 转出的 class 形态（converted/ 下）
                    if (f.isFile() && f.getName().toLowerCase().endsWith(".jar")) jarList.add(f);
                }
                java.io.File conv = new java.io.File(jarDir.toFile(), "converted");
                java.io.File[] cv = conv.listFiles();
                if (cv != null) {
                    for (java.io.File f : cv) {
                        if (f.isFile() && f.getName().toLowerCase().endsWith(".jar")) jarList.add(f);
                    }
                }
            }
        }
        if (jarList.isEmpty()) return;
        java.util.regex.Pattern urlPattern =
                java.util.regex.Pattern.compile("https?://[A-Za-z0-9.\\-_~]+(?::\\d{1,5})?");
        int budget = 48;
        for (java.io.File j : jarList) {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(j)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                while (en.hasMoreElements() && budget > 0) {
                    java.util.zip.ZipEntry ze = en.nextElement();
                    // dex jar 一条 classes.dex 装着全部字符串常量，不能按 .class 过滤
                    if (ze.isDirectory()) continue;
                    if (ze.getSize() > 12L * 1024 * 1024) continue;
                    byte[] b = zf.getInputStream(ze).readAllBytes();
                    java.util.regex.Matcher m =
                            urlPattern.matcher(new String(b, StandardCharsets.ISO_8859_1));
                    while (m.find() && budget > 0) {
                        int before = map.size();
                        addEgressTarget(map, m.group(), "jar 站点包", "jar", "");
                        if (map.size() > before) budget--;
                    }
                }
            } catch (Throwable t) {
                System.out.println("[egress] jar scan " + j.getName() + ": " + t);
            }
        }
    }

    private static void addEgressTarget(Map<String, JSONObject> map, String url, String ref,
                                        String source, String site) {
        String[] hp = core.EgressStats.hostPort(url);
        if (hp == null) return;
        // 127.0.0.1/::1 是"假 target"：米搜/盘搜的 ext 里就写着本地代理端口，
        // 探它只会得到 refused，对"放行出站"没有任何指导意义。
        if (hp[0].startsWith("127.") || "localhost".equalsIgnoreCase(hp[0])
                || "::1".equals(hp[0]) || "0.0.0.0".equals(hp[0])) return;
        String key = hp[0] + ":" + hp[1];
        try {
            JSONObject o = map.get(key);
            if (o == null) {
                o = new JSONObject()
                        .put("host", hp[0])
                        .put("port", Integer.parseInt(hp[1]))
                        .put("source", source == null ? "" : source)
                        .put("site", site == null ? "" : site)
                        .put("refs", new JSONArray());
                map.put(key, o);
            } else if (o.optString("source", "").isEmpty() && source != null) {
                // 同一 host:port 先由配置发现、后由 ext/池子提到：优先保留更"可归因"的来源
                o.put("source", source);
                if (site != null && !site.isEmpty()) o.put("site", site);
            }
            if (ref == null || ref.trim().isEmpty()) return;
            JSONArray refs = o.optJSONArray("refs");
            if (refs == null || refs.length() >= 4) return;
            for (int i = 0; i < refs.length(); i++) {
                if (ref.equals(refs.optString(i))) return;
            }
            refs.put(ref.trim());
        } catch (Throwable ignored) {
            /* 单条坏了不影响整表 */
        }
    }

    /** GET /api/egress：运行时失败画像 + 最近一次体检结果。 */
    private static String egressReportJson() throws Exception {
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("observed", core.EgressStats.snapshot())
                .put("pools", poolSnapshotJson());
        JSONObject last = lastEgressAudit;
        out.put("lastAudit", last == null ? JSONObject.NULL : last);
        JSONObject sc = lastSourceCheckJson();
        out.put("lastSourceCheck", sc == null ? JSONObject.NULL : sc);
        return out.toString();
    }

    private static JSONObject lastSourceCheckJson() {
        JSONObject sc = LAST_SOURCE_CHECK;
        if (sc != null) return sc;
        try {
            String s = core.DataPaths.read(SOURCE_CHECK_FILE);
            if (s != null && !s.trim().isEmpty()) {
                sc = new JSONObject(s);
                LAST_SOURCE_CHECK = sc;
            }
        } catch (Throwable ignored) {
        }
        return sc;
    }

    /** 诊断包用的出站快照：不触发网络、不写盘。 */
    private static JSONObject egressDiagnosticsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("observed", core.EgressStats.snapshot());
            o.put("pools", poolSnapshotJson());
            o.put("lastAudit", lastEgressAudit == null ? JSONObject.NULL : lastEgressAudit);
            JSONObject sc = lastSourceCheckJson();
            o.put("lastSourceCheck", sc == null ? JSONObject.NULL : sc);
            o.put("observerAvailable", core.EgressObserver.available());
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONArray poolSnapshotJson() {
        JSONArray out = new JSONArray();
        try {
            for (Map.Entry<String, JSONObject> e : POOL_RESOLVED.entrySet()) {
                JSONObject o = new JSONObject(e.getValue().toString());
                o.put("site", POOL_SITE.getOrDefault(e.getKey(), ""));
                out.put(o);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * POST /api/egress/audit：对配置里的目标做 TCP 探活。
     *
     * <p>判据是"能否建立 TCP 连接"，不做 TLS/HTTP 请求：
     * 出站防火墙拦的是端口，连不上就是连不上；HTTP 403 之类属于源站行为，
     * 混进来会让"端口被拦"的结论失真。
     *
     * <p>2 秒超时 + 12 并发：41 个源通常 20 多个唯一 host:port，
     * 最坏 2~4 秒出结果，设置页点一下不会觉得卡。
     */
    private static String egressAuditJson(String body) throws Exception {
        boolean resolvePools = true;
        try {
            if (body != null && !body.trim().isEmpty()) {
                resolvePools = new JSONObject(body).optBoolean("resolvePools", true);
            }
        } catch (Throwable ignored) {
        }
        JSONArray targets = egressTargets(resolvePools);
        List<JSONObject> results = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(12, Math.max(2, targets.length())));
        try {
            List<Future<JSONObject>> futures = new ArrayList<>();
            for (int i = 0; i < targets.length(); i++) {
                final JSONObject t = targets.getJSONObject(i);
                futures.add(pool.submit(() -> probeEgressTarget(t)));
            }
            for (Future<JSONObject> f : futures) {
                try {
                    results.add(f.get(20, TimeUnit.SECONDS));
                } catch (Throwable ignored) {
                    /* 单个目标超时/异常：不拖垮整次体检 */
                }
            }
        } finally {
            pool.shutdownNow();
        }
        int ok = 0, timeout = 0, refused = 0, dns = 0, other = 0;
        for (JSONObject o : results) {
            String k = o.optString("kind", "");
            if ("ok".equals(k)) ok++;
            else if ("timeout".equals(k)) timeout++;
            else if ("refused".equals(k)) refused++;
            else if ("dns".equals(k)) dns++;
            else other++;
        }
        // 疑似被拦的排最前面，用户一眼看到要放行什么
        results.sort((a, b) -> rankEgressKind(a.optString("kind", ""))
                - rankEgressKind(b.optString("kind", "")));
        JSONArray arr = new JSONArray();
        for (JSONObject o : results) arr.put(o);
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("generatedAt", System.currentTimeMillis())
                .put("total", results.size())
                .put("okCount", ok)
                .put("timeoutCount", timeout)
                .put("refusedCount", refused)
                .put("dnsCount", dns)
                .put("otherCount", other)
                .put("targets", arr)
                .put("pools", poolReportJson());
        lastEgressAudit = out;
        return out.toString();
    }

    /**
     * 池子解析结果 + 与上次记录的对比。
     *
     * <p>域名池会轮换，但 Spider 实例缓存钉住旧 base；这里只负责把
     * "池子现在指向哪、和上次比变没变"展示出来，不改运行中的实例。
     * 用户据此点「刷新源地址」才会真正重拉。
     */
    private static JSONArray poolReportJson() {
        try {
            JSONObject prev = loadPoolPrev();
            JSONArray out = new JSONArray();
            for (Map.Entry<String, JSONObject> e : POOL_RESOLVED.entrySet()) {
                JSONObject r = e.getValue();
                String site = POOL_SITE.getOrDefault(e.getKey(), "");
                String base = r.optString("base", "");
                String old = prev.optString(site, "");
                JSONObject o = new JSONObject(r.toString());
                o.put("site", site);
                o.put("prevBase", old);
                o.put("changed", !old.isEmpty() && !old.equals(base));
                out.put(o);
                if (!site.isEmpty() && !base.isEmpty()) {
                    try {
                        prev.put(site, base);
                    } catch (Throwable ignored) {
                    }
                }
            }
            savePoolPrev(prev);
            return out;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static final String EGRESS_POOLS_FILE = "egress-pools.json";
    private static volatile JSONObject POOL_PREV;

    private static JSONObject loadPoolPrev() {
        JSONObject cached = POOL_PREV;
        if (cached != null) {
            try {
                return new JSONObject(cached.toString());
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
        JSONObject out = new JSONObject();
        try {
            String s = core.DataPaths.read(EGRESS_POOLS_FILE);
            if (s != null && !s.trim().isEmpty()) {
                JSONObject o = new JSONObject(s).optJSONObject("sites");
                if (o != null) out = o;
            }
        } catch (Throwable ignored) {
        }
        POOL_PREV = out;
        try {
            return new JSONObject(out.toString());
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void savePoolPrev(JSONObject sites) {
        try {
            JSONObject o = new JSONObject().put("updatedAt", System.currentTimeMillis())
                    .put("sites", sites);
            core.DataPaths.write(EGRESS_POOLS_FILE, o.toString());
            POOL_PREV = new JSONObject(sites.toString());
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 源生命周期

    /**
     * POST /api/source/refresh：清掉 Spider 实例缓存。
     *
     * <p>不碰配置文件、不重新导入。解决的是"域名池换了地址但实例还钉着旧 base"：
     * 下次请求会重新 new + init，从而重拉池子（2026-12-03 与 Fongmi 的生命周期
     * 对比后确认：猫窝与 Fongmi 都按实例缓存，区别只是 Fongmi 冷启动才重建）。
     */
    private static String sourceRefreshJson() {
        try {
            int n = CACHE.size();
            CACHE.clear();
            int sc = SEARCH_CACHE.clear();
            lastEgressAudit = null;
            core.LogBuffer.info("source", "刷新源地址：清空 " + n + " 个实例缓存、" + sc + " 条搜索缓存");
            return new JSONObject().put("ok", true)
                    .put("cleared", n)
                    .put("searchCleared", sc)
                    .put("at", System.currentTimeMillis())
                    .toString();
        } catch (Throwable t) {
            try {
                return new JSONObject().put("ok", false).put("msg", String.valueOf(t)).toString();
            } catch (Throwable ignored) {
                return "{\"ok\":false,\"msg\":\"refresh failed\"}";
            }
        }
    }

    /** 当前生效的源配置地址：配置里记的 _activeUrl 优先，其次导入历史第一条。 */
    private static String activeSourceUrl() {
        try {
            String u = loadConfigSites().optString("_activeUrl", "").trim();
            if (!u.isEmpty()) return u;
        } catch (Throwable ignored) {
        }
        JSONArray h = importHistoryRead();
        for (int i = 0; i < h.length(); i++) {
            JSONObject e = h.optJSONObject(i);
            if (e != null) {
                String u = e.optString("url", "").trim();
                if (!u.isEmpty()) return u;
            }
        }
        return "";
    }

    private static volatile JSONObject LAST_SOURCE_CHECK;
    private static final String SOURCE_CHECK_FILE = "source-check.json";

    /**
     * 按导入流程拉一份源配置：UA 兜底、HTML→/tv 补路径、base64/图片包解码、
     * 多仓取第一个仓。检查更新必须与真实导入走同一条路，否则会出现
     * "导入能成功、检查说不是 JSON"的假阴性（2026-12-03 肥猫首页实测）。
     */
    private static JSONObject fetchSourceDoc(String url) throws Exception {
        if (isCatSourceUrl(url)) {
            JSONObject cr = catImportRemote(url);
            JSONObject doc = buildCatConfigDoc(url, cr);
            return new JSONObject().put("doc", doc).put("url", url);
        }
        String[] smart = fetchConfigSmart(url, null);
        String raw = smart[0];
        String base = smart[1];
        if (raw == null || raw.trim().isEmpty()) return null;
        JSONObject doc = parseJsonLoose(raw, base);
        JSONArray urls = doc.optJSONArray("urls");
        if (urls != null && urls.length() > 0) {
            String[] first = repoOf(urls, 0, base);
            String innerUrl = first == null ? "" : first[1];
            if (innerUrl.isEmpty()) throw new Exception("多仓索引没有可用地址");
            String[] innerSmart = fetchConfigSmart(innerUrl, null);
            String inner = innerSmart[0];
            if (inner == null || inner.trim().isEmpty()) throw new Exception("仓地址拉取失败");
            doc = parseJsonLoose(inner, innerSmart[1]);
            base = innerSmart[1];
        }
        return new JSONObject().put("doc", doc).put("url", base);
    }

    /**
     * GET /api/source/check-update：用导入来源 URL 重拉一次配置，只 diff 不落盘。
     *
     * <p>对比 ext / api / jar / 站点增删。ext 是肥猫这类源的"域名池入口"，
     * 上游换池子时这里能看出来；jar 带 ;md5; 时 spec 变化也在这里体现。
     * 结果同时落盘，供设置页展示和定时任务复用。
     */
    private static synchronized String sourceCheckUpdateJson() {
        JSONObject out = new JSONObject();
        long now = System.currentTimeMillis();
        try {
            String url = activeSourceUrl();
            out.put("ok", false).put("url", url).put("checkedAt", now);
            if (url.isEmpty()) {
                out.put("msg", "没有可检查的源配置地址（本地文件导入无法检查）");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject docWrap;
            try {
                docWrap = fetchSourceDoc(url);
            } catch (Throwable t) {
                out.put("msg", "拉取源配置失败：" + t.getMessage());
                saveSourceCheck(out);
                return out.toString();
            }
            if (docWrap == null) {
                out.put("msg", "拉取源配置失败（网络不可达或地址已失效）");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject fresh = docWrap.getJSONObject("doc");
            if (fresh == null) {
                out.put("msg", "上游返回的不是 JSON 配置");
                saveSourceCheck(out);
                return out.toString();
            }
            String cfgBase = docWrap.optString("url", url);
            out.put("url", cfgBase);
            if (!fresh.has("sites")) {
                out.put("msg", "上游是多仓索引（urls），请在应用内选择仓库后再检查");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject old = loadConfigSites();
            Map<String, JSONObject> aAll = sitesByKey(old);
            /*
             * 多包：只比“这个地址对应的包”的站点。
             *
             * 追加后本地 sites 是多个包的并集；直接拿整份比新包，会把其他包的
             * 站点全算成 removed，检查更新永远报“删了几十站”。
             */
            JSONObject packsCfg = old.optJSONObject("_packs");
            String checkPackId = packIdFor(cfgBase);
            JSONObject checkPack = packsCfg == null ? null : packsCfg.optJSONObject(checkPackId);
            Map<String, JSONObject> a = new LinkedHashMap<>();
            for (Map.Entry<String, JSONObject> e : aAll.entrySet()) {
                String sp = e.getValue().optString("_pack", "");
                boolean samePack = checkPack != null ? checkPackId.equals(sp) : sp.isEmpty();
                if (samePack) a.put(e.getKey(), e.getValue());
            }
            Map<String, JSONObject> b = sitesByKey(fresh);
            JSONArray extChanges = new JSONArray();
            JSONArray apiChanges = new JSONArray();
            JSONArray jarChanges = new JSONArray();
            int added = 0, removed = 0;
            for (Map.Entry<String, JSONObject> e : b.entrySet()) {
                JSONObject o = a.get(e.getKey());
                if (o == null) {
                    added++;
                    continue;
                }
                JSONObject n = e.getValue();
                String oldExt = String.valueOf(normalizeExtValue(o.opt("ext"), cfgBase));
                String newExt = String.valueOf(normalizeExtValue(n.opt("ext"), cfgBase));
                if (!oldExt.equals(newExt)) {
                    putChange(extChanges, e.getKey(), oldExt, newExt);
                }
                String oldApi = String.valueOf(normalizeExtValue(o.opt("api"), cfgBase));
                String newApi = String.valueOf(normalizeExtValue(n.opt("api"), cfgBase));
                if (!oldApi.equals(newApi)) {
                    putChange(apiChanges, e.getKey(), oldApi, newApi);
                }
                /*
                 * 追加包的普通站会被写入“下放的顶层 jar”；上游原文里这些站
                 * 没有 jar 字段。直接比会把每一站都报成 jar 变更（假阳性）。
                 * 两边都归一成“有效 jar”：站点 jar → 包顶层 spider。
                 */
                String oldJar = o.optString("jar", "");
                String newJar = n.optString("jar", "");
                if (newJar.isEmpty()) newJar = fresh.optString("spider", "");
                if (oldJar.isEmpty()) oldJar = old.optString("spider", "");
                if (!oldJar.equals(newJar)) {
                    putChange(jarChanges, e.getKey(), oldJar, newJar);
                }
            }
            for (String k : a.keySet()) {
                if (!b.containsKey(k)) removed++;
            }
            /*
             * 只比上游的 spider 字段。spiderJvm 是 JVM 导入时写的本地转换产物
             * （file:/.../converted/...），拿它跟上游比必然"变更"，是假阳性。
             */
            String oldSpider = checkPack != null
                    ? checkPack.optString("spider", "")
                    : old.optString("spider", "");
            String newSpider = fresh.optString("spider", "");
            boolean spiderChanged = !oldSpider.equals(newSpider);
            boolean tablesChanged = false;
            if (checkPack != null) {
                JSONObject pt = checkPack.optJSONObject("tables");
                for (String table : CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                    JSONArray oa = pt == null ? null : pt.optJSONArray(table);
                    JSONArray na = fresh.optJSONArray(table);
                    String os = oa == null ? "[]" : oa.toString();
                    String ns = na == null ? "[]" : na.toString();
                    if (!os.equals(ns)) {
                        tablesChanged = true;
                        break;
                    }
                }
            }
            boolean update = added > 0 || removed > 0 || extChanges.length() > 0
                    || apiChanges.length() > 0 || jarChanges.length() > 0
                    || spiderChanged || tablesChanged;
            out.put("ok", true)
                    .put("updateAvailable", update)
                    .put("pack", checkPack != null ? checkPackId : "")
                    .put("tablesChanged", tablesChanged)
                    .put("added", added)
                    .put("removed", removed)
                    .put("extChanges", extChanges)
                    .put("apiChanges", apiChanges)
                    .put("jarChanges", jarChanges)
                    .put("spiderChanged", spiderChanged)
                    .put("oldSites", a.size())
                    .put("newSites", b.size());
            saveSourceCheck(out);
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("msg", "检查失败：" + t);
            } catch (Throwable ignored) {
            }
            saveSourceCheck(out);
        }
        return out.toString();
    }

    private static void putChange(JSONArray arr, String key, String before, String after) {
        try {
            if (arr.length() >= 20) return;
            arr.put(new JSONObject()
                    .put("key", key)
                    .put("before", cut(before, 240))
                    .put("after", cut(after, 240)));
        } catch (Throwable ignored) {
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String normExt(Object v) {
        if (v == null || v == JSONObject.NULL) return "";
        if (v instanceof JSONObject) return ((JSONObject) v).toString();
        if (v instanceof JSONArray) return ((JSONArray) v).toString();
        return String.valueOf(v);
    }

    /**
     * ext 比对前把相对路径解析成绝对 URL。
     *
     * 导入期会把 `./js/x.js` 解析成 `http://源站/js/x.js` 再落盘；上游配置里
     * 仍是相对写法。直接字符串比对会每次检查都报"ext 变化"（2026-12-03 实测）。
     */
    private static Object normalizeExtValue(Object v, String base) {
        if (v instanceof String) {
            String s = (String) v;
            if (base != null && !base.isEmpty()
                    && (s.startsWith("./") || s.startsWith("/"))) {
                try {
                    // URI.resolve 会处理 ./ 与 ../；URL 不会，会留下 /./ 造成假变更
                    return new java.net.URI(base).resolve(s).normalize().toString();
                } catch (Throwable ignored) {
                    return s;
                }
            }
            return s;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            JSONArray out = new JSONArray();
            for (int i = 0; i < a.length(); i++) out.put(normalizeExtValue(a.opt(i), base));
            return out;
        }
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            JSONObject out = new JSONObject();
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                try {
                    out.put(k, normalizeExtValue(o.opt(k), base));
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
        return v == null ? "" : v;
    }

    private static Map<String, JSONObject> sitesByKey(JSONObject cfg) {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        JSONArray sites = cfg.optJSONArray("sites");
        if (sites == null) return out;
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String k = s.optString("key", "").trim();
            if (k.isEmpty()) k = s.optString("name", "") + "|" + s.optString("api", "");
            out.put(k, s);
        }
        return out;
    }

    private static void saveSourceCheck(JSONObject out) {
        LAST_SOURCE_CHECK = out;
        try {
            core.DataPaths.write(SOURCE_CHECK_FILE, out.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 定时检查源更新（默认关闭，policy: {@code sourceAutoCheck:{enabled,intervalHours}}）。
     *
     * <p>只检查、不自动应用：自动替换会冲掉本地多实例与手动改过的 ext，
     * 因此默认只把结果写进 source-check.json，前端据此提示。
     */
    private static void startSourceCheckScheduler() {
        if (!core.Jars.isJvmHost()) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(90_000L);
            } catch (InterruptedException e) {
                return;
            }
            while (true) {
                try {
                    JSONObject sc = loadPolicy().optJSONObject("sourceAutoCheck");
                    if (sc != null && sc.optBoolean("enabled", false)) {
                        int hours = Math.max(1, Math.min(24 * 30, sc.optInt("intervalHours", 24)));
                        JSONObject last = LAST_SOURCE_CHECK;
                        if (last == null) {
                            try {
                                String s = core.DataPaths.read(SOURCE_CHECK_FILE);
                                if (s != null && !s.trim().isEmpty()) last = new JSONObject(s);
                            } catch (Throwable ignored) {
                            }
                        }
                        long at = last == null ? 0 : last.optLong("checkedAt", 0);
                        if (System.currentTimeMillis() - at >= hours * 3600_000L) {
                            sourceCheckUpdateJson();
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(30 * 60_000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "meow-source-check");
        t.setDaemon(true);
        t.start();
    }

    /** 排序权重：越可能"被出站拦"越靠前。 */
    private static int rankEgressKind(String kind) {
        switch (kind) {
            case "timeout": return 0;
            case "dns": return 1;
            case "unreachable": return 2;
            case "refused": return 3;
            case "tls": return 4;
            case "socket": return 5;
            case "other": return 6;
            default: return 7;   // ok
        }
    }

    /**
     * POST /api/egress/scan：逐站触发 home（可选 detail），同时观测本进程出站连接。
     *
     * <p>与 audit 的分工：audit 是"配置里写了什么"的秒级探活；scan 是"站点实际
     * 会连什么"的抽样，慢且只承诺端口并集。默认只跑 home；detail 需要先从 home
     * 结果里取第一条 vod_id。play 不放进来：解析慢、且容易触发源站风控。
     */
    private static String egressScanJson(String body) {
        JSONObject out = new JSONObject();
        java.util.concurrent.ExecutorService obsPool = null;
        try {
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            JSONArray actionArr = in.optJSONArray("actions");
            boolean deep = false;
            if (actionArr != null) {
                for (int i = 0; i < actionArr.length(); i++) {
                    if ("detail".equals(actionArr.optString(i, ""))) deep = true;
                }
            }
            int limit = Math.max(1, Math.min(80, in.optInt("limit", 40)));
            long perSite = Math.max(2000L, Math.min(20_000L, in.optLong("timeoutMs", 8_000L)));
            java.util.List<String> keys = implementedSiteKeys();
            if (keys.size() > limit) keys = keys.subList(0, limit);
            boolean observe = in.optBoolean("observe", true) && core.EgressObserver.available();
            java.util.concurrent.Future<JSONObject> obsFuture = null;
            if (observe) {
                obsPool = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "meow-egress-observe");
                    t.setDaemon(true);
                    return t;
                });
                long window = Math.min(15_000L, Math.max(2_000L, perSite * Math.max(1, keys.size() / 4) + 1_500L));
                obsFuture = obsPool.submit(() -> core.EgressObserver.observe(window));
            }
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "meow-egress-scan");
                t.setDaemon(true);
                return t;
            });
            JSONArray sites = new JSONArray();
            java.util.List<java.util.concurrent.Future<JSONObject>> fs = new java.util.ArrayList<>();
            try {
                for (String k : keys) {
                    final String key = k;
                    final boolean d = deep;
                    fs.add(pool.submit(() -> scanOneSite(key, d, perSite)));
                }
                for (java.util.concurrent.Future<JSONObject> f : fs) {
                    try {
                        sites.put(f.get(perSite + 3_000L, TimeUnit.MILLISECONDS));
                    } catch (Throwable t) {
                        /* 单站超时：不拖垮整轮 */
                    }
                }
            } finally {
                pool.shutdownNow();
            }
            int ok = 0;
            for (int i = 0; i < sites.length(); i++) {
                if (sites.optJSONObject(i) != null && sites.optJSONObject(i).optBoolean("ok", false)) ok++;
            }
            JSONObject obs = null;
            if (obsFuture != null) {
                try {
                    obs = obsFuture.get(18, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
            out.put("ok", true)
                    .put("generatedAt", System.currentTimeMillis())
                    .put("total", sites.length())
                    .put("okCount", ok)
                    .put("deep", deep)
                    .put("observeAvailable", core.EgressObserver.available())
                    .put("sites", sites)
                    .put("observed", obs == null ? new JSONArray() : obs.optJSONArray("endpoints"));
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("msg", "扫描失败：" + t);
            } catch (Throwable ignored) {
            }
        } finally {
            if (obsPool != null) obsPool.shutdownNow();
        }
        return out.toString();
    }

    /**
     * 单站扫描：home →（可选）detail。
     *
     * <p>用 {@link core.MemoryExchange} 走内部 dispatch，不经过真实网络和鉴权；
     * 站点 key 里的 {@code #} 是 URI fragment 分隔符，必须编码成 %23，
     * 否则多实例（AppQi#2）会被截成 AppQi。
     */
    private static JSONObject scanOneSite(String key, boolean deep, long timeoutMs) {
        JSONObject out = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            out.put("key", key).put("ok", false).put("count", 0).put("detail", 0);
            String path = "/api/" + key.replace("#", "%23") + "/home";
            core.MemoryExchange home = new core.MemoryExchange(path, "GET", null);
            handleInner(home);
            JSONObject hj = home.responseJson();
            int count = 0;
            String id = "";
            if (hj != null) {
                JSONArray list = hj.optJSONArray("list");
                if (list != null) {
                    count = list.length();
                    if (count > 0) {
                        JSONObject first = list.optJSONObject(0);
                        if (first != null) id = first.optString("vod_id", "");
                    }
                }
            }
            out.put("count", count);
            if (home.responseCode() >= 400 || hj == null) {
                out.put("error", cut(home.responseText(), 160));
            }
            if (deep && !id.isEmpty()) {
                core.MemoryExchange detail = new core.MemoryExchange(
                        "/api/" + key.replace("#", "%23") + "/detail", "POST",
                        new JSONObject().put("id", id).toString());
                handleInner(detail);
                JSONObject dj = detail.responseJson();
                if (dj != null) {
                    JSONArray list = dj.optJSONArray("list");
                    out.put("detail", list == null ? 0 : list.length());
                }
            }
            out.put("ok", count > 0 || out.optInt("detail", 0) > 0);
        } catch (Throwable t) {
            try {
                out.put("error", cut(String.valueOf(t), 160));
            } catch (Throwable ignored) {
            }
        }
        try {
            out.put("ms", System.currentTimeMillis() - t0);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject probeEgressTarget(JSONObject t) throws Exception {
        String host = t.optString("host", "");
        int port = t.optInt("port", 0);
        long t0 = System.currentTimeMillis();
        String kind = "ok";
        String detail = "";
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(host, port), 2000);
        } catch (Throwable e) {
            kind = core.EgressStats.classify(e);
            String m = e.getMessage();
            detail = e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + m);
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
        JSONObject out = new JSONObject(t.toString())
                .put("ok", "ok".equals(kind))
                .put("kind", kind)
                .put("ms", System.currentTimeMillis() - t0);
        if (!detail.isEmpty()) out.put("detail", detail);
        return out;
    }

    private static void handleLives(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod() == null ? "" : ex.getRequestMethod().toUpperCase();
        if ("GET".equals(method) || "HEAD".equals(method)) {
            JSONArray lives = livesWithBuiltin();
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("lives", lives)
                    // 内置源是"表为空时才给的默认值"，前端据此标出来，
                    // 让用户知道它可以删、删了就不会再来
                    // 还没被删的内置源 URL 列表（前端据此给设置页条目打「内置」标签）。
                    // ★ 以前是 boolean（"内置源是否生效"）；内置源有两条之后
                    //   必须逐条表达，否则删了一条就分不清剩下那条还算不算内置
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        String url = in.optString("url", "").trim();
        JSONArray lives = new JSONArray(tableOrEmpty(loadConfigSites(), "lives").toString());

        if ("DELETE".equals(method)) {
            if (url.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
                return;
            }
            /*
             * 删内置源：它是"表里没有时补的默认项"，本来可能就不在表里。
             * 用逐条禁用标记把它关掉 —— 否则用户删完，下次进来表里没有，
             * 默认值又被端上来，等于删不掉。
             *
             * 内置源有两条（Guovin / iptv-org），**必须逐条记**：
             * 用户可能只不想要其中一条。
             */
            if (isBuiltinLiveUrl(url)) {
                boolean inTable = false;
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject l = lives.optJSONObject(i);
                    if (l != null && url.equals(l.optString("url", "").trim())) inTable = true;
                }
                if (!inTable) {
                    JSONObject saved = loadConfigSites();
                    JSONArray off = new JSONArray();
                    for (String u : disabledBuiltin()) off.put(u);
                    off.put(url);
                    saved.put("builtinLiveOff", off);
                    if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                        sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                        return;
                    }
                    invalidateConfigTables();
                    sendJson(ex, 200, new JSONObject().put("ok", true).put("removed", 1)
                            .put("lives", livesWithBuiltin()).toString());
                    return;
                }
            }
            JSONArray next = new JSONArray();
            int removed = 0;
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l != null && url.equals(l.optString("url", "").trim())) {
                    removed++;
                    continue;
                }
                if (l != null) next.put(l);
            }
            if (removed == 0) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
                return;
            }
            /*
             * 删的是内置源时，同时写逐条禁用标记。
             * 不写的话：表里那条没了 → 表可能变空 → 下次读表时空表又补默认值
             * → 用户发现"删了又回来了"。
             */
            boolean removedBuiltin = isBuiltinLiveUrl(url);
            if (!saveLives(next, removedBuiltin ? url : null)) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true).put("removed", removed)
                    .put("lives", livesWithBuiltin()).toString());
            return;
        }

        if (!"POST".equals(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"GET/POST/DELETE only\"}");
            return;
        }

        /*
         * 恢复内置源：清掉逐条禁用标记，让被删的内置源重新补回列表。
         *
         * 为什么需要：内置源可以逐条删，但删掉后想找回只能手动输地址 ——
         * 而且手动加回来的不再算「内置」（`builtinLiveOff` 仍记着它）。
         * 这个分支就是"删错了能撤回"，用户不用记那些 CDN 地址。
         */
        if (in.optBoolean("resetBuiltin", false)) {
            JSONObject saved = loadConfigSites();
            saved.remove("builtinLiveOff");
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            invalidateConfigTables();
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("lives", livesWithBuiltin())
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }

        // 同 url 已存在：只更新名字，不重复加（重复条目会让直播页列出两个一样的源）
        for (int i = 0; i < lives.length(); i++) {
            JSONObject l = lives.optJSONObject(i);
            if (l == null) continue;
            if (!url.equals(l.optString("url", "").trim())) continue;
            String nm = in.optString("name", "").trim();
            if (!nm.isEmpty()) l.put("name", nm);
            if (!saveLives(lives, null)) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true).put("duplicate", true)
                    .put("lives", livesWithBuiltin())
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        JSONObject verifyInfo = null;
        if (in.optBoolean("verify", false)) {
            verifyInfo = new JSONObject(livePlaylist(new JSONObject().put("url", url).toString()));
            int got = verifyInfo.optInt("channels", 0);
            if (!verifyInfo.optBoolean("ok", false) || got <= 0) {
                sendJson(ex, 200, new JSONObject()
                        .put("ok", false)
                        .put("verified", false)
                        .put("msg", verifyInfo.optString("msg", "列表里没有解析出频道"))
                        .toString());
                return;
            }
        }

        JSONObject entry = new JSONObject().put("url", url);
        String name = in.optString("name", "").trim();
        if (name.isEmpty()) name = hostNameOf(url);
        entry.put("name", name.isEmpty() ? ("直播源 " + (lives.length() + 1)) : name);
        lives.put(entry);
        if (!saveLives(lives, null)) {
            sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
            return;
        }
        /*
         * ★ 必须回 livesWithBuiltin() 而不是 lives。
         *
         *   `lives` 只是**存储表**：内置源是"表里没有时补的默认项"，根本不在表里
         *   （用户删过才会留禁用标记）。早期这里回 raw lives，设置页加完一条
         *   自定义源就把两条内置源从列表里抹掉了 —— 后端数据没丢，但用户看到
         *   "内置的不显示了"，以为被覆盖。GET 一直是合并过的，所以只有 POST 后
         *   这一瞬间错位（2026-11-10 用户截图报障）。
         */
        JSONObject okOut = new JSONObject().put("ok", true).put("lives", livesWithBuiltin())
                .put("builtin", builtinLiveUrls());
        if (verifyInfo != null) {
            okOut.put("verified", true).put("channels", verifyInfo.optInt("channels", 0));
        }
        sendJson(ex, 200, okOut.toString());
    }

    /**
     * 写 lives 表并让 5 秒配置快照失效。只改这一个表，其余原样保留。
     *
     * @param disableBuiltinUrl 删的正好是某条内置源时传它的 url（记进逐条禁用
     *                          列表）；否则 null。内置源有两条，不能用一个
     *                          boolean 表示"全关"
     */
    private static boolean saveLives(JSONArray lives, String disableBuiltinUrl) {
        try {
            synchronized (IMPORT_LOCK) {
                JSONObject saved = loadConfigSites();
                /*
                 * 落盘前清掉空 URL 条目：列表已经不显示它们了（见 livesWithBuiltin），
                 * 留在文件里只会让用户下次导入/换端时又看到一条空白源。
                 */
                JSONArray clean = new JSONArray();
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject l = lives.optJSONObject(i);
                    if (l == null) continue;
                    if (l.optString("url", "").trim().isEmpty()) continue;
                    clean.put(l);
                }
                saved.put("lives", clean);
                if (disableBuiltinUrl != null && !disableBuiltinUrl.isEmpty()) {
                    JSONArray off = new JSONArray();
                    for (String u : disabledBuiltin()) off.put(u);
                    if (!disabledBuiltin().contains(disableBuiltinUrl)) off.put(disableBuiltinUrl);
                    saved.put("builtinLiveOff", off);
                }
                if (!core.DataPaths.write("config.sites.json", saved.toString())) return false;
                invalidateConfigTables();
            }
            return true;
        } catch (Throwable t) {
            System.out.println("[lives] save failed: " + t);
            return false;
        }
    }

    /** 从 URL 里取主机名，给没填名字的源当默认显示名。 */
    private static String hostNameOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 解析 IPTV 播放列表。
     *
     * <p>两种格式都存在，必须都认：
     * <pre>
     * #EXTM3U
     * #EXTINF:-1 tvg-name="CCTV1" group-title="央视",CCTV-1
     * http://x/live.m3u8
     *
     * 央视,#genre#
     * CCTV1,http://x/live.m3u8
     * </pre>
     *
     * <p>txt 那种"分组名,#genre#"是行业事实标准写法，M3U 的 `group-title` 是可选的——
     * 没有分组信息的频道统一落到「未分组」，不要丢。
     *
     * <p>播放列表可能放在局域网（自建 IPTV hub），所以走**宽松档** SSRF：
     * 只拒回环与链路本地，和媒体代理一致。
     */
    private static String livePlaylist(String body) {
        JSONObject out = new JSONObject();
        String url = "";
        try {
            JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            url = req.optString("url", "");
            if (url.isEmpty()) {
                out.put("ok", false).put("msg", "url required");
                return out.toString();
            }
            if (!core.UrlSafety.isSafeMediaUrl(url)) {
                out.put("ok", false).put("msg", "url not allowed");
                return out.toString();
            }
            String text;
            // 源的"新鲜度"：GitHub Pages 会给 Last-Modified，前端据此显示
            // 「更新于 X 天前」—— 实测 Guovin 那条停在 10-12（25 天前），
            // 这是死链率高的直接原因，必须在界面上能看见
            String lastModified = null;
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setConnectTimeout(8_000);
                c.setReadTimeout(20_000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) {
                    out.put("ok", false).put("msg", "HTTP " + code);
                    return out.toString();
                }
                lastModified = c.getHeaderField("Last-Modified");
                text = read(c.getInputStream());
            } finally {
                c.disconnect();
            }
            JSONArray groups = parsePlaylist(text);
            int channels = 0;
            for (int i = 0; i < groups.length(); i++) {
                channels += groups.optJSONObject(i).optJSONArray("channels").length();
            }
            out.put("ok", true).put("groups", groups).put("channels", channels);
            if (lastModified != null && !lastModified.trim().isEmpty()) {
                out.put("updated", lastModified);
            }
            return out.toString();
        } catch (Throwable t) {
            /*
             * 失败原因要能直接指导用户：原来只回 "parse failed: <异常>"，
             * 用户分不清是源站挂了还是本机防火墙拦了出站（2026-12-03 飞牛论坛）。
             */
            String kind = core.EgressStats.classify(t);
            String[] hp = core.EgressStats.hostPort(url);
            String where = hp == null ? "" : "（" + hp[0] + ":" + hp[1] + "）";
            String msg;
            switch (kind) {
                case "timeout":
                    msg = "连接源站超时" + where
                            + "：若部署机（如飞牛）防火墙限制出站，请放行该端口后重试";
                    break;
                case "refused":
                    msg = "源站端口拒绝连接" + where + "：源站服务未启动或已下线";
                    break;
                case "dns":
                    msg = "源站域名解析失败" + where;
                    break;
                default:
                    msg = "连接源站失败" + where + "：" + t.getClass().getSimpleName();
                    break;
            }
            core.EgressStats.recordFromUrl(url, t, "直播");
            try {
                out.put("ok", false).put("msg", msg);
            } catch (Exception ignored) {
            }
            return out.toString();
        }
    }

    private static JSONArray parsePlaylist(String text) {
        JSONArray groups = new JSONArray();
        JSONObject byName = new JSONObject(); // group -> JSONObject（保存插入顺序靠数组）
        List<String> order = new ArrayList<>();
        String pendingName = null;
        String pendingGroup = null;
        try {
            // BOM / CRLF 都要吃掉，否则第一行 #EXTM3U 判断会失败。
            // 这里用 char 码点而不是转义：写转义时被工具链吃过一次，直接变成
            // 真控制字符写进字符串字面量，编译器只报"未结束的字符串文字"。
            String lf = String.valueOf((char) 10);
            String t = text.replace(String.valueOf((char) 0xFEFF), "")
                    .replace(String.valueOf((char) 13) + lf, lf)
                    .replace(String.valueOf((char) 13), lf);
            for (String rawLine : t.split(lf)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#EXTM3U")) continue;
                if (line.startsWith("#EXTINF")) {
                    pendingName = afterLastComma(line);
                    pendingGroup = attrOf(line, "group-title");
                    continue;
                }
                if (line.startsWith("#")) continue;
                if (line.endsWith(",#genre#")) {
                    // txt 格式的分组分隔行
                    pendingGroup = line.substring(0, line.length() - 8).trim();
                    continue;
                }
                int comma = line.indexOf(',');
                String channelName = pendingName;
                String channelUrl = line;
                if (channelName == null) {
                    // txt：`频道名,地址`；没有逗号就整行当地址
                    if (comma > 0 && !line.startsWith("http")) {
                        channelName = line.substring(0, comma).trim();
                        channelUrl = line.substring(comma + 1).trim();
                    } else {
                        channelName = "频道 " + (order.size() + 1);
                    }
                }
                if (!channelUrl.startsWith("http")) continue;
                String g = pendingGroup == null || pendingGroup.isEmpty() ? "未分组" : pendingGroup;
                /*
                 * 跳过源的元数据分组。
                 *
                 * Guovin 那类自动更新的列表会在最前面塞一个
                 * `group-title="🕘️更新时间"` + 一个时间戳"频道"，用户进直播页
                 * 默认选中的就是它 —— 右边显示一串 2026-10-12 11:25:50，
                 * 看着像坏了。它不是频道，只是列表的生成时间。
                 */
                if (isMetadataGroup(g)) {
                    pendingName = null;
                    continue;
                }
                JSONObject group = byName.optJSONObject(g);
                if (group == null) {
                    group = new JSONObject();
                    group.put("group", g);
                    group.put("channels", new JSONArray());
                    byName.put(g, group);
                    order.add(g);
                }
                group.getJSONArray("channels").put(new JSONObject()
                        .put("name", channelName == null ? "" : channelName)
                        .put("urls", new JSONArray().put(channelUrl)));
                pendingName = null;
            }
            for (String g : order) groups.put(byName.getJSONObject(g));
        } catch (Exception ignored) {
        }
        return groups;
    }

    /**
     * 这个分组名是不是"源的元数据"而不是真频道组。
     *
     * <p>只认两种明确写法（更新时间 / 更新日期），不做模糊匹配：真实频道组
     * 叫这些名字的概率极低，而误删一整个组比多显示一个时间戳更糟。
     */
    private static boolean isMetadataGroup(String g) {
        return g != null && (g.contains("更新时间") || g.contains("更新日期"));
    }

    private static String afterLastComma(String line) {
        int i = line.lastIndexOf(',');
        return i >= 0 && i < line.length() - 1 ? line.substring(i + 1).trim() : null;
    }

    private static String attrOf(String line, String key) {
        String needle = key + "=\"";
        int i = line.indexOf(needle);
        if (i < 0) return null;
        int start = i + needle.length();
        int end = line.indexOf('"', start);
        return end > start ? line.substring(start, end) : null;
    }

    // ---------------------------------------------------------------- 配置表消费

    /** config.sites.json 的短缓存：媒体代理每个分片都会查表，不能每次都读盘。 */
    private static volatile JSONObject CFG_SNAPSHOT = null;
    private static volatile long CFG_SNAPSHOT_AT = 0;

    private static JSONObject configTables() {
        long now = System.currentTimeMillis();
        JSONObject snap = CFG_SNAPSHOT;
        if (snap != null && now - CFG_SNAPSHOT_AT < 5000) return snap;
        snap = loadConfigSites();
        CFG_SNAPSHOT = snap;
        CFG_SNAPSHOT_AT = now;
        return snap;
    }

    private static void invalidateConfigTables() {
        CFG_SNAPSHOT = null;
        CFG_SNAPSHOT_AT = 0;
    }

    /**
     * 取“当前站点所属包”的表。
     *
     * <p>严格隔离：站点属于追加包 P 时只看 P 的快照；P 没带这张表就返回空，
     * **不回退基础包的表**——否则单包时没有的行为会在合并后冒出来，破坏
     * “独立能用 → 合并后仍一样”的承诺。基础包站点（无 _pack）才用顶层表。
     */
    /**
     * 站点 → 所属包。
     *
     * <p>先按**运行时站点键**精确查（`AppRJ#2` 这种多实例键才是 SITE_PACK
     * 里登记的那一项），查不到再剥掉 `#n` 按类名回退。原来只剥后查，
     * 追加包里与基础包同类的站点会全部落回基础包的表——实测 B 包的
     * `AppRJ#2` 解析用了基础包的 parses。
     */
    private static String packOf(String site) {
        String s = site == null ? "" : site;
        String pack = SITE_PACK.getOrDefault(s, "");
        if (!pack.isEmpty()) return pack;
        String base = s;
        int h = base.indexOf('#');
        if (h > 0) base = base.substring(0, h);
        return base.isEmpty() ? "" : SITE_PACK.getOrDefault(base, "");
    }

    private static JSONArray tableForSite(String site, String name) {
        String pack = packOf(site);
        if (!pack.isEmpty()) {
            JSONObject packs = configTables().optJSONObject("_packs");
            JSONObject p = packs == null ? null : packs.optJSONObject(pack);
            JSONObject tables = p == null ? null : p.optJSONObject("tables");
            JSONArray arr = tables == null ? null : tables.optJSONArray(name);
            return arr == null ? new JSONArray() : arr;
        }
        return tableOrEmpty(configTables(), name);
    }

    /**
     * `headers` 表：全局默认请求头。
     *
     * <p>只在调用方没给的时候兜底——spider 自己带的 Referer/UA 永远优先，
     * 否则会把"某站点专用头"套到别的站点上。
     */
    private static String defaultHeader(String key) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "headers");
        String want = key.toLowerCase();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.toLowerCase().equals(want)) return o.optString(k, "");
            }
        }
        return "";
    }

    /**
     * `hosts` 表：`"example.com=1.2.3.4"` 形式的域名覆盖。
     *
     * <p>只在 **http** 上生效。https 换 IP 会让 SNI 对不上，多数 CDN 直接
     * 421/SSL 错误——这条我们在 safeDns 上已经踩过一次，不再犯第二次。
     *
     * @return {@code [重写后的 URL, 原 Host 头]}，未命中返回 null
     */
    private static String[] tableHostOverride(URL u) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "hosts");
        String host = u.getHost();
        for (int i = 0; i < rows.length(); i++) {
            String row = rows.optString(i, "").trim();
            int eq = row.indexOf('=');
            if (eq <= 0) continue;
            String from = row.substring(0, eq).trim();
            String to = row.substring(eq + 1).trim();
            if (from.isEmpty() || to.isEmpty()) continue;
            if (from.equalsIgnoreCase(host)) {
                String rewritten = u.toString().replaceFirst(
                        "(?i)^(https?://)" + java.util.regex.Pattern.quote(host), "$1" + to);
                return new String[]{rewritten, from};
            }
            // 反向命中：入口已经改写成 IP 之后，后续每一跳拿到的 host 是 IP，
            // 这时仍要把原始域名补回 Host 头，否则虚拟主机/防盗链会拒。
            if (to.equalsIgnoreCase(host)) return new String[]{u.toString(), from};
        }
        return null;
    }

    /** ads 过滤开关：policy.filterAds，默认关（理由见调用点注释）。 */
    private static boolean filterAdsEnabled() {
        try {
            return loadPolicy().optBoolean("filterAds", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 该 URL 的主机是否命中 `ads` 表。
     *
     * <p>匹配照抄上游 `Util.containOrMatch`：配置项可以是普通子串（域名），
     * 也可以写成 `/正则/`。正则编译失败时退化成子串比较——配置里一个坏正则
     * 不该让整条流被静默丢掉。
     */
    private static boolean isAdHost(String url) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "ads");
        if (rows.length() == 0) return false;
        String host;
        try {
            host = new URL(url).getHost();
        } catch (Exception e) {
            return false;
        }
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase();
        for (int i = 0; i < rows.length(); i++) {
            String rule = rows.optString(i, "").trim();
            if (rule.isEmpty()) continue;
            if (rule.length() > 2 && rule.startsWith("/") && rule.endsWith("/")) {
                try {
                    if (java.util.regex.Pattern.compile(rule.substring(1, rule.length() - 1))
                            .matcher(host).find()) return true;
                } catch (Exception ignore) {
                    if (h.contains(rule.toLowerCase())) return true;
                }
            } else if (h.contains(rule.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- rules 表

    /**
     * `rules` 表的一条。字段照抄 Fongmi 的 {@code bean.Rule}：
     * {@code hosts / regex / exclude / script / click}。
     *
     * <p>上游拿它喂 WebView 嗅探器（{@code Sniffer.getRule}）：按 host 选规则，
     * 再用 regex/exclude 判断某个 URL 值不值得拦。我们是 JVM，没有嗅探器，
     * 但**这套规则用来判断"这个地址像不像播放地址"完全够用**——
     * 正好补 type 0 页面嗅探的短板：现在三档正则会把广告 CDN 也当成候选。
     */
    private static final class SniffRule {
        String name = "";
        List<String> hosts = new ArrayList<>();
        List<String> regex = new ArrayList<>();
        List<String> exclude = new ArrayList<>();
        /** click 里的 URL 模板：命中后取真实地址（上游用它拼二次跳转） */
        List<String> click = new ArrayList<>();
    }

    /** 读 rules 表；坏 JSON / 缺字段都退化成空列表。 */
    private static List<SniffRule> loadRules() {
        List<SniffRule> out = new ArrayList<>();
        JSONArray arr = tableForSite(core.SiteCtx.site(), "rules");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            SniffRule r = new SniffRule();
            r.name = o.optString("name", "");
            JSONArray h = o.optJSONArray("hosts");
            if (h != null) for (int j = 0; j < h.length(); j++) r.hosts.add(h.optString(j, ""));
            JSONArray rx = o.optJSONArray("regex");
            if (rx != null) for (int j = 0; j < rx.length(); j++) r.regex.add(rx.optString(j, ""));
            JSONArray ex = o.optJSONArray("exclude");
            if (ex != null) for (int j = 0; j < ex.length(); j++) r.exclude.add(ex.optString(j, ""));
            JSONArray ck = o.optJSONArray("click");
            if (ck != null) for (int j = 0; j < ck.length(); j++) r.click.add(ck.optString(j, ""));
            out.add(r);
        }
        return out;
    }

    /**
     * 按 URL 找命中的规则。语义照抄 {@code Sniffer.getRule}：
     * 同时拿"页面 host"和"url 查询参数里的 host"去比，
     * **第一个命中的规则生效**（顺序有意义，配置里靠前的优先）。
     */
    private static SniffRule ruleFor(String pageUrl, String mediaUrl) {
        List<SniffRule> rules = loadRules();
        if (rules.isEmpty()) return null;
        String hosts;
        try {
            String a = new URL(pageUrl).getHost();
            String b = "";
            try {
                String q = new URL(pageUrl).getQuery();
                if (q != null) {
                    for (String kv : q.split("&")) {
                        if (kv.startsWith("url=") || kv.startsWith("v=")) {
                            b = new URL(URLDecoder.decode(kv.substring(kv.indexOf('=') + 1),
                                    StandardCharsets.UTF_8.name())).getHost();
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
                /* 查询参数里没有可解析的 url 就只比页面 host */
            }
            hosts = (a == null ? "" : a) + "," + (b == null ? "" : b);
        } catch (Exception e) {
            return null;
        }
        String h = hosts.toLowerCase();
        for (SniffRule r : rules) {
            for (String want : r.hosts) {
                if (want == null || want.isEmpty()) continue;
                if (matchHost(h, want)) return r;
            }
        }
        return null;
    }

    /** 子串或 `/正则/`，与 `isAdHost` 同一套写法。 */
    private static boolean matchHost(String hostCsv, String want) {
        String w = want.trim();
        if (w.isEmpty()) return false;
        if (w.length() > 2 && w.startsWith("/") && w.endsWith("/")) {
            try {
                return java.util.regex.Pattern.compile(w.substring(1, w.length() - 1))
                        .matcher(hostCsv).find();
            } catch (Exception ignore) {
                return hostCsv.contains(w.toLowerCase());
            }
        }
        return hostCsv.contains(w.toLowerCase());
    }

    /**
     * 用 rules 给嗅探候选打分：命中规则且不在 exclude 里 → 接受；命中 exclude → 拒绝。
     *
     * <p>没有 rules 表时返回 null（表示"无意见"），调用方退回原来的三档逻辑——
     * 不能因为配置里没写 rules 就让页面嗅探整体失效。
     */
    private static Boolean ruleVerdict(String pageUrl, String mediaUrl) {
        try {
            SniffRule r = ruleFor(pageUrl, mediaUrl);
            if (r == null) return null;
            for (String ex : r.exclude) {
                if (ex == null || ex.isEmpty()) continue;
                if (mediaUrl.contains(ex)) return Boolean.FALSE;
            }
            for (String rx : r.regex) {
                if (rx == null || rx.isEmpty()) continue;
                if (mediaUrl.contains(rx)) return Boolean.TRUE;
            }
            // 命中 host 但没写 regex：上游此时仍会走默认 SNIFFER 正则，
            // 我们交给调用方的三档逻辑兜底，所以这里不确定
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- doh 表

    /**
     * `doh` 表：[{name, url, ips?}]。上游用它做安全 DNS 的服务商列表。
     *
     * <p>我们原来只认 policy.json 的 `safeDns` 开关 + 硬编码的公共 DoH 提供商，
     * 配置里给了 `doh` 表也不看。现在优先用配置里的第一个可用项——
     * 用户指定了 DoH 就说明他所在网络下公共 DoH 可能不通。
     */
    private static String dohProviderFromTable() {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "doh");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            String url = o.optString("url", "").trim();
            if (url.startsWith("http")) return url;
        }
        return "";
    }

    /** 对 http URL 应用 hosts 表；返回 {实际连接地址, 需要补的 Host 头}。 */
    private static String[] mapHost(String url) {        try {
            URL u = new URL(url);
            if (!"http".equalsIgnoreCase(u.getProtocol())) return new String[]{url, ""};
            String[] m = tableHostOverride(u);
            return m == null ? new String[]{url, ""} : m;
        } catch (Exception e) {
            return new String[]{url, ""};
        }
    }

    /** 哪些 api 形态属于"外部脚本运行时"。jar（csp_）不算。 */
    private static boolean isScriptApi(String api) {
        if (api == null || api.isEmpty()) return false;
        String a = api.toLowerCase();
        // 脚本地址常带版本参数（`drpy2.min.js?v=3`）：只看 endsWith 会漏。
        int q = a.indexOf('?');
        if (q > 0) a = a.substring(0, q);
        int h = a.indexOf('#');
        if (h > 0) a = a.substring(0, h);
        return a.endsWith(".js") || a.endsWith(".mjs")
                || a.startsWith("js:") || a.startsWith("node:")
                || a.endsWith(".py") || a.startsWith("py:")
                // Hentai-Park 源（drpy 内置 Park 引擎）：`park:<key>` 指源镜像上的 <key>.js
                || a.startsWith("park:")
                // HGhubX v1 源包（drpy 内置 HGhubX 引擎）：`hgx:<manifest.id>`
                || a.startsWith("hgx:")
                // HPP 插件（HGhub Plugin Protocol，drpy 内置 HPP 引擎）：`hpp:<meta.id>`
                || a.startsWith("hpp:")
                // 猫源（猫爪 / 猫影视 / xiugou-tv `.js.md5` Node 整包源）：`cat:node`
                || a.startsWith("cat:");
    }

    /**
     * 排序：jar 源在前，同类型内按健康分降序。
     *
     * <p>为什么 jar 必须硬优先（而不是交给健康分一起排）：
     * jar 源是本地代码直接发请求，延迟只由目标站决定（实测 0.2~3s）；
     * 脚本源要多跳一次运行时容器（我们 → 容器 → 目标站），容器一忙
     * 整段卡死。两者**延迟下限差一个数量级**，混排会让容器故障时
     * 快源也被压在几百个慢源后面 —— 实测 OECT 第一轮只 returned=45。
     *
     * <p>组内仍按健康分排，保持原语义。
     */
    /**
     * B 站分类衍生源（合集/明星MV/少儿/小学/初中/高中）。
     *
     * <p>它们每个源一次返回 20 条 UGC 短视频，而且通常最快返回。实测搜「复联五」
     * 时 6 个分类源先回来直接铺满 120 条，真正 CMS 正片只有 2 条，要等 done
     * 排序后才翻到最前。这里只把它们排到主源之后（不删），首屏先由正片源占住。
     */
    private static boolean isLowPriorityCategorySite(String site) {
        String api = API.get(site);
        return api != null && api.startsWith("csp_Bili");
    }

    private static java.util.List<String> sortJarFirstThenScore(java.util.List<String> targets) {
        java.util.List<String> sorted = routes.HealthRoutes.sortByScore(targets);
        java.util.List<String> primaryJars = new ArrayList<>(sorted.size());
        java.util.List<String> lowJars = new ArrayList<>();
        java.util.List<String> scripts = new ArrayList<>();
        for (String s : sorted) {
            if (isScriptApi(API.get(s))) scripts.add(s);
            else if (isLowPriorityCategorySite(s)) lowJars.add(s);
            else primaryJars.add(s);
        }
        primaryJars.addAll(lowJars);
        primaryJars.addAll(scripts);
        return primaryJars;
    }

    /**
     * 把动作转给外部脚本运行时（drpy）。
     *
     * <p>协议故意做成"和本站点分派同形"：`POST {runtime}/{site}/{action}`，
     * 请求体就是原来的 body，额外用头带脚本地址与 ext。这样运行时不需要
     * 反查我们的站点表，也不会把两边的配置语义绑死。
     *
     * <p>运行时地址从 `policy.json` 的 `jsRuntime` 读（默认空 = 未配置），
     * 与 `danmakuApi` 同一套思路：不内置端口，由部署方或插件注入。
     */
    /**
     * 这个失败是不是"运行时本身有问题"（而不是源站没内容）。
     *
     * <p>只有运行时故障才该累积熔断计数。源站返回空 list 是正常业务结果，
     * 计入熔断会让"某个冷门词搜不到"误伤整个运行时。
     *
     * <p>判据取 callScriptRuntime 抛出的几类特征串：连接被拒、读超时、
     * HTTP 5xx。这几类都能在它的错误分支里看到原文。
     */
    private static boolean looksLikeRuntimeFault(String out) {
        if (out == null) return true;
        String s = out;
        return s.contains("js runtime HTTP 5") || s.contains("js runtime HTTP 502")
                || s.contains("js runtime HTTP 503") || s.contains("js runtime HTTP 504")
                || s.contains("Connection refused") || s.contains("Read timed out")
                || s.contains("connect timed out") || s.contains("connect timed out")
                || s.contains("SocketTimeoutException");
    }

    /**
     * 脚本运行时的**熔断器**（不是"跳过源"，是"缩短超时"）。
     *
     * <p><b>为什么不跳过源</b>：跳过会让那批源在冷却期内彻底消失，
     * 容器恢复了也发现不了（表现是"配了 200 多个源却只有 10 个可用"）。
     * 熔断只压超时，源仍然参与每一轮搜索，恢复后的第一次调用就能自证可用。
     *
     * <p><b>为什么要熔断</b>：所有脚本源共享同一个运行时容器，属同一故障域。
     * 容器挂掉时逐个等 30 秒是纯浪费——12 个并发槽 × 30 秒预算只能试 12 个源，
     * jar 源全被饿死（实测 OECT 第二轮起 returned=0）。
     * 熔断期用 1 秒超时：同样的预算能试 360 个源，等于"快速失败"。
     *
     * <p>判据是**连续失败计数**（不按时间窗）：连续 3 次失败即熔断，
     * 任意一次成功立刻闭合。比"5 分钟冷却"更贴近真实状态。
     */
    private static final java.util.concurrent.atomic.AtomicInteger scriptRuntimeFails =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 恢复正常所需连续成功次数（与阈值对称，避免抖动）。 */
    private static final java.util.concurrent.atomic.AtomicInteger scriptRuntimeOks =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 正常超时：容器健康时多数源 1~2 秒返回，8 秒足够且不误杀。 */
    private static final int SCRIPT_RUNTIME_TIMEOUT_MS = 8_000;
    /**
     * "这个源上次卡过"时用的缩短超时。
     *
     * <p><b>为什么不是 1 秒</b>（2026-10-30 OECT 实测，试过 1 秒已回滚）：
     * drpy 源要多跳一层外部容器（我们 → Node → 目标站），处理一个源
     * 本身就要 2~6 秒。压到 1 秒等于**必然超时**，于是所有源一起失败、
     * `timedOut` 从 194 涨到 670、结果从 28 条掉到 0 条。
     *
     * <p>3 秒是"能跑完大部分失败路径、又比 8 秒省一半以上"的位置：
     * 连不上的站通常在 2~3 秒内就会报 ECONNREFUSED / ENOTFOUND，
     * 真正能出结果的源 1~2 秒就返回，两者都能落在这个窗口内。
     */
    private static final int SCRIPT_RUNTIME_FAST_TIMEOUT_MS = 3_000;
    /**
     * 连续失败多少次算熔断。
     *
     * <p><b>从 3 降到 1</b>（2026-10-30 修正）：所有脚本源共享同一个运行时容器，
     * 属同一故障域 —— 第一个源超时基本就说明容器不可用。等 3 次意味着
     * 白付 3 × 8 秒；改成 1 次后，第一轮首个超时就把后续源压到 1 秒快速试。
     *
     * <p>误判风险很低：容器健康时脚本源 1~2 秒返回，不会触发；
     * 且恢复走对称判据 —— 连续成功 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次才闭合
     * （见 recordScriptRuntime）。注意"熔断期间超时 1 秒"仍会真实调用容器，
     * 所以只要容器恢复，第一个 1 秒内返回的源就会开启恢复计数。
     */
    private static final int SCRIPT_RUNTIME_FAIL_THRESHOLD = 1;

    /** 熔断是否打开（打开 = 用 1 秒超时快速试）。 */
    private static boolean scriptRuntimeBreakerOpen() {
        return scriptRuntimeFails.get() >= SCRIPT_RUNTIME_FAIL_THRESHOLD;
    }

    /**
     * 运行时服务的健康状态缓存。
     *
     * <p><b>为什么不只看"熔断计数"</b>：熔断是按**调用失败**累加的，
     * 而"要不要提这一批源"是**提交前**的决定 —— 前者滞后一整轮。
     * 实测 OECT：226 个脚本源每轮各等 1~8 秒，光"证明容器坏了"就要
     * 十几秒，而这一轮的结果已经被拖垮了。
     *
     * <p>所以加一条**主动探测 + 短缓存**：每 {@value #RT_PROBE_TTL_MS} 毫秒
     * 最多探测一次 `/health`，探不通就把全部脚本源整类刨除本轮。
     * 探测本身有 800ms 上限，不会成为新的慢点。
     *
     * <p><b>为什么"整类刨除"是对的</b>：所有脚本源共用同一个容器，
     * 属同一故障域。容器挂了，226 个源一个都不可能成功 ——
     * 继续提交只是把并发槽一个个喂给 1~8 秒的超时。
     *
     * <p><b>恢复</b>：缓存到期的下一次探测只要通了就立刻放行，
     * 不需要人工介入，也不需要重启后端。
     */
    private static final java.util.concurrent.atomic.AtomicLong rtProbeAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile boolean rtHealthy = true;
    private static final long RT_PROBE_TTL_MS = 15_000L;

    /**
     * 探测运行时是否可用；结果缓存 15 秒。
     *
     * <p>失败只影响**本轮要不要提交脚本源**，不影响 jar 源 ——
     * 这正是 jar 优先之外的第二道保险：容器挂了，jar 源照样全跑。
     */
    private static boolean scriptRuntimeUsable() {
        long now = System.currentTimeMillis();
        long last = rtProbeAt.get();
        if (now - last < RT_PROBE_TTL_MS) return rtHealthy;
        if (!rtProbeAt.compareAndSet(last, now)) return rtHealthy;
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "");
        /*
         * 两条 `.js` 通道（TV 本机网关）：jsRuntime=QuickJS，drpyRuntimeAddr=Node。
         * "运行时可用"的判据必须是**至少一条通道活着** —— 只看 jsRuntime 时，
         * x86 TV（QuickJS 无 .so）即使 Node 正常也会把全部脚本源整类刨除，
         * 新增的 Node 通道等于白接。
         */
        String drpy = drpyRuntimeAddr();
        if (base.isEmpty() && drpy.isEmpty()) {
            // 没配运行时：不是"挂了"，而是这类源本来就不该提交
            rtHealthy = false;
            return false;
        }
        boolean ok = !base.isEmpty() && runtimeHealth(base);
        if (!ok && !drpy.isEmpty() && !sameRuntime(drpy, base)) ok = runtimeHealth(drpy);
        if (ok != rtHealthy) {
            core.LogBuffer.info("search", "运行时健康探测 " + (ok ? "恢复" : "失败")
                    + " → " + (ok ? "脚本源恢复参与" : "本轮起跳过全部脚本源"));
            System.err.println("[search] runtime probe " + (ok ? "UP" : "DOWN"));
        }
        if (ok && scriptRuntimeFails.get() > 0) {
            /*
             * 探活通过就把熔断计数清零（2026-11-27）。
             *
             * 为什么不能只靠"成功调用"闭合：熔断期间超时被压到
             * SCRIPT_RUNTIME_FAST_TIMEOUT_MS（3 秒），而冷启动 / 慢源在这个窗口里
             * 几乎不可能成功 → 计数永远回不到 0，整个脚本运行时被永久按"快失败"
             * 处理。实测 OECT 1.2.25：runtime py=yes、/health 正常，但所有
             * .js/.py 源一律超时，只有 jar 源出结果。运行时活着就该立刻闭合。
             */
            scriptRuntimeFails.set(0);
            scriptRuntimeOks.set(0);
            core.LogBuffer.info("search", "jsRuntime 探活通过 → 熔断复位");
        }
        rtHealthy = ok;
        return ok;
    }

    /**
     * 单次 `/health` 探活（1500ms，理由见 scriptRuntimeUsable 内的注释）。
     * 只给后台/提交前判活用，绝不在请求线程里同步等太久。
     */
    private static boolean runtimeHealth(String base) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection)
                    new java.net.URL(base.replaceAll("/$", "") + "/health").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            try {
                c.getInputStream().close();
            } catch (Throwable ignored) {
            }
            return code == 200;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * Node（drpy）引擎在不在：`park:` / `hgx:` 站只有它跑得了。
     *
     * <p>**不能拿 jsRuntime 糊过去**（2026-12-13 用户真机）：iOS 的 jsRuntime 指向
     * 端内 pyrt（19331），它只转发 `.js`、跑不了 Node 上的 park 引擎。要是把
     * "jsRuntime 活着"当成"Node 可用"，多仓探测就会把整仓 park 站判成能用，
     * 用户切过去才发现全废 —— 比现在报"0 站"更误导。
     *
     * <p>只认三条路：独立 `parkRuntimeAddr` / `drpyRuntimeAddr`（含 node 自己写的
     * `gateway/drpy-runtime.json`）/ 一个**自己声明不支持 py 的** jsRuntime（PC 与
     * Docker 的 jsRuntime 就是 drpy，`/health` 报 py:false）。
     */
    private static boolean nodeEngineUsable() {
        String park = parkRuntimeAddr();
        if (!park.isEmpty() && runtimeHealth(park)) return true;
        String drpy = drpyRuntimeAddr();
        if (!drpy.isEmpty() && runtimeHealth(drpy)) return true;
        String js = "";
        try {
            js = loadPolicy().optString("jsRuntime", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按没配处理 */
        }
        if (js.isEmpty() || isLocalQuickJsBase(js)) return false;
        // 报 py:true 的那个是 pyrt（它转发 .js，但没有 park 引擎）
        return runtimeHealth(js) && !runtimeSupportsPy();
    }

    /**
     * 当前运行时是否支持 .py（/health 的 caps.py）。
     *
     * <p>为什么需要：iOS 端内只有 drpy（只跑 .js）。用户配置里带 .py 源时，
     * 宿主会把 .py 的 api 也投给 jsRuntime —— drpy 当 JS 去解析，报的是
     * 语法错误（"Unexpected token" 一类），完全看不出"这个运行时没有 Python"。
     * /health 带 caps 后，这里先判一次，直接给准确原因。
     *
     * <p>老运行时没有 caps 字段：按"支持"处理，不改变既有行为。
     */
    private static final java.util.concurrent.atomic.AtomicLong rtCapAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile Object rtPyCap = null; // null=未知, Boolean
    private static final long RT_CAP_TTL_MS = 60_000L;
    // 独立 Python 引擎（pyRuntimeAddr → pyrt）的探测缓存：口径见 pyRuntimeUsable()
    private static final java.util.concurrent.atomic.AtomicLong rtPyUsableAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile Object rtPyUsable = null; // null=未知, Boolean

    private static boolean isPyApi(String api) {
        if (api == null) return false;
        String a = api.trim();
        return a.startsWith("py:") || a.endsWith(".py") || a.contains(".py?");
    }

    private static boolean runtimeSupportsPy() {
        long now = System.currentTimeMillis();
        long last = rtCapAt.get();
        if (now - last < RT_CAP_TTL_MS && rtPyCap != null) return (Boolean) rtPyCap;
        if (!rtCapAt.compareAndSet(last, now)) {
            return rtPyCap == null || (Boolean) rtPyCap;
        }
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "");
        if (base.isEmpty()) {
            rtPyCap = Boolean.FALSE;
            return false;
        }
        boolean py = true;
        boolean known = false;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(base.replaceAll("/$", "") + "/health").openConnection();
            // 与 scriptRuntimeUsable 同一口径：800ms 在弱 NAS 满载时会误判（见那里注释）
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                String body = read(c.getInputStream());
                try {
                    org.json.JSONObject o = new org.json.JSONObject(body);
                    if (o.has("py")) {
                        py = o.optBoolean("py", true);
                        known = true;
                    } else if ("meow-drpy".equals(o.optString("service", ""))) {
                        // 老版 drpy 没写 caps 字段：它是纯 JS 运行时，不能当成支持 .py
                        py = false;
                        known = true;
                    } else {
                        // 老运行时（pyrt / 第三方）没有 caps：视为支持，保持既有行为
                        py = true;
                        known = true;
                    }
                } catch (Throwable ignore) {
                    py = true;
                }
            }
        } catch (Throwable ignore) {
            // 探不到就当支持：让运行时用真实错误回答，不要在这里武断拒绝
            py = true;
        }
        rtPyCap = py;
        /*
         * ★ 探测失败/非 200 时不要把 true 缓存满 60 秒。
         *   踩过（2026-11-26 真机）：宿主启动时 drpy 还没监听，探活失败被缓存成
         *   “支持 .py”，于是设置页 `/api/runtime/status` 报 py=yes、.py 请求全
         *   打给只跑 JS 的 drpy。已知值才用长 TTL，未知值 3 秒后重探。
         */
        if (!known) rtCapAt.set(System.currentTimeMillis() - RT_CAP_TTL_MS + 3_000L);
        if (!py) {
            core.LogBuffer.info("search", "jsRuntime 不支持 .py（只跑 JS）→ .py 源将直接给出原因");
        }
        return py;
    }

    /**
     * 独立 Python 引擎（{@code pyRuntimeAddr} → pyrt）能不能跑 .py。
     *
     * <p><b>为什么必须有这个、不能只看 {@link #runtimeSupportsPy()}（2026-12-03
     * fpk 用户报障）</b>：分层后 policy 是两个键——{@code jsRuntime} 指向 drpy
     * （纯 JS，/health 报 py:false），{@code pyRuntimeAddr} 指向 pyrt（py:true）。
     * 多仓 hint 与「运行时」状态只调 runtimeSupportsPy 时，只要 jsRuntime 是
     * drpy 就会报「当前运行时只支持 js」，而 .py 执行路由（callScriptRuntime）
     * 早就支持 pyRuntimeAddr 直连 —— 执行层与提示层口径打架，用户明明能用
     * 110 个 py 站却被劝退（OECT fpk 实测）。
     *
     * <p>缓存口径与 runtimeSupportsPy 相同：已知值 60 秒，未知值 3 秒后重探。
     */
    private static boolean pyRuntimeUsable() {
        long now = System.currentTimeMillis();
        long last = rtPyUsableAt.get();
        if (now - last < RT_CAP_TTL_MS && rtPyUsable != null) return (Boolean) rtPyUsable;
        if (!rtPyUsableAt.compareAndSet(last, now)) {
            return rtPyUsable == null || (Boolean) rtPyUsable;
        }
        String a = pyRuntimeAddr();
        if (a.isEmpty()) {
            rtPyUsable = Boolean.FALSE;
            return false;
        }
        boolean known = false;
        boolean py = false;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(a.replaceAll("/$", "") + "/health").openConnection();
            // 同 scriptRuntimeUsable 的口径：弱 NAS 满载时 800ms 会误判
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                String body = read(c.getInputStream());
                try {
                    org.json.JSONObject o = new org.json.JSONObject(body);
                    // pyrt 的 /health 写死 py:true；有 py 字段就用它，防御未来变体
                    py = o.optBoolean("py", "pyrt".equals(o.optString("service", "")));
                    known = true;
                } catch (Throwable ignore) {
                    py = false;
                }
            }
        } catch (Throwable ignore) {
            py = false;
        }
        rtPyUsable = py;
        if (!known) rtPyUsableAt.set(System.currentTimeMillis() - RT_CAP_TTL_MS + 3_000L);
        return py;
    }

    /**
     * 设置页「运行时」分区用的状态快照：地址 + 活体探测 + .py 能力。
     *
     * <p>为什么不复用 /api/health：health 必须毫秒级、不能发网络请求；
     * 这里允许一次 800ms 探测（scriptRuntimeUsable 自带 15 秒缓存），
     * 只在用户打开设置页或点「重新检测」时调用。
     */
    private static String runtimeStatusJson() {
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "");
        boolean ok = !base.isEmpty() && scriptRuntimeUsable();
        /*
         * 只在探测成功时问 caps：运行时连不上时 runtimeSupportsPy 会保守返回
         * true，那会把「没启动」显示成「支持 .py」，比未知更误导。
         *
         * ★ py 能力是两个引擎的并（2026-12-03 fpk 报障）：jsRuntime（drpy）报
         *   py:false 时，独立 Python 引擎（pyRuntimeAddr → pyrt）可能仍然可用 ——
         *   「运行时」分区若只看 jsRuntime，用户看到「Python 源」绿点却被告知
         *   只支持 js。pyRuntimeUsable 探的是另一条通道。
         */
        boolean pyUp = pyRuntimeUsable();
        String py = (ok && runtimeSupportsPy()) || pyUp ? "yes"
                : (ok || pyUp ? "no" : "unknown");
        try {
            JSONObject o = new JSONObject();
            o.put("url", base);
            o.put("ok", ok);
            o.put("py", py);
            o.put("breaker", scriptRuntimeBreakerOpen() ? "open" : "closed");
            o.put("fails", scriptRuntimeFails.get());
            return o.toString();
        } catch (Throwable t) {
            return "{\"url\":\"\",\"ok\":false,\"py\":\"unknown\"}";
        }
    }

    /**
     * 单个脚本源最近一次"卡满超时"的时间戳。
     *
     * <p><b>为什么按源记，而不只是全局熔断</b>：容器可能只是"某几个源的
     * 规则卡在远程拉取"，其余源是好的。全局熔断会把好源一起压成 1 秒
     * （虽然它们 1 秒内能返回，但边界上可能误杀）。按源记能精确到
     * "这一批源最近卡过"，让它们优先用缩短超时试。
     *
     * <p><b>TTL 必须是"明显大于一轮搜索耗时"的量级</b>。
     * 踩过（2026-10-30 OECT 实测）：原来是 60 秒，而 OECT 上一轮
     * （270 源、12 并发、含 134 个失效源）就要 30 秒 —— 两轮不到标记
     * 就过期了，慢源永远重新从 8 秒档开始，降档效果完全被抵消。
     * 实测连续跑 11 轮，耗时稳定在 30~32 秒，一次都没收敛。
     *
     * <p>10 分钟的依据：真正的慢源（站点已关停、DNS 解析不动）不会在
     * 几分钟内自己变好；而运行时整体恢复时可以靠 {@link #rtHealthy}
     * 的 15 秒探测兜底，不依赖这个 TTL 来"发现恢复"。
     * 表里只放"最近卡过"的源，正常源不进，不会无限增长。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> scriptSlowUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 单个源被判定"慢"之后，多久内用缩短超时。 */
    private static final long SCRIPT_SLOW_TTL_MS = 10L * 60 * 1000;

    /** 这个脚本源最近是不是卡过（60 秒内）。 */
    private static boolean scriptSiteSlow(String site) {
        Long until = scriptSlowUntil.get(site);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            scriptSlowUntil.remove(site);
            return false;
        }
        return true;
    }

    /** 记下"这个源卡满了超时"，60 秒内它用快速超时。 */
    private static void markScriptSiteSlow(String site) {
        if (site == null || site.isEmpty()) return;
        scriptSlowUntil.put(site, System.currentTimeMillis() + SCRIPT_SLOW_TTL_MS);
        // 表可能被大量一次性慢源撑大：超过 512 条时清掉已过期的
        if (scriptSlowUntil.size() > 512) {
            long now = System.currentTimeMillis();
            scriptSlowUntil.entrySet().removeIf(e -> now >= e.getValue());
        }
    }

    /**
     * 记一次脚本运行时调用的成败，驱动熔断状态。
     *
     * <p><b>为什么要"连续成功 N 次"才关，而不是成功 1 次就关</b>
     * （2026-10-30 OECT 实测）：容器半死时慢源与快源混杂返回，
     * 成功一次就清零会让熔断反复开合 —— 日志里
     * "进入熔断" → "熔断关闭" 连续刷了十几轮，每次开合都改变超时，
     * 整体耗时反而不可预测（实测同一份配置 8s~31s 跳变）。
     *
     * <p>改成对称判据：
     *   - 失败：连续 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次 → 熔断
     *   - 成功：连续 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次 → 闭合
     * 中间任一相反结果都把对方计数清零，保持"连续"语义。
     *
     * <p>阈值当前为 1（见常量的理由），所以对称判据退化成"一次翻面"；
     * 若将来把阈值调大，这里的逻辑不用改。
     */
    private static void recordScriptRuntime(boolean ok) {
        if (ok) {
            scriptRuntimeFails.set(0);
            int n = scriptRuntimeOks.incrementAndGet();
            if (n == SCRIPT_RUNTIME_FAIL_THRESHOLD && scriptRuntimeBreakerOpenPreviously) {
                scriptRuntimeBreakerOpenPreviously = false;
                core.LogBuffer.info("search", "jsRuntime 熔断关闭（连续成功 " + n + " 次）");
            }
        } else {
            scriptRuntimeOks.set(0);
            int n = scriptRuntimeFails.incrementAndGet();
            if (n == SCRIPT_RUNTIME_FAIL_THRESHOLD) {
                scriptRuntimeBreakerOpenPreviously = true;
                core.LogBuffer.warn("search", "jsRuntime 连续失败达 " + n
                        + " 次，进入熔断（超时压到 " + SCRIPT_RUNTIME_FAST_TIMEOUT_MS + "ms）");
            }
        }
    }

    /** 上一次的状态，只为"翻转时才打日志"（避免刷屏）。 */
    private static volatile boolean scriptRuntimeBreakerOpenPreviously = false;

    /**
     * Python 引擎地址（`policy.pyRuntimeAddr`，或环境变量 `MEOW_PY_RUNTIME`）。
     *
     * <p>★ 键名是 <b>pyRuntimeAddr</b>，不是 pyRuntime：iOS 壳已经把
     * `policy.pyRuntime` 用作**启动状态对象**（`{state,error,at}`，见
     * `client/apps/ios/Meow/PythonRuntime.swift`）。地址与状态必须分键，
     * 否则 iOS 侧写一次状态就把地址覆盖成 JSON 对象。
     *
     * <p>★ 与 iOS 的分工：端内 **不写这个键** ——
     * iOS 是"单地址"形态（jsRuntime 指向端内 pyrt，.js 由它转给端内 node），
     * 这里返回空时 `callScriptRuntime` 会自动回落到 jsRuntime，iOS 行为一字不变。
     * 将来若要把端内 pyrt 拆成独立 py 地址，只需在 PythonRuntime.swift 里
     * 往 policy 写 `pyRuntimeAddr`，本端不用再改。
     */
    /**
     * 独立 Park 引擎地址（可选）。
     *
     * <p>默认不需要配：drpy 已内置 Park 引擎（park-engine.js），`park:` 源
     * 直接走 jsRuntime。这里只是给"想拆独立引擎"的部署一个出口
     * （policy.json 的 parkRuntimeAddr / 环境变量 MEOW_PARK_RUNTIME）。
     */
    private static String parkRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("parkRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("MEOW_PARK_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    private static String pyRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("pyRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理，回落 jsRuntime */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("MEOW_PY_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    /**
     * 独立 HGhubX 引擎地址（可选）。
     *
     * <p>默认不配：drpy 已内置 HGhubX 引擎（hgx-engine.js），`hgx:` 源直接走
     * jsRuntime。移动端例外——TV/iOS 的网关把 hgxRuntimeAddr 写成 node 载荷端口
     * （19332），因为那里的 jsRuntime 是 QuickJS，跑不了带同步 HTTP 的包。
     */
    private static String hgxRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("hgxRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("MEOW_HGX_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    /**
     * 独立 drpy（Node）运行时地址：移动端 `.js` 的 Node 通道。
     *
     * <p>PC/Docker 的 jsRuntime 本来就是 drpy，这个键为空，路由与改造前一致。
     * TV 的 jsRuntime 是 QuickJS；装了 Node 运行时后，node 载荷里的
     * `node-drpy/server.js` 会在 19342 起一个标准 drpy 服务，能力与 PC 一致。
     *
     * <p>地址来源三档，优先级从高到低：
     * <ol>
     *   <li>policy 里<b>非本机</b>的 {@code drpyRuntimeAddr}（用户把 drpy 拆到
     *       另一台机器，网关的自动探测不覆盖它）</li>
     *   <li>{@code gateway/drpy-runtime.json} 状态文件 —— node 在 listen 成功后
     *       自己写，端口每次启动可能不同，只有它是最新真值</li>
     *   <li>policy 里的本机地址（网关启动时探测写下的，可能比状态文件旧）</li>
     * </ol>
     * 都没有时返回空串，`.js` 回落 QuickJS（与以前一致）。
     */
    private static String drpyRuntimeAddr() {
        String policy = "";
        try {
            policy = loadPolicy().optString("drpyRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (!policy.isEmpty() && !policy.startsWith("http://127.0.0.1:") && !policy.startsWith("http://localhost:")) {
            return policy.replaceAll("/$", "");
        }
        try {
            String raw = core.DataPaths.read("drpy-runtime.json");
            if (raw != null && !raw.trim().isEmpty()) {
                String live = new JSONObject(raw).optString("addr", "").trim();
                if (!live.isEmpty()) return live.replaceAll("/$", "");
            }
        } catch (Throwable ignored) {
            /* 状态文件没写/损坏都按没配处理 */
        }
        if (!policy.isEmpty()) return policy.replaceAll("/$", "");
        return System.getenv().getOrDefault("MEOW_DRPY_RUNTIME", "").trim().replaceAll("/$", "");
    }

    /**
     * 猫源引擎（drpy 内置 `cat-engine.js`）的 Node 运行时地址。
     *
     * <p>优先 drpyRuntimeAddr（移动端 19342 / iOS 19330 / Docker jsRuntime），
     * 其次 jsRuntime（PC 插件/容器），再回落移动端 Park 服务（19332，也挂了猫源引擎）。
     * 只有 QuickJS 时返回空串 —— 猫源是 Node 整包，QuickJS 跑不了，需给出可读提示。
     */
    private static String catRuntimeAddr() {
        String d = drpyRuntimeAddr();
        if (!d.isEmpty()) return d;
        String js = "";
        boolean quick = false;
        try {
            JSONObject p = loadPolicy();
            js = p.optString("jsRuntime", "").trim();
            quick = "quickjs".equalsIgnoreCase(p.optString("jsRuntimeKind", ""));
        } catch (Throwable ignored) {
            /* policy 读失败按未配置处理 */
        }
        if (js.isEmpty()) js = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "").trim();
        js = js.replaceAll("/$", "");
        if (isLocalQuickJsBase(js)) quick = true;
        if (!js.isEmpty() && !quick) return js;
        String hgx = hgxRuntimeAddr();
        if (!hgx.isEmpty()) return hgx;
        String park = parkRuntimeAddr();
        if (!park.isEmpty()) return park;
        return "";
    }

    /**
     * 这个地址是否正好指向「本机的 Node 运行时」（drpy / 端内 node 模块）。
     *
     * <p>只给内置红果门面用（/hongguo/stream 在 127.0.0.1:<runtime port>，Docker
     * 里是 drpy:9330）：代理 / 转码的 SSRF 校验按 host+port 精确比对运行时基址，
     * 不做前缀或端口段放行，防止把回环再打开成通用正向代理。
     * 候选基址：drpyRuntimeAddr()、policy.jsRuntime、MEOW_JS_RUNTIME、MEOW_DRPY_RUNTIME。
     */
    private static boolean isRuntimeOwnUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            java.net.URI u = java.net.URI.create(url.trim());
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null) return false;
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            // 只放行内置红果门面路径，避免回环 Node 运行时的其他端点（drpy 代理等）被借道 SSRF
            String ownPath = u.normalize().getPath();
            if (ownPath == null || !ownPath.startsWith("/hongguo/")) return false;
            int port = u.getPort();
            if (port < 0) port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            String[] cands = new String[]{
                    safeDrpyRuntimeAddr(),
                    policyStr("jsRuntime"),
                    System.getenv().getOrDefault("MEOW_JS_RUNTIME", ""),
                    System.getenv().getOrDefault("MEOW_DRPY_RUNTIME", "")
            };
            for (String cand : cands) {
                if (cand == null || cand.trim().isEmpty()) continue;
                try {
                    java.net.URI cu = java.net.URI.create(cand.trim());
                    String ch = cu.getHost();
                    if (ch == null) continue;
                    String cs = cu.getScheme() == null ? "http" : cu.getScheme();
                    if (!"http".equalsIgnoreCase(cs) && !"https".equalsIgnoreCase(cs)) continue;
                    int cp = cu.getPort();
                    if (cp < 0) cp = "https".equalsIgnoreCase(cs) ? 443 : 80;
                    if (ch.equalsIgnoreCase(host) && cp == port
                            && cs.equalsIgnoreCase(scheme)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                    /* 单个候选不合法跳过 */
                }
            }
        } catch (Throwable ignored) {
            /* 非法 URL 不算自家运行时 */
        }
        return false;
    }

    private static String safeDrpyRuntimeAddr() {
        try {
            return drpyRuntimeAddr();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String policyStr(String key) {
        try {
            return loadPolicy().optString(key, "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * node 进程没了：删状态文件 + 清 policy 里的本机地址。
     *
     * <p>只删状态文件不够：网关启动时已把本机地址写进 policy，而
     * {@link #drpyRuntimeAddr()} 在状态文件缺失时会回落到 policy —— 不清掉的话
     * 之后每个 `.js` 源都要先连一次死端口。用户手配的非本机地址保留。
     */
    private static void clearDrpyRuntimeState() {
        try {
            java.io.File f = core.DataPaths.file("drpy-runtime.json");
            if (f != null && f.isFile()) f.delete();
        } catch (Throwable ignored) {
            /* 删不掉不影响功能：下次连接拒绝还会走兜底 */
        }
        try {
            String cur = core.DataPaths.read("policy.json");
            if (cur == null || cur.trim().isEmpty()) return;
            JSONObject o = new JSONObject(cur);
            String a = o.optString("drpyRuntimeAddr", "").trim();
            if (a.startsWith("http://127.0.0.1:") || a.startsWith("http://localhost:")) {
                o.remove("drpyRuntimeAddr");
                core.DataPaths.write("policy.json", o.toString());
            }
        } catch (Throwable ignored) {
            /* policy 读/写失败按没配处理 */
        }
    }

    private static boolean sameRuntime(String a, String b) {
        return a != null && b != null
                && a.replaceAll("/$", "").equalsIgnoreCase(b.replaceAll("/$", ""));
    }

    private static boolean isBuiltinCmsSite(String key) {
        return key != null && BUILTIN_CMS.containsKey(key);
    }

    /** 站点稳定排序权重：豆瓣 0，内置源 1，其余 2（见 sitesJson）。 */
    private static int siteOrderRank(String key, String name) {
        if ("Douban".equalsIgnoreCase(key) || "豆瓣".equals(name)) return 0;
        if (isBuiltinCmsSite(key)) return 1;
        return 2;
    }

    /**
     * 内置源的苹果 CMS 门面地址（Node 运行时上的 /hongguo/cms）。
     *
     * <p>回落到 jsRuntime 时排除端内 QuickJS（它没有和 drpy 一样的 hongguo 门面），
     * 宁可返回空串让上层给出「需要 Node 运行时」的可操作提示。
     */
    private static String builtinCmsBase(String key) {
        String path = BUILTIN_CMS.get(key);
        if (path == null || path.isEmpty()) return "";
        String base = drpyRuntimeAddr();
        if (base.isEmpty()) {
            String js = "";
            try {
                js = loadPolicy().optString("jsRuntime", "");
            } catch (Throwable ignored) {
                /* policy 读失败按未配置处理 */
            }
            if (js == null || js.trim().isEmpty()) {
                js = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "");
            }
            js = js == null ? "" : js.trim().replaceAll("/$", "");
            boolean quickjsOnly = false;
            try {
                quickjsOnly = "quickjs".equalsIgnoreCase(loadPolicy().optString("jsRuntimeKind", ""));
            } catch (Throwable ignored) {
                /* 同 callScriptRuntime 的判据 */
            }
            if (quickjsOnly || isLocalQuickJsBase(js)) js = "";
            base = js;
        }
        if (base == null || base.isEmpty()) return "";
        return base.replaceAll("/$", "") + path;
    }

    /** 是否指向端内 QuickJS（127.0.0.1:19381–19389，见 QuickJsRuntimeServer.PORT_MIN）。 */
    private static boolean isLocalQuickJsBase(String base) {
        if (base == null || base.isEmpty()) return false;
        try {
            java.net.URI u = java.net.URI.create(base);
            String h = u.getHost();
            int p = u.getPort();
            return ("127.0.0.1".equals(h) || "localhost".equalsIgnoreCase(h))
                    && p >= 19381 && p <= 19389;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** QuickJS 的「该源需要 Node」结构化标记（见 QuickJsRuntimeServer 的错误 JSON）。 */
    private static boolean needsNode(String out) {
        if (out == null || out.isEmpty()) return false;
        try {
            return new JSONObject(out).optBoolean("needsNode", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 脚本运行时调用（两层引擎分开路由，2026-11-28 中期方案）。
     *
     * <p>路由规则：
     * <ul>
     *   <li>{@code .py} 源 + 配了 {@code pyRuntimeAddr} → **直连 Python 引擎**（pyrt），
     *       不再要求它支持 .js，也不再依赖 drpy 一定在线</li>
     *   <li>{@code .py} 源 + 没配 → 回落 jsRuntime（兼容老部署：pyrt 同时服务 .py、
     *       把 .js 转发给 drpy；iOS 端内也是这个形态）</li>
     *   <li>{@code .js} 源 → 有 drpy 地址时按 {@code jsRuntimePrefer} 选引擎：
     *       {@code node}（默认）先 node、连不上回落 QuickJS；{@code quickjs}
     *       先 QuickJS、它报 {@code needsNode} 再改发 node</li>
     * </ul>
     *
     * <p>独立 Python 引擎连接被拒（插件被卸 / 容器没起）时再回落一次 jsRuntime，
     * 两条都不可达才报错 —— 这样"卸载 pyrt"只会让 .py 变慢/报错，绝不会把 .js 带死。
     */
    private static String callScriptRuntime(String site, String api, String action, String body)
            throws IOException {
        String jsBase = loadPolicy().optString("jsRuntime", "");
        // 容器部署不方便改 policy.json，允许用环境变量兜底（compose 里指向 drpy 服务）
        if (jsBase.isEmpty()) jsBase = System.getenv().getOrDefault("MEOW_JS_RUNTIME", "");
        /*
         * Park 引擎随 drpy 走：drpy 内置了 Park 引擎（park-engine.js），
         * `park:` 默认就发往 jsRuntime，部署里不用多一个容器。
         * parkRuntimeAddr 仍保留：给"想拆独立引擎"的部署一个出口。
         */
        boolean isPark = api != null && api.trim().toLowerCase().startsWith("park:");
        /*
         * ★ 回落顺序是 jsRuntime **之前**先看 drpy（2026-12-13 用户真机）。
         * iOS 的 jsRuntime 指向端内 pyrt（19331）：它只转发 `.js`、跑不了 park 引擎，
         * `park:key` 进去会被当 py 脚本去 import，报的是 `unknown url type`。
         * 端内 drpy 明明在 19330，只是没被选到。先认 drpy，才轮得到 jsRuntime。
         */
        String parkBase = "";
        if (isPark) {
            parkBase = parkRuntimeAddr();
            if (parkBase.isEmpty()) parkBase = drpyRuntimeAddr();
            if (parkBase.isEmpty()) parkBase = jsBase;
        }
        /*
         * HGhubX / HPP 同样随 drpy 走；移动端把 hgxRuntimeAddr 指到 node 载荷（19332）。
         * 不配时回落 jsRuntime —— 但 QuickJS 跑不了带同步 HTTP 的包，所以
         * TV/iOS 的网关必须写这个键（见 GatewayServer.ensureParkRuntime）。
         * hpp:（HGhub Plugin Protocol）与 hgx: 走同一份运行时与同一套回落顺序。
         */
        boolean isHgx = api != null && (api.trim().toLowerCase().startsWith("hgx:")
                || api.trim().toLowerCase().startsWith("hpp:"));
        // 同 park：先 drpy，再 jsRuntime（iOS 的 jsRuntime 是 pyrt，跑不了 hgx 引擎）
        String hgxBase = "";
        if (isHgx) {
            hgxBase = hgxRuntimeAddr();
            if (hgxBase.isEmpty()) hgxBase = drpyRuntimeAddr();
            if (hgxBase.isEmpty()) hgxBase = jsBase;
        }
        String pyBase = isPyApi(api) ? pyRuntimeAddr() : "";
        boolean usePy = !pyBase.isEmpty();
        boolean isCat = api != null && api.trim().toLowerCase().startsWith("cat:");
        String catBase = isCat ? catRuntimeAddr() : "";
        boolean isJs = !isPark && !isHgx && !isCat && !isPyApi(api);
        /*
         * `.js` 引擎选择（policy.jsRuntimePrefer）：
         * - node（默认）：有 drpy 地址就发 node，连不上回落 jsRuntime
         * - quickjs：先 QuickJS 省内存；它返回 needsNode:true 再改发 node
         * 没有 drpy 地址时两种取值都落到 jsRuntime —— 与改造前完全一致。
         */
        String drpyBase = isJs ? drpyRuntimeAddr() : "";
        boolean preferQuickJs = "quickjs".equalsIgnoreCase(
                loadPolicy().optString("jsRuntimePrefer", "node").trim());
        /*
         * jsRuntime 为空（x86 TV 没有 QuickJS 的 .so）而 drpy 可用时，不管偏好
         * 都只能走 drpy —— 否则会落到下面的 base.isEmpty()，明明有 Node 却报
         * 「jsRuntime 未配置」。
         */
        boolean drpyFirst = isJs && !drpyBase.isEmpty() && !sameRuntime(drpyBase, jsBase)
                && (jsBase.isEmpty() || !preferQuickJs);
        String jsTarget = drpyFirst ? drpyBase : jsBase;
        String base = isCat ? catBase
                : (isPark ? parkBase : (isHgx ? hgxBase : (usePy ? pyBase : jsTarget)));
        /*
         * TV 的 jsRuntime 是 QuickJS（policy.jsRuntimeKind=quickjs），它跑不了
         * park:/hgx:（两者都依赖 Node 载荷里的引擎）。没装 Node 时原来会回落到
         * jsRuntime，报「脚本下载失败/协议不支持」——用户看不出是缺运行时。
         * 这里提前给可操作的提示；装了 Node 时 parkRuntimeAddr/hgxRuntimeAddr
         * 已被网关写进 policy，不会走到这个分支。
         *
         * 判据除了 kind 还认本机 QuickJS 端口段：旧版网关会把自己的地址误判成
         * "用户手配"并清掉 kind（2026-12-11 修），policy 里可能没有这个键。
         */
        boolean quickjsOnly = "quickjs".equals(loadPolicy().optString("jsRuntimeKind", ""))
                || isLocalQuickJsBase(jsBase);
        if (quickjsOnly && isPark && parkRuntimeAddr().isEmpty()) {
            return "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（Park 引擎）；请到 设置→本机插件 安装并启动 Node 运行时\"}";
        }
        if (quickjsOnly && isHgx && hgxRuntimeAddr().isEmpty()) {
            return "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（HGhubX 引擎）；请到 设置→本机插件 安装并启动 Node 运行时\"}";
        }
        if (base.isEmpty()) {
            // park:/hgx:/cat: 缺的是 Node 引擎，别让用户去翻 jsRuntime 配置
            if (isCat) {
                return "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（猫源引擎）；请到 设置→本机插件 安装并启动 Node 运行时\"}";
            }
            return (isPark || isHgx)
                    ? "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（Park/HGhubX 引擎）；请先启动 Node 运行时\"}"
                    : "{\"code\":-1,\"msg\":\"jsRuntime 未配置：该源是 drpy 脚本，需要先启动 JS 运行时插件\"}";
        }
        // 走兼容路径（.py 但没有独立 Python 引擎）时，要求 jsRuntime 自己声明支持 py
        if (!usePy && isPyApi(api) && !runtimeSupportsPy()) {
            return "{\"code\":-1,\"msg\":\"jsRuntime 只支持 .js：.py 源需要 pyrt 或内嵌 CPython（当前运行时 /health 报告 py=false）\"}";
        }
        String kind = isCat ? "cat runtime" : (isPark ? "park runtime" : (isHgx ? "hgx runtime" : (usePy ? "py runtime" : "js runtime")));
        try {
            String out = postToScriptRuntime(base, site, api, action, body);
            /*
             * QuickJS 优先时：它只会在「源需要模块系统」这一种情况打 needsNode。
             * 此时改发 node —— 用户选 quickjs 是省内存，不是放弃能力。
             */
            if (isJs && !drpyFirst && !drpyBase.isEmpty() && needsNode(out)) {
                core.LogBuffer.warn("runtime", "QuickJS 判定需要 Node（" + site + "）→ 改发 drpy");
                try {
                    return postToScriptRuntime(drpyBase, site, api, action, body);
                } catch (java.net.ConnectException ce) {
                    clearDrpyRuntimeState();
                    return "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("该源需要 Node 运行时，但 drpy 不可达（" + drpyBase
                            + "）；请到 设置→本机插件 检查 Node 运行时")
                            + "}";
                }
            }
            return out;
        } catch (java.net.SocketTimeoutException te) {
            /*
             * 超时必须在这里转成 JSON，不能让 IOException 冒泡出去。
             *
             * 原因：call() 只 catch 自己的逻辑异常，IOException 会直接抛到
             * 搜索任务层；那一层把所有异常都变成空串，于是"运行时超时"和
             * "这个源没内容"在日志里完全无法区分 —— 而前者正是需要驱动熔断的。
             */
            /*
             * ★ 整条文案必须一起 quote。早先写成
             *   "{\"msg\":\"...: " + JSONObject.quote(x) + "\"}"
             * 会在 x 自带引号时产出 `"msg":"...: "Read timed out""` —— 非法 JSON，
             * 前端直接解析失败（实测 18av_py 等重脚本超时即触发）。
             */
            return "{\"code\":-1,\"msg\":"
                    + JSONObject.quote(kind + " SocketTimeoutException: " + String.valueOf(te.getMessage()))
                    + "}";
        } catch (java.net.ConnectException ce) {
            /*
             * `.js` 的 node/QuickJS 互兜（两种偏好都要兜）：
             * - node 优先但 node 没了 → 回落 QuickJS，并删状态文件，
             *   否则之后每个 .js 源都要先吃一次连接拒绝
             * - QuickJS 优先但 QuickJS 没了 → 改发 node（有的话）
             * 两者都不可达才报错；.py 的兜底逻辑在下面，互不影响。
             */
            if (isJs) {
                if (drpyFirst) {
                    String q = jsBase.replaceAll("/$", "");
                    if (!q.isEmpty() && !sameRuntime(q, drpyBase)) {
                        core.LogBuffer.warn("runtime", "drpyRuntimeAddr 不可达（" + drpyBase + "）→ 回落 jsRuntime");
                        clearDrpyRuntimeState();
                        try {
                            return postToScriptRuntime(jsBase, site, api, action, body);
                        } catch (java.net.ConnectException ce2) {
                            return "{\"code\":-1,\"msg\":"
                                    + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                                    + "}";
                        }
                    }
                } else if (!drpyBase.isEmpty() && !sameRuntime(drpyBase, jsBase)) {
                    core.LogBuffer.warn("runtime", "jsRuntime 不可达（" + jsBase + "）→ 改发 drpy");
                    try {
                        return postToScriptRuntime(drpyBase, site, api, action, body);
                    } catch (java.net.ConnectException ce2) {
                        clearDrpyRuntimeState();
                        return "{\"code\":-1,\"msg\":"
                                + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                                + "}";
                    }
                }
            }
            // 独立 Python 引擎不可达 → 回落 jsRuntime 再试一次（老部署 pyrt 在 jsRuntime 上）
            String jsNorm = jsBase.replaceAll("/$", "");
            if (usePy && !jsNorm.isEmpty() && !jsNorm.equals(base)) {
                core.LogBuffer.warn("runtime", "pyRuntimeAddr 不可达（" + base + "）→ 回落 jsRuntime");
                try {
                    return postToScriptRuntime(jsBase, site, api, action, body);
                } catch (java.net.ConnectException ce2) {
                    return "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                            + "}";
                }
            }
            if (isCat) {
                // 移动端/Park fallback：状态文件里 drpy 端口过期时，19332 的 park-server
                // 也挂了同一个 cat-engine，可以兜住；再不行才报 Connection refused。
                for (String altRaw : new String[]{hgxRuntimeAddr(), parkRuntimeAddr(), jsBase}) {
                    String alt = altRaw == null ? "" : altRaw.trim().replaceAll("/$", "");
                    if (alt.isEmpty() || isLocalQuickJsBase(alt) || sameRuntime(alt, base)) continue;
                    try {
                        return postToScriptRuntime(alt, site, api, action, body);
                    } catch (java.net.ConnectException ignored) {
                        /* 继续试下一个 Node 运行时 */
                    }
                }
                if (!drpyBase.isEmpty() && sameRuntime(base, drpyBase)) clearDrpyRuntimeState();
            }
            return "{\"code\":-1,\"msg\":"
                    + JSONObject.quote(kind + " Connection refused: " + String.valueOf(ce.getMessage()))
                    + "}";
        }
    }

    /** 实际发一次 {@code POST /{site}/{action}} 给脚本运行时（js/py 共用协议）。 */
    private static String postToScriptRuntime(String base, String site, String api,
                                              String action, String body) throws IOException {
        String url = base.replaceAll("/$", "") + "/" + URLEncoder.encode(site, "UTF-8")
                + "/" + URLEncoder.encode(action, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            /*
             * ★ 超时按运行时"健康度"动态给，不要写死 30 秒。
             *
             * 写死 30 秒的代价可以算出来：只有 12 个并发槽时，
             * 一轮 30 秒预算最多只能试 12 个脚本源（12×30÷30）。
             * 而配置里脚本源动辄 200+ 个、且全指向同一个运行时容器 ——
             * 容器一挂，这 200 多个源会逐个耗尽 30 秒，把 jar 源彻底饿死。
             * 实测 OECT：第一轮 returned=45、第二轮起全是 0。
             *
             * 改成"正常 8 秒 / 熔断期 1 秒"：
             *   - 容器正常时多数源 1~2 秒返回，8 秒足够，不误杀
             *   - 容器挂了时 1 秒快速失败，12 槽 × 30 秒能过 360 个源
             *   - 源**一个都不跳过**，只是"快速证明它现在不可用"，
             *     容器一旦恢复，下一次调用就能在 1 秒内成功并自动闭合熔断
             */
            boolean open = scriptRuntimeBreakerOpen() || scriptSiteSlow(site);
            int t = open ? SCRIPT_RUNTIME_FAST_TIMEOUT_MS : SCRIPT_RUNTIME_TIMEOUT_MS;
            c.setConnectTimeout(Math.min(t, 3_000));
            c.setReadTimeout(t);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            // 脚本地址可能是 .js，也可能以 ./ 开头（相对配置根）。原样传，
            // 由运行时按自己的方式解析——两个地方各猜一次一定会不一致。
            c.setRequestProperty("X-DRPY-Api", URLEncoder.encode(api, "UTF-8"));
            String ext = EXT.getOrDefault(site, "");
            // URLEncoder 会把空格编成 '+'，drpy 侧只做 decodeURIComponent 不会还原；
            // 统一用 %20，保证猫源 ext JSON 里带空格的字段原样保留。
            if (!ext.isEmpty()) {
                c.setRequestProperty("X-DRPY-Ext",
                        URLEncoder.encode(ext, "UTF-8").replace("+", "%20"));
            }
            c.getOutputStream().write((body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8));
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = read(in);
            if (code >= 400) {
                return "{\"code\":-1,\"msg\":" + JSONObject.quote("js runtime HTTP " + code + ": " + (text.length() > 200 ? text.substring(0, 200) : text)) + "}";
            }
            return emptyFallback(action, text);
        } finally {
            c.disconnect();
        }
    }

    /**
     * 这次调用有没有真的拿到内容（区别于"结构合法但空"）。
     *
     * <p><b>为什么不能复用 {@link #isErrorPayload}</b>：drpy 任务超时后返回
     * 空 body，`callScriptRuntime` 用 `emptyFallback` 把它兜成 `{"list":[]}` —
     * 结构完全合法、`code` 字段都没有，`isErrorPayload` 判成成功。
     * 于是"慢且没产出"的源在健康表里记成一次成功，永远不会降档，
     * 每轮继续烧 3~6 秒（实测 OECT 近百个这样的源）。
     *
     * <p>判据按动作区分：
     * <ul>
     *   <li>search：`list` 非空才算有产出（空数组 = 没搜到，但网络是通的）</li>
     *   <li>detail / home / category / play / action / proxy：响应体非空即可</li>
     * </ul>
     */
    private static boolean hasRealPayload(String action, String out) {
        if (out == null) return false;
        String t = out.trim();
        if (t.isEmpty()) return false;
        if ("search".equals(action)) {
            try {
                JSONArray list = new JSONObject(t).optJSONArray("list");
                return list != null && list.length() > 0;
            } catch (Exception e) {
                return false;
            }
        }
        // 其余动作只要不是空壳就行
        return !"{}".equals(t) && !"[]".equals(t);
    }

    /** spider 把错误写进 body（{"code":-1,...}）时也算失败。 */
    private static boolean isErrorPayload(String out) {
        if (out == null) return true;
        String t = out.trim();
        if (!t.startsWith("{")) return false;
        try {
            JSONObject o = new JSONObject(t);
            return o.optInt("code", 0) < 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * spider 返回空串时补一个结构合法的空结果。
     *
     * <p><b>为什么需要</b>：{@code Spider} 基类的 {@code detailContent} /
     * {@code searchContent} / {@code playerContent} 默认实现都是 {@code return ""}。
     * 没覆盖这些方法的源（实测 {@code Douban} 就没有 {@code detailContent}）
     * 会让宿主原样透传空 body，客户端 {@code JSON.parse("")} 抛异常，
     * 只能显示"后端返回空响应（服务可能正在重启）"——把"这个源不支持详情"
     * 误报成"后端挂了"，排查方向完全错。
     *
     * <p>空 body 违反 HTTP API 契约，兜底成空结构后客户端能正常走"无数据"分支。
     */
    /**
     * detail 返回的线路表缓存：`site|vod_id` → `vod_play_from` 按 `$$$` 拆分后的列表。
     *
     * <p><b>为什么必须缓存</b>：CatVod 的 {@code playerContent(flag, id, flags)}
     * 第三个参数就是这张线路表。部分 spider（实测 AppRJ / Jpys / AppGet）
     * 在内部用 {@code flags.indexOf(flag)} 的结果去取 {@code vod_play_url}
     * 的第 N 组地址 —— 传空 List 时下标是 -1，直接
     * {@code ArrayIndexOutOfBoundsException}。前端逐条线路都收到「该线路暂不可用」，
     * 用户看到的就是「所有线路都播不了」，而弹幕正常（弹幕不走这条链路）。
     *
     * <p>上限 256 条 LRU：一个剧 4~10 条线路，足够覆盖「详情 → 播放」的窗口，
     * 又不会把几十个站点的详情常驻内存（iOS 的 JVM 堆只有 ~500MB）。
     */
    private static final Map<String, List<String>> PLAY_FLAGS =
            new LinkedHashMap<String, List<String>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) {
                    return size() > 256;
                }
            };

    /** 从 detailContent 的响应里抽取每个条目的线路表（只取前 32 条，批量详情够用）。 */
    private static void rememberPlayFlags(String site, String detailJson) {
        if (detailJson == null || detailJson.isEmpty()) return;
        try {
            JSONArray list = new JSONObject(detailJson).optJSONArray("list");
            if (list == null) return;
            int n = Math.min(list.length(), 32);
            for (int i = 0; i < n; i++) {
                JSONObject v = list.optJSONObject(i);
                if (v == null) continue;
                String from = v.optString("vod_play_from", "");
                String id = v.optString("vod_id", "");
                if (from.isEmpty() || id.isEmpty()) continue;
                List<String> flags = new ArrayList<>();
                for (String f : from.split("\\$\\$\\$")) {
                    if (!f.isEmpty()) flags.add(f);
                }
                if (flags.isEmpty()) continue;
                synchronized (PLAY_FLAGS) {
                    PLAY_FLAGS.put(site + "|" + id, flags);
                }
            }
        } catch (Throwable ignored) {
            // 缓存失败不影响详情响应；play 时会退化到原来的空表行为
        }
    }

    /** 取缓存；未命中返回空表（与历史行为一致，再靠 play 里的补详情重试兜底）。 */
    private static List<String> playFlagsFor(String site, String id) {
        synchronized (PLAY_FLAGS) {
            List<String> v = PLAY_FLAGS.get(site + "|" + id);
            return v == null ? new ArrayList<String>() : v;
        }
    }

    private static String emptyFallback(String action, String raw) {
        if (raw != null && !raw.trim().isEmpty()) return raw;
        switch (action) {
            case "detail":
            case "category":
            case "search":
                return "{\"list\":[]}";
            case "home":
                return "{\"class\":[],\"filters\":{}}";
            case "play":
                return "{\"parse\":0,\"url\":\"\",\"msg\":\"该源未提供播放地址\","
                        + "\"code\":\"PLAY_RESOLVE_NO_URL\",\"stage\":\"resolve\",\"retryable\":true}";
            case "action":
                return "";
            default:
                return raw == null ? "" : raw;
        }
    }

    private static String callRaw(Object o, String action, JSONObject b, String site) throws Exception {
        synchronized (o) {
            switch (action) {
                case "home":
                    return str(method(o, "homeContent", boolean.class).invoke(o, true));
                case "category": {
                    String id = b.optString("id", b.optString("tid", ""));
                    String page = b.optString("page", b.optString("pg", "1"));
                    HashMap<String, String> filters = new HashMap<>();
                    JSONObject f = b.optJSONObject("filters");
                    if (f != null) {
                        // android-json 的 JSONObject 没有 keySet()，用 keys()
                        java.util.Iterator<String> it = f.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            filters.put(k, f.optString(k, ""));
                        }
                    }
                    return str(method(o, "categoryContent", String.class, String.class, boolean.class, HashMap.class)
                            .invoke(o, id, page, true, filters));
                }
                case "detail": {
                    String id = b.optString("id", b.optString("ids", ""));
                    // CatVod 约定 ids 是逗号分隔的多个 id（批量详情）。
                    // 但部分源（实测 SP360）的 id 本身就是 JSON 字符串，里面含逗号，
                    // 无条件 split 会把 JSON 切碎 → spider 里 JSONObject 解析抛
                    // "Unterminated object" → 详情页 500、这个源永远播不了。
                    // 所以：看起来像 JSON 的 id 整串传，不拆。
                    String t = id.trim();
                    java.util.List<String> ids = (t.startsWith("{") || t.startsWith("["))
                            ? new ArrayList<>(Arrays.asList(id))
                            : new ArrayList<>(Arrays.asList(id.split(",")));
                    String raw = str(method(o, "detailContent", List.class).invoke(o, ids));
                    rememberPlayFlags(site, raw);
                    return raw;
                }
                case "search": {
                    String wd = b.optString("wd", "");
                    String pg = b.optString("pg", "1");
                    return invokeSearch(o, wd, pg, site);
                }
                case "play": {
                    // 网盘 cookie 在 JVM 宿主里没有 Android SharedPreferences 持久化，
                    // 每次播放前按需把本机保存的 cookie 注入 jar 的读取链。
                    routes.PanRoutes.ensureInjected();
                    String flag = b.optString("flag", "");
                    String id = b.optString("id", "");
                    /*
                     * ★ CatVod 的第三个参数是「详情里所有线路的 flag」。
                     * 有些 spider（实测 AppRJ / Jpys / AppGet）在 playerContent 里
                     * 用 flag 在 flags 里的下标去取 vod_play_url 的第 N 组，
                     * 传空 List 就等于让它们拿 -1 当地址下标 →
                     * ArrayIndexOutOfBoundsException → 前端逐条提示"该线路暂不可用"，
                     * 用户看到的就是"所有线路都播不了"（弹幕却正常，因为弹幕不走这条）。
                     * flags 由 detail 时缓存，详见 rememberPlayFlags()。
                     */
                    java.util.List<String> flags = playFlagsFor(site, id);
                    try {
                        return normalizePlay(str(method(o, "playerContent", String.class, String.class, List.class)
                                .invoke(o, flag, id, flags)));
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        // 某些 spider 的 playerContent 对 id 格式很敏感（例如 Jpys 会抛
                        // ArrayIndexOutOfBoundsException）。这里降级成一条可读错误，
                        // 而不是让整个请求 500，前端可以提示用户换线路。
                        Throwable cause = ite.getCause() == null ? ite : ite.getCause();
                        /*
                         * 缓存没热的情况（重启后从历史/收藏直接进播放页，没先拉 detail）：
                         * 补一次 detailContent 把 flags 建起来，再重试一次。
                         * 只在「空 flags + 越界」时做，正常播放不付这个代价。
                         */
                        if (flags.isEmpty() && cause instanceof ArrayIndexOutOfBoundsException) {
                            try {
                                java.util.List<String> ids = new ArrayList<>(Arrays.asList(id.split(",")));
                                String raw = str(method(o, "detailContent", List.class).invoke(o, ids));
                                rememberPlayFlags(site, raw);
                                java.util.List<String> again = playFlagsFor(site, id);
                                if (!again.isEmpty()) {
                                    return normalizePlay(str(method(o, "playerContent",
                                            String.class, String.class, List.class)
                                            .invoke(o, flag, id, again)));
                                }
                            } catch (Throwable ignored) {
                                // 补详情的失败不覆盖原始错误：原始错误更有诊断价值
                            }
                        }
                        return new JSONObject()
                                .put("parse", 1)
                                .put("url", "")
                                .put("msg", "该线路暂不可用：" + friendlySourceError(cause))
                                .put("code", "PLAY_RESOLVE_EXCEPTION")
                                .put("stage", "resolve")
                                .put("retryable", true)
                                .put("detail", cause.getClass().getSimpleName())
                                .toString();
                    }
                }
                case "live": {
                    // CatVod 契约：liveContent(String url) 返回频道组数组。
                    // url 来自 config 的 lives 表，没配就传空串——
                    // 多数 spider 用不到这个参数，但要避免把 null 传进去触发 NPE。
                    String url = b.optString("url", "");
                    return normalizeLive(str(method(o, "liveContent", String.class).invoke(o, url)));
                }
                case "action":
                    return str(method(o, "action", String.class).invoke(o, b.optString("action", "")));
                default:
                    throw new IllegalArgumentException("unknown action: " + action);
            }
        }
    }

    /**
     * 调用 spider 的搜索，兼容 2 参与 3 参两种重载。
     *
     * <p><b>这是个真实的坑</b>：spider 基类同时声明了
     * {@code searchContent(key, quick)} 与 {@code searchContent(key, quick, pg)}，
     * 而基类的默认实现返回 {@code ""}。
     *
     * <p>部分 spider（实测 {@code AppYQK}）<b>只覆盖了 2 参版本</b>。
     * 如果宿主无条件调 3 参版，就会落到基类默认实现，<b>静默返回空串</b>——
     * 表现为"搜索永远没结果，但首页正常、也不报错"。
     *
     * <p>策略：先试 3 参（带分页，更完整），结果为空再退回 2 参。
     * 两者都空就是真的没结果。
     */
    private static String invokeSearch(Object spider, String wd, String pg, String site) {
        if (System.getenv("MEOW_DEBUG_INIT") != null) {
            System.out.println("[search] site=" + site + " wdLen=" + wd.length()
                    + " pg=" + pg + " spider=" + spider.getClass().getName()
                    + "@" + Integer.toHexString(System.identityHashCode(spider)));
        }
        String out = "";
        System.out.println("[search] site=" + site + " cls="
                + (spider == null ? "null" : spider.getClass().getName())
                + " wd=[" + wd + "] pg=" + pg);
        try {
            out = str(method(spider, "searchContent", String.class, boolean.class, String.class)
                    .invoke(spider, wd, false, pg));
        } catch (Throwable ignored) {
            // 没有 3 参重载，或执行异常 → 走 2 参
        }
        System.out.println("[search] 3-arg len=" + (out == null ? -1 : out.length())
                + " emptyList=" + isEmptyList(out == null ? "" : out));
        if (out != null && !out.trim().isEmpty() && !isEmptyList(out)) return out;

        try {
            String two = str(method(spider, "searchContent", String.class, boolean.class)
                    .invoke(spider, wd, false));
            System.out.println("[search] 2-arg len=" + (two == null ? -1 : two.length()));
            // 2 参有内容就优先用它；否则保留 3 参的原始返回（可能是带分页信息的空结构）
            if (two != null && !two.trim().isEmpty() && !isEmptyList(two)) return two;
            if (out != null && !out.trim().isEmpty()) return out;
            /*
             * ★ 快搜通道（quick=true）必须补一次。
             *
             * 踩过（2026-11-23 aiwex 加密源）：它的 searchContent 在 quick=false 时
             * 直接返回空，**0.02 秒、一个网络请求都不发**；同一份 jar 在 TVBox /
             * 影视仓里能搜到，因为它们的聚合搜索默认就是 quick=true。
             * 我们原来只试 false，于是"首页正常、搜索永远空、也不报错"。
             */
            try {
                String quick = str(method(spider, "searchContent", String.class, boolean.class)
                        .invoke(spider, wd, true));
                if (core.LogBuffer.debugEnabled()) {
                    core.LogBuffer.debug("search", "2-arg(quick) " + site + " len="
                            + (quick == null ? -1 : quick.length()));
                }
                if (quick != null && !quick.trim().isEmpty() && !isEmptyList(quick)) return quick;
            } catch (Throwable ignored) {
                // 没有这个重载或执行异常：保持原来的空结果
            }
            /*
             * 3 参 + quick=true：TVBox 的"快速搜索"走的就是这个重载。
             * 有些源把快/慢两条链路分开实现，只补 2 参仍然拿不到（实测 aiwex Wex 系）。
             */
            try {
                String q3 = str(method(spider, "searchContent", String.class, boolean.class, String.class)
                        .invoke(spider, wd, true, pg));
                if (core.LogBuffer.debugEnabled()) {
                    core.LogBuffer.debug("search", "3-arg(quick) " + site + " len="
                            + (q3 == null ? -1 : q3.length()));
                }
                if (q3 != null && !q3.trim().isEmpty() && !isEmptyList(q3)) return q3;
            } catch (Throwable ignored) {
            }
            return two == null ? "" : two;
        } catch (Throwable t) {
            // ★ 只记 t.toString() 得到的是 "java.lang.reflect.InvocationTargetException"，
            //   真实原因（NoSuchMethod / NPE / 源站异常）全在 cause 里。踩过：TV 上几十条
            //   一模一样的 "2-arg failed: InvocationTargetException"，既不知道是哪个源，
            //   也不知道为什么 —— 等于没记。这里解包到最内层并带上站点名。
            //
            // ★ 2026-11-27 审计修正两处：
            //   ① 级别 error → warn：这是**源包配置问题**（缺类/VerifyError），
            //      不是后端故障。原来每次全新搜索都写 19 条 error（占缓冲 91% 字节），
            //      面板的"错误数"因此永远在报警，真正的 500 反而没记。
            //   ② 消息只留第一行：VerifyError 的 getMessage 带整段
            //      "Exception Details: Location…"，实测 620B/条，把缓冲撑爆。
            Throwable root = unwrap(t);
            String detail = site + ": " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : " — " + firstLine(root.getMessage()));
            core.LogBuffer.warn("search", "源不可用 " + detail);
            return out == null ? "" : out;
        }
    }

    /** 剥掉 InvocationTargetException / ExceptionInInitializerError 这层包装。 */
    private static Throwable unwrap(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c
                && (c instanceof java.lang.reflect.InvocationTargetException
                    || c instanceof ExceptionInInitializerError
                    || c instanceof java.lang.reflect.UndeclaredThrowableException)) {
            c = c.getCause();
        }
        return c;
    }

    /** 判断 spider 返回的 JSON 是否"列表为空"（{@code {"list":[]}} 之类）。 */
    private static boolean isEmptyList(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray list = o.optJSONArray("list");
            return list != null && list.length() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Method method(Object o, String name, Class<?>... types) throws NoSuchMethodException {
        Method m = o.getClass().getMethod(name, types);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * CatVod 的 play 结果里 url 有三种形状，前端只想要一个可用地址：
     *
     * <ul>
     *   <li>字符串：直接用；</li>
     *   <li>对象 {@code {"values":[{"n":"高清","v":"http://..."}],"position":0}}：
     *       CatVodSpider 现行画质形状，取 position 指向的那一项；</li>
     *   <li>数组：老式 {@code ["标清","http://a","高清","http://b"]} 成对写法，
     *       或纯地址 {@code ["http://a","http://b"]}。取第一个 http。</li>
     * </ul>
     *
     * <p>不管哪种形状都额外输出 {@code qualities:[{name,url}]}——
     * 归一化只该"多给一份可切换清单"，不该把标签信息丢掉：
     * 原实现把数组换成单串后，画质名就永久消失了。
     *
     * <p>{@code skips} / {@code subs} / {@code position} 原样透传，不做单位换算：
     * 它们的单位是**毫秒**（CatVodSpider 的 {@code Demo.skips()} 与
     * {@code Response.position()} 都按毫秒校验），换成本地口径会在两处各错一次。
     */
    /**
     * 是否是可用于播放的地址。除常规 http(s) 外，部分 Guard 爬虫会返回
     * {@code proxy://do=bili&aid=...&cid=...&qn=32&type=mpd} 这类伪 URL，
     * 表示走宿主 jar Proxy 的本地代理端点；不能把它当非法地址丢掉。
     */
    private static boolean isPlayableUrl(String s) {
        if (s == null) return false;
        return s.startsWith("http://") || s.startsWith("https://")
                || s.startsWith("proxy://") || s.startsWith("proxy:?");
    }

    /** 把 spider 的 proxy:// 伪地址展开成本宿主可访问的 /proxy? 真地址。 */
    private static String expandPlayUrl(String s) {
        if (s == null) return "";
        if (s.startsWith("proxy://")) {
            String rest = s.substring("proxy://".length());
            return "http://127.0.0.1:" + currentPort() + "/proxy?" + rest;
        }
        if (s.startsWith("proxy:?")) {
            return "http://127.0.0.1:" + currentPort() + "/proxy?" + s.substring("proxy:?".length());
        }
        return s;
    }

    private static String normalizePlay(String raw) {
        if (raw == null || raw.isEmpty()) return "{}";
        try {
            JSONObject o = new JSONObject(raw);
            JSONArray qualities = new JSONArray();
            Object u = o.opt("url");

            if (u instanceof JSONObject) {
                JSONObject q = (JSONObject) u;
                JSONArray values = q.optJSONArray("values");
                int picked = -1;
                if (values != null) {
                    for (int i = 0; i < values.length(); i++) {
                        JSONObject v = values.optJSONObject(i);
                        if (v == null) continue;
                        String name = v.optString("n", "");
                        String url = v.optString("v", "");
                        if (!isPlayableUrl(url)) continue;
                        url = expandPlayUrl(url);
                        qualities.put(new JSONObject().put("name", name).put("url", url));
                        if (picked < 0 && i == q.optInt("position", 0)) picked = qualities.length() - 1;
                    }
                    if (picked < 0 && qualities.length() > 0) picked = 0;
                }
                o.put("url", picked < 0 ? "" : qualities.getJSONObject(picked).optString("url", ""));
            } else if (u instanceof JSONArray) {
                JSONArray arr = (JSONArray) u;
                // 成对写法：偶数位是标签、奇数位是地址。
                // 判定必须同时要求"奇数位是播放地址"且"偶数位不是地址"——
                // 只看奇数位会把纯地址列表 ["http://a","http://b"] 误读成
                // "标签=http://a, 地址=http://b"（实测踩过）。
                boolean paired = arr.length() >= 2 && arr.length() % 2 == 0;
                for (int i = 0; paired && i < arr.length(); i += 2) {
                    if (isPlayableUrl(arr.optString(i, ""))
                            || !isPlayableUrl(arr.optString(i + 1, ""))) paired = false;
                }
                String chosen = null;
                if (paired) {
                    for (int i = 0; i < arr.length(); i += 2) {
                        String url = expandPlayUrl(arr.optString(i + 1, ""));
                        qualities.put(new JSONObject()
                                .put("name", arr.optString(i, "")).put("url", url));
                        if (chosen == null) chosen = url;
                    }
                } else {
                    for (int i = 0; i < arr.length(); i++) {
                        String s = arr.optString(i, "");
                        if (isPlayableUrl(s)) {
                            s = expandPlayUrl(s);
                            qualities.put(new JSONObject().put("name", "").put("url", s));
                            if (chosen == null) chosen = s;
                        }
                    }
                }
                o.put("url", chosen == null ? "" : chosen);
            } else if (u instanceof String) {
                String s = (String) u;
                if (isPlayableUrl(s)) o.put("url", expandPlayUrl(s));
            }

            if (qualities.length() > 0) o.put("qualities", qualities);

            Object h = o.opt("header");
            if (h instanceof JSONObject) {
                o.put("header", ((JSONObject) h).toString());
            }
            return o.toString();
        } catch (Exception e) {
            return raw;
        }
    }

    /**
     * 直播结果归一化。
     *
     * <p>CatVod 约定是 `[{name, channel:[{name, urls:[...]}]}]`，但实测三种写法都有：
     * 顶层是数组、顶层是 `{data:[...]}`、或者干脆返回空串。前端只认数组，
     * 所以这里统一：非数组一律当空，单对象包成单元素数组。
     *
     * <p>`urls` 里每项形如 `http://x.m3u8$频道名`（`$` 后是备用显示名），
     * 这个 `$` 不能在这里剥——前端要用它做"同一频道的多线路"。
     */
    private static String normalizeLive(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "[]";
        try {
            String t = raw.trim();
            if (t.startsWith("[")) return t;
            JSONObject o = new JSONObject(t);
            JSONArray data = o.optJSONArray("data");
            if (data != null) return data.toString();
            JSONArray list = o.optJSONArray("list");
            if (list != null) return list.toString();
            // 单个组对象
            if (o.has("channel")) return "[" + t + "]";
            return "[]";
        } catch (Exception e) {
            return "[]";
        }
    }

    // ---------------------------------------------------------------- parse

    /**
     * `parses` 表里的一条。
     *
     * <p>字段语义照抄 CatVod：`type` 决定怎么解析，`url` 是解析服务的基址，
     * `ext.header` 是请求头，`ext.flag` 是"适配哪些播放线路"。
     */
    private static final class ParseEntry {
        String name = "";
        int type = 0;
        String url = "";
        JSONObject header = new JSONObject();
        List<String> flags = new ArrayList<>();
        /** ext 的原始 JSON 文本；type 2/3 要把整个 ext 编码后传给 jar 里的 parser 类 */
        String extJson = "";
    }

    /** 读数据目录 config.sites.json 的 parses 表；缺文件/坏 JSON 都返回空列表。 */
    private static List<ParseEntry> loadParses(String site) {
        List<ParseEntry> out = new ArrayList<>();
        JSONArray arr = tableForSite(site, "parses");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            ParseEntry e = new ParseEntry();
            e.name = o.optString("name", "");
            e.type = o.optInt("type", 0);
            e.url = o.optString("url", "");
            JSONObject ext = o.optJSONObject("ext");
            if (ext != null) {
                // optString 对对象返回的是它的 JSON 文本，正好是下发给 parser 的形态
                e.extJson = ext.toString();
                JSONObject h = ext.optJSONObject("header");
                if (h != null) e.header = h;
                JSONArray f = ext.optJSONArray("flag");
                if (f != null) {
                    for (int j = 0; j < f.length(); j++) e.flags.add(f.optString(j, ""));
                }
            } else {
                String raw = o.optString("ext", "");
                if (raw.startsWith("{")) e.extJson = raw;
            }
            out.add(e);
        }
        return out;
    }

    /**
     * `POST /api/parse`（也支持 GET 带 query，方便 curl）。
     *
     * <p>请求：{@code {"url":"https://site/v/123.html","flag":"线路1","name":"可选"}}
     * <br>响应：{@code {"ok":true,"url":"...","header":"{...}","from":"解析器名"}}
     *
     * <p><b>type 0 怎么处理</b>：上游是 WebView 嗅探。服务端没有浏览器内核，
     * 这里退一步抓 HTML 按特征找地址（见 tryPageSniff）——能覆盖苹果CMS 系与
     * 「JSON 里塞 m3u8」的页面，纯 JS 拼算的地址依然拿不到。返回的 {@code note}
     * 会说明是哪种命中方式，前端据此判断可信度，不会假装成功。
     *
     * <p><b>type 2/3 怎么处理</b>：{@code url} 是 jar 内 parser 类的后缀
     * （{@code Json<后缀>} / {@code Mix<后缀>}），反射调用，语义照抄
     * Fongmi 的 {@code JarLoader.jsonExt/jsonExtMix}。
     *
     * <p><b>type 4 的真实语义</b>（读 Fongmi `ParseJob.superParse` 确认）：
     * 并行跑所有 type 1 与 type 0，先成功者胜。我们这里的并发池对四种类型
     * 一视同仁地并发，"先成功者胜"的语义不变。
     */
    private static void handleParse(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        JSONObject req;
        try {
            req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        Map<String, String> q = query(ex);
        String webUrl = req.optString("url", q.getOrDefault("url", ""));
        String flag = req.optString("flag", q.getOrDefault("flag", ""));
        String only = req.optString("name", q.getOrDefault("name", ""));
        /*
         * 多包：解析器表按站点所属包取（前端 PlayView 知道当前站点）。
         * 老客户端不带 site → 走基础包顶层表，行为与改造前一致。
         */
        String site = req.optString("site", q.getOrDefault("site", ""));
        if (webUrl.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        // 解析目标由调用方给，和 /api/proxy/stream 一样必须挡住内网，
        // 否则这个端点就成了"能读内网 JSON"的探测口。
        //
        // ★ 但**只有真正的 http(s) 地址**才校验：站点返回的常常是**加密播放串**
        //   （咕噜的 `xfy-…`、部分站的 `X-…`），它不是 URL，也不会被我们直接
        //   请求 —— tryOneParse 只是把它拼到解析器接口后面当参数发出去。
        //   误拦它等于所有加密线路都播不了（实测 2026-11-28：Gulu 全站播放
        //   一律 403 `url not allowed`，前端表现为"点播放进不去"）。
        //   内网 URL 仍然拒：那种输入会进入 tryPageSniff 的真实抓取路径。
        String lowerUrl = webUrl.toLowerCase(java.util.Locale.ROOT);
        boolean looksLikeHttpUrl = lowerUrl.startsWith("http://") || lowerUrl.startsWith("https://");
        if (looksLikeHttpUrl && !core.UrlSafety.isSafeHttpUrl(webUrl)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }

        List<ParseEntry> all = loadParses(site);
        List<ParseEntry> candidates = new ArrayList<>();
        for (ParseEntry e : all) {
            if (!only.isEmpty() && !only.equals(e.name)) continue;
            if (!serverSideParse(e.type)) continue;
            if (!only.isEmpty() || matchesFlag(e, flag)) candidates.add(e);
        }
        // flag 过滤后为空时退回全部可用类型（与 Fongmi getParses(type, flag) 一致：
        // ext.flag 是"优先适配"，不是"白名单"，否则一条没配 flag 的线路就全废）
        if (candidates.isEmpty() && only.isEmpty()) {
            for (ParseEntry e : all) if (serverSideParse(e.type)) candidates.add(e);
        }
        if (candidates.isEmpty()) {
            int unsupported = 0;
            boolean hasBrowser = false;
            for (ParseEntry e : all) {
                if (serverSideParse(e.type)) continue;
                unsupported++;
                if (e.type == 0) hasBrowser = true;
            }
            String msg;
            if (unsupported == 0) msg = "配置里没有 parses 表，无法解析";
            else if (hasBrowser) msg = "配置里的 " + unsupported + " 条解析器都依赖 WebView 嗅探，服务端跑不了";
            else msg = "配置里的 " + unsupported + " 条解析器类型服务端跑不了";
            sendJson(ex, 200, new JSONObject().put("ok", false)
                    .put("code", "PARSE_NO_CANDIDATE")
                    .put("msg", msg).put("attempts", new JSONArray()).toString());
            return;
        }

        // 并发跑：先成功者胜。用独立小池子，避免占满 POOL 把正常浏览请求挤住
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, candidates.size()));
        List<Future<JSONObject>> futures = new ArrayList<>();
        try {
            for (ParseEntry e : candidates) {
                futures.add(pool.submit(() -> tryParse(e, webUrl, flag, all, site)));
            }
            JSONObject lastError = null;
            JSONArray attempts = new JSONArray();
            long deadline = System.currentTimeMillis() + PARSE_TIMEOUT_MS;
            for (Future<JSONObject> f : futures) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                JSONObject r;
                try {
                    r = f.get(left, TimeUnit.MILLISECONDS);
                } catch (Exception ignore) {
                    continue; // 超时/异常都只算这一条失败，继续看别人
                }
                if (r != null && r.optBoolean("ok", false)) {
                    sendJson(ex, 200, r.toString());
                    return;
                }
                if (r != null) {
                    lastError = r;
                    try {
                        attempts.put(new JSONObject()
                                .put("name", r.optString("from", ""))
                                .put("code", r.optString("code", "PARSE_FAILED"))
                                .put("msg", r.optString("msg", ""))
                                .put("httpStatus", r.optInt("httpStatus", 0)));
                    } catch (Exception ignored) {
                        /* 单条明细失败不影响总结果 */
                    }
                }
            }
            JSONObject out = lastError == null ? new JSONObject() : lastError;
            out.put("ok", false);
            if (!out.has("msg")) out.put("msg", "所有解析器都没返回可用地址");
            out.put("code", out.optString("code", "PARSE_FAILED"));
            // 告诉前端到底试了几个、每个解析器为什么失败——
            // 否则用户只看到"解析失败"，无法判断是源问题还是能力不足。
            // type 0 现在也会被尝试（服务端页面嗅探），所以不再统计"跳过的浏览器解析器"。
            out.put("tried", candidates.size());
            out.put("attempts", attempts);
            sendJson(ex, 200, out.toString());
        } finally {
            pool.shutdownNow();
        }
    }

    /** `ext.flag` 为空表示"通用"；否则要求线路名命中其中一项（不区分大小写）。 */
    private static boolean matchesFlag(ParseEntry e, String flag) {
        if (e.flags.isEmpty()) return true;
        if (flag == null || flag.isEmpty()) return true;
        String f = flag.toLowerCase();
        for (String x : e.flags) {
            if (x != null && f.contains(x.toLowerCase())) return true;
        }
        return false;
    }

    /**
     * 跑一条 type1 解析器：{@code GET {entry.url}{webUrl}}，从 JSON 里取 url。
     *
     * <p>响应形状兼容两种（实测上游 `readJsonResult` 就是这么读的）：
     * 顶层 {@code url}，或 {@code data.url}。
     * 同时把响应里的 ua/referer/cookie 收进 header 带回播放器——
     * 解析出的地址大多需要和解析服务一致的 Referer 才能播。
     */
    private static JSONObject tryOneParse(ParseEntry e, String webUrl) {
        JSONObject out = new JSONObject();
        HttpURLConnection c = null;
        try {
            out.put("from", e.name);
            String target = e.url + webUrl; // CatVod 是字符串直拼，不是 URL 编码
            c = (HttpURLConnection) new URL(target).openConnection();
            c.setConnectTimeout(6_000);
            c.setReadTimeout(10_000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            java.util.Iterator<String> hk = e.header.keys();
            while (hk.hasNext()) {
                String key = hk.next();
                c.setRequestProperty(key, e.header.optString(key, ""));
            }
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                out.put("ok", false).put("msg", "解析接口 HTTP " + code)
                        .put("code", "PARSE_HTTP_" + code).put("httpStatus", code);
                return out;
            }
            String text = read(c.getInputStream());
            return resultFromParser(new JSONObject(text), e.header, e.name);
        } catch (Exception ex) {
            // android-json 的 put 抛受检异常，catch 里不能再抛
            try {
                out.put("ok", false).put("msg", "解析器请求失败")
                        .put("code", "PARSE_EXCEPTION")
                        .put("detail", ex.getClass().getSimpleName());
            } catch (Exception ignored) {
                /* 构造错误响应都失败就只能返回空对象 */
            }
            return out;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** type 1/2/3 服务端都能跑；type 0 用页面嗅探近似（见 tryPageSniff）。 */
    private static boolean serverSideParse(int type) {
        return type == 0 || type == 1 || type == 2 || type == 3;
    }

    /** 按 type 分派：1 走 HTTP 直连，2/3 反射 jar 里的 parser 类，0 走页面嗅探。 */
    private static JSONObject tryParse(ParseEntry e, String webUrl, String flag,
                                       List<ParseEntry> all, String site) {
        if (e.type == 2) return tryJsonExt(e, webUrl, all, site);
        if (e.type == 3) return tryJsonMix(e, webUrl, flag, all, site);
        if (e.type == 0) return tryPageSniff(e, webUrl);
        return tryOneParse(e, webUrl);
    }

    /**
     * type 0 的服务端近似实现。
     *
     * <p>上游是「开 WebView 打开播放页，拦请求拿媒体地址」。JVM 宿主里没有浏览器内核，
     * 所以这里退一步：抓 HTML，按常见播放页的特征找地址。覆盖的是苹果CMS 系的
     * {@code player_aaaa} 与「JSON 里塞 m3u8」两类（占网页源绝大多数），
     * 纯前端算出来的地址（JS 拼签名）依然拿不到——那种只能靠客户端 WebView。
     *
     * <p>返回的 header 带 Referer=页面地址：这类地址几乎都校验 Referer。
     */
    private static JSONObject tryPageSniff(ParseEntry e, String webUrl) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            String page = e.url.isEmpty() ? webUrl : e.url + webUrl; // 与 startWeb 的拼接方式一致
            if (!core.UrlSafety.isSafeHttpUrl(page)) return parseFail(out, "播放页地址不被允许");
            String[] got = fetchText(page, webUrl, 2);
            if (got == null) return parseFail(out, "播放页抓取失败");
            String[] hit = sniffMediaUrls(got[0], got[1]);
            if (hit == null) return parseFail(out, "页面里没有找到可播放地址（可能需要 JS 渲染）");
            /*
             * 第一档（player_config）拿到的是**播放器初始化参数**，不等于媒体地址。
             * MacCMS 有两种常见形态正好踩这里：
             *   · url 是下一层播放页（/play/123-1-1.html）
             *   · encrypt:1 时 url 是 base64
             * 不校验就直接 ok:true 返回，播放器看到的是"manifest 解析失败"，
             * 而且**永远等不到换线**——错误被归因成解码/清单问题。
             *
             * 只多跟一层：再深就不是嗅探，是把别人的站当爬虫代理了。
             */
            String resolved = resolveSniffedMedia(hit[0], got[1], 1);
            if (resolved == null) {
                return parseFail(out, "播放页没有给出媒体地址（可能是加密或需要 JS 渲染）");
            }
            if (!resolved.equals(hit[0])) {
                out.put("note", (hit[1].isEmpty() ? "" : hit[1] + "+") + "resolved");
            }
            hit = new String[]{resolved, hit[1]};
            // rules 表是否决/确认层：命中 exclude 就换下一个候选，命中 regex 就直接采信。
            // 三档正则只认"长得像媒体地址"，分不清正片和广告 CDN；rules 是配置作者
            // 针对具体站点写的，可信度更高。没有 rules 表时 ruleVerdict 返回 null，
            // 保持原行为不变。
            if (Boolean.FALSE.equals(ruleVerdict(page, hit[0]))) {
                String[] alt = sniffNextCandidate(got[0], got[1], hit[0], page);
                if (alt == null) return parseFail(out, "候选地址被 rules 表排除");
                hit = alt;
            }
            JSONObject header = new JSONObject();
            header.put("Referer", got[1]);
            header.put("User-Agent", "Mozilla/5.0");
            out.put("ok", true).put("url", hit[0]).put("header", header.toString());
            if (!hit[1].isEmpty()) out.put("note", hit[1]);
            return out;
        } catch (Throwable t) {
            return parseFail(out, "页面嗅探失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 抓页面；{@code depth} 是还能跟几层 iframe。
     *
     * <p>返回 {@code {html, finalUrl}}，finalUrl 用来把相对地址补全、并作为 Referer。
     * 每跳都过严格 SSRF 校验：iframe 的地址来自对方页面，不能无条件信任。
     */
    private static String[] fetchText(String url, String referer, int depth) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(6_000);
            c.setReadTimeout(8_000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setRequestProperty("Referer", referer);
            int code = c.getResponseCode();
            String location = c.getHeaderField("Location");
            if (code >= 300 && code < 400 && location != null && depth > 0) {
                String next = new URL(new URL(url), location).toString();
                if (!core.UrlSafety.isSafeHttpUrl(next)) return null;
                c.disconnect();
                return fetchText(next, referer, depth - 1);
            }
            if (code < 200 || code >= 300) return null;
            String text = readLimited(c.getInputStream(), 600_000);
            String base = c.getURL() == null ? url : c.getURL().toString();
            // 页面里常把播放器地址放在 iframe：跟一层（同源才跟，避免变成任意外链抓取器）
            String iframe = firstIframe(text, base);
            if (iframe != null && depth > 0 && sameOrigin(iframe, base)
                    && core.UrlSafety.isSafeHttpUrl(iframe)) {
                String[] inner = fetchText(iframe, base, depth - 1);
                if (inner != null && sniffMediaUrls(inner[0], inner[1]) != null) return inner;
            }
            return new String[]{text, base};
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 读最多 max 字节：播放页再大也只需要头部这些字符。 */
    private static String readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            int take = Math.min(n, max - total);
            if (take <= 0) break;
            bos.write(buf, 0, take);
            total += take;
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String firstIframe(String html, String base) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<iframe[^>]+src=[\"']([^\"']+)[\"']", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(html);
        while (m.find()) {
            try {
                String abs = new URL(new URL(base), m.group(1)).toString();
                if (abs.startsWith("http")) return abs;
            } catch (Exception ignored) {
                /* 坏地址跳过 */
            }
        }
        return null;
    }

    private static boolean sameOrigin(String a, String b) {
        try {
            URL ua = new URL(a);
            URL ub = new URL(b);
            return ua.getHost().equalsIgnoreCase(ub.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 从页面文本里找媒体地址。返回 {@code {url, 命中方式}}，找不到返回 null。
     *
     * <p>顺序就是可信度顺序：先苹果CMS 的 player_aaaa（结构化的），再 JSON 字段，
     * 最后才是裸地址（裸地址可能是广告位 / 预告片）。
     *
     * <p>预处理要先还原转义再匹配：页面里 {@code \/} 与 {@code \u002F} 很常见，
     * 不还原就会把 {@code https:\/\/x\/a.m3u8} 当成相对路径。
     */
    static String[] sniffMediaUrls(String html, String base) {
        if (html == null || html.isEmpty()) return null;
        String t = html.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/");
        // 1) 苹果CMS：player_aaaa={"url":"..."}
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("player_[a-z]+\\s*=\\s*\\{[^}]*?\"url\"\\s*:\\s*\"([^\"]+)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) {
            String raw = m.group(1);
            /*
             * MacCMS 的 encrypt:1 会把真实地址塞成 base64。
             * 这种值**不能当相对路径补全**（补完就成了 /aHR0c… 这种假地址），
             * 原样交给 resolveSniffedMedia 去解码。
             */
            if (decodeBase64Media(raw) != null) {
                return new String[]{raw, "player_config_b64"};
            }
            return new String[]{absolutize(raw, base), "player_config"};
        }
        // 2) JSON 字段：url/src/file 里带 .m3u8 / .mp4
        m = java.util.regex.Pattern
                .compile("\"(?:url|src|file|video|playurl)\"\\s*:\\s*\"([^\"]{4,600}?\\.(?:m3u8|mp4)[^\"]*)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) return new String[]{absolutize(m.group(1), base), "json_field"};
        // 3) 裸地址（用空格/引号/尖括号收边界，不用 \s，避免转义层数出错）
        m = java.util.regex.Pattern
                .compile("https?://[^\"'<> \\\\]{4,600}?\\.(?:m3u8|mp4)(?:\\?[^\"'<> \\\\]*)?",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) return new String[]{m.group(), "bare_url"};
        return null;
    }

    /** 这个地址看起来就是媒体本身（而不是网页或一段 base64）。 */
    private static boolean looksLikeMediaUrl(String u) {
        if (u == null || u.isEmpty()) return false;
        return u.toLowerCase().matches("(?s).*\\.(m3u8|mp4|flv|mkv|m4s|ts|mov|webm)(\\?.*)?$");
    }

    /**
     * base64 形态的播放地址（MacCMS 的 {@code encrypt:1}）。
     *
     * <p>解出来必须还是媒体地址才算：正常 URL 偶尔也会"看起来像 base64"，
     * 少这一步会把真地址解成一串乱码。
     */
    private static String decodeBase64Media(String s) {
        if (s == null) return null;
        String t = s.trim().replace('-', '+').replace('_', '/').replaceAll("\\s", "");
        if (t.length() < 16) return null;
        try {
            String dec = new String(java.util.Base64.getDecoder().decode(t),
                    StandardCharsets.UTF_8).trim();
            if (dec.startsWith("http") && looksLikeMediaUrl(dec)) return dec;
        } catch (Throwable ignored) {
            /* 不是合法 base64：按普通地址处理 */
        }
        return null;
    }

    /**
     * 把一个嗅探结果解析成真正的媒体地址。
     *
     * <p>顺序：本来就是媒体 → base64 解一次 → 当播放页再嗅一层（限深）。
     * 返回 null 表示"这个页面确实没给媒体地址"——调用方要报解析失败，
     * 而不是把网页/base64 当播放地址交给播放器（那样报的是 manifest 解析失败，
     * 用户永远等不到换线）。
     */
    private static String resolveSniffedMedia(String url, String base, int depth) {
        if (url == null || url.isEmpty()) return null;
        if (looksLikeMediaUrl(url)) return url;
        String dec = decodeBase64Media(url);
        if (dec != null) return dec;
        if (depth <= 0) return null;
        if (url.equals(base)) return null;
        if (!core.UrlSafety.isSafeHttpUrl(url)) return null;
        String[] page = fetchText(url, base, 1);
        if (page == null) return null;
        String[] inner = sniffMediaUrls(page[0], page[1]);
        if (inner == null) return null;
        return resolveSniffedMedia(inner[0], page[1], depth - 1);
    }

    /**
     * 被 rules 排除后找下一个候选：把页面里**所有**媒体地址按同样三档顺序列出，
     * 跳过已经试过的那个，返回第一个没被 rules 排除的。
     *
     * <p>为什么需要它：一个播放页常有多个 .m3u8（预告片、广告、正片），
     * 三档正则只能给出第一个，被 rules 判为广告后如果直接放弃，
     * 就等于"明明有正片地址却报告解析失败"。
     */
    private static String[] sniffNextCandidate(String html, String base, String tried, String page) {
        if (html == null || html.isEmpty()) return null;
        String t = html.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/");
        // 收集全部候选（按可信度：player_config > json_field > bare_url）
        List<String[]> all = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("player_[a-z]+\\s*=\\s*\\{[^}]*?\"url\"\\s*:\\s*\"([^\"]+)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{absolutize(m.group(1), base), "player_config"});
        m = java.util.regex.Pattern
                .compile("\"(?:url|src|file|video|playurl)\"\\s*:\\s*\"([^\"]{4,600}?\\.(?:m3u8|mp4)[^\"]*)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{absolutize(m.group(1), base), "json_field"});
        m = java.util.regex.Pattern
                .compile("https?://[^\"'<> \\\\]{4,600}?\\.(?:m3u8|mp4)(?:\\?[^\"'<> \\\\]*)?",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{m.group(), "bare_url"});

        java.util.Set<String> seen = new java.util.HashSet<>();
        seen.add(tried);
        for (String[] c : all) {
            if (c[0] == null || !seen.add(c[0])) continue;
            if (Boolean.FALSE.equals(ruleVerdict(page, c[0]))) continue;
            return c;
        }
        return null;
    }

    private static String absolutize(String u, String base) {
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        try {
            return new URL(new URL(base), u).toString();
        } catch (Exception e) {
            return u;
        }
    }

    /**
     * 把解析器返回的 JSON 统一收敛成前端认的形状。
     *
     * <p>三种来源（type1 的 HTTP、type2/3 的 jar 类）字段命名一致，只有类型不同，
     * 所以这里不区分来源——字段映射写两遍迟早会漂。
     */
    private static JSONObject resultFromParser(JSONObject json, JSONObject configuredHeader, String from) throws Exception {
        JSONObject out = new JSONObject();
        out.put("from", from == null ? "" : from);
        String url = json.optString("url", "");
        if (url.isEmpty()) {
            JSONObject data = json.optJSONObject("data");
            if (data != null) url = data.optString("url", "");
        }
        if (url.isEmpty() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            out.put("ok", false).put("msg", "解析接口未返回可用地址");
            return out;
        }
        JSONObject header = new JSONObject();
        java.util.Iterator<String> jk = json.keys();
        while (jk.hasNext()) {
            String key = jk.next();
            String lower = key.toLowerCase();
            if (lower.equals("ua")) header.put("User-Agent", json.optString(key, ""));
            else if (lower.equals("referer")) header.put("Referer", json.optString(key, ""));
            else if (lower.equals("cookie")) header.put("Cookie", json.optString(key, ""));
        }
        JSONObject inner = json.optJSONObject("header");
        if (inner != null) {
            java.util.Iterator<String> ik = inner.keys();
            while (ik.hasNext()) {
                String key = ik.next();
                header.put(key, inner.optString(key, ""));
            }
        }
        if (configuredHeader != null) {
            java.util.Iterator<String> ek = configuredHeader.keys();
            while (ek.hasNext()) {
                String key = ek.next();
                if (!header.has(key)) header.put(key, configuredHeader.optString(key, ""));
            }
        }
        out.put("ok", true).put("url", url);
        if (header.length() > 0) out.put("header", header.toString());
        // 解析器可能要求"再解析一次"（返回的还是网页地址），带上 jx 让前端决定
        String jx = json.optString("jx", "");
        if (!jx.isEmpty()) out.put("jx", jx);
        return out;
    }

    /**
     * type 2（jsonExt）：{@code url} 是 jar 里 parser 类的后缀，例如 {@code Basic}
     * 对应 {@code com.github.catvod.parser.JsonBasic}。
     *
     * <p>不能自己实现这套语义：parser 类是 jar 内的具体实现（Basic / Parallel /
     * Sequence），各自有不同的并发与降级策略，我们只负责按 CatVod 的入参形态调用。
     *
     * <p>入参 {@code jxs} 是「解析器名 → 解析器地址」，地址里要带上 {@code cat_ext}
     * （base64 后的 ext），parser 靠它才知道用哪个 header / flag。
     */
    private static JSONObject tryJsonExt(ParseEntry e, String webUrl, List<ParseEntry> all,
                                         String site) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            LinkedHashMap<String, String> jxs = new LinkedHashMap<>();
            for (ParseEntry x : all) {
                if (x.type == 1 && !x.name.isEmpty()) jxs.put(x.name, extUrl(x));
            }
            Class<?> cls = loadClassForSite(site, "com.github.catvod.parser.Json" + e.url);
            java.lang.reflect.Method m = cls.getMethod("parse", LinkedHashMap.class, String.class);
            JSONObject r = (JSONObject) m.invoke(null, jxs, webUrl);
            if (r == null) {
                out.put("ok", false).put("msg", "解析器 " + e.url + " 没有返回结果");
                return out;
            }
            return resultFromParser(r, e.header, e.name);
        } catch (ClassNotFoundException nf) {
            return parseFail(out, "jar 里没有 Json" + e.url + "（可用的：Basic/Parallel/Sequence）");
        } catch (Throwable t) {
            return parseFail(out, "解析器 " + e.url + " 执行失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * type 3（jsonExtMix）：url 指向 {@code Mix<后缀>}（jar 内有 Demo / Web）。
     *
     * <p>与 type 2 的差别是入参：每个解析器给三件套 {@code {type, ext, url}}，
     * 另外单独传站点名与 flag —— 同一条线路在不同站点下要选不同的解析器。
     */
    private static JSONObject tryJsonMix(ParseEntry e, String webUrl, String flag,
                                         List<ParseEntry> all, String site) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
            for (ParseEntry x : all) {
                if (!x.name.isEmpty()) jxs.put(x.name, mixMap(x));
            }
            Class<?> cls = loadClassForSite(site, "com.github.catvod.parser.Mix" + e.url);
            java.lang.reflect.Method m = cls.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
            JSONObject r = (JSONObject) m.invoke(null, jxs, e.name, flag == null ? "" : flag, webUrl);
            if (r == null) {
                out.put("ok", false).put("msg", "解析器 " + e.url + " 没有返回结果");
                return out;
            }
            return resultFromParser(r, e.header, e.name);
        } catch (ClassNotFoundException nf) {
            return parseFail(out, "jar 里没有 Mix" + e.url + "（可用的：Demo/Web）");
        } catch (Throwable t) {
            return parseFail(out, "解析器 " + e.url + " 执行失败：" + t.getClass().getSimpleName());
        }
    }

    /** catch 里不能再抛受检异常（android-json 的 put 是受检的），统一走这里。 */
    private static JSONObject parseFail(JSONObject out, String msg) {
        try {
            out.put("ok", false).put("msg", msg);
        } catch (Exception ignored) {
            /* 连错误信息都写不进去就只能返回原对象 */
        }
        return out;
    }

    /**
     * CatVod 的 {@code Parse.extUrl()}：ext 非空且 url 带查询串时，把 ext 以
     * {@code cat_ext=} 塞进查询串——parser 类只拿得到 URL，靠这个参数还原配置。
     */
    private static String extUrl(ParseEntry e) {
        int q = e.url.indexOf('?');
        if (e.extJson.isEmpty() || e.extJson.equals("{}") || q < 0) return e.url;
        return e.url.substring(0, q + 1) + "cat_ext=" + b64Url(e.extJson) + "&" + e.url.substring(q + 1);
    }

    /** CatVod 的 {@code Parse.mixMap()}：type 3 每个解析器交给 parser 的三件套。 */
    private static HashMap<String, String> mixMap(ParseEntry e) {
        HashMap<String, String> m = new HashMap<>();
        m.put("type", String.valueOf(e.type));
        m.put("ext", e.extJson.isEmpty() ? "{}" : e.extJson);
        m.put("url", e.url);
        return m;
    }

    /**
     * URL-safe base64（与 android {@code Base64.URL_SAFE} 同字母表、带 padding）。
     *
     * <p>刻意不按 android 的 76 列折行：折行后的 {@code \n} 会被 parser 当数据解，
     * 上游那个写法在 ext 超长时本身就是坏的；短的 ext（现实里全部）两者一致。
     */
    private static String b64Url(String s) {
        try {
            return java.util.Base64.getUrlEncoder().encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- search all

    // ---------------------------------------------------------------- 异步搜索任务

    /**
     * 一次搜索任务的可读快照。
     *
     * <p><b>为什么要有这个东西</b>：原来 {@code POST /api/search} 在**请求线程**里
     * 跑完整个聚合（实测 2~8 秒，搜索不到的词会跑满 20 秒）。而请求线程池只有
     * 12 个（{@code POOL}），实测 12 个并发搜索就能把池占满 —— 此时
     * {@code /api/health} 的延迟从毫秒级涨到 **9.1 秒**，表现为"整个应用卡死"。
     *
     * <p>拆成"启动任务 + 轮询快照"之后：
     * <ul>
     *   <li>搜索在后台线程跑，占多久都不影响其他接口</li>
     *   <li>轮询是毫秒级短请求</li>
     *   <li>收尾可以放心放大（现在 15 秒），因为不再占请求线程</li>
     *   <li>用户看到前几条就能点进详情，后端继续搜 —— 详情走别的线程，互不影响</li>
     * </ul>
     */
    static final class SearchTask {
        final String id;
        final String wd;
        final long startedAt = System.currentTimeMillis();
        /**
         * 当前已完成聚合的结果（按完成顺序）——**只由聚合线程访问**。
         *
         * <p>轮询端点不读这个 map，读下面的 {@link #snapshot}。
         */
        final Map<String, JSONObject> merged = new LinkedHashMap<>();
        /**
         * 已序列化的结果快照（整段 JSON 数组文本），由聚合线程周期性整体替换。
         *
         * <p><b>为什么不用共享 map + 锁</b>：踩过（实测极米 Z6X Pro / Android 9 /
         * armeabi-v7a，累计 20+ 次 `data_app_native_crash`）——
         * <pre>
         *   signal 6 (SIGABRT), tid: HeapTaskDaemon
         *   Abort message: '/dev/ashmem/dalvik-main space (region space) (deleted)'
         *   art::gc::Verification::LogHeapCorruption
         *   art::gc::collector::ConcurrentCopying::MarkNonMoving
         * </pre>
         * 只要"聚合线程写、轮询线程读"共享同一个可变对象图，无论怎么加锁，
         * 总有窗口让 GC 在标记阶段看到被并发修改的对象。ART 的并发拷贝 GC
         * 直接把进程 abort（不是抛 OOM，捕不到也记不下）。
         *
         * <p>改成**只发布不可变的 String**：聚合线程算好整段 JSON 后一次性
         * volatile 赋值，轮询线程只读这个引用再拼进响应。String 不可变，
         * 两个线程之间没有任何共享可变状态，GC 也就没有机会看到不一致。
         */
        volatile String snapshot = "[]";
        /** 快照对应的条目数。 */
        volatile int snapshotCount;
        /** 上次发布快照的时间（只由聚合线程读写）。 */
        long lastPublishAt;
        volatile boolean done;
        volatile long finishedAt;
        volatile int returned;
        volatile int total;
        /**
         * 本轮因命中噪音词被剔除的条目数。
         *
         * <p>必须报给前端：不报的话用户看到结果变少会以为源站没有，
         * 而其实是自己配的词表滤掉了（设置页改完忘了自己开过滤很常见）。
         */
        volatile int noiseFiltered;
        /** rank 模式下被标记降级的条数（filter 模式恒为 0）。 */
        volatile int noiseDowngraded;
        volatile String error;
        /** 发起这次搜索的客户端链路 id（可能为空：没有业务动作时） */
        final String traceId;
        /**
         * 用户点了「停止搜索」。
         *
         * <p>聚合循环在每个站点间隙检查它并提前收尾；已经在跑的源不再等，
         * 已产出的结果留在快照里（前端停止轮询后仍可见）。
         */
        volatile boolean cancelled;

        SearchTask(String id, String wd, String traceId) {
            this.id = id;
            this.wd = wd;
            this.traceId = traceId == null ? "" : traceId;
        }
    }

    private static final Map<String, SearchTask> SEARCH_TASKS = new ConcurrentHashMap<>();
    /**
     * 搜索编排线程池：只负责"启动 searchAll 并写回状态"，不干具体抓取。
     *
     * <p>与 {@code FANOUT} 分开是硬要求 —— searchAll 内部要用 FANOUT 提交全部源，
     * 如果编排本身也占 FANOUT，就成了"池中任务等同池任务"，见 startSearchTask 的注释。
     *
     * <p>cached 池：一次搜索占一个，结束后释放；并发搜索（用户快速改词）时短暂多几个。
     */
    /**
     * 搜索编排池：无上限的 cached 池在并发搜索多时会按搜索数建线程（日志 A7）。
     * 固定 8 个足够（一次搜索只占 1 个，且真正并发在 FANOUT）；
     * 超出的搜索排队，快照显示 0 条直到轮到——可接受，且不再无限涨线程。
     */
    private static final ExecutorService SEARCH_ORCH = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "meow-search-orch");
        t.setDaemon(true);
        return t;
    });
    /** 任务保留时长：够用户从详情页返回后还能看到结果，又不至于积压内存。 */
    /** 完成任务的最短保留时间（用户从详情页返回后还能看到结果）。 */
    private static final long SEARCH_TASK_MIN_TTL_MS = 60_000L;
    /** 最多保留几个任务 —— 低内存设备上这个比 TTL 更重要。 */
    private static final int SEARCH_TASK_MAX_KEPT = 3;

    /**
     * 清理过期/过多的搜索任务。
     *
     * <p><b>为什么要限个数而不只是 TTL</b>：实测极米 Z6X Pro（堆上限 192MB），
     * 连续 6 次搜索后进程被杀。每个完成任务都留着 `merged`（36 条结果对象 +
     * 每个 entry 的 sources 数组），5 分钟 TTL 下连续搜索会一直累积，
     * 顶到堆上限就 OOM，然后被极米的 `xgimi_reclaimservice` 干掉。
     *
     * <p>真机上用户也可能"搜一个词 → 换一个词 → 再换"，一分钟内好几次。
     * 所以：保留最近 3 个 + 最少 60 秒，超出的立刻丢。
     */
    private static void pruneSearchTasks() {
        long now = System.currentTimeMillis();
        java.util.List<SearchTask> done = new java.util.ArrayList<>();
        for (SearchTask t : SEARCH_TASKS.values()) if (t.done) done.add(t);
        // 先按时间清掉超过 60 秒的
        for (SearchTask t : done) {
            if (now - t.finishedAt > SEARCH_TASK_MIN_TTL_MS) SEARCH_TASKS.remove(t.id);
        }
        // 仍然超过上限 → 从最老的开始删（保留正在跑的不动）
        if (SEARCH_TASKS.size() > SEARCH_TASK_MAX_KEPT) {
            java.util.List<SearchTask> finished = new java.util.ArrayList<>();
            for (SearchTask t : SEARCH_TASKS.values()) if (t.done) finished.add(t);
            finished.sort((a, b) -> Long.compare(a.finishedAt, b.finishedAt));
            int excess = SEARCH_TASKS.size() - SEARCH_TASK_MAX_KEPT;
            for (int i = 0; i < excess && i < finished.size(); i++) {
                SEARCH_TASKS.remove(finished.get(i).id);
            }
        }
    }

    /** 把任务当前状态序列化成轮询响应。 */
    private static String taskJson(SearchTask t, boolean includeGroups) {
        /*
         * 普通字段用 JSONObject 拼（自带正确转义），
         * 只有 `groups` 是手工拼的 —— 它是聚合线程已序列化好的不可变文本，
         * 塞进 JSONObject 会被当普通字符串转义成 "groups":"[...]"。
         */
        String head;
        try {
            JSONObject o = new JSONObject();
            o.put("taskId", t.id);
            o.put("done", t.done);
            o.put("returned", t.returned);
            o.put("total", t.total);
            o.put("noiseFiltered", t.noiseFiltered);
            o.put("noiseDowngraded", t.noiseDowngraded);
            o.put("wd", t.wd);
            if (t.error != null) o.put("error", t.error);
            String h = o.toString();
            head = h.substring(0, h.length() - 1);   // 去掉结尾的 }
        } catch (Throwable e) {
            head = "{\"taskId\":\"\"";
        }
        StringBuilder sb = new StringBuilder(head);
        if (includeGroups) {
            sb.append(",\"groups\":").append(t.snapshot)
              .append(",\"count\":").append(t.snapshotCount);
        }
        sb.append('}');
        return sb.toString();
    }

    /**
     * 把当前聚合结果序列化成不可变快照发布出去。
     *
     * <p>由聚合线程调用（唯一写者），轮询线程只读 {@code task.snapshot}。
     * 这样两个线程之间没有任何共享可变对象 —— 这是 ART 并发拷贝 GC 报
     * "堆损坏" 的根因（见 SearchTask.snapshot 的注释）。
     */
    private static void publishSnapshot(SearchTask t, Map<String, JSONObject> merged) {
        publishSnapshot(t, merged, false);
    }

    /**
     * @param force true = 忽略节流，必定发布（收尾时用）
     */
    private static void publishSnapshot(SearchTask t, Map<String, JSONObject> merged, boolean force) {
        try {
            /*
             * ★ 节流：最多每 800ms 发布一次，且"条目数没变就不发"。
             *
             * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a，累计 22 次
             * `data_app_native_crash`，全部是 `HeapTaskDaemon` + region-space GC
             * 的 `LogHeapCorruption`）：每次发布都 `arr.toString()` 生成一份完整
             * JSON 文本。44 个源、每个源若干条结果，一轮搜索会生成几十份
             * 几 KB~几十 KB 的短命 String，加上 JSONObject 中转，
             * 正好踩中 Android 9 region-space 的并发拷贝 GC 的已知脆弱点 ——
             * 它在标记阶段看到跨 region 引用不一致就直接 abort 进程。
             *
             * 这里把发布频率压到"最多 1.25 次/秒"，且条目数不变就不重新序列化。
             * 用户侧感知不到差别（前端本来就是 500ms 轮询一次），
             * 但短命大对象数量降低一个量级。
             */
            long now = System.currentTimeMillis();
            synchronized (merged) {
                int size = merged.size();
                /*
                 * 32 位（小堆）用**纯时间节流**：搜索时每收一个源 size 都会变，
                 * 原来"size 变了就发"等于没节流 —— 44 个源 = 44 次全量序列化。
                 * 实测这台极米在聚合搜索时正是死在这类短命大对象上
                 * （HeapTaskDaemon + LogHeapCorruption）。前端本来就是 500ms
                 * 轮询，1.5 秒一份快照完全够用；收尾 force 一次保证完整。
                 */
                // is32BitAndroid() 而不是 is32Bit()：后者读 sun.arch.data.model，
                // ART 上取不到恒 false → 节流从未生效（踩过，串行那边同源 bug）
                boolean lowMem = dalvikHeapLimitMB() > 0 && is32BitAndroid();
                if (!force) {
                    if (lowMem) {
                        if (now - t.lastPublishAt < 1_500L) return;
                    } else if (size == t.snapshotCount && now - t.lastPublishAt < 1_500L) {
                        return;
                    }
                }
                t.snapshotCount = size;
                t.lastPublishAt = now;
                JSONArray arr = new JSONArray();
                for (JSONObject v : merged.values()) arr.put(v);
                t.snapshot = arr.toString();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 建一个后台搜索任务，立刻返回 taskId。
     *
     * <p>任务跑在 {@link FANOUT} 上而不是请求线程里 —— 这正是"不占请求池"的关键。
     */
    private static String startSearchTask(String body) {
        pruneSearchTasks();
        String id = Long.toString(System.currentTimeMillis(), 36)
                + Integer.toString(java.util.concurrent.ThreadLocalRandom.current().nextInt(1 << 20), 36);
        String wd = "";
        try {
            wd = new JSONObject(body).optString("wd", "");
        } catch (Throwable ignored) {
        }
        final SearchTask task = new SearchTask(id, wd, core.Trace.currentTraceId());
        SEARCH_TASKS.put(id, task);
        final String payload = body;
        /*
         * ★ 编排线程必须独立，不能跑在 FANOUT 上。
         *
         * 踩过（实测极米 Z6X Pro：连续两次全量搜索后网关彻底不响应）：
         * searchAll 内部会往 FANOUT 提交全部源的任务，而它自己又跑在 FANOUT 上 ——
         * 这是"池中任务等待同池任务"的线程饥饿。FANOUT 在 4 核设备上只有 8 个线程
         * （cores*2），一个搜索任务占 1 个去等另外 270 个任务，再叠上并发搜索，
         * 池很快被"等待者"填满，提交被 AbortPolicy 拒掉，而等待者永远等不到完成。
         * 表现：进程活着、端口连不上、/api/health 超时。
         *
         * 用独立的单线程调度器：它只负责"启动一次 searchAll 并写回状态"，
         * 真正的并发仍然由 FANOUT 承担，两者职责分开。
         */
        SEARCH_ORCH.execute(() -> {
            long t0 = System.currentTimeMillis();
            try {
                searchAll(payload, task);
            } catch (Throwable t) {
                task.error = String.valueOf(t);
            } finally {
                LAST_SEARCH_MS = System.currentTimeMillis() - t0;
                // 无论正常结束还是抛异常都要置 done，否则前端永远轮询下去
                task.done = true;
                task.finishedAt = System.currentTimeMillis();
            }
        });
        return taskJson(task, false);
    }

    /**
     * 搜索别名缓存：norm 关键词 -> {alias, expireAt}。
     *
     * <p>只对「短 + 带数字」的疑似缩写词调用豆瓣 suggest（如复联五、唐探3），
     * 正常影视名不产生额外网络请求；命中或未命中都缓存 6 小时，避免重复搜时
     * 再等豆瓣。结果为空串表示确认过没有可靠别名。
     */
    private static final Map<String, String[]> SEARCH_ALIAS_CACHE = new ConcurrentHashMap<>();
    private static final long SEARCH_ALIAS_TTL_MS = 6L * 3600_000L;

    private static String resolveSearchAlias(String wd) {
        String w = norm(wd);
        if (w.length() < 3 || w.length() > 4) return wd;
        boolean hasDigit = false;
        for (int i = 0; i < w.length(); i++) {
            if (Character.isDigit(w.charAt(i))) { hasDigit = true; break; }
        }
        if (!hasDigit) return wd;
        long now = System.currentTimeMillis();
        String[] hit = SEARCH_ALIAS_CACHE.get(w);
        if (hit != null && hit.length > 1) {
            try {
                if (now < Long.parseLong(hit[1])) {
                    return hit[0] == null || hit[0].isEmpty() ? wd : hit[0];
                }
            } catch (Throwable ignored) {
            }
        }
        String alias = "";
        try {
            org.json.JSONArray arr = core.Scrape.suggest(wd);
            if (arr != null) {
                for (int i = 0; i < arr.length() && i < 6; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String type = o.optString("type", "");
                    if (!type.isEmpty() && !"movie".equals(type) && !"tv".equals(type)) continue;
                    String raw = o.optString("title", "");
                    String t = norm(raw);
                    /*
                     * 只在「明确扩写」时采用：
                     *   复联5 → 复仇者联盟5（有序子序列、变长、原文不是字面包含）
                     * 流浪地球2 → 流浪地球2 这类不扩写的不动，避免改坏原词。
                     */
                    if (t.length() <= w.length()) continue;
                    if (t.contains(w)) continue;
                    if (!isOrderedSubsequence(w, t)) continue;
                    alias = raw;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        SEARCH_ALIAS_CACHE.put(w, new String[]{alias, String.valueOf(now + SEARCH_ALIAS_TTL_MS)});
        if (SEARCH_ALIAS_CACHE.size() > 128) {
            for (Map.Entry<String, String[]> e : SEARCH_ALIAS_CACHE.entrySet()) {
                try {
                    if (now >= Long.parseLong(e.getValue()[1])) SEARCH_ALIAS_CACHE.remove(e.getKey());
                } catch (Throwable ignored) {
                }
            }
        }
        return alias.isEmpty() ? wd : alias;
    }

    private static String searchAll(String body) throws Exception {
        return searchAll(body, null);
    }

    /**
     * @param task 非 null 时把聚合进度实时写进它（轮询端点读这个）
     */
    private static String searchAll(String body, SearchTask task) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        String inputWd = req.optString("wd", "");
        if (inputWd.isEmpty()) return "{\"groups\":[]}";
        String resolvedWd = resolveSearchAlias(inputWd);
        if (!resolvedWd.equals(inputWd)) {
            core.LogBuffer.info("search", "别名扩展：「" + inputWd + "」→「" + resolvedWd + "」");
        }
        final String wd = resolvedWd;
        SEARCH_ROUNDS.incrementAndGet();
        int skippedDegraded = 0;
        /*
         * 噪音词表：用户自行维护（设置 → 搜索与源），命中即从聚合结果里剔除。
         *
         * <p>为什么每轮只读一次：policy.json 是本地文件，但每条结果都读盘会
         * 把这个方法变成 I/O 密集 —— 270 个源、上千条结果时差异明显。搜索是
         * 秒级操作，改完词表下一轮生效完全够用。
         *
         * <p>为什么不删掉前端 searchRank.ts 的 UGC_RE 而只留这个：那个在
         * **前端只做降权**（"解说"排后面但仍然可见），因为有人就是找解说合集；
         * 这里是**用户主动开启**的硬过滤。两者目的不同，不能互相替代。
         */
        java.util.List<String> noiseWords = noiseWords();
        /*
         * 词表的两种作用方式（设置页可选）：
         *   filter —— 命中即从聚合结果里剔除（默认，用户提需求时的原意）
         *   rank   —— 保留但排到最后，用户偶尔想看解说时不必反复改词表
         * 为什么要给这个开关：有人把"解说"当噪音、有人偶尔就想看解说合集。
         * 强制二选一都不对，而"改词表开关"太粗暴（词表内容会丢）。
         */
        boolean noiseFilterMode = !"rank".equals(noiseMode());
        java.util.concurrent.atomic.AtomicInteger noiseHit =
                new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger noiseMarked =
                new java.util.concurrent.atomic.AtomicInteger(0);

        List<String> targets = new ArrayList<>();
        JSONArray reqSites = req.optJSONArray("sites");
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) targets.add(reqSites.optString(i));
        } else {
            // 在 SITES 上同步地做一次快照，再遍历快照。
            // 导入配置会在另一线程 clear+put 整张表，直接遍历 keySet 会撞
            // ConcurrentModificationException，表现为"搜索偶发 500"。
            synchronized (SITES) {
                targets.addAll(SITES.keySet());
            }
            /*
             * 只跳过两种：手动停用、环境不支持（配置缺失 / 运行时没接）。
             * 见 HealthRoutes.isSkipped 的说明 —— "自动降级 30 分钟"已删除。
             */
            List<String> alive = new ArrayList<>();
            int skipped = 0;
            /*
             * ★ 不按"源的类型"跳过任何站点。
             *
             * 早先这里有一段"脚本运行时不可用 → 整类跳过 227 个脚本源"的逻辑，
             * 已删除。理由（2026-10-30 复核）：
             *   - 跳过是对用户可见的功能损失，容器恢复后也发现不了
             *   - 上游影视仓的做法是**只排序、永不跳过**（SiteHealthStore
             *     的 skip() 只排除空 key 与推送站）
             *   - 真正要治的是"慢源占满并发槽"，那由 callScriptRuntime 的
             *     熔断机制解决：容器挂了就把超时压到 1 秒快速失败，
             *     源仍参与每一轮，恢复后第一次调用即可自证可用
             */
            /*
             * 硬阈值：连续 2 次超时的源本轮不提交。
             *
             * 与 isSiteSkipped 的区别：
             *   - isSiteSkipped = "永远不该搜"（用户停用 / 环境不支持）
             *   - isTimeoutSkipped = "现在搜它只是白占 8 秒并发槽"
             *
             * 实测背景（OECT）：TingBook 卡 76 秒、Tvyb 卡 31 秒，
             * 健康分排序只能让它们排到末尾，但 270 个源 ÷ 12 并发意味着
             * 排最后也照样会被提交 —— 整轮被拖到 20 秒。
             *
             * 不设时间窗：任意一次非超时结果立刻清零（见 recordTimeout），
             * 所以不存在"被跳过很久"的问题。
             */
            int timeoutSkipped = 0;
            /*
             * ★ 运行时挂了 → 整类刨除脚本源。
             *
             * 所有 .js 源共用同一个 drpy 容器，属同一故障域：容器不可用时
             * 226 个源一个都不可能成功，继续提交只是把并发槽一个个喂给
             * 1~8 秒超时。实测（2026-10-30 OECT）：不刨除时整轮 23~30 秒
             * 且撞满总预算，jar 源的 36 条结果被 226 个必败源拖住。
             *
             * 只影响**本轮**：探测结果缓存 15 秒，容器恢复后下一次
             * 探测通过就立刻恢复参与，不需要重启。
             */
            final boolean rtUsable = scriptRuntimeUsable();
            int rtSkipped = 0;
            /*
             * 已确认失效的源（累计失败多、近期没成功过）。
             *
             * 见 HealthRoutes.isFailedSkipped 的说明：OECT 上近百个 drpy 源
             * 指向已关停的站点，drpy 每次 `fetch failed`。它们既不超时
             * （timeoutStreak 不涨）、也不是 unsupported（配置合法），
             * 旧逻辑一个都拦不住，每轮各烧 3~6 秒。
             */
            int failedSkipped = 0;
            int slowEmptySkipped = 0;
            int guardSkipped = 0;
            for (String s : targets) {
                if (isSiteSkipped(s)) {
                    skipped++;
                    continue;
                }
                /*
                 * 加密源熔断：这个源在自己的调用里把 JVM 打死过（core/GuardBreaker）。
                 * 聚合搜索每轮提交 12 路并发，再碰它一次就是再闪退一次，
                 * 所以从提交列表里直接摘掉，并在本轮日志里留一行痕迹。
                 */
                if (core.Jars.isGuardSite(s) && core.GuardBreaker.blocked(s)) {
                    guardSkipped++;
                    continue;
                }
                if (!rtUsable && isScriptApi(API.get(s))) {
                    rtSkipped++;
                    continue;
                }
                if (routes.HealthRoutes.isFailedSkipped(s)) {
                    failedSkipped++;
                    continue;
                }
                if (routes.HealthRoutes.isTimeoutSkipped(s)) {
                    timeoutSkipped++;
                    continue;
                }
                /*
                 * 慢且空（结构性慢源 Gulu 这类）：连续 3 次跑满预算还是空，
                 * 临时不提交。否则每轮都要为它等 10 秒，而它什么也不给。
                 * 有内容或快速返回会清零，TTL 到期自动再试一次。
                 */
                if (routes.HealthRoutes.isSlowEmptySkipped(s)) {
                    slowEmptySkipped++;
                    continue;
                }
                alive.add(s);
            }
            if (rtSkipped > 0) {
                core.LogBuffer.warn("search",
                        "jsRuntime 不可用，本轮跳过 " + rtSkipped + " 个脚本源（jar 源照常搜）");
                System.err.println("[search] jsRuntime DOWN, skip " + rtSkipped + " script sites");
            }
            if (failedSkipped > 0) {
                core.LogBuffer.info("search", "跳过 " + failedSkipped
                        + " 个已失效源（累计失败多且 30 分钟内无成功，60 秒后自动重试）");
                System.err.println("[search] skip " + failedSkipped + " failed sites");
            }
            if (timeoutSkipped > 0) {
                core.LogBuffer.info("search",
                        "跳过 " + timeoutSkipped + " 个连续超时源（下轮有成功即恢复）");
                System.err.println("[search] skip " + timeoutSkipped + " timeout sites");
            }
            if (slowEmptySkipped > 0) {
                SEARCH_SLOW_EMPTY_SKIPPED.addAndGet(slowEmptySkipped);
                core.LogBuffer.info("search",
                        "跳过 " + slowEmptySkipped + " 个慢空源（连续 3 次跑满预算无结果，"
                                + "5 分钟起退避；有内容即恢复）");
                System.err.println("[search] skip " + slowEmptySkipped + " slow-empty sites");
            }
            if (guardSkipped > 0) {
                core.LogBuffer.warn("search", "跳过 " + guardSkipped
                        + " 个已熔断源（曾在调用中把进程打崩；恢复见 /api/debug/guard-breaker）");
                System.err.println("[search] skip " + guardSkipped + " guard-broken sites");
            }
            if (!alive.isEmpty()) {
                /*
                 * ★ 保底：跳过之后至少留 MIN_ALIVE_SITES 个源。
                 *
                 * 失效判据是"累计失败"，配置刚导入、源站集体抽风、
                 * 或上次跑在错误网络下时，可能一次把所有源都判死 ——
                 * 那样搜索会稳定返回 0 条，看起来像"功能坏了"。
                 * 保留一批可搜的源，宁可慢一点也不能没结果。
                 *
                 * 保留策略：按健康分取最高的那批（sorted 里排名靠前的），
                 * 而不是随机 —— 它们的成功率历史上更高。
                 */
                if (alive.size() < MIN_ALIVE_SITES) {
                    int need = MIN_ALIVE_SITES - alive.size();
                    java.util.List<String> sortedAll = routes.HealthRoutes.sortByScore(targets);
                    for (String s : sortedAll) {
                        if (need <= 0) break;
                        if (alive.contains(s)) continue;
                        alive.add(s);
                        need--;
                    }
                    core.LogBuffer.info("search",
                            "跳过过多源，回补 " + (MIN_ALIVE_SITES - need) + " 个参与保证有结果");
                }
                targets = alive;
                skippedDegraded = skipped;
            }
            /*
             * ★ 排序有两条优先级，健康分只是其中一条。
             *
             * 第一条（硬优先）：**jar 源一律排在脚本源前面**。
             *
             * 为什么这是硬优先而不是交给健康分：jar 源是本地代码，延迟
             * 由目标站决定（实测 0.2~3s）；脚本源要多跳一次运行时容器
             * （我们→容器→目标站），容器一忙就整段卡住。两者**下限不同**，
             * 混在一起排会让容器故障时快源也被压在后面。
             *
             * 实测背景（OECT）：270 站里 226 个是脚本源，容器卡死时
             * 12 个并发槽全被它们占满，44 个 jar 源一个都轮不上 →
             * 第一轮 returned=45、第二轮起 0。把 jar 提到前面后，
             * 首屏必先是 jar 源的结果。
             *
             * 第二条：同类型内部按健康分排（历史上更可靠、更快的在前）。
             * 这与影视仓 SiteHealthStore.sortSites 同语义。
             *
             * 注意：排序只影响提交顺序，CompletionService 仍按完成顺序聚合，
             * 所以它真正的作用是"让好源更快进入并发窗口"——不改变结果集。
             */
            targets = sortJarFirstThenScore(targets);
        }

        // 并发上限由前端「搜索线程」设置控制，避免同时打太多源被限流
        int threads = req.optInt("threads", 20);
        threads = Math.max(1, Math.min(32, threads));
        long searchStart = System.currentTimeMillis();

        Map<String, Future<String>> futures = new LinkedHashMap<>();
        // 完成顺序队列：谁先回来先聚合谁，避免按提交顺序串行等待，
        // 让快站的结果不必等前面慢站超时才能进结果。
        // 用 FANOUT 而不是 POOL：否则 270 个任务排在 12 个线程后面，
        // 慢源占满线程就等于整次搜索白跑（见 FANOUT 的注释）。
        /*
         * ★ 用"按堆大小定容的固定池"而不是 cached 池 + 信号量。
         *
         * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a / 堆上限 192MB）：
         * 原来 cached 池会把 44 个任务各建一个线程，全部阻塞在 gate.acquire()
         * 上 —— 44 个线程 × 每次搜索，连续搜几次就顶到进程内存上限，
         * 然后被极米的 xgimi_reclaimservice 杀掉（进程消失、端口关闭、无堆栈）。
         *
         * 固定池的语义正好是我们要的：**线程数封顶、其余任务在队列里等**，
         * 不会为了"排队"额外创建线程。慢源占着线程时，快源排在后面照样能跑
         * （队列是 FIFO，而源已按健康分排过序，好源在前）。
         */
        /*
         * ★ 并发上限必须按 **Dalvik 真实增长上限** 算，不能按 maxMemory()。
         *
         * 踩过（2026-10-29 实测极米 Z6X Pro / Android 9 / armeabi-v7a / zygote32）：
         * 两台设备装同一个 APK、导入逐字节相同的 270 站配置 —— MuMu（x86_64）
         * 6.3s 出 10 个源，投影仪却在首次搜索结果刚回来的瞬间被 SIGABRT 杀掉。
         * tombstone 固定是：
         *   `HeapTaskDaemon` → `ConcurrentCopying::MarkNonMoving`
         *   → `Verification::LogHeapCorruption` → `abort`
         * 即 32 位 ART 的并发拷贝 GC 在标记阶段发现对象图不一致。
         *
         * 触发条件是"堆压迫下的 GC"，而压迫来源正是这里的并发数：本类
         * `android:largeHeap="true"`，`Runtime.maxMemory()` 因此返回 **512MB**，
         * 按"每源 4MB、用 1/3"算出 memBound=42，前端传的 12 就原样通过。
         * 但 ART 实际按 `dalvik.vm.heapgrowthlimit=192MB` 起步增长，
         * 12 路并发（每路 OkHttp 连接 + JSON 解析 + spider 对象）很快把
         * region space 顶到 growth limit，ART 于是开始
         * `VMRuntime.clampGrowthLimit` 式收缩 → 连续 GC → 命中该 bug。
         *
         * MuMu 是 64 位、region space 4GB 起，同样的并发远够不到压力线，
         * 所以从来没暴露 —— 这就是"同配置同版本，只有投影仪崩"的全部原因。
         *
         * 因此取两者**较小值**做预算：有 growthlimit 时按它算，取不到
         * （JVM/PC 插件）才退回 maxMemory。
         */
        long heapLimitMB = dalvikHeapLimitMB();
        long budgetBytes = heapLimitMB > 0
                ? heapLimitMB * 1024L * 1024L
                : Runtime.getRuntime().maxMemory();
        // 每个源按 4MB 估，只用预算的 1/3 给"同时跑"，其余留给 UI/缓存/其他请求
        int memBound = (int) Math.max(2, (budgetBytes / 3) / (4L * 1024 * 1024));
        /*
         * 32 位 Android 不再设 12 并发上限：用户显式传 threads 时完全按用户设置，
         * 没传才用 memBound 兜底（192MB/3/4MB=16）。2026-12-18 真机 .88
         * （极米 Android 9，192MB growthlimit）用 20 并发跑了 16 轮：实际
         * worker/闸门/扇出峰值均为 20，堆峰值 52MB，进程 PID 不变、无崩溃；
         * 异常设备仍可用 debug.meow.serial=1 强制串行。
         */
        // is32BitAndroid()：is32Bit() 在 ART 上恒 false，判据从未生效（与串行/节流同源 bug）
        final boolean lowMemDevice = dalvikHeapLimitMB() > 0 && is32BitAndroid();
        /*
         * ★ 用户显式设置优先，memBound 只作兜底。
         *
         * 设置页「搜索线程」有 4/8/12/16/20/24 六档，默认 20（prefs.searchThreads），
         * 每次搜索都会带上来。早先这里无条件 `min(threads, memBound)`，
         * 等于把用户的选择悄悄改掉 —— 实测 MuMu 上选 24 实际只跑 16
         * （192MB/3/4MB=16），界面上看不出差别，用户只会觉得"选了没用"。
         *
         * 2026-12-18：32 位 Android 的 12 并发上限已移除，统一按用户显式设置执行；
         * 真机验证 20 线程稳定性（历史 12 上限见 docs/28 的 ART GC 记录）。
         * 规则：
         *   1. 请求里带了 threads（>0）→ **完全按用户的**
         *   2. 没带 → 用 memBound 兜底（防止老客户端不带参数时按默认 20 冲大设备）
         */
        final boolean userSet = req.has("threads") && req.optInt("threads", 0) > 0;
        int effThreads;
        if (userSet) {
            effThreads = Math.max(1, Math.min(64, threads));
        } else {
            effThreads = Math.max(2, Math.min(threads, memBound));
        }
        /*
         * ★ 32 位 Android 聚合搜索必须串行（2026-11-05 真机定论）。
         *
         * 踩过：之前把串行挂在 lowMemDevice 下，而它依赖 is32Bit() 的
         * `sun.arch.data.model` —— ART 上取不到 → 开关从未生效，于是
         * "串行也崩"的结论是错的。
         *
         * 真串行（effThreads=1）实测：8 站聚合 **返回真实结果、网关不崩**；
         * 而 6 并发 1~2 秒必 SIGABRT。这和历史数据吻合（6 源稳、10 源崩）。
         * 64 位/PC 完全不受影响；搜索预算会让串行在 8~10 秒内返回部分结果。
         */
        /*
         * 32 位 Android 不再一刀切写死串行（2026-12-18 复核）。
         *
         * 历史结论来自极米 Z6X Pro / Android 9 的单机现象（:spider 进程连空闲
         * 时都会在 GC 后崩），但同机 Fongmi 用 20 线程搜索同配置并不崩，说明
         * "32 位 ART 不能并发"并不成立；硬压成 1 的代价是 97 个源串行、首屏
         * 和完整结果都要慢一个数量级。12 并发上限也已移除，按用户设置并发；
         * 保留 debug.meow.serial=1 作为异常设备的回退开关。
         */
        if (boolProp("debug.meow.serial")) {
            effThreads = 1;
            core.LogBuffer.info("search", "debug.meow.serial=1：本轮并发=1");
        } else if (is32BitAndroid()) {
            core.LogBuffer.info("search", "32 位并发模式：本轮并发=" + effThreads);
        }
        searchConcurrencyHook = effThreads;
        searchConcurrencyCapped = lowMemDevice && userSet && threads > effThreads;
        // 超时池上限跟随本轮并发（effThreads + 8），避免慢源无限占线程
        alignSiteTimeoutPool(effThreads);
        /*
         * ★ 进程级共享池：线程永久复用（与上游 Fongmi 的 Task.largeExecutor 同形态）。
         *
         * 早先"每轮新建池"是为了躲开跨轮残留，但那牺牲了线程复用，
         * 而且治的是症状 —— 真正的病根是 227 个不可用的脚本源各占 5~30 秒
         * （见 targets 过滤处的 jsRuntime 预检）。预检把这些源在本轮直接排除后，
         * 残留量降到"最多几个真的慢源"，共享池完全够用。
         *
         * ★ core 必须等于 max。ThreadPoolExecutor 的语义是：线程数到 core 后
         * 任务先入无界队列、队列不满就不扩到 max —— 所以 core 写小数会让
         * 池永远只有那么多线程（踩过：core=2 把 docker 的 12 并发压成 2）。
         *
         * 超出 effThreads 的并发由下面的信号量 gate 控制：任务照常提交、
         * 但真正同时跑的数量被压到 effThreads，其余在 gate 上排队（不占连接）。
         */
        java.util.concurrent.ExecutorService searchPool = sharedSearchPool(effThreads);
        /*
         * 本轮 Future 列表：收尾时只取消本轮自己的任务，绝不碰别的轮次。
         * 旧的"收尾直接 drain 共享队列"会误删下一轮刚 submit 的任务
         * （实测连续两次搜索，第二次只剩 1/95 个源返回、结果 0 条）。
         */
        final java.util.List<java.util.concurrent.Future<String>> roundFutures =
                java.util.Collections.synchronizedList(new ArrayList<>());
        final int myEpoch;
        /*
         * 新一轮开始：先在锁内递增 epoch、取消上一轮还在等 inner.get 的外层
         * worker，再清掉上一轮还排在共享队列里的任务。新轮任务此时还没提交，
         * 所以清队列不会伤到自己；旧轮收尾看到 epoch 变了也不会再 drain。
         */
        synchronized (SEARCH_ROUND_LOCK) {
            myEpoch = SEARCH_EPOCH.incrementAndGet();
            cancelSearchFutures(CURRENT_SEARCH_FUTURES);
            CURRENT_SEARCH_FUTURES = roundFutures;
            try {
                if (searchPool instanceof java.util.concurrent.ThreadPoolExecutor) {
                    java.util.List<Runnable> stale = new ArrayList<>();
                    ((java.util.concurrent.ThreadPoolExecutor) searchPool).getQueue().drainTo(stale);
                    if (!stale.isEmpty()) {
                        core.LogBuffer.info("search", "新一轮清掉旧轮遗留 " + stale.size() + " 个排队任务");
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        java.util.concurrent.CompletionService<String> done =
                new java.util.concurrent.ExecutorCompletionService<>(searchPool);
        Map<Future<String>, String> futureToSite = new HashMap<>();
        /*
         * 强制刷新：跳过结果缓存（仍会写回）。
         * 前端「重新搜索」按钮用它；默认走缓存。
         */
        final boolean forceRefresh = req.optBoolean("refresh", false);
        /** 本轮命中缓存的源数量（诊断用）。 */
        int cacheHits = 0;
        /** 命中缓存的源及其原始 JSON，等 merged 建好后统一并入。 */
        final Map<String, String> cachePending = new LinkedHashMap<>();
        /*
         * ★ 并发闸门：真正限制"同时跑几个源"的是它，不是池大小。
         *
         * 共享池的 max 是 32（进程级），而本轮只想跑 effThreads 个。
         * 270 个源一次 submit 的话，池会一路扩到 32 —— 32 位设备上就是
         * 32 份 OkHttp 连接 + JSON 解析同时在堆里活着，正是 GC 压迫的来源。
         * 用信号量把"真正在跑"的数量压到 effThreads，其余在线程池队列里等，
         * 不占线程、不占连接。
         *
         * 与 Fongmi 的对应关系：它的 largeExecutor 固定 20 线程，
         * 靠"线程数=并发数"天然限流；我们共享池要能服务不同设备，
         * 所以用信号量把并发独立出来控制。
         */
        final java.util.concurrent.Semaphore gate =
                new java.util.concurrent.Semaphore(effThreads, true);
        /*
         * 本轮代号已在上面锁内递增（myEpoch）。
         */
        /*
         * ★ 并发上限要按"设备堆大小"再压一层，不能只信前端传的 threads。
         *
         * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a）：
         * `dalvik.vm.heapgrowthlimit` 只有 **192MB**，而 44 个源同时跑时
         * 每个源要 2~5MB（OkHttp 连接 + JSON 解析 + spider 对象），
         * 合计 88~220MB 直接顶到堆上限 → OOM → 极米的 `xgimi_reclaimservice`
         * 把进程干掉。表现是"进程直接消失、端口关闭、拿不到任何堆栈"
         * （docs/28 §10.1 记了两轮的那个现象）。
         *
         * MuMu 上从没暴露是因为它内存 6GB、堆上限更高，同样的并发吃得下。
         *
         * 用 `Runtime.maxMemory()` 反推安全的并发数：每个源按 4MB 估，
         * 只用堆的 1/4 留给"同时跑"的部分（其余留给 UI、缓存、其他请求）。
         */
        /*
         * ★ 冷源（未命中缓存）必须排在最前面提交。
         *
         * 踩过（2026-10-30 用户报的场景）：搜「我不是大师」中途改搜「庆余年」，
         * 回头再搜「我不是大师」时 80% 命中缓存 → mostlyCached 立刻成立 →
         * 聚合循环几乎马上 break → **剩下 20% 的冷源任务还在池里排队就被
         * drainTo 扔掉了**。结果每次都是同样的 80% 命中、同样的 20% 缺失，
         * 那 20% 永远补不上，用户只能点强刷。
         *
         * 把冷源提到最前面，它们就能在 break 之前跑完并写进缓存，
         * 下一轮命中率自然往上爬（80% → 95% → 全中）。
         *
         * 为什么不"延后 break"：那会让每次搜索都为 2 个 30 秒的慢源等满
         * 预算，把 263 个已到手的结果一起拖住 —— 正是要避免的。
         * 让冷源先跑，是"既快又能自愈"的唯一组合。
         */
        {
            /*
             * ★ 分桶顺序必须是"先 jar，后冷热"，不能反过来。
             *
             * 踩过（2026-10-30 OECT 实测）：这层重排是在
             * sortJarFirstThenScore **之后**做的二次分桶，于是它把
             * "jar 优先"整个覆盖掉了 —— 实测 cold=254 warm=11，
             * 而 jar 源只有 44 个，意味着 254 个冷源里绝大部分是 drpy，
             * 重排后它们全部排到 jar 前面，12 个并发槽被 227 个
             * fetch failed 的 drpy 源占满，jar 源排队等 8 秒超时。
             * 表现就是"明明有 jar 优先，却还是被 drpy 占满"。
             *
             * 现在按 (isScript, 是否命中缓存) 两级排序：
             *   第一级 jar 源整体在前，第二级才在各自内部把冷源提前。
             * 这样既能保证 jar 先跑，又保留"冷源优先预热缓存"的自愈。
             */
            java.util.List<String> coldMainJar = new ArrayList<>();
            java.util.List<String> warmMainJar = new ArrayList<>();
            java.util.List<String> coldLowJar = new ArrayList<>();
            java.util.List<String> warmLowJar = new ArrayList<>();
            java.util.List<String> coldScript = new ArrayList<>();
            java.util.List<String> warmScript = new ArrayList<>();
            for (String s : targets) {
                boolean hit = !forceRefresh && SEARCH_CACHE.get(s, wd, "1") != null;
                boolean script = isScriptApi(API.get(s));
                boolean low = isLowPriorityCategorySite(s);
                if (script) {
                    if (hit) warmScript.add(s); else coldScript.add(s);
                } else if (low) {
                    if (hit) warmLowJar.add(s); else coldLowJar.add(s);
                } else {
                    if (hit) warmMainJar.add(s); else coldMainJar.add(s);
                }
            }
            if (!warmMainJar.isEmpty() || !coldLowJar.isEmpty() || !warmLowJar.isEmpty()
                    || !warmScript.isEmpty()) {
                int coldN = coldMainJar.size() + coldLowJar.size() + coldScript.size();
                java.util.List<String> ordered = new ArrayList<>(targets.size());
                // 主 jar 先跑完，再跑 B 站分类/UGC 源，最后才是脚本源；
                // 每一级内部仍保持冷源优先，避免暖 UGC 源插到冷正片源前面。
                ordered.addAll(coldMainJar);
                ordered.addAll(warmMainJar);
                ordered.addAll(coldLowJar);
                ordered.addAll(warmLowJar);
                ordered.addAll(coldScript);
                ordered.addAll(warmScript);
                targets = ordered;
                core.LogBuffer.info("search", "冷热重排：冷源 " + coldN
                        + " 个优先（主 jar → 分类源 → 脚本），命中缓存 "
                        + (warmMainJar.size() + warmLowJar.size() + warmScript.size()) + " 个排后");
                System.err.println("[search] 冷热重排 cold=" + coldN
                        + " warm=" + (warmMainJar.size() + warmLowJar.size() + warmScript.size())
                        + " jar=" + (coldMainJar.size() + warmMainJar.size())
                        + " low=" + (coldLowJar.size() + warmLowJar.size())
                        + " script=" + (coldScript.size() + warmScript.size()));
            }
        }
        for (String s : targets) {
            /*
             * ★ 结果缓存命中 → 直接并入结果，不提交任务。
             *
             * 为什么不能在 submit 之后靠 poll 收：聚合循环是"一次 poll 一个
             * 已完成任务"的模型，而提前收尾（break）会跳过尚未 poll 的那些。
             * 实测踩过：263 个命中却只聚合出 17 条，就是因为 break 时还有
             * 200 多个缓存结果排在 CompletionService 队列里没被取出。
             *
             * 直接写 merged 没有这个问题：结果当场就位，remaining/futures
             * 都不包含它，收尾逻辑自然不受影响。
             */
            if (!forceRefresh) {
                String cached = SEARCH_CACHE.get(s, wd, "1");
                if (cached != null) {
                    /*
                     * 先攒着，等 merged 建好后再统一并入（见下面的 cachePending）。
                     * 这里不能直接 merge：merged 要到提交循环之后才声明，
                     * 而缓存命中发生在提交循环内部。
                     */
                    cachePending.put(s, cached);
                    cacheHits++;
                    continue;
                }
            }
            Future<String> f;
            /*
             * 慢源分流（2026-11-29）：历史耗时超出默认预算的源走独立小池 +
             * 独立闸门 + 自适应预算，不再和快源抢主流槽。
             *
             * 判据来自 HealthRoutes.budgetFor（成功耗时 EMA × 2，夹在
             * [默认预算, 20s]）。没有历史样本的新源一律按普通源处理 ——
             * 先跑一轮拿到样本，第二轮才可能进慢通道。
             *
             * 为什么区分 gate：慢源若还用主信号量，就占掉快源的并发位，
             * 分流等于没做（实测这类源一旦参与就是每轮 8~12 秒）。
             */
            final boolean slowSite = routes.HealthRoutes.isSlowSite(s, SEARCH_SITE_TIMEOUT_MS);
            final long siteBudget = routes.HealthRoutes.budgetFor(s, SEARCH_SITE_TIMEOUT_MS);
            final java.util.concurrent.Semaphore siteGate = slowSite ? SEARCH_SLOW_GATE : gate;
            try {
                f = done.submit(() -> {
                    boolean acquired = false;
                    boolean running = false;
                    SEARCH_INFLIGHT.incrementAndGet();
                    try {
                        try {
                            /*
                             * ★ 有界获取，不能无限等（2026-12-01 OECT 死锁实测）。
                             *
                             * 慢源闸门只有 3 个许可，且历史 bug 里释放的是**主闸门**，
                             * 三个许可被永久泄漏后，后续慢源任务在 acquire 上永久阻塞；
                             * 共享池工作线程一个个被占满，整轮搜索 0 条、后续搜索也 0 条，
                             * 只能重启后端（jstack 实测 8 个 meow-search 全卡在这里）。
                             * 现在：许可等不到就放弃这个源，绝不让一个源拖死整池。
                             */
                            acquired = siteGate.tryAcquire(
                                    Math.max(2_000L, siteBudget),
                                    java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (!acquired) return "";
                            SEARCH_RUNNING.incrementAndGet();
                            running = true;
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return "";
                        }
                        long t0 = System.currentTimeMillis();
                        try {
                            /*
                             * ★ jar 源必须有单源硬超时。
                             *
                             * 踩过（2026-10-30 OECT 实测）：删掉两段式执行之后，
                             * `SEARCH_SITE_TIMEOUT_MS` 变成了"只有定义没有使用"，
                             * 于是 jar 源完全没有超时保护 —— 实测 Tvyb / TingBook
                             * 各卡 **96 秒**（它们的 HTTP 超时在 jar 内部，
                             * 我们改不了）。12 个并发槽被这类源各占 96 秒，
                             * 整轮预算 30 秒内一个都出不来 → 返回 0 条。
                             *
                             * 恢复"池线程 + 超时池掐表"的两段式：
                             *   searchPool 线程 ──submit──> SITE_TIMEOUT_POOL 线程（跑 spider）
                             *        └── inner.get(8s) 掐表
                             *
                             * 已知限制（-javaagent 实测确认，2026-10-30）：
                             * `cancel(true)` 对卡在 socket.read() 的 OkHttp **无效**。
                             * 在 `okhttp3.RealCall.execute()` 上插桩观测到：
                             * 外层 8 秒超时之后仍有 11~20 个 Call 活着，
                             * 最长到 **36 秒**才结束，且 `canceled=false`。
                             * 根因是 `java.net.Socket` 的阻塞读不检查中断标志。
                             *
                             * 所以真正兜住并发的是超时池的**冗余容量**，不是 cancel：
                             * 池大小 = effThreads + 8（见 alignSiteTimeoutPool），
                             * 那 8 个位置专门容留"已放弃但还没退出的残骸"。
                             * 同一批插桩还证明 `RealCall.execute` 覆盖了所有
                             * jar 源的网络调用（44 个源 → 25 个类 → 96 次调用），
                             * 不存在绕过 OkHttp 的路径，所以没有别的可取消点。
                             */
                            java.util.concurrent.Future<String> inner;
                            try {
                                /* 慢源走独立小池：它自己就要跑 9~12 秒，放主池只会被 8 秒砍掉 */
                                inner = (slowSite ? SEARCH_SLOW_POOL : SITE_TIMEOUT_POOL)
                                        .submit(() -> call(s, "search",
                                                new JSONObject().put("wd", wd).put("pg", "1").toString()));
                            } catch (java.util.concurrent.RejectedExecutionException rex) {
                                return "";
                            }
                            try {
                                String got = inner.get(siteBudget,
                                        java.util.concurrent.TimeUnit.MILLISECONDS);
                                // 正常返回（无论有没有结果）：清掉超时计数，
                                // 源站恢复后能立刻回到正常轮次
                                routes.HealthRoutes.recordTimeout(s, false);
                                /*
                                 * ★ 缓存写在**worker 里**，不写在聚合循环里。
                                 *
                                 * 踩过（2026-10-30 用户提出的场景）：搜「我不是大师」
                                 * 跑到 4~5 秒时用户改搜「庆余年」，第一轮被 epoch 作废、
                                 * 聚合循环 break；等用户再搜回「我不是大师」，只有
                                 * **已经进过聚合循环**的那些源有缓存，晚到的都没缓存。
                                 *
                                 * 更糟的是 mostlyCached 快速收尾：命中 ≥80% 就直接
                                 * break，剩下那些源的任务在池里跑完却没人 poll →
                                 * 永远不写缓存。于是每次都是同样的 80% 命中 + 20%
                                 * 真跑，**那 20% 永远补不上**，只能靠强刷。
                                 *
                                 * 写在这里就与"是否被 poll"解耦：任务一旦真的拿到
                                 * spider 的返回就落缓存，无论聚合循环收得早还是晚。
                                 * 空串不缓存（那是超时/异常的返回值，不是源站的真实答复，
                                 * 缓存了会在 3 分钟内让该源看起来一直"没结果"）。
                                 */
                                if (!got.isEmpty()) SEARCH_CACHE.put(s, wd, "1", got);
                                if (task != null && !task.traceId.isEmpty()) {
                                    long cost = System.currentTimeMillis() - t0;
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            true, null, t0 - task.startedAt, cost);
                                }
                                return got;
                            } catch (java.util.concurrent.TimeoutException te) {
                                // 放弃等待并尽量取消；取消不掉由 effThreads+8 的缓冲位兜住。
                                // 记一次超时：连续 2 次下一轮就不再提交这个源。
                                SEARCH_TIMEOUTS.incrementAndGet();
                                inner.cancel(true);
                                if (task != null && !task.traceId.isEmpty()) {
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            false, "SEARCH_TIMEOUT", t0 - task.startedAt, siteBudget);
                                }
                                // 把"已经等了多久"交给健康记录：慢源靠它拿到第二轮预算
                                routes.HealthRoutes.recordTimeout(s, true, siteBudget);
                                return "";
                            } catch (Throwable t) {
                                inner.cancel(true);
                                /*
                                 * 之前这里是纯静默 return "" —— 源里抛 Error
                                 * （StackOverflowError / NoClassDefFoundError / d2j 的
                                 * VerifyError）时，日志里一个字都没有，看起来就像
                                 * "这个源没结果"。排「一搜索就闪退」时正是被这条蒙住：
                                 * Error 被吞掉的同时还可能把进程带走，两件事分不开。
                                 */
                                System.err.println("[search] site " + s + " threw "
                                        + t.getClass().getName() + ": " + t.getMessage());
                                // 非超时的异常不算"慢源"：清零计时器，让源站恢复时能回来
                                routes.HealthRoutes.recordTimeout(s, false);
                                if (task != null && !task.traceId.isEmpty()) {
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            false, "SEARCH_THROW",
                                            t0 - task.startedAt, System.currentTimeMillis() - t0);
                                }
                                return "";
                            }
                        } catch (Throwable t) {
                            System.err.println("[search] site " + s + " outer threw "
                                    + t.getClass().getName() + ": " + t.getMessage());
                            return "";
                        } finally {
                            long cost = System.currentTimeMillis() - t0;
                            // 只记慢站，正常站在 1s 内，全记会淹没日志
                            if (cost > 3_000L) System.err.println("[search] slow " + s + " " + cost + "ms");
                        }
                    } finally {
                        /*
                         * ★ 必须归还**用来申请的那个**闸门（siteGate）。
                         *
                         * 踩过（2026-12-01 OECT 实测）：这里原来写的是 gate.release()，
                         * 而 acquire 用的是慢源独立闸门 siteGate —— 慢源每跑一次，
                         * 慢闸门少一个许可、主闸门多一个。3 个慢源之后慢闸门归零，
                         * 后续慢源任务永久阻塞，把 8~12 个搜索工作线程全部占死，
                         * 整轮 0 条、以后每轮都 0 条，只能重启后端。
                         * 慢源分流（2026-11-29 1.3.4）引入，是本次「一直在搜索」的根因。
                         */
                        if (running) SEARCH_RUNNING.decrementAndGet();
                        if (acquired) siteGate.release();
                        SEARCH_INFLIGHT.decrementAndGet();
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException rex) {
                // 队列满了：这个源本轮不参与，不影响其他源
                System.err.println("[search] rejected " + s);
                continue;
            }
            futures.put(s, f);
            futureToSite.put(f, s);
            roundFutures.add(f);
        }

        // 按片名合并
        //
        // 【为什么必须有总超时】各 spider 内部没有统一的超时约束，实测有个别站会
        // 卡在 socket 读上几十秒不返回。原先用无参 get() 等，一个站卡住整个搜索就
        // 一直挂着（实测 90s 仍无响应）。这里改为共享一个总预算：到点就放弃还没
        // 回来的站，用已拿到的结果返回。放弃的只是慢站，不影响快站的聚合。
        long searchDeadline = System.currentTimeMillis() + SEARCH_TOTAL_TIMEOUT_MS;
        /*
         * 有 task 时直接往它的 map 里写：轮询端点读的就是这一份，
         * 于是"搜到一个源用户就能看到一个"。
         * 加锁粒度是**每次写一个 entry**，轮询那边同步读取，不会读到半个对象。
         */
        Map<String, JSONObject> merged = task == null ? new LinkedHashMap<>() : task.merged;
        /*
         * 把命中缓存的结果先并进来。
         *
         * 它们不进 futures/remaining，所以：
         *   - 不占线程池、不抢信号量
         *   - 提前收尾时不会丢（聚合循环只 poll futures 里的任务）
         * 实测踩过：改成走 done.submit 时，263 个命中只因提前 break
         * 就只聚合出 17 条。
         */
        for (Map.Entry<String, String> e : cachePending.entrySet()) {
            mergeOne(merged, e.getKey(), e.getValue(), wd, noiseWords,
                    noiseFilterMode, noiseHit, noiseMarked);
        }
        cachePending.clear();
        int remaining = futures.size();
        final int totalTargets = futures.size();
        final int totalAll = cacheHits + totalTargets;
        int returned = 0;
        /*
         * 2026-12-18：缓存结果首批快照立刻发布。
         *
         * 以前要等第一个冷源返回或循环结束才 publish，命中缓存的结果只能憋在
         * merged 里；前端第一帧只看到 0 条 + "0/3 个源"，约 0.5~1s 后才看到
         * 131 条。现在先把缓存并进 merged 后立即发布一次，并把进度口径统一成
         * 全部目标源（已缓存 + 真跑），不再出现"131 条但 0/3 源"的错位。
         */
        if (task != null) {
            task.total = totalAll;
            task.returned = cacheHits;
            if (!merged.isEmpty()) publishSnapshot(task, merged, true);
        }
        // 本轮脚本源的真实成败（用于运行时自适应降级，见下面的赋值处）
        int scriptTried = 0, scriptEmpty = 0;
        /*
         * 提交给池的脚本源总数 —— 已不再用于"跳过"，只作诊断输出。
         *
         * 排查"为什么这轮只跑了几十个源"时，这行能区分两种情况：
         * 配置里本来就只有这些源，还是脚本源被熔断压制了。
         */
        int scriptSubmitted = 0;
        for (String s : targets) {
            if (isScriptApi(API.get(s))) scriptSubmitted++;
        }
        core.LogBuffer.info("search", "targets=" + targets.size() + " scriptSubmitted="
                + scriptSubmitted + " apiTable=" + API.size()
                + " breaker=" + (scriptRuntimeBreakerOpen() ? "OPEN" : "closed")
                + " fails=" + scriptRuntimeFails.get());
        /*
         * 收尾等待预算：取"本站表里已知最慢源的历史耗时"，夹在 [MIN, 12s] 之间。
         *
         * ★ 为什么不能拍一个固定值：站表规模与源站快慢在不同形态下差一个量级
         *   （PC 插件 44 站、TV 270 站；Gz360 首轮 17.9s、次轮 0.8s）。
         *   固定值要么让所有搜索都慢，要么继续截掉慢源。
         *
         * ★ 为什么用"最慢"而不是平均：抖动的定义就是"偶尔某个源没进来"，
         *   平均值会被大量快源稀释，正好漏掉那个会抖的源。
         */
        long slowest = 0L;
        int slowCount = 0;
        for (String s : targets) {
            long c = routes.HealthRoutes.lastCost(s);
            // 只把"明显慢"的计入：正常源 0.1~1s，超过 2s 才算慢源（实测 Gz360 首轮 17.9s）
            if (c >= 2_000L) { slowCount++; slowest = Math.max(slowest, c); }
        }
        /*
         * 上限 10 秒而不是 12：实测 12 秒上限下，最长一次搜索花了 15.6 秒
         * （总预算 20s 内但体验已明显卡）。用户能接受的搜索等待大约在
         * 5~8 秒，超过就该用已有结果先给出来。
         *
         * 超过 10 秒的慢源本来就该被降级机制处理（连续 3 次失败 → 30 分钟跳过），
         * 不该让每次搜索都为它等满。
         */
        long waitBudget = Math.min(10_000L, Math.max(SEARCH_MIN_MS, slowest + SEARCH_IDLE_MS));
        if (slowCount > 0) {
            core.LogBuffer.info("search", "slowSites=" + slowCount + " slowest=" + slowest
                    + "ms waitBudget=" + waitBudget + "ms");
        }
        final long loopStart = System.currentTimeMillis();
        long lastProgress = System.currentTimeMillis();
        /** 慢源收尾只看「结果真的变多」：空源/重复结果返回不刷新它，否则空源也会拖住收尾。 */
        long lastResultProgress = loopStart;
        while (remaining-- > 0) {
            /*
             * ★ GC 闸门（`meow.gcgate=<MB>`，TV 端 32 位才设）：在**站点间隙**
             * 主动做一次 GC，而不是让 ART 在搜索风暴里自己触发。
             *
             * <p>依据（2026-11-05 真机 + AOSP pie heap.cc）：
             * <ul>
             *   <li>ART 下一次并发 GC 只等 {@code 128~512KB} 分配
             *       （kMin/kMaxConcurrentRemainingBytes），搜索时变成每秒数次；</li>
             *   <li>该机器 32 位 ART 的 {@code ConcurrentCopying} 有缺陷，
             *       <b>并发</b> GC 撞上就 {@code LogHeapCorruption} → SIGABRT；</li>
             *   <li>而"安静时刻"的显式 GC（boot 期 preGc）实测从未崩过。</li>
             * </ul>
             * 串行模式下这个循环就是唯一的搜索线程，在这里 GC 等于把
             * "随机时刻的并发 GC"换成"站点之间的可控 GC"。
             */
            gcGateTick();
            /*
             * ★ 被新一轮取代 → 立即退出。
             *
             * 用户连点两次搜索时，第一轮的聚合循环立刻停，把 CPU 与线程
             * 让给新一轮；它已产出的部分结果不再写进快照（快照属于旧 task，
             * 前端已经在读新 task 了）。
             */
            if (SEARCH_EPOCH.get() != myEpoch) {
                core.LogBuffer.info("search", "第 " + myEpoch + " 轮被新一轮取代，提前退出");
                break;
            }
            // 用户点了「停止搜索」：在站点间隙收尾，不再等剩余慢源
            if (task != null && task.cancelled) {
                core.LogBuffer.info("search", "用户停止搜索，提前收尾（已返回 " + returned + " 条）");
                break;
            }
            /*
             * ★ 全部已返回 → 立刻结束，不要再等一个空闲窗口。
             *
             * 踩过（实测数据）：18 个快源最慢 0.90s 全部返回，但聚合耗时稳定在
             * 4.2~5.0s。原因就是少了这一句——第 18 个源处理完后 remaining 已为 0，
             * 循环仍会再进一次，此时 mostReturned 成立、idleLeft 刚重置为 3500ms，
             * 于是白白 poll 等满 3.5 秒才退出。
             *
             * 3.5s ≈ 多出的一整个空闲窗口，对"全部源都很快"的常见情况是纯浪费。
             */
            if (returned >= totalTargets) break;
            long left = searchDeadline - System.currentTimeMillis();
            if (left <= 0) break;
            /*
             * 空闲提前收尾要三条同时成立，缺一条都会把慢源随机截掉（这就是抖动的来源）：
             *   1) 已经有结果 —— 一个都没有时收尾会把"刚开始还没回来"误判成"全挂"
             *   2) 已经跑满 SEARCH_MIN_MS —— 给首轮建连的慢源起步机会
             *   3) 多数站已返回 —— 剩下的确实是长尾，不是在排队
             *
             * ★ 第 3 条用"已返回比例"而不是绝对数：各形态的站表规模差很多
             *   （TV/docker 270 个、PC 插件 44 个、降级过滤后实际参与的可能只有 26 个），
             *   用绝对数会在小站表上一开始就满足、在大站表上永远不满足。
             */
            /*
             * 全部真跑的源都已返回 → 立刻收尾，不等空闲窗口。
             *
             * 命中缓存的源不进 futures，所以 remaining/returned 只反映
             * 真实在跑的源；缓存结果已在 merged 里就位。
             */
            int pendingReal = totalTargets - returned;
            boolean noPendingReal = pendingReal <= 0;
            boolean longEnough = System.currentTimeMillis() - searchStart >= waitBudget;
            boolean mostReturned = totalTargets > 0 && returned * 10 >= totalTargets * 9;
            /*
             * 2026-12-18 慢源收尾：≥80% 真源已返回且已有结果、至少跑满 5s 后，
             * 只需 1.5s 无新源返回就收尾。实测投影仪最后 8 个空源拖 10s
             * 却不增加条目，提前收尾让排序和「重新搜索」按钮早 8~10s 回来。
             * 仍有源持续返回时会刷新 lastProgress，不会误截活跃源。
             */
            boolean tailReady = merged.size() > 0 && totalTargets > 0
                    && returned * 10 >= totalTargets * 8
                    && System.currentTimeMillis() - searchStart >= SEARCH_TAIL_MIN_MS;
            /*
             * ★ 绝大多数源命中缓存时，剩余的真源只给一个短窗口。
             *
             * 判据分母必须是全部目标源（cacheHits + totalTargets），原来误用
             * futures.size() 会把 43 命中 + 7 冷源也判成 mostlyCached 并立刻
             * break；冷源刚提交就跑不完，结果覆盖度越来越差。现在虽然成立，
             * 也先等 SEARCH_CACHED_GRACE_MS 让快冷源补进缓存/快照；慢源不拖满。
             */
            boolean mostlyCached = totalAll > 0 && cacheHits * 10 >= totalAll * 8
                    && merged.size() > 0;
            boolean cachedGraceOver = System.currentTimeMillis() - loopStart >= SEARCH_CACHED_GRACE_MS;
            if (merged.size() > 0 && (noPendingReal || (mostlyCached && cachedGraceOver)
                    || longEnough || mostReturned || tailReady)) {
                long idleWindow;
                long progressRef = lastProgress;
                if (noPendingReal || mostlyCached) idleWindow = 0;
                else if (tailReady) {
                    idleWindow = SEARCH_TAIL_IDLE_MS;
                    // 慢源收尾按「结果有增长」计空闲，不按源返回（空源会无限续命）
                    if (!mostlyCached && !noPendingReal) progressRef = lastResultProgress;
                } else idleWindow = SEARCH_IDLE_MS;
                long idleLeft = idleWindow - (System.currentTimeMillis() - progressRef);
                if (idleLeft <= 0) {
                    if (tailReady && !mostlyCached && !longEnough && !mostReturned) {
                        core.LogBuffer.info("search", "慢源收尾：已返回 " + returned
                                + "/" + totalTargets + " 源，空闲 " + SEARCH_TAIL_IDLE_MS + "ms 收尾");
                    }
                    break;
                }
                left = Math.min(left, idleLeft);
            }
            // 多数命中缓存但冷源窗口还没到：只等到窗口结束，不阻塞满预算
            if (mostlyCached && !cachedGraceOver) {
                left = Math.min(left, Math.max(1L,
                        SEARCH_CACHED_GRACE_MS - (System.currentTimeMillis() - loopStart)));
            }
            Future<String> f;
            try {
                f = done.poll(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            lastProgress = System.currentTimeMillis();
            returned++;
            if (task != null) {
                task.returned = cacheHits + returned;
                task.noiseFiltered = noiseHit.get();
                task.noiseDowngraded = noiseMarked.get();
            }
            String name = futureToSite.getOrDefault(f, "");
            String raw;
            try {
                raw = f.get();
            } catch (Exception ex) {
                continue;
            }
            /*
             * 统计脚本源的真实成败 —— 只用于日志诊断。
             *
             * 不再驱动"跳过"决策：熔断在 callScriptRuntime 内部按调用成败
             * 自己维护（recordScriptRuntime），这里只是把"这轮脚本源整体
             * 表现如何"记下来，方便排查。
             */
            if (isScriptApi(API.get(name))) {
                scriptTried++;
                if (raw == null || raw.isEmpty()) scriptEmpty++;
            }
            /*
             * 缓存已在 worker 里写过了（见 SITE_TIMEOUT_POOL.submit 那段注释），
             * 这里只做聚合。**不要再在这里写一遍** —— 聚合循环会因
             * epoch 作废 / mostlyCached 提前 break 而漏掉晚到的源，
             * 写在这里就等于"只有被 poll 到的源才有缓存"。
             */
            if (raw == null || raw.isEmpty()) continue;
            int resultCountBefore = merged.size();
            mergeOne(merged, name, raw, wd, noiseWords,
                    noiseFilterMode, noiseHit, noiseMarked);
            if (merged.size() > resultCountBefore) lastResultProgress = System.currentTimeMillis();
            /*
             * 每收一个源就发布一次快照（不可变 String，见 SearchTask.snapshot）。
             * 只在**聚合线程内部**构造，构造完一次性 volatile 赋值，
             * 轮询线程读到的永远是完整、自洽的一份。
             */
            if (task != null) publishSnapshot(task, merged);
        }

        /*
         * ★ 收尾：只处理本轮自己的任务，不关闭共享池。
         *
         * 只有本轮仍是最新一轮时，才清共享队列里本轮还没开始的任务；
         * 被新一轮取代时绝不能 drain —— 此时共享队列里排的已经是新一轮
         * 刚提交的任务，旧轮一清就把它们全删了（实测第二次搜索 0 条）。
         * 随后取消本轮仍未完成的外层任务，让被取代/停止轮占用 inner.get
         * 的池线程和闸门尽快释放给下一轮。
         */
        try {
            synchronized (SEARCH_ROUND_LOCK) {
                if (SEARCH_EPOCH.get() == myEpoch
                        && searchPool instanceof java.util.concurrent.ThreadPoolExecutor) {
                    java.util.List<Runnable> dropped = new ArrayList<>();
                    ((java.util.concurrent.ThreadPoolExecutor) searchPool).getQueue().drainTo(dropped);
                    if (!dropped.isEmpty()) {
                        core.LogBuffer.info("search", "收尾丢弃 " + dropped.size() + " 个本轮未开始的源任务");
                    }
                }
            }
            cancelSearchFutures(roundFutures);
        } catch (Throwable ignored) {
        }

        /*
         * 脚本源的整轮表现只记日志，**不做任何跳过/降级决策**。
         *
         * 熔断在调用层（callScriptRuntime → recordScriptRuntime）按单次成败
         * 自己维护，粒度更细、恢复更快：连续 3 次运行时故障即压超时，
         * 任意一次成功立刻恢复。这里只把汇总写进日志便于排查。
         */
        if (scriptSubmitted >= 5) {
            core.LogBuffer.info("search", "脚本源本轮：提交 " + scriptSubmitted
                    + "，回来 " + scriptTried + "，空 " + scriptEmpty
                    + "，熔断=" + (scriptRuntimeBreakerOpen() ? "OPEN" : "closed"));
        }

        JSONArray groups = new JSONArray();
        synchronized (merged) {
            for (JSONObject v : merged.values()) groups.put(v);
        }
        System.err.println("[search] wd=" + wd + " sites=" + futures.size()
                + " groups=" + groups.length()
                + " cacheHits=" + cacheHits
                + " elapsed=" + (System.currentTimeMillis() - searchStart) + "ms");
        core.LogBuffer.info("search", "wd=" + wd + " 源=" + futures.size()
                + " 缓存命中=" + cacheHits + " 条目=" + groups.length()
                + " 耗时=" + (System.currentTimeMillis() - searchStart) + "ms");
        if (task != null) {
            /*
             * 收尾时必须再发布一次快照。
             *
             * 踩过（2026-10-30）：快照原本只在"有源返回时"发布，
             * 而全部命中缓存的那一轮 `remaining=0`，聚合循环一次都没进，
             * 于是 snapshot 始终是空数组 —— 前端轮询拿到 done=true
             * 却 count=0，显示"没有结果"，实际服务端日志是 34 条。
             */
            publishSnapshot(task, merged, true);
            task.done = true;
            task.finishedAt = System.currentTimeMillis();
        }
        JSONObject out = new JSONObject().put("groups", groups);
        // 告诉前端跳过了几个死源，避免"为什么这次结果变少了"的困惑
        if (skippedDegraded > 0) out.put("skippedDegraded", skippedDegraded);
        return out.toString();
    }

    /**
     * 把一个源的原始 JSON 结果并入聚合表。
     *
     * <p><b>为什么抽成方法</b>：缓存命中路径和真跑路径必须走完全相同的
     * 解析与相关性过滤，否则"缓存里的结果"和"刚跑出来的结果"会不一致
     * （比如缓存写的是过滤前的原始 JSON，合并时漏了 relevant 判断，
     * 就会冒出与关键词无关的条目）。
     *
     * <p><b>不按片名合并</b>：每个源各出一条。合并（key=片名）看着"干净"，
     * 但会丢掉线路 —— 详情页的线路来自单一站点，合并后点进去只剩第一个源的
     * 线路。影视仓的做法就是每源一条（同一部片出现 N 次，各带自己的源标记）。
     */
    private static void mergeOne(Map<String, JSONObject> merged, String name, String raw,
                               String wd, java.util.List<String> noiseWords,
                               boolean noiseFilter, java.util.concurrent.atomic.AtomicInteger noiseHit,
                               java.util.concurrent.atomic.AtomicInteger noiseMarked) {
        try {
            JSONArray list = new JSONObject(raw).optJSONArray("list");
            if (list == null) return;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String title = item.optString("vod_name", "").trim();
                if (title.isEmpty()) continue;
                // 相关性过滤：部分源（实测 Hxq 等）搜索接口失灵时会原样返回首页
                // 推荐列表，搜什么词都吐同一批热播。不过滤的话聚合结果里全是
                // 与关键词无关的条目，用户会以为搜错了。
                if (!relevant(title, wd)) continue;
                /*
                 * 噪音词过滤：命中片名或备注就从结果里剔除。
                 *
                 * 匹配 remarks 是必要的 —— 大量源站把"解说""合集"写在备注里
                 * 而不是片名（片名仍是正剧名），只看片名会漏掉这类。
                 * 用 contains 而非分词：用户填的是"解说""混剪"这种短词，
                 * 中文分词在这里没有收益，反而会让"解说的艺术"匹配不到"解说"。
                 */
                boolean noise = false;
                if (!noiseWords.isEmpty()) {
                    String remarks = item.optString("vod_remarks", "");
                    noise = isNoise(title, remarks, noiseWords);
                }
                if (noise) {
                    if (noiseFilter) {
                        if (noiseHit != null) noiseHit.incrementAndGet();
                        continue;
                    }
                    /* rank 模式：保留条目，只打标记。前端 scoreGroup 见到
                       `noise:true` 就把它压到所有非噪音之后。 */
                    if (noiseMarked != null) noiseMarked.incrementAndGet();
                }
                String key = name + '\u0001' + title + '\u0001' + item.optString("vod_id", "");
                // 轮询端点会并发读 merged，写这一块要加同一把锁
                synchronized (merged) {
                    JSONObject entry = merged.get(key);
                    if (entry == null) {
                        entry = new JSONObject()
                                .put("vod_name", title)
                                .put("vod_pic", item.optString("vod_pic", ""))
                                .put("vod_remarks", item.optString("vod_remarks", ""))
                                .put("sources", new JSONArray());
                        merged.put(key, entry);
                    }
                    /* 同一 key 可能被多个源收录，任一源判定噪音就整体降级
                       （同一部"解说"不会因为另一个源没标备注就变回正片）。 */
                    if (noise) entry.put("noise", true);
                    ((JSONArray) entry.get("sources")).put(new JSONObject()
                            .put("site", name)
                            .put("site_name", SITES.getOrDefault(name, name))
                            .put("vod_id", item.optString("vod_id", ""))
                            .put("remarks", item.optString("vod_remarks", ""))
                            /* 线路数（2026-11-30）：搜索卡片要显示「N 线路」。
                               搜索结果的 brief 不一定带播放串（实测豆瓣/CMS 多数不带），
                               带就带出去、不带就是空串，前端只在 >1 时显示。 */
                            .put("play_from", item.optString("vod_play_from", "")));
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 判断搜索结果是否与关键词相关。
     *
     * 规则故意放得很松，只剔除"完全无关"的条目：
     *  - 片名包含关键词，或关键词包含片名（后者覆盖"我不是大师"匹配"我不是大师 第一季"）
     *  - 关键词较长时（≥3 字）允许只命中前半段，容忍"庆余年" vs "庆余年第二季"
     * 一个字的关键词不做过滤，否则几乎全被误杀。
     */
    private static boolean relevant(String title, String wd) {
        String t = norm(title);
        String w = norm(wd);
        if (w.isEmpty() || t.isEmpty()) return true;
        if (w.length() < 2) return true;
        if (t.contains(w) || w.contains(t)) return true;
        // 取关键词前 2/3 做宽松匹配（"庆余年第二季" 搜 "庆余年" 已在上一条覆盖）
        if (w.length() >= 3) {
            String head = w.substring(0, Math.max(2, w.length() * 2 / 3));
            if (t.contains(head)) return true;
            /*
             * 缩写/合称：源站按别名能搜到，但标题是另一套写法。
             * 实测 2026-12-17 用户反馈「复联五」搜不到，源站返回的标题是
             * 《复仇者联盟5》；norm 已把中文数字归一成阿拉伯数字 →
             * w="复联5" 是 t="复仇者联盟5" 的有序子序列（复→联→5）。
             * 只在 >=3 字时开启，避免两个字的关键词误匹配太多。
             */
            if (isOrderedSubsequence(w, t)) return true;
        }
        return false;
    }

    /** a 的每个字符是否按原顺序出现在 b 中（用于「复联五 → 复仇者联盟5」这类缩写/合称） */
    private static boolean isOrderedSubsequence(String a, String b) {
        int i = 0;
        for (int j = 0; j < b.length() && i < a.length(); j++) {
            if (a.charAt(i) == b.charAt(j)) i++;
        }
        return i == a.length();
    }

    /**
     * 词表的作用方式：{@code filter}（默认，剔除）或 {@code rank}（保留但沉底）。
     *
     * <p>只认这两个值：写错了按 filter 处理 —— 用户填了词表却因为拼错
     * 一个词就完全失效，比"多滤掉几条"更难排查。
     */
    private static String noiseMode() {
        try {
            String m = loadPolicy().optString("searchNoiseMode", "filter");
            return "rank".equals(m) ? "rank" : "filter";
        } catch (Throwable t) {
            return "filter";
        }
    }

    /**
     * 读用户维护的噪音词表（policy.json 的 {@code searchNoise}）。
     *
     * <p>分隔符与弹幕屏蔽词保持一致（逗号/中文逗号/分号/换行），用户在同一套
     * 输入习惯里不用换心智。
     *
     * <p>空表返回空 List（不是 null）：调用方 {@code noiseWords.isEmpty()} 判空，
     * 返回 null 会 NPE。这是"没配就不过滤"的唯一开关，不额外加布尔字段 ——
     * 一个词表 + 一个开关会让人误以为"填了但没开"是 bug。
     */
    private static java.util.List<String> noiseWords() {
        try {
            String raw = loadPolicy().optString("searchNoise", "");
            if (raw == null || raw.trim().isEmpty()) return java.util.Collections.emptyList();
            java.util.List<String> out = new java.util.ArrayList<>();
            for (String w : raw.split("[,，;；\r\n]+")) {
                String t = w.trim();
                // 单字太容易误伤（"剧""片"会命中几乎所有内容），跳过
                if (t.length() >= 2) out.add(t);
            }
            return out;
        } catch (Throwable t) {
            return java.util.Collections.emptyList();
        }
    }

    /**
     * 单条结果是否命中噪音词。
     *
     * <p>同时看片名和备注：大量源站把"解说/合集"放在 remarks 里而片名仍是
     * 正剧名，只看片名会漏掉最难忍的那一类。
     *
     * <p>大小写不敏感（"Reaction" 与 "reaction" 都算）。
     */
    private static boolean isNoise(String title, String remarks,
                                   java.util.List<String> words) {
        if (words == null || words.isEmpty()) return false;
        String t = title == null ? "" : title.toLowerCase();
        String r = remarks == null ? "" : remarks.toLowerCase();
        for (String w : words) {
            String k = w.toLowerCase();
            if (t.contains(k) || r.contains(k)) return true;
        }
        return false;
    }

    /**
     * 归一化：去掉标点/空白/全角符号，统一小写，中文数字转阿拉伯数字
     * （「复联五」与「复仇者联盟5」需要能对上；「第一季」与「第1季」同理）。
     */
    private static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char digit = cnDigit(c);
            if (digit != 0) {
                sb.append(digit);
                continue;
            }
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /** 中文数字字符 → '0'..'9'，不是中文数字返回 0（\u0000 作哨兵，'0' 是合法结果） */
    private static char cnDigit(char c) {
        switch (c) {
            case '零': case '〇': case '○': return '0';
            case '一': case '壹': case '幺': return '1';
            case '二': case '贰': case '两': return '2';
            case '三': case '叁': return '3';
            case '四': case '肆': return '4';
            case '五': case '伍': return '5';
            case '六': case '陆': return '6';
            case '七': case '柒': return '7';
            case '八': case '捌': return '8';
            case '九': case '玖': return '9';
            default: return 0;
        }
    }

    // ---------------------------------------------------------------- danmaku

    /**
     * 弹幕源的显示名（对齐影视仓/肥猫界面的中文昵称）。
     * 肥猫在 {@code merge/p016q/C0151t.java} 里硬编码了这 6 个 Tab 名，
     * 我们这里做「id → 中文名」映射，同时允许动态源（danmu_api 的 from xxx）透传。
     */
    private static final Map<String, String> DANMAKU_LABELS = new LinkedHashMap<>();
    static {
        DANMAKU_LABELS.put("iqiyi", "爱爱");
        DANMAKU_LABELS.put("qiyi", "爱爱");
        DANMAKU_LABELS.put("tencent", "腾疼");
        DANMAKU_LABELS.put("qq", "腾疼");
        DANMAKU_LABELS.put("youku", "悠悠");
        DANMAKU_LABELS.put("bilibili", "哔哔");
        DANMAKU_LABELS.put("bilibili1", "哔哔");
        DANMAKU_LABELS.put("mango", "茫茫");
        DANMAKU_LABELS.put("imgo", "茫茫");
        DANMAKU_LABELS.put("migu", "咪咕");
        DANMAKU_LABELS.put("sohu", "搜狐");
        DANMAKU_LABELS.put("leshi", "乐视");
        DANMAKU_LABELS.put("xigua", "西瓜");
        DANMAKU_LABELS.put("renren", "人人");
        DANMAKU_LABELS.put("hanjutv", "韩剧");
        DANMAKU_LABELS.put("bahamut", "巴哈");
        DANMAKU_LABELS.put("dandan", "弹弹");
        DANMAKU_LABELS.put("animeko", "Animeko");
        DANMAKU_LABELS.put("360", "采集站");
        DANMAKU_LABELS.put("cms", "采集站");
        DANMAKU_LABELS.put("danmu_api", "自建");
        DANMAKU_LABELS.put("aggregator", "聚合");
        DANMAKU_LABELS.put("spider", "源自带");
        DANMAKU_LABELS.put("direct", "直取");
    }

    private static String danmakuLabel(String source) {
        if (source == null) return "其他";
        return DANMAKU_LABELS.getOrDefault(source.toLowerCase(), source);
    }

    /**
     * 弹幕源优先级。数值越小越先尝试；同优先级并发。
     *
     * <p>顺序依据 2026-10-21 实测：
     * <ol>
     *   <li><b>iqiyi</b> —— 官方 Bullet 链路实测 26104 条，最稳</li>
     *   <li><b>tencent</b> —— {@code MbSearchHttp} 实测 200/15 条，可用</li>
     *   <li><b>danmu_api</b> —— 用户自建（policy.json 的 danmakuApi），覆盖面广</li>
     *   <li><b>aggregator</b> —— 肥猫联盟 6 域名（已大面积失效，仅作兜底）</li>
     * </ol>
     * youku / bilibili 需要 cookie，实测返回空；采集站 {@code vs.okcdn100.top} 已 404。
     * 这几个留着开关但默认关闭，等有 cookie 方案再打开。
     */
    private static final String[] DANMAKU_PRIORITY = {"iqiyi", "tencent", "danmu_api", "aggregator"};

    /**
     * 弹幕搜索 + 自动抓取的统一入口（手动兜底）。
     *
     * <p>GET /api/proxy/danmaku/search?name=xxx&amp;episode=1
     * <pre>
     * { "name": "我不是大师",
     *   "sources": [{"id":"iqiyi","label":"爱爱","count":24}, ...],
     *   "items": [ {"name":"...第1集...","url":"/api/proxy/danmaku/xml?id=iqiyi:4255991179147000:1",
     *               "source":"iqiyi","label":"爱爱","episode":1,"host":"..."} ] }
     * </pre>
     * 排序：先按 episode 数值，再按 source 优先级，保证「第1集/第2集/…/第10集」自然递增。
     */
    /**
     * 固定胶囊顺序（对齐影视仓/肥猫的 6 个 Tab）。
     *
     * <p>无论本次搜索是否命中，前端都按这个顺序渲染胶囊；
     * 未命中的显示 0 并在点击后是空列表，这样胶囊位置不会跳动。
     * 额外抓到的平台追加在后面。
     */
    private static final String[] DANMAKU_FIXED_LABELS = {
            "采集站", "爱爱", "腾疼", "悠悠", "哔哔", "茫茫"
    };

    /**
     * 手动搜索结果短缓存（5 分钟）：同一片名反复开面板/切胶囊时不重复打三家。
     *
     * <p>缓存的是**完整响应 JSON**（含固定胶囊与截断后的 items），
     * 所以命中后「胶囊数字 == 能翻到的条数」这条不变量仍然成立。
     */
    private static final TtlCache DANMAKU_SEARCH_CACHE = new TtlCache(32, 4_000_000L);

    /**
     * 弹弹play 三段式的**前两段**缓存（2026-11-27）。
     *
     * <p>为什么必须缓存：danmu_api 自带限流 {@code RATE_LIMIT_MAX_REQUESTS=3}
     * （默认 1 分钟最多 3 次请求）。而我们取一集弹幕正好要打三次：
     * <pre>
     *   /api/v2/search/anime?keyword=…   → animeId
     *   /api/v2/bangumi/{animeId}        → episodeId
     *   /api/v2/comment/{episodeId}      → XML
     * </pre>
     * 也就是说**一集就把额度用光**，用户切到第二集立刻被限流 → 聚合源返回空 →
     * 首屏只能退回 iqiyi 的几十条，12 秒后的复查也拿不到全量。
     * 实测（.34）：三体 ep1 拿到 43,507 条，紧接着 ep2 只有 24 条。
     *
     * <p>前两段的结果对同一部剧是稳定的（animeId 不变、episodes 列表不变），
     * 缓存后每集只剩 1 次 comment 请求，连续切集才不会被自己打限流。
     * 30 分钟与弹幕缓存同寿命足够：追剧期间不会跨集变 animeId。
     */
    private static final TtlCache DM_ANIME_CACHE = new TtlCache(64, 2_000_000L);
    private static final TtlCache DM_BANGUMI_CACHE = new TtlCache(64, 2_000_000L);

    private static void handleDanmakuSearch(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String name = q.getOrDefault("name", "").trim();
        if (name.isEmpty()) {
            sendJson(ex, 200, "{\"items\":[],\"sources\":[],\"fixed\":[]}");
            return;
        }
        String clean = cleanName(name);
        /*
         * 搜索源与播放源分开：policy.danmakuApi 可能是 meow 后端的
         * /api/proxy/danmaku（播放 XML），手动搜索需要 JSON 候选，不能混用。
         * 缓存键带上源集合的指纹：node 模块起来/换后端/改 policy 后旧缓存自动失效。
         */
        String[] searchHosts = danmakuSearchHosts();
        String searchCacheKey = "dms|" + clean + "|"
                + Integer.toHexString(java.util.Arrays.toString(searchHosts).hashCode());
        boolean searchFresh = "1".equals(q.getOrDefault("fresh", ""));
        if (!searchFresh) {
            String cachedJson = DANMAKU_SEARCH_CACHE.get(searchCacheKey);
            if (cachedJson != null) {
                sendText(ex, 200, cachedJson, "application/json; charset=utf-8");
                return;
            }
        }
        List<JSONObject> items = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        // 1) danmu_api / 聚合站 → via=aggregator
        //
        // 【性能】原先串行轮询 7 个 host、每个 8s 超时 → 最坏 56s。
        // 实测用户自建 danmu_api 5ms 就返回 200+ 条，但后面 6 个社区镜像
        // （vercel.junce.* 等）多为死域名，每个都要等满超时，导致总耗时 8s+。
        //
        // 改为：并发轮询 + 单 host 超时降到 3s + **谁先回非空用谁**。
        // 不能再按提交顺序 Future.get()：第一个慢/XML 的远端会把本机 0.1s 的
        // danmu_api 饿死（2026-12-12 投影仪实测，见 pollAggregators 注释）。
        List<JSONObject> aggregated = pollAggregators(searchHosts, clean, 4_000);
        for (JSONObject o : aggregated) {
            o.put("via", "aggregator");
            if (seen.add("aggregator|" + o.optString("source") + "|" + o.optString("name"))) {
                items.add(o);
            }
        }

        // 2) 官方 API 直连 → via=direct
        for (JSONObject o : searchOfficialSources(clean)) {
            o.put("via", "direct");
            if (seen.add("direct|" + o.optString("source") + "|" + o.optString("name"))) {
                items.add(o);
            }
        }

        // 3) 排序：episode 升序 → via(direct 先) → 源优先级 → name
        items.sort((a, b) -> {
            int ea = a.optInt("episode", 9999), eb = b.optInt("episode", 9999);
            if (ea != eb) return Integer.compare(ea, eb);
            int va = "direct".equals(a.optString("via")) ? 0 : 1;
            int vb = "direct".equals(b.optString("via")) ? 0 : 1;
            if (va != vb) return Integer.compare(va, vb);
            int pa = sourcePriority(a.optString("source")), pb = sourcePriority(b.optString("source"));
            if (pa != pb) return Integer.compare(pa, pb);
            return a.optString("name").compareTo(b.optString("name"));
        });

        // 4) 上限 3000（原 40 → 200 → 600 都曾白丢候选）
        //
        // 【2026-11-04 用户报「总数 197 只能滚动到 52」的真因】
        // 计数（下面第 5 步）原来遍历的是**未截断**的 items，而返回给前端的是
        // 截断后的 arr。实测一部剧：direct 130 + aggregator 197 = 327 条，
        // arr 只留 200 条（排序后 direct 优先，aggregator 只剩 52 条），
        // 于是胶囊写着「腾疼 197」，点进去只能翻到 52 条 —— 数字和内容对不上。
        // 现在：上限抬到 600（327 条约 60KB，局域网可接受），并且
        // **计数改成遍历截断后的 arr**，任何情况下「胶囊数字 == 能翻到的条数」。
        /*
         * 3000 是"长番兜底"而不是随意数字：海贼王/柯南这类 1000+ 集的，
         * 按集数升序排完截到 200/600 会把用户正在看的那一集（比如第 900 集）
         * 直接切掉 —— 用户在前端翻到底也找不到自己那一集。
         * 1100 条的 JSON 约 220KB，局域网一次拉完约 0.2s，可以接受。
         */
        // 3.5) 同平台同集去重：direct 已覆盖时丢掉 aggregator 的重复候选
        items = dedupeDanmakuCandidates(items);
        int cap = Math.min(items.size(), 3000);
        JSONArray arr = new JSONArray();
        for (int i = 0; i < cap; i++) arr.put(items.get(i));

        // 5) 分组：同一 label 下按 via 拆成 direct / aggregator 两路，
        //    前端用不同颜色区分，数据不混。
        //    ★ 必须数 arr（截断后）而不是 items，否则数字会大于实际可翻条数。
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (String lb : DANMAKU_FIXED_LABELS) counts.put(lb, new int[2]);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            int[] c = counts.computeIfAbsent(o.optString("label"), k -> new int[2]);
            if ("direct".equals(o.optString("via"))) c[0]++;
            else c[1]++;
        }
        JSONArray srcArr = new JSONArray();
        int aggregatorTotal = 0;
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            int d = e.getValue()[0], a = e.getValue()[1];
            aggregatorTotal += a;
            if (d + a == 0) continue;   // 无命中的固定胶囊由前端补 0
            srcArr.put(new JSONObject()
                    .put("label", e.getKey())
                    .put("count", d + a)
                    .put("direct", d)
                    .put("aggregator", a));
        }
        JSONArray fixedArr = new JSONArray();
        for (String lb : DANMAKU_FIXED_LABELS) fixedArr.put(lb);

        String payload = new JSONObject()
                .put("name", clean)
                .put("fixed", fixedArr)
                .put("sources", srcArr)
                .put("items", arr)
                .toString();
        /*
         * 聚合为 0 只缓存 30 秒（正常 5 分钟）。
         *
         * 踩过（2026-12-12 投影仪实测）：第一次手动搜索时 node 里的 danmu_api
         * 还没起来（或远端 XML host 吃掉轮询预算），聚合结果为 0；原来无条件
         * 缓存 5 分钟，用户之后每次搜都命中这条空聚合，表现是「只有直连」。
         * 空结果短缓存既不让一次失败冻住面板，也不至于每次刷新都打源。
         */
        long ttl = aggregatorTotal > 0 ? 5 * 60_000L : 30_000L;
        DANMAKU_SEARCH_CACHE.put(searchCacheKey, payload, ttl);
        sendText(ex, 200, payload, "application/json; charset=utf-8");
    }

    /** 源的尝试优先级（数字小的先）。 */
    private static int sourcePriority(String source) {
        if (source == null) return 99;
        for (int i = 0; i < DANMAKU_PRIORITY.length; i++) {
            if (DANMAKU_PRIORITY[i].equalsIgnoreCase(source)) return i;
        }
        return 50;
    }

    /**
     * 搜索聚合站（danmu_api / 肥猫联盟域名兼容形态），返回结构化候选。
     * 从 name 里的 {@code from xxx} 解析真实平台，映射成中文 label。
     */
    /**
     * 并发轮询多个聚合 host，返回**最先返回的非空**结果。
     *
     * <p>为什么并发：用户自建 danmu_api 通常 5ms 返回，而内置兜底里
     * 多个社区镜像已是死域名，串行会把它们的超时累加到用户身上。
     *
     * <p>★ 为什么不能按提交顺序 Future.get()（2026-12-12 投影仪实测）：
     * policy.danmakuApi 里可能留着旧的远端后端播放地址（返回 2.4MB XML），
     * 它排在列表前面；按顺序等它会把后面 0.1s 就返回的本机 danmu_api
     * 一起拖到超时，表现为「手动搜索永远只有直连」。改成 CompletionService，
     * 谁先回非空用谁，慢 host 不再饿死快 host。
     */
    private static List<JSONObject> pollAggregators(String[] hosts, String clean, int timeout) {
        List<JSONObject> out = new ArrayList<>();
        if (hosts == null || hosts.length == 0) return out;

        int perHost = Math.max(1_000, Math.min(timeout, 3_000));
        java.util.concurrent.ExecutorCompletionService<List<JSONObject>> cs =
                new java.util.concurrent.ExecutorCompletionService<>(POOL);
        List<java.util.concurrent.Future<List<JSONObject>>> fs = new ArrayList<>();
        for (String h : hosts) {
            fs.add(cs.submit(() -> {
                try {
                    return searchAggregator(h, clean, perHost);
                } catch (Throwable t) {
                    core.LogBuffer.warn("danmaku",
                            "聚合源失败 " + core.LogBuffer.scrub(h) + "：" + t);
                    return new ArrayList<JSONObject>();
                }
            }));
        }

        long deadline = System.currentTimeMillis() + timeout + 500L;
        int done = 0;
        while (done < fs.size()) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            java.util.concurrent.Future<List<JSONObject>> f;
            try {
                f = cs.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            done++;
            try {
                List<JSONObject> r = f.get();
                if (r != null && !r.isEmpty()) {
                    out.addAll(r);
                    // 首个结果足够多 → 不再等剩下的（候选高度重叠）
                    if (out.size() >= 3) break;
                }
            } catch (Exception ignored) {
            }
        }
        // 未完成的请求取消，别继续占 POOL 线程；HTTP 读不一定立刻中断，但不再等
        for (java.util.concurrent.Future<List<JSONObject>> f : fs) {
            if (!f.isDone()) f.cancel(true);
        }
        return out;
    }

    private static List<JSONObject> searchAggregator(String host, String clean, int timeout) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String searchUrl = danmakuUrl(host, URLEncoder.encode(clean, "UTF-8"), "1", "json");
        String find = fetchText(searchUrl, timeout);
        if (find == null || !find.trim().startsWith("[")) return out;
        JSONArray arr = new JSONArray(find);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            String n = o.optString("name", "第" + (i + 1) + "集");
            if (u.isEmpty()) continue;
            String src = parseSourceFromName(n);
            out.add(new JSONObject()
                    .put("name", n)
                    .put("url", u)
                    .put("source", src)
                    .put("label", danmakuLabel(src))
                    .put("episode", parseEpisodeFromName(n))
                    // 上/中/下分段（综艺一期拆两集）：去重键与自动匹配都要用它，
                    // 否则「第1期 上」和「第1期 下」会被当成同一集只剩一条（2026-11-29）
                    .put("part", parseEpisodePart(n))
                    .put("host", host));
        }
        return out;
    }

    /** 从「...from iqiyi - 【qiyi】 第1集」里解析出 iqiyi。 */
    private static String parseSourceFromName(String name) {
        if (name == null) return "aggregator";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("from\\s+([a-zA-Z0-9]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(name);
        if (m.find()) return m.group(1).toLowerCase();
        java.util.regex.Matcher b = java.util.regex.Pattern.compile("【([^】]+)】").matcher(name);
        if (b.find()) return b.group(1).toLowerCase();
        return "aggregator";
    }

    /** 从「第12集」「第 3 期」里解析出 12 / 3；解析不到返回 9999（排最后）。 */
    private static int parseEpisodeFromName(String name) {
        if (name == null) return 9999;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d+)\\s*[集期话回]").matcher(name);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        // 「EP12」「E12」
        java.util.regex.Matcher e = java.util.regex.Pattern
                .compile("(?:EP|E)\\s*(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(name);
        if (e.find()) {
            try {
                return Integer.parseInt(e.group(1));
            } catch (Exception ignored) {
            }
        }
        return 9999;
    }

    /**
     * 从集名里解析「上/中/下」分段（综艺一期拆两集的形态）。
     *
     * <p>为什么需要：一期拆两集时，两个候选的集号完全一样（都是第 N 期），
     * 只靠集号会把「下」当成「上」的重复去重掉、自动抓取也永远命中的是同一条。
     * 分段是集号的**第二维**。认三种写法：「第X期 下」「第X期（下）」「第X期【下】」、
     * 结尾孤立的「上/中/下」，以及「上期/下期」这种前置写法；不认句子中间
     * 出现的单字（"上线"这类会误伤）。
     */
    static String parseEpisodePart(String name) {
        if (name == null) return "";
        String s = name.trim();
        /*
         * ★ 「期X」紧贴形态（2026-11-29 用户实操「后会友期」）：
         *   「【imgo】 第3期上：话需讲清楚 2026-10-29期」——上下字样紧贴期号、
         *   后面还有副标题和日期，末尾/括号规则都命不中 → part 全空 →
         *   同一个第 N 期 的上/下解析成同一条去重键，「下」被当重复吃掉，
         *   用户看到的就是"每期只有上集弹幕"。这条规则只对「期」放宽
         *   （「集/话」保持严格，避免「第5集：上京城」这类副标题误伤）。
         *
         * ★ 前瞻排除 CJK 汉字（2026-11-29 收紧）：分段字后面必须是分隔符/
         *   结束/数字（如「期上：」「期下 2026-…」「期上」结尾）。否则
         *   「暑期上映」「学期中」这类普通词语会被误判成分段，去重键被污染
         *   （多留候选，不丢内容——方向安全，但没必要）。英文/数字后缀不排
         *    （「期上EP1」这类写法要认）。
         */
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("期\\s*([上中下])(?![上下中\\u4e00-\\u9fff])").matcher(s);
        if (m.find()) return m.group(1);
        // 「期」后面跟分段且在末尾：「第X期 下」「第X期：下」
        m = java.util.regex.Pattern
                .compile("期\\s*[:\\-—]?\\s*([上中下])\\s*$").matcher(s);
        if (m.find()) return m.group(1);
        // 括号/方括号里的分段：「第X期（下）」「第X期[下]」「（下）」
        m = java.util.regex.Pattern
                .compile("[（(【\\[](上|中|下)[）)】\\]]").matcher(s);
        if (m.find()) return m.group(1);
        // 前置写法：「上期」「下期」
        m = java.util.regex.Pattern.compile("^([上中下])期").matcher(s);
        if (m.find()) return m.group(1);
        // 结尾孤立的分段：「… 第1期 下」以外的「… 下」结尾（前面是空格/分隔符）
        m = java.util.regex.Pattern.compile("[\\s._\\-—]([上中下])\\s*$").matcher(s);
        if (m.find()) return m.group(1);
        return "";
    }

    /**
     * 官方源搜索：iqiyi（已验证）+ tencent（已验证）。
     *
     * <p>youku / bilibili 的搜索接口实测需要 cookie（返回空），采集站 {@code vs.okcdn100.top} 已 404，
     * 所以默认不纳入。它们的协议已从肥猫 {@code merge/p016q/J.java} 还原：
     * <pre>
     * youku:    https://search.youku.com/api/search?pg=1&keyword=     → pageComponentList
     * bilibili: https://api.bilibili.com/x/web-interface/search/type?search_type=media_bangumi
     * 采集站:    https://vs.okcdn100.top/api.php/provide/vod/?ac=detail&wd=
     * </pre>
     * 有 cookie 方案后补 searchYouku / searchBilibili 即可，接口已留好。
     */
    /**
     * 片名归一：去年份/括号别名、去季号、去标点空白。
     *
     * <p>用于跨源比对，不用于展示。只做保守变换，避免把「2046」这类
     * 纯数字片名改坏；季号交给 {@link #extractSeasonNo} 单独比较。
     */
    private static String normTitleKey(String s) {
        if (s == null) return "";
        String t = s;
        t = t.replaceAll("[（(][^）)]{0,20}[)）]", " ");
        t = t.replaceAll("第\\s*[一二三四五六七八九十\\d]+\\s*[季部]", " ");
        t = t.replaceAll("(?i)\\b(?:season|s)\\s*\\d+\\b", " ");
        t = t.replaceAll("[《》\\[\\]【】:：·,，.。!！?？\\-—_/\\\\|\\s]", "");
        return t.trim();
    }

    /**
     * 候选与目标片名的匹配分：基础名相同/包含、季号一致、集数多者优先。
     *
     * <p>为什么需要它：爱奇艺/腾讯搜索对「庆余年」会同时返回第一季、第二季、
     * 解说、预告；旧实现取「第一个频道匹配的正片」，经常拿到错季 —— 弹幕
     * 时间轴与剧情对不上。360 那条已经按季度挑（{@code splitSeasonKeyword}），
     * 这里补上直连两家的同一层判据。
     *
     * <p>不做硬过滤：别名/翻译名差异会误杀，只用于**排序**选最佳候选。
     */
    private static int danmakuTitleScore(String clean, String title, int episodes,
            int wantEp, int wantYear) {
        String a = normTitleKey(clean);
        String b = normTitleKey(title);
        int score = 0;
        if (!a.isEmpty() && !b.isEmpty()) {
            if (a.equals(b)) score += 100;
            else if (b.contains(a) || a.contains(b)) score += 60;
            else {
                // 最长公共子串，给「庆余年」vs「庆余年2特别版」这类留分
                int common = 0;
                for (int i = 0; i < a.length(); i++) {
                    for (int j = i + 1; j <= a.length(); j++) {
                        if (b.contains(a.substring(i, j))) common = Math.max(common, j - i);
                    }
                }
                if (common >= Math.min(3, a.length())) score += common * 4;
            }
        }
        int want = extractSeasonNo(clean);
        int got = extractSeasonNo(title);
        if (want > 0) {
            if (got == want) score += 80;
            else if (got == 0) score -= 30;
            else score -= 120;
        } else if (got > 0) {
            // 目标没写季号：第一季优先，后续季依次降权
            score -= got * 5;
        }
        score += Math.min(20, Math.max(0, episodes) / 5);
        /*
         * ★ 集数覆盖（2026-11-27）：候选总集数不够这一集 → 直接排除。
         *
         * 旧实现只按"集数越多分越高"（上面那 +20），于是「我的三体 第四季」
         * 这种 9 集的短片也能和 30 集正片同档；更糟的是用户看第 20 集时，
         * 12 集的候选照样被选中，最后拿到的是错的集。
         * iqiyi/tencent 直连用同一份判据，和聚合源（danmakuCandidateScore）保持一致。
         */
        if (episodes > 0 && wantEp > 0) {
            if (episodes < wantEp) score -= 300;
            else score += 40;
        }
        /*
         * 年份（同名不同年）：三体 2022 动画 / 2023 剧版，iqiyi 搜索会一起返回。
         * 只在两边都拿到年份时才判，避免把"没有年份信息的老条目"一刀切掉。
         */
        if (wantYear > 0) {
            int gotYear = parseYearOf(title);
            if (gotYear > 0) score += (gotYear == wantYear) ? 80 : -150;
        }
        return score;
    }

    /**
     * 从名字/日期里抠四位年份（1990–2099）。
     *
     * <p>支持三种写法：`三体(2023)`、`三体（2023）`、`2023-01-01T00:00:00Z`。
     * 取不到返回 0（调用方据此跳过年份判据，不是"当成 0 年"）。
     */
    private static int parseYearOf(String s) {
        if (s == null || s.isEmpty()) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?<![0-9])(19[9][0-9]|20[0-9]{2})(?![0-9])").matcher(s);
        while (m.find()) {
            int y = parseIntSafe(m.group(1), 0);
            if (y >= 1990 && y <= 2099) return y;
        }
        return 0;
    }

    /** 平台名归一：360 的 qiyi/qq/bilibili1/imgo 与聚合源的 iqiyi/tencent/... 对齐。 */
    private static String normDanmakuPlatform(String source, String platform) {
        String s = platform == null ? "" : platform.trim().toLowerCase();
        if (s.isEmpty() && source != null) s = source.trim().toLowerCase();
        if (s.isEmpty() || "360".equals(s) || "aggregator".equals(s)) return s;
        if (s.equals("qiyi") || s.equals("iqiyi")) return "iqiyi";
        if (s.equals("qq") || s.equals("tencent")) return "tencent";
        if (s.equals("imgo") || s.equals("mango") || s.equals("mgtv")) return "mango";
        if (s.startsWith("bilibili")) return "bilibili";
        return s;
    }

    /** 候选优先级：direct > aggregator；带 platform 的 360 候选 > 纯 cid 的腾讯搜索。 */
    private static int danmakuCandidateRank(JSONObject o) {
        int r = "direct".equals(o.optString("via")) ? 10 : 0;
        if (!o.optString("platform").isEmpty()) r += 3;
        if ("iqiyi".equals(normDanmakuPlatform(o.optString("source"), o.optString("platform")))) r += 1;
        return r;
    }

    /**
     * 同平台同集去重：只留优先级最高的一条。
     *
     * <p>实测（2026-11-19）：360 与 danmu_api 指向同一个腾讯 video id 时，
     * 返回条数逐字节一致（仙逆 25,446 条）；用户会在面板里看到两条几乎一样的
     * 候选。保留 direct 是因为它更快、且保留顶/底模式；360 的每集 vid 比
     * 腾讯搜索的 cid（还要再转一次）更精确。aggregator 仍保留平台不同、
     * 或 direct 没覆盖的集。
     */
    private static List<JSONObject> dedupeDanmakuCandidates(List<JSONObject> items) {
        Map<String, JSONObject> best = new java.util.LinkedHashMap<>();
        Map<String, Integer> ranks = new java.util.HashMap<>();
        for (JSONObject o : items) {
            // ★ 分段（上/中/下）必须进键（2026-11-29）：综艺一期拆两集时
            //   「第N期 上」「第N期 下」集号相同、平台相同，旧键会把「下」
            //   当成重复丢掉 —— 用户看到的就是"每期只有上期弹幕"。
            String key = normDanmakuPlatform(o.optString("source"), o.optString("platform"))
                    + "|" + o.optInt("episode", 9999)
                    + "|" + o.optString("part", "");
            int rank = danmakuCandidateRank(o);
            Integer prevRank = ranks.get(key);
            if (prevRank == null) {
                best.put(key, o);
                ranks.put(key, rank);
            } else if (rank > prevRank) {
                // LinkedHashMap 替换 value 不改变首次插入位置，输出顺序仍按排序结果
                best.put(key, o);
                ranks.put(key, rank);
            }
        }
        return new ArrayList<>(best.values());
    }

    /** 官方源异常冷却（网络/解析异常 60 秒内不再打；空结果不算失败）。 */
    private static final Map<String, Long> DANMAKU_SOURCE_DOWN = new ConcurrentHashMap<>();
    private static final long DANMAKU_SOURCE_COOLDOWN_MS = 60_000L;

    private static boolean danmakuSourceDown(String src) {
        Long until = DANMAKU_SOURCE_DOWN.get(src);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            DANMAKU_SOURCE_DOWN.remove(src);
            return false;
        }
        return true;
    }

    private static void markDanmakuSource(String src, boolean ok) {
        if (src == null || src.isEmpty()) return;
        if (ok) DANMAKU_SOURCE_DOWN.remove(src);
        else DANMAKU_SOURCE_DOWN.put(src, System.currentTimeMillis() + DANMAKU_SOURCE_COOLDOWN_MS);
    }

    /**
     * 官方源搜索：爱奇艺 / 腾讯 / 360 三路并发。
     *
     * <p><b>为什么改成并发</b>（2026-11-19）：旧实现串行，爱奇艺 12s +
     * 腾讯 12s + 360 最多 3×8s，最坏四十多秒；而 360 只是补「前两家搜不到」
     * 的缺口，前两家有结果时等它纯属浪费。并发后总预算 9 秒，谁先到谁先入列。
     *
     * <p>异常退避：某一家抛异常（风控/网络）后 60 秒内跳过它；
     * **空结果不退避**——那通常只是"这部剧这家没有"，退避会误伤下一部剧。
     */
    private static List<JSONObject> searchOfficialSources(String clean) {
        List<JSONObject> out = new ArrayList<>();
        List<java.util.concurrent.Future<List<JSONObject>>> fs = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (!danmakuSourceDown("iqiyi")) {
            names.add("iqiyi");
            fs.add(POOL.submit(() -> searchIqiyi(clean)));
        }
        if (!danmakuSourceDown("tencent")) {
            names.add("tencent");
            fs.add(POOL.submit(() -> searchTencent(clean)));
        }
        if (!danmakuSourceDown("360")) {
            names.add("360");
            fs.add(POOL.submit(() -> search360(clean)));
        }
        /*
         * 总预算 9 秒，但**每个源单独限时**（2026-11-27 改）。
         *
         * <p>原来所有源共用一个 deadline，第一个 future（iqiyi）慢就吃掉全部：
         * 实测 iqiyi 搜索 9 秒没回 → tencent / 360 根本没机会跑 →
         * 「搜索弹幕」整体 11.17 秒且结果为空。现在 iqiyi 最多占 5 秒，
         * 剩下的时间留给后面的源，总耗时不变但**能拿到结果**。
         */
        long deadline = System.currentTimeMillis() + 9_000L;
        long perSource = 5_000L;
        for (int i = 0; i < fs.size(); i++) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            long wait = Math.min(left, perSource);
            try {
                List<JSONObject> r = fs.get(i).get(wait, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (r != null && !r.isEmpty()) out.addAll(r);
            } catch (java.util.concurrent.TimeoutException te) {
                // ★ 必须 cancel：否则这个 future 继续占着 POOL 的线程，
                // 播放页并发来请求时会互相拖慢（"池内提交同池任务"同款自锁）。
                fs.get(i).cancel(true);
                System.err.println("[danmaku] search " + names.get(i) + " timeout ("
                        + wait + "ms of " + perSource + "ms per source)");
            } catch (Throwable t) {
                markDanmakuSource(names.get(i), false);
                System.err.println("[danmaku] search " + names.get(i) + " failed: " + t);
            }
        }
        return out;
    }

    /** 360 搜索的基础 URL（{@code kw} 由调用方编码）。 */
    private static final String S360_SEARCH =
            "https://api.so.360kan.com/index?force_v=1&from=&pageno=1&v_ap=1&tab=all&kw=";
    /** 360 需要桌面 Chrome 的 UA，否则返回空 rows。 */
    private static final String S360_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36";

    /**
     * 从「庆余年第二季」里拆出 (基础词, 季度号)。
     *
     * <p>360 的站内搜索对关键词很敏感：搜「庆余年」有 4 条（含第二季），
     * 搜「庆余年第二季」**0 条**，搜「庆余年2」只有 2 条。所以必须先拆：
     * 基础词拿去请求，季度号只用来挑哪一条。
     *
     * @return {@code [基础词, 季度号字符串]}，无季度时第二项为空串
     */
    private static String[] splitSeasonKeyword(String raw) {
        String s = raw == null ? "" : raw.trim();
        java.util.regex.Matcher cn = java.util.regex.Pattern
                .compile("第\\s*([一二三四五六七八九十\\d]+)\\s*[季部]\\s*$").matcher(s);
        if (cn.find()) {
            return new String[]{s.substring(0, cn.start()).trim(), cn.group(1)};
        }
        java.util.regex.Matcher en = java.util.regex.Pattern
                .compile("(?i)\\s*(?:season\\s*(\\d+)|\\sS(\\d{1,2}))\\s*$").matcher(s);
        if (en.find()) {
            String n = en.group(1) != null ? en.group(1) : en.group(2);
            return new String[]{s.substring(0, en.start()).trim(), n};
        }
        // 结尾纯数字：只剥一位（「庆余年2」→「庆余年」+2），
        // 避免把「2046」「1921」这类片名拆坏
        java.util.regex.Matcher num = java.util.regex.Pattern.compile("^(.*[^\\d\\s])\\s*(\\d)$").matcher(s);
        if (num.find()) {
            return new String[]{num.group(1).trim(), num.group(2)};
        }
        return new String[]{s, ""};
    }

    /** 中文数字 → 阿拉伯数字（只覆盖季度会用到的 1–20）。 */
    private static int cnNum(String s) {
        if (s == null || s.isEmpty()) return 0;
        if (s.matches("\\d+")) return Integer.parseInt(s);
        String digits = "零一二三四五六七八九十";
        if ("十".equals(s)) return 10;
        if (s.length() == 1) {
            int i = digits.indexOf(s);
            return i < 0 ? 0 : i;
        }
        if (s.length() == 2 && s.startsWith("十")) {
            int i = digits.indexOf(s.charAt(1));
            return i < 0 ? 0 : 10 + i;
        }
        if (s.length() == 2 && s.endsWith("十")) {
            int i = digits.indexOf(s.charAt(0));
            return i < 0 ? 0 : i * 10;
        }
        if (s.length() == 3 && s.charAt(1) == '十') {
            int a = digits.indexOf(s.charAt(0));
            int b = digits.indexOf(s.charAt(2));
            return a < 0 || b < 0 ? 0 : a * 10 + b;
        }
        return 0;
    }

    /**
     * 360 看（采集站）搜索：给出「哪个平台、第几集」的定位信息。
     *
     * <p>覆盖的是爱奇艺/腾讯搜索不到的正片：芒果、优酷、B站、咪咕等。
     * 候选的 {@code url} 指向我们自己的 XML 端点，由 {@link #fetchDanmakuAuto0}
     * 按 {@code id=平台:平台内id:集} 再走对应平台的弹幕接口。
     *
     * <p><b>为什么只收有 seriesPlaylinks 的</b>：那个数组是 360 抓好的
     * 「每集播放页 URL」，里面直接带平台内的视频 id（如爱奇艺
     * {@code v_16qlxcepnkk.html}），比「按标题再搜一次」精确得多。
     * 没有它的条目（电影、综艺、或只给了专辑首页）拿不到逐集 id，展开不了。
     */
    /**
     * 从 360 的搜索结果里取某一集的腾讯 vid（自动抓取用）。
     *
     * <p>为什么自动抓取也走 360：它给的 {@code seriesPlaylinks} 已经是
     * 「每集一个播放页 URL」，URL 里直接带 vid；而 {@link #searchTencent}
     * 拿到的是 cid，还要多一次 {@code float_vinfo2} 请求才能换到 vid
     * （且对未上线/超前点播的集经常换不到）。
     *
     * @return vid；360 没有这部剧、或这部剧不在腾讯时返回空串
     */
    private static String tencentVidFrom360(String clean, int ep) {
        try {
            List<JSONObject> cands = search360(clean);
            for (JSONObject o : cands) {
                String id = o.optString("id", "");
                // 候选的 id 形如 "tencent:<vid>:<集>"（360 的来源标记在 source 字段）
                if (!id.startsWith("tencent:")) continue;
                if (o.optInt("episode", 0) != ep) continue;
                String[] p = id.split(":");
                if (p.length >= 3) return p[1];
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] tencentVidFrom360: " + t);
        }
        return "";
    }

    private static List<JSONObject> search360(String clean) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        /*
         * 360 结果缓存 5 分钟：自动链每一集都会调 tencentVidFrom360 → search360，
         * 而 360 搜索实测 1–3 秒（还带 3 次重试）。同一部剧连看时只需搜一次，
         * 否则每集首屏都被这 1–3 秒挤占（实测 ep4 冷抓 8.08s 仍落空）。
         * 空结果不缓存：360 会间歇性返回空，缓存住会让整部剧 5 分钟没弹幕。
         */
        String cached360 = S360_CACHE.get(clean);
        if (cached360 != null && !cached360.isEmpty()) {
            try {
                JSONArray a = new JSONArray(cached360);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null) out.add(o);
                }
                if (!out.isEmpty()) return out;
            } catch (Exception ignored) {
                S360_CACHE.remove(clean);
            }
        }
        String[] parts = splitSeasonKeyword(clean);
        String base = parts[0].isEmpty() ? clean : parts[0];
        int wantSeason = cnNum(parts[1]);

        /*
         * ★ 360 会**间歇性返回空结果**（2026-11-02 实测）：
         *   同一条请求，第 1、2 次返回 {@code code:0} 但 `longData` 是空对象
         *   （连 rows 键都没有），第 3 次才给出 4 条。间隔约 2 秒。
         *   这不是限流报错，是它的缓存/预热行为——只看一次会得到"这部剧 360 没有"
         *   的错误结论（我在命令行里就因此误判过两次）。
         *
         * 所以这里重试 3 次、每次间隔 400ms。总耗时上限约 1.2s + 3×请求时间，
         * 而它在 searchOfficialSources 里是**串行最后一步**，只在这两家都没结果时
         * 才有意义，加这点延迟不影响主路径。
         */
        JSONArray rows = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            String body = fetchText(S360_SEARCH + URLEncoder.encode(base, "UTF-8"),
                    8_000, "https://www.360kan.com/", S360_UA);
            if (body != null && body.trim().startsWith("{")) {
                JSONObject data = new JSONObject(body).optJSONObject("data");
                JSONObject longData = data == null ? null : data.optJSONObject("longData");
                JSONArray r = longData == null ? null : longData.optJSONArray("rows");
                if (r != null && r.length() > 0) {
                    rows = r;
                    break;
                }
            }
            if (attempt < 2) {
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (rows == null || rows.length() == 0) return out;

        /*
         * 挑哪一条：优先「季度号对得上」，其次「集数最多的正片」。
         *
         * 实测 rows 里常混着「解说版」「手语版」「特别版」——它们集数少、
         * 且没有 seriesPlaylinks，天然被下面的过滤挡掉；但同一部剧的不同年份
         * 版本（凡人修仙传 2020 动漫 / 2025 电视剧）必须靠集数多来选。
         */
        JSONObject picked = null;
        int bestScore = -1;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            JSONArray sp = r.optJSONArray("seriesPlaylinks");
            if (sp == null || sp.length() == 0) continue;
            String title = r.optString("titleTxt", "");
            int season = extractSeasonNo(title);
            int score = sp.length();
            // 季度完全对得上 → 直接锁定，不用比集数
            if (wantSeason > 0 && season == wantSeason) {
                picked = r;
                bestScore = Integer.MAX_VALUE;
                break;
            }
            // 没有季度要求时，只要不是番外/解说就收（按集数最多）
            boolean isSpinoff = title.contains("解说") || title.contains("手语")
                    || title.contains("特别版") || title.contains("预告");
            if (wantSeason == 0 && isSpinoff) continue;
            if (wantSeason > 0 && season > 0 && season != wantSeason) continue;
            if (score > bestScore) {
                bestScore = score;
                picked = r;
            }
        }
        if (picked == null) return out;

        String title = picked.optString("titleTxt", base);
        String cat = picked.optString("cat_name", "");
        String year = picked.optString("year", "");
        String seriesSite = picked.optString("seriesSite", "");
        JSONArray links = picked.optJSONArray("seriesPlaylinks");

        // 按平台分组：seriesPlaylinks 是「第 1..N 集」的顺序数组，
        // 下标即集号（与上游 kan360.js 的 `name = i + 1` 一致）。
        java.util.LinkedHashMap<String, List<JSONObject>> bySite = new java.util.LinkedHashMap<>();
        for (int i = 0; i < links.length(); i++) {
            Object item = links.opt(i);
            String epUrl = null;
            if (item instanceof JSONObject) {
                epUrl = ((JSONObject) item).optString("url", "");
            } else if (item instanceof String) {
                // 少数节点是纯字符串（关联链接），退回专辑主链接
                JSONObject pl = picked.optJSONObject("playlinks");
                epUrl = pl == null ? "" : pl.optString(seriesSite, "");
            }
            if (epUrl == null || epUrl.isEmpty()) continue;
            // 平台归属：优先 seriesSite；它为空时按 URL 域名猜
            String site = seriesSite.isEmpty() ? guessPlatformByUrl(epUrl) : seriesSite;
            if (site.isEmpty()) continue;
            /*
             * 只收我们有取弹幕实现的平台，且**归一成 handler key**。
             *
             * 360 的平台名（qiyi / qq / bilibili1 / imgo）与 {@link #loadDanmakuById}
             * 认的 key（iqiyi / tencent）不一致；不归一的话候选全变成空 XML。
             * 归一后 url 里的 id 形如 {@code iqiyi:tvId:3} ——
             * tvId 用 {@code v_xxx} 形式，由 {@link #loadDanmakuById} 现查真实时长。
             */
            String handler = danmakuHandlerFor(site);
            if (handler == null) continue;
            String innerId = extractPlatformId(site, epUrl);
            if (innerId.isEmpty()) continue;
            int ep = i + 1;
            String label = danmakuLabel(site);
            List<JSONObject> bucket = bySite.get(site);
            if (bucket == null) {
                bucket = new ArrayList<>();
                bySite.put(site, bucket);
            }
            bucket.add(new JSONObject()
                    .put("name", title + "(" + year + ") 第" + ep + "集")
                    .put("url", "/api/proxy/danmaku/xml?id=" + handler + ":" + innerId + ":" + ep)
                    .put("id", handler + ":" + innerId + ":" + ep)
                    .put("source", "360")
                    .put("label", label)
                    .put("platform", site)
                    .put("episode", ep)
                    .put("host", "360kan.com")
                    .put("cat", cat));
        }
        for (List<JSONObject> bucket : bySite.values()) out.addAll(bucket);
        if (!out.isEmpty()) {
            System.out.println("[danmaku] 360: " + title + " → "
                    + bySite.keySet() + " 共 " + out.size() + " 集");
        }
        if (!out.isEmpty()) {
            try {
                S360_CACHE.put(clean, new JSONArray(out).toString(), 5 * 60_000L);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 360 站内搜索结果（clean → 候选 JSON），5 分钟。 */
    private static final TtlCache S360_CACHE = new TtlCache(32, 2_000_000L);

    /** 从标题里抽季度号（第2季 / 第二季 / Season 2 / S2）。 */
    private static int extractSeasonNo(String title) {
        if (title == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*([一二三四五六七八九十\\d]+)\\s*[季部]").matcher(title);
        if (m.find()) return cnNum(m.group(1));
        java.util.regex.Matcher e = java.util.regex.Pattern
                .compile("(?i)(?:season\\s*(\\d+)|\\bS(\\d{1,2})\\b)").matcher(title);
        if (e.find()) {
            try {
                return Integer.parseInt(e.group(1) != null ? e.group(1) : e.group(2));
            } catch (Exception ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 按 URL 域名猜平台 key（seriesSite 为空时兜底）。 */
    private static String guessPlatformByUrl(String url) {
        if (url == null) return "";
        String u = url.toLowerCase();
        if (u.contains("iqiyi.com")) return "qiyi";
        if (u.contains("v.qq.com") || u.contains("qq.com")) return "qq";
        if (u.contains("youku.com")) return "youku";
        if (u.contains("bilibili.com")) return "bilibili1";
        if (u.contains("mgtv.com")) return "mango";
        if (u.contains("miguvideo.com")) return "migu";
        if (u.contains("sohu.com")) return "sohu";
        if (u.contains("le.com")) return "leshi";
        if (u.contains("ixigua.com")) return "xigua";
        return "";
    }

    /**
     * 从平台播放页 URL 里抽出「平台内的视频 id」。
     *
     * <p>只有抽得出 id 的平台才算「能取到弹幕」，其余返回空串 → 该集被丢弃。
     */
    private static String extractPlatformId(String site, String url) {
        if (site == null || url == null) return "";
        String u = url.trim();
        try {
            String s = site.toLowerCase();
            if (s.equals("qiyi") || s.equals("iqiyi")) {
                // http://www.iqiyi.com/v_16qlxcepnkk.html → v_16qlxcepnkk
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/v_([a-z0-9]+)\\.html").matcher(u);
                return m.find() ? "v_" + m.group(1) : "";
            }
            if (s.equals("qq") || s.equals("tencent")) {
                // https://v.qq.com/x/cover/<cid>/<vid>.html → vid
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/([a-z0-9]{8,})\\.html").matcher(u);
                if (m.find()) return m.group(1);
                java.util.regex.Matcher q = java.util.regex.Pattern
                        .compile("[?&]vid=([a-z0-9]+)").matcher(u);
                return q.find() ? q.group(1) : "";
            }
            if (s.equals("youku")) {
                // https://v.youku.com/v_show/id_XNTk1MjM0NTY=.html → id_XNTk1MjM0NTY=
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("id_([A-Za-z0-9=]+)").matcher(u);
                return m.find() ? "id_" + m.group(1) : "";
            }
            if (s.startsWith("bilibili")) {
                // https://www.bilibili.com/bangumi/play/ep123456 → ep123456
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(ep\\d+|ss\\d+|BV[a-zA-Z0-9]+)").matcher(u);
                return m.find() ? m.group(1) : "";
            }
            if (s.equals("mango") || s.equals("imgo")) {
                // https://www.mgtv.com/b/466047/19712564.html → 19712564
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(\\d{6,})\\.html").matcher(u);
                return m.find() ? m.group(1) : "";
            }
            if (s.equals("migu")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(\\d{6,})").matcher(u);
                return m.find() ? m.group(1) : "";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * 这个平台有没有「取弹幕」的实现，返回 handler key（null = 不支持）。
     *
     * <p><b>只有腾讯能从 360 的数据里直接取到弹幕</b>（2026-11-02 实测）：
     * 360 的 `seriesPlaylinks[].url` 对腾讯是
     * {@code https://v.qq.com/x/cover/<cid>/<vid>.html}，那个 {@code vid}
     * （形如 {@code j4102tpddr4}）**正是 mfm.video.qq.com 要的 target_id**，
     * 实测一次就返回 284 条真实弹幕。这顺带解决了老实现里最绕的一步
     * （拿 cid 还要过 float_vinfo2 转 vid）。
     *
     * <p><b>爱奇艺不行</b>：360 给的 {@code v_xxx.html} 里那个 {@code v_xxx}
     * 与 Bullet 接口要的 16 位数字 tvId 是两套 id，且爱奇艺没有任何公开接口
     * 能做这个转换（pcw-api 的 baseinfo/info/videolist 全 404，播放页是 SPA
     * 外壳、HTML 里搜不到 tvId）。所以爱奇艺继续走 {@link #searchIqiyi}
     * 的「按标题搜整季」路线，360 这一路跳过它，避免产出点不动的候选。
     *
     * <p><b>新增平台时必须同步这个方法</b>，并且真的实现 {@link #loadDanmakuById}
     * 里对应的分支——否则用户会看到一堆点了只有空 XML 的候选。
     */
    private static String danmakuHandlerFor(String site) {
        if (site == null) return null;
        String s = site.toLowerCase();
        if (s.equals("qq") || s.equals("tencent")) return "tencent";
        return null;
    }


    /** 爱奇艺搜索：search.video.iqiyi.com → albumDocInfo.videoinfos（含 tvId / timeLength）。 */
    private static List<JSONObject> searchIqiyi(String clean) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String searchUrl = IQIYI_SEARCH + URLEncoder.encode(clean, "UTF-8");
        /*
         * ★ 12 秒 → 2.5 秒（2026-11-27）：fetchText 的 timeout 是
         * **connect 与 read 各一份**，所以传 2.5 秒 = 最坏 5 秒。
         * 实测爱奇艺搜索**搜不到**时要多等 8.4 秒才回（"no docinfos"），
         * 整条弹幕链因此被拖到 10 秒才判失败（[slow] 10040ms）。
         * 搜得到时它 1~2 秒就回（iqiyi ok 784996B），不受影响 ——
         * 砍的是"注定没结果"的等待，不是"慢但会成功"的等待。
         * ★ 2.5 秒 → 4 秒（connect+read 各一份 = 最坏 8 秒）：实测慢的那次
         * 是 8.4 秒才回，2.5 秒的 connect 会把"慢但搜得到"也砍掉。
         */
        String body = fetchText(searchUrl, 4_000, IQIYI_REFERER);
        if (body == null) return out;
        JSONObject data = new JSONObject(body).optJSONObject("data");
        JSONArray docs = data == null ? null : data.optJSONArray("docinfos");
        if (docs == null) return out;

        /*
         * 先挑「最像目标片名」的专辑，再展开分集。
         *
         * 旧实现遇到第一个频道匹配的正片就 break：搜「庆余年」时第一季/第二季/
         * 解说版都在 docinfos 里，顺序由上游决定，经常拿到错季 —— 弹幕时间轴
         * 和剧情对不上。评分只看标题/季号/集数，不做硬过滤（别名会误杀）。
         */
        JSONObject best = null;
        JSONArray bestVids = null;
        String bestTitle = clean;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < docs.length(); i++) {
            JSONObject album = docs.optJSONObject(i).optJSONObject("albumDocInfo");
            if (album == null) continue;
            if (!IQIYI_CHANNEL.matcher(album.optString("channel", "")).matches()) continue;
            JSONArray vids = album.optJSONArray("videoinfos");
            if (vids == null || vids.length() == 0) continue;
            String title = album.optString("albumTitle", clean);
            int score = danmakuTitleScore(clean, title, vids.length(), 0, 0);
            if (score > bestScore) {
                bestScore = score;
                best = album;
                bestVids = vids;
                bestTitle = title;
            }
        }
        if (best == null || bestVids == null) return out;

        for (int k = 0; k < bestVids.length(); k++) {
            JSONObject v = bestVids.optJSONObject(k);
            if (v == null) continue;
            String tvId = String.valueOf(v.optLong("tvId", 0));
            int ep = v.optInt("itemNumber", k + 1);
            if (tvId.length() < 8) continue;
            // 把时长一起带进缓存：真正取弹幕时按 300 秒一片算分片数，
            // 没有时长就只能瞎猜（早先传集数 → 只下 1 片）。
            int dur = v.optInt("timeLength", 0);
            if (dur > 0) IQIYI_DURATION.put(tvId, dur);
            out.add(new JSONObject()
                    .put("name", bestTitle + " 第" + ep + "集")
                    .put("url", "/api/proxy/danmaku/xml?id=iqiyi:" + tvId + ":" + ep)
                    .put("id", "iqiyi:" + tvId + ":" + ep)
                    .put("source", "iqiyi")
                    .put("label", "爱爱")
                    .put("episode", ep)
                    .put("host", "iqiyi.com"));
        }
        return out;
    }

    /**
     * 腾讯视频搜索：MbSearchHttp（POST JSON）→ normalList.itemList[].doc.id（cid）。
     *
     * <p>注意：搜索结果给的是 <b>cid</b>（专辑/剧集 id），弹幕接口要的是 <b>video_id</b>
     * （形如 {@code k41020ir430}）。两者需要经过 {@code float_vinfo2} 转换，
     * 所以候选里先存 cid，真正取弹幕时再解析（见 {@link #fetchTencentByCid}）。
     */
    private static List<JSONObject> searchTencent(String clean) throws Exception {
        return searchTencent(clean, 0, 0);
    }

    /** 带目标集号/年份的搜索排序；自动抓取必须传，否则会选到预告/电影等短条目。 */
    private static List<JSONObject> searchTencent(String clean, int wantEp, int wantYear) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONObject payload = new JSONObject()
                .put("version", "")
                .put("sceneId", 21)
                .put("platform", "23")
                .put("filterValue", "firstTabid=150")
                .put("uuid", "05d689a9-7991-4f54-befb-b616e473b95a")
                .put("retry", 0)
                .put("query", clean);
        /*
         * ★ 12 秒 → 2.5 秒（2026-11-27）：postJson 的 timeout 同样是
         * connect/read 各一份，2.5 秒 = 最坏 5 秒。实测腾讯搜索在这台机器上
         * 会卡住 8~9 秒才放弃，**且不发任何日志**（异常被 postJson 吞掉），
         * 于是整条弹幕链的总耗时由它决定 —— 未知片实测 10.04 秒，
         * 拆开是「iqiyi ≤5s + tencent ~8.4s + aggregator 1.6s」。
         * 搜得到时腾讯 1~2 秒就回，不受影响。
         * ★ 2.5 秒 → 4 秒（connect+read 各一份 = 最坏 8 秒）。
         */
        String body = postJson(TENCENT_SEARCH, payload.toString(), TENCENT_REFERER, 4_000);
        if (body == null) return out;
        JSONObject data = new JSONObject(body).optJSONObject("data");
        JSONObject normal = data == null ? null : data.optJSONObject("normalList");
        JSONArray list = normal == null ? null : normal.optJSONArray("itemList");
        if (list == null) return out;

        /*
         * 按标题/季号排序：自动抓取只取 out.get(0)，必须把最匹配的那条放最前。
         * 腾讯搜索的 doc.title 带 <em> 高亮，评分前先剥掉。
         */
        List<JSONObject> picked = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int i = 0; i < list.length() && i < 5; i++) {
            JSONObject doc = list.optJSONObject(i).optJSONObject("doc");
            if (doc == null) continue;
            String cid = doc.optString("id", "");
            if (cid.isEmpty()) continue;
            String rawTitle = doc.optString("title", doc.optString("videoTitle", ""));
            String title = rawTitle.replaceAll("<[^>]+>", "");
            int eps = Math.max(doc.optInt("episodeCount", 0), doc.optInt("videoNum", 0));
            picked.add(new JSONObject()
                    .put("name", clean + " · 腾疼")
                    .put("url", "/api/proxy/danmaku/xml?id=tencent:" + cid + ":1")
                    .put("id", "tencent:" + cid + ":1")
                    .put("source", "tencent")
                    .put("label", "腾疼")
                    .put("episode", 1)
                    .put("host", "v.qq.com"));
            scores.add(danmakuTitleScore(clean, title, eps, wantEp, wantYear));
        }
        for (int a = 1; a < picked.size(); a++) {
            for (int b = a; b > 0 && scores.get(b) > scores.get(b - 1); b--) {
                JSONObject jo = picked.get(b);
                picked.set(b, picked.get(b - 1));
                picked.set(b - 1, jo);
                int si = scores.get(b);
                scores.set(b, scores.get(b - 1));
                scores.set(b - 1, si);
            }
        }
        out.addAll(picked);
        return out;
    }

    /**
     * 腾讯：cid → float_vinfo2 取 video_ids → 拉弹幕。
     *
     * @param cid 搜索结果里的 doc.id（专辑 id）
     * @param ep  集数（从 1 开始）；越界直接失败（不能夹到最后一集，否则第 N 集拿到别的集弹幕）
     */
    private static String fetchTencentByCid(String cid, int ep) {
        try {
            String body = fetchTextPlain(TENCENT_VINFO + cid, 12_000, TENCENT_REFERER);
            if (body == null) return "";
            int st = body.indexOf('{');
            if (st < 0) return "";
            JSONObject o = new JSONObject(body.substring(st));
            JSONObject c = o.optJSONObject("c");
            JSONArray vids = c == null ? null : c.optJSONArray("video_ids");
            if (vids == null || vids.length() == 0) return "";
            if (ep < 1 || ep > vids.length()) {
                System.err.println("[danmaku] tencent cid " + cid + " has " + vids.length()
                        + " eps, want " + ep + " → skip candidate");
                return "";
            }
            String vid = vids.optString(ep - 1, "");
            if (vid.isEmpty()) return "";
            return fetchTencentXml(vid, ep);
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent by cid: " + t);
            return "";
        }
    }

    /**
     * 弹幕代理。按肥猫 merge/p015p/m.java 的 Fongmi 协议实现：
     *   1. GET {host}/api/v2/fongmi/danmaku?name=&episode=&format=xml  -> [{name,url}]
     *   2. GET url                                   -> <i><d p="...">...</d></i>
     * 多源降级。
     */
    private static final String[] DANMAKU_HOSTS = {
            /*
             * ★ 2026-11-27 二次清理（每个都在 .34 上直连实测过）：
             *   vercel.junce.dpdns.org  → 402 DEPLOYMENT_DISABLED（Vercel 部署被停用）
             *   danmu.junce.dpdns.org   → DNS 无记录
             *   api.danmu.icu           → DNS 无记录
             *   fc.lyz05.cn             → 403 Cloudflare 人机挑战，脚本过不去
             *   api.dandanplay.net      → 403（带 UA/Referer 仍 403，要 AppId 签名）
             *   dmku.hls.one            → /api/v2/search/anime 等三种路径全 404
             *                             （只剩 nginx 默认页，服务已下线）
             *
             * 留着它们只会：占 POOL 的线程槽、每次搜索把片名发给死服务器、
             * 日志刷一堆超时掩盖真问题。真正可用的聚合源是用户自建的
             * danmu_api（`127.0.0.1:9321` / docker 的 danmu_api 服务），
             * 内置池只是"没自建时"的兜底。
             */
            /*
             * startling-pothos：503 usage_exceeded 是 Netlify **额度**超限，
             * 下个计费周期会自愈 —— 它是唯一有恢复可能的兜底，保留。
             * 额度耗尽期间靠 markDanmakuHost 的 60 分钟长冷却压住重试成本
             * （见 markDanmakuHost：内置 host 与自建 host 用不同冷却）。
             */
            "https://startling-pothos-0ee7cd.netlify.app",
    };

    /**
     * 内置运行时模块提供的弹幕服务（TV：node 模块里的 danmu_api）。
     *
     * <p><b>为什么走注入而不是读文件</b>：TV 壳在**主进程**里起网关
     * （ApiServer 就在这个进程），而 node 在 `:node` 进程 —— 两者静态字段不共享。
     * 模块是否安装由壳用 PackageManager 判断（跨进程可行），判断完把地址注入进来。
     * PC/Docker 没人注入，等于不生效。
     *
     * <p>每次请求都问一次（不缓存）：端口是探出来的，模块重启可能换端口，
     * 缓存住就会"模块在跑、弹幕不出来"。
     *
     * <p>兼容旧路径：壳没装 hook 时读 {@code meow.danmaku.bundled} 系统属性。
     */
    private static String bundledDanmakuHost() {
        try {
            String v = platform.Bridge.danmakuHost();
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {
        }
        try {
            String v = System.getProperty("meow.danmaku.bundled", "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {
        }
        /*
         * 文件兜底（iOS 壳）：端内 node 起来后由壳写 data/danmaku-host.txt。
         *
         * 为什么不用 JNI 设系统属性：node 比 JVM 晚起，属性只能设一次、异常难兜底；
         * 文件是壳与宿主之间唯一不依赖 JNI 的通道，node 什么时候好就什么时候写，
         * 宿主每次请求重读（文件几百字节，弹幕请求很少）。
         */
        try {
            java.io.File f = core.DataPaths.file("danmaku-host.txt");
            if (f != null && f.isFile() && f.length() > 0 && f.length() < 4096) {
                String v = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8).trim();
                if (!v.isEmpty()) return v;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 这个 host 是不是本机回环（本机服务的失败不该进 5 分钟冷却）。 */
    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        int i = h.indexOf("://");
        if (i >= 0) h = h.substring(i + 3);
        return h.startsWith("127.0.0.1") || h.startsWith("localhost") || h.startsWith("[::1]");
    }

    /** config.sites.json 里的 `danmaku` 字段（TVBox / Fongmi 生态约定）。
     *
     * <p><b>为什么要有它</b>（2026-11-06 实测）：上游配置普遍带这个字段，形如
     * `http://127.0.0.1:2525/danmu?name={name}&epid={episode}`（指向用户自建的
     * danmu_api）。Fongmi 的 `DanmakuSetting.getEffectiveApiUrl()` 就是
     * 「用户设置 → 配置的 danmaku 字段」，而我们**以前完全没读这个字段** ——
     * 导入配置后弹幕地址被直接丢掉，表现就是"Fongmi 有弹幕、我们没有"。
     *
     * <p>读文件是有成本的（config.sites.json 几百 KB），所以缓存 30 秒；
     * 导入配置会重写该文件，到期自然生效。
     */
    private static volatile String configDanmakuUrl = "";
    private static volatile long configDanmakuAt = 0L;

    private static String configDanmakuHost() {
        long now = System.currentTimeMillis();
        if (now - configDanmakuAt < 30_000L) return configDanmakuUrl;
        String v = "";
        try {
            v = loadConfigSites().optString("danmaku", "").trim();
        } catch (Throwable ignored) {
        }
        configDanmakuUrl = v;
        configDanmakuAt = now;
        return v;
    }

    /** 这个 host 是不是"带占位符的模板"（Fongmi 的 getCall 语义）。 */
    private static boolean isDanmakuTemplate(String host) {
        return host != null && (host.contains("{name}") || host.contains("{episode}"));
    }

    /**
     * 聚合站健康记忆：host → 下次可重试的时间戳。
     *
     * <p>为什么要它：这些站全是境外域名，出口不通时**每个都要等满超时**。
     * 实测一集查无弹幕时整条链要 36.9 秒，期间播放器一直显示"加载中"。
     * 记住失败、冷却期内直接跳过，最坏耗时从 37 秒降到秒级。
     *
     * <p>冷却 5 分钟而不是永久：网络可能恢复、站点可能复活，
     * 永久拉黑会让用户重启后才恢复。冷却到期自然重试一次。
     */
    private static final Map<String, Long> DANMAKU_HOST_DOWN = new ConcurrentHashMap<>();
    /** 自建/本机 host：网络抖一下很常见，5 分钟后就该再试。 */
    private static final long DANMAKU_HOST_COOLDOWN_MS = 5 * 60_000L;
    /**
     * 内置公共镜像的冷却（2026-11-27）。
     *
     * <p>内置池只剩 netlify 一个，而它挂的方式是**额度耗尽**（503 usage_exceeded），
     * 恢复时间以"月"计、不是以"分钟"计。按 5 分钟冷却会每一集都去撞一次，
     * 白白把首屏预算耗在一个确定不会好的地址上。
     * 1 小时冷却的意义：额度真恢复了，最多一小时自动生效，不用等发版。
     */
    private static final long DANMAKU_HOST_COOLDOWN_BUILTIN_MS = 60 * 60_000L;

    /** 本地软限流：danmu_api 默认 3 次/分钟，命中后直接跳过而不是撞 429 再冷却 5 分钟。 */
    private static final Map<String, long[]> DANMAKU_HOST_RATE = new ConcurrentHashMap<>();
    private static final int DANMAKU_CUSTOM_RATE_MAX = 3;
    private static final long DANMAKU_CUSTOM_RATE_WINDOW_MS = 60_000L;
    private static final ThreadLocal<Boolean> DM_LOCAL_RATE_SKIPPED = new ThreadLocal<>();

    private static boolean danmakuLocalRateAllow(String host) {
        if (host == null || host.isEmpty() || !isCustomDanmakuHost(host)) return true;
        long now = System.currentTimeMillis();
        long[] cell = DANMAKU_HOST_RATE.computeIfAbsent(host, k -> new long[]{now, 0});
        synchronized (cell) {
            if (now - cell[0] >= DANMAKU_CUSTOM_RATE_WINDOW_MS) {
                cell[0] = now;
                cell[1] = 0;
            }
            if (cell[1] >= DANMAKU_CUSTOM_RATE_MAX) return false;
            cell[1]++;
        }
        return true;
    }

    /** 聚合协议（search/bangumi/comment）的统一抓取入口：自建 host 走 3 次/分钟软限流。 */
    private static String fetchDanmakuAggText(String host, String url, int timeout) {
        if (!danmakuLocalRateAllow(host)) {
            DM_LOCAL_RATE_SKIPPED.set(Boolean.TRUE);
            System.err.println("[danmaku] local rate guard skip " + host + " (3/min)");
            return null;
        }
        return fetchText(url, timeout, DANMAKU_REFERER);
    }

    /** 该 host 是否在冷却期（刚失败过，别再等它的超时） */
    private static boolean danmakuHostDown(String host) {
        Long until = DANMAKU_HOST_DOWN.get(host);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            DANMAKU_HOST_DOWN.remove(host);   // 冷却到期，放它再试一次
            return false;
        }
        return true;
    }

    /** 记一次失败；成功则清除记录。 */
    private static void markDanmakuHost(String host, boolean ok) {
        if (host == null || host.isEmpty()) return;
        // 本机服务（node 模块）冷启动时端口还没听，失败是暂时的，
        // 进冷却会让"开机先播一集"永远拿不到弹幕
        if (isLoopbackHost(host)) return;
        if (ok) {
            DANMAKU_HOST_DOWN.remove(host);
            return;
        }
        // 内置镜像多为"额度耗尽/部署停用"这类持续性故障，用长冷却；
        // 自建地址是网络抖动，短冷却（见两个常量的注释）。
        long ms = isCustomDanmakuHost(host)
                ? DANMAKU_HOST_COOLDOWN_MS
                : DANMAKU_HOST_COOLDOWN_BUILTIN_MS;
        DANMAKU_HOST_DOWN.put(host, System.currentTimeMillis() + ms);
    }

    /**
     * 实际使用的弹幕源列表：用户配置的排在最前。
     *
     * 公共弹幕站经常整体挂掉（额度耗尽 / 部署停用 / CF 拦截），
     * 写死在代码里就只能等发版，所以允许在设置里填自己的源。
     * 配置格式：host 或完整 URL，含 {name} / {episode} 占位符则直接替换，
     * 否则按 Fongmi 协议拼 /api/v2/fongmi/danmaku。
     */
    /**
     * 弹幕聚合服务地址列表（按优先级）。
     *
     * <p>来源三处，前面的优先：
     * <ol>
     *   <li>{@code MEOW_DANMAKU_API} 环境变量（Docker compose / PC sidecar 注入，
     *       支持逗号或换行分隔多个）</li>
     *   <li>{@code policy.json} 的 {@code danmakuApi} 字段（用户在设置页填的）</li>
     *   <li>内置 {@link #DANMAKU_HOSTS} 兜底</li>
     * </ol>
     *
     * <p>环境变量排最前，是因为容器部署时它由 compose 注入，比卷里的文件更"当前"。
     */
    private static String[] danmakuHosts() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        // 1) 环境变量
        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) {
            for (String line : env.split("[\\r\\n,]+")) {
                String s = line.trim();
                if (!s.isEmpty() && seen.add(s)) out.add(s);
            }
        }

        // 2) policy.json
        try {
            String custom = loadPolicy().optString("danmakuApi", "").trim();
            if (!custom.isEmpty()) {
                for (String line : custom.split("[\\r\\n,]+")) {
                    String s = line.trim();
                    if (!s.isEmpty() && seen.add(s)) out.add(s);
                }
            }
        } catch (Throwable ignored) {
        }

        /*
         * 2.2) 本机运行时模块自带的 danmu_api（TV 装了 node 模块才有）。
         *
         * 排在用户设置之后、配置字段之前：用户显式配过就听用户的；
         * 没配过时，本机服务比境外镜像快几个数量级（回环 vs 跨境）。
         */
        String bundled = bundledDanmakuHost();
        if (!bundled.isEmpty() && seen.add(bundled)) out.add(bundled);

        /*
         * 2.5) 导入配置里的 danmaku 字段。
         *
         * 优先级语义与 Fongmi 对齐：用户设置（policy / 环境变量）> 配置里的 danmaku >
         * 内置镜像。用户显式设过就不被配置覆盖。
         */
        String fromConfig = configDanmakuHost();
        if (!fromConfig.isEmpty()) {
            for (String line : fromConfig.split("[\r\n,]+")) {
                String s = line.trim();
                if (!s.isEmpty() && seen.add(s)) out.add(s);
            }
        }

        // 3) 内置兜底（跳过冷却中的站——它们刚失败过，再等超时只是拖慢响应）
        for (String h : DANMAKU_HOSTS) {
            if (seen.add(h) && !danmakuHostDown(h)) out.add(h);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 手动搜索用的聚合源（必须返回 JSON 候选）。
     *
     * <p>不能直接复用 {@link #danmakuHosts()}：policy.danmakuApi 可能是
     * meow 后端的“播放”端点 {@code /api/proxy/danmaku}，它返回 XML；手动搜索
     * 需要 {@code [{name,url}]} JSON。直接拿它当搜索源会 100% 空，还会占掉
     * 轮询预算（2026-12-12 投影仪实测：本机网关的 policy 里留着之前连 OECT
     * 时写入的播放地址，结果手动搜索永远只有直连）。
     *
     * <p>顺序：本机 node（最快）→ 环境变量/policy/配置（转成搜索端点）→ 内置。
     * 播放路径仍用 {@link #danmakuHosts()}，两者互不影响。
     */
    private static String[] danmakuSearchHosts() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        String bundled = bundledDanmakuHost();
        if (!bundled.isEmpty() && seen.add(bundled)) out.add(bundled);

        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) {
            for (String line : env.split("[\\r\\n,]+")) addSearchHost(out, seen, line);
        }
        try {
            addSearchHost(out, seen, loadPolicy().optString("danmakuApi", ""));
        } catch (Throwable ignored) {
        }
        String fromConfig = configDanmakuHost();
        if (!fromConfig.isEmpty()) {
            for (String line : fromConfig.split("[\\r\\n,]+")) addSearchHost(out, seen, line);
        }
        for (String h : DANMAKU_HOSTS) {
            if (seen.add(h) && !danmakuHostDown(h)) out.add(h);
        }
        return out.toArray(new String[0]);
    }

    private static void addSearchHost(List<String> out, java.util.Set<String> seen, String raw) {
        String h = toSearchHost(raw);
        if (!h.isEmpty() && seen.add(h)) out.add(h);
    }

    /**
     * 把配置里的弹幕地址转成“手动搜索可用的 JSON 端点模板”。
     *
     * <ul>
     *   <li>meow 后端 {@code /api/proxy/danmaku}（播放 XML）→
     *       {@code /api/proxy/danmaku/search?name={name}&episode={episode}}</li>
     *   <li>已经是 {@code /api/proxy/danmaku/search} → 补占位符</li>
     *   <li>带 {@code {name}}/{@code {episode}} 的用户 danmu_api → 原样保留</li>
     *   <li>danmu_api 基址 → 原样，{@link #danmakuUrl} 会补 /api/v2/fongmi/danmaku</li>
     * </ul>
     */
    private static String toSearchHost(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int q = s.indexOf('?');
        String path = q >= 0 ? s.substring(0, q) : s;
        String query = q >= 0 ? s.substring(q) : "";
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("/api/proxy/danmaku")) {
            String base = path.substring(0, path.length() - "/api/proxy/danmaku".length());
            return base + "/api/proxy/danmaku/search?name={name}&episode={episode}";
        }
        if (lower.endsWith("/api/proxy/danmaku/search")) {
            if (query.contains("{name}") && query.contains("{episode}")) return s;
            return path + "?name={name}&episode={episode}";
        }
        return s;
    }

    /** 拼弹幕搜索地址：支持含占位符的自定义 URL */
    private static String danmakuUrl(String host, String name, String episode, String format) {
        if (host.contains("{name}") || host.contains("{episode}")) {
            return host.replace("{name}", name).replace("{episode}", episode);
        }
        return host + "/api/v2/fongmi/danmaku?name=" + name
                + "&episode=" + episode + "&format=" + format;
    }

    /**
     * 两段式第一段（TV / Fongmi 用）。
     *
     * <p>Fongmi 的 {@code DanmakuApi.search()} 期望这个端点返回 <b>候选列表 JSON</b>：
     * <pre>
     * GET /api/proxy/danmaku/list?name=我不是大师&amp;episode=1
     * → [ {"name":"我不是大师 第1集","url":"http://host/api/proxy/danmaku/xml?id=iqiyi:...", ...} ]
     * </pre>
     * 拿到列表后 Fongmi 自己再 GET 那个 url 拿 XML。
     * 在 config.json 里把 {@code danmaku} 指向本端点即可让 TV 用上我们的弹幕。
     */
    private static void handleDanmakuList(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String name = q.getOrDefault("name", "").trim();
        String episode = q.getOrDefault("episode", "1");
        if (name.isEmpty()) {
            sendJson(ex, 200, "[]");
            return;
        }
        String clean = cleanName(name);
        int ep = parseEpisodeFromName(episode);
        if (ep == 9999) {
            try {
                ep = parseEpisodeNo(episode);
            } catch (Exception ignored) {
                ep = 1;
            }
        }

        // 自动抓取路径：优先直连，拿到 XML 后包装成一条候选，让 Fongmi 走第二段
        // 上/下分段从原始集名里带下去（综艺一期拆两集，2026-11-29）
        String xml = fetchDanmakuAuto(clean, ep, parseEpisodePart(episode));
        JSONArray arr = new JSONArray();
        if (xml != null && xml.contains("<d ")) {
            arr.put(new JSONObject()
                    .put("name", clean + " 第" + ep + "集")
                    .put("url", baseUrlFor(ex) + "/api/proxy/danmaku?name="
                            + URLEncoder.encode(clean, "UTF-8") + "&episode=" + ep));
        }
        sendJson(ex, 200, arr.toString());
    }

    /**
     * 两段式第二段：按 id 取 XML。
     *
     * <pre>
     * GET /api/proxy/danmaku/xml?id=iqiyi:4255991179147000:1
     * GET /api/proxy/danmaku/xml?id=tencent:mzc00200j47k5l3:1
     * </pre>
     * id 格式 {@code 源:资源ID:集数}，由我们自己的 {@code /list} 或 {@code /search} 生成，
     * 不依赖上游临时地址（会失效）。
     */
    /**
     * 弹幕预取：片尾前把下一集的弹幕先抓好（2026-11-02 用户要求）。
     *
     * <pre>
     * POST /api/proxy/danmaku/prefetch?name=小城良方&episode=2
     * → {"ok":true,"queued":true}   立刻返回，抓取在后台线程
     * → {"ok":true,"cached":true}   已经在缓存里，什么都不用做
     * </pre>
     *
     * <p><b>为什么立刻返回</b>：预取是"顺手做的事"，前端在片尾前 2–3 分钟调，
     * 那时用户还在看片。让它阻塞 10 秒毫无意义，失败也不影响任何东西。
     *
     * <p><b>为什么只走内置源，不碰 danmu_api</b>：
     * danmu_api 默认限流 <b>3 次/分钟</b>（`RATE_LIMIT_MAX_REQUESTS`）。
     * 一次播放会预取 1 次，若连看 3 集就把额度吃光，用户真正要播的那集
     * 反而拿到 429 —— 预取反而害了主路径。
     * 内置源（爱奇艺 / 360→腾讯）没有限流，1–3 秒就能拿到，
     * 这才是值得预取的部分；danmu_api 的补全仍由 {@link #fetchDanmakuAuto0}
     * 的后台线程慢慢跑，不占预取预算。
     *
     * <p><b>幂等</b>：已有缓存直接返回 cached，不重复抓。
     * 同一集并发预取也只会有一次真正执行（靠 {@link #DANMAKU_INFLIGHT}）。
     */
    /**
     * 弹幕预取：片尾前把下一集的弹幕先抓好（2026-11-02 用户要求）。
     *
     * <pre>
     * POST /api/proxy/danmaku/prefetch?name=小城良方&episode=2
     * → {"ok":true,"queued":true}   立刻返回，抓取在后台线程
     * → {"ok":true,"cached":true}   已经在缓存里，什么都不用做
     * → {"ok":true,"disabled":true} 用户关掉了预取
     * </pre>
     *
     * <p><b>为什么立刻返回</b>：预取是"顺手做"，前端在片尾前 N 分钟调，
     * 那时用户还在看片。让它阻塞 10 秒毫无意义，失败也不影响任何东西。
     *
     * <p><b>★ 预取**优先走用户配置的降级链**（含 danmu_api）</b>
     * （2026-11-02 用户指正：「已经提前错开 3 分钟了，足够」）。
     *
     * <p>之前的实现为了躲 danmu_api 的限流（`RATE_LIMIT_MAX_REQUESTS` 默认
     * 3 次/分钟）只走内置源。但那个担心是**错估了时间尺度**：
     * 预取发生在片尾前 3 分钟，而限流窗口是 1 分钟 —— 一次播放只预取 1 集，
     * 三分钟内最多 1 次预取 + 1 次主请求，根本打不满 3 次额度。
     * 而且预取拿到的就是"更全的那份"，切集时直接命中，比"先给内置再补全"
     * 体验更好（用户不会看到弹幕从少变多）。
     *
     * <p>所以现在：预取和主请求走**同一套 {@link #fetchDanmakuAuto0}**，
     * 只是不阻塞、不返回内容。它自带并发抢占，所以即使 danmu_api 慢，
     * 内置源的结果也会先落进缓存。
     *
     * <p><b>幂等</b>：已有缓存直接返回 cached。同一集并发预取只会有一次
     * 真正执行（靠 {@link #DANMAKU_INFLIGHT}）。
     */
    private static void handleDanmakuPrefetch(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String name = q.getOrDefault("name", "").trim();
        String direct = q.getOrDefault("url", "").trim();
        String episode = q.getOrDefault("episode", "2");
        if (name.isEmpty() && direct.isEmpty()) {
            sendJson(ex, 200, "{\"ok\":false,\"msg\":\"name required\"}");
            return;
        }
        // 设置页可关（policy.json 的 danmakuPrefetch，默认开）
        if (!isDanmakuPrefetchEnabled()) {
            sendJson(ex, 200, "{\"ok\":true,\"disabled\":true}");
            return;
        }
        final String clean = cleanName(name);
        int epNo;
        try {
            epNo = parseEpisodeNo(episode);
        } catch (Exception e) {
            epNo = 2;
        }
        final int ep = epNo;
        /*
         * 年份同 handleDanmaku：预取和主请求写的是同一个缓存键，若预取不带年份
         * 就会按错候选抓一份写进去，主请求随后命中的正是这份错的 ——
         * 所以预取必须和主请求用同一组入参。
         */
        int yearRaw = parseIntSafe(q.getOrDefault("year", "").trim(), 0);
        if (yearRaw <= 0) yearRaw = parseYearOf(name);
        final int year = yearRaw;
        // 带源地址时预热直取缓存（键与主请求一致：dmu|md5(url)）；
        // 否则预热标题搜索缓存（dm|片名|集号）。
        final String directKey = direct.isEmpty() ? "" : "dmu|" + md5Hex(direct);
        final String via = "spider".equalsIgnoreCase(q.getOrDefault("via", "").trim()) ? "spider" : "direct";
        final String referer = safeDmHeaderParam(q.get("referer"));
        final String ua = safeDmHeaderParam(q.get("ua"));
        final String cacheKey = directKey.isEmpty() ? "dm|" + clean + "|" + ep : directKey;

        // 已有缓存（内存或磁盘）→ 无事可做。
        // ★ 磁盘那半用只读探测：预取自己的"查有没有"不能篡改 activeKey/LRU
        if (DANMAKU_CACHE.get(cacheKey) != null || danmakuOnDiskUnread(cacheKey)) {
            sendJson(ex, 200, "{\"ok\":true,\"cached\":true,\"episode\":" + ep + "}");
            return;
        }

        sendJson(ex, 200, "{\"ok\":true,\"queued\":true,\"episode\":" + ep + "}");

        /*
         * 后台走完整降级链（与主请求同一条路径）。
         *
         * 直接调 fetchDanmakuAuto 而不是自己拼源：它已经有
         * 「并发抢占 + 后台补全 + 1.2 倍覆盖门槛」，重复实现只会让两边行为漂移。
         * 预取的价值就是"把主请求要做的活提前做完"，所以必须同一条路。
         */
        Thread t = new Thread(() -> {
            try {
                /*
                 * 让路 5 秒，不是 1.5 秒（2026-11-19 实测改）。
                 *
                 * 预取和主请求同时抓同一集时，两边各打一遍 360 搜索 + 90 个
                 * 腾讯分片，主请求的 6 秒首屏预算被拖爆 → 返回 0 条，而后台
                 * 补全 6 秒后才写入 27,127 条。预取提前 3 分钟触发，等 5 秒
                 * 完全不影响它的价值；用户真在这 5 秒内切集，主请求独占上游
                 * 反而更快，预取醒来看到 inflight 会自动放弃。
                 */
                Thread.sleep(5_000);
                /*
                 * 预取只是"顺手做"：全局并发满了就跳过，别把上游（尤其 danmu_api
                 * 3 次/分钟）打爆，也别拖慢用户真正点开的主请求。
                 */
                if (!DANMAKU_PREFETCH_SLOTS.tryAcquire()) {
                    System.err.println("[danmaku] prefetch " + clean + " ep" + ep
                            + " 跳过（全局预取并发已满）");
                    return;
                }
                try {
                    long t0 = System.currentTimeMillis();
                    if (!directKey.isEmpty()) {
                        // 主请求直取进行中 → 预取让路，不抢同一上游。
                        if (DANMAKU_INFLIGHT.contains(directKey)) {
                            System.err.println("[danmaku] prefetch direct " + via
                                    + " 跳过（主请求进行中）");
                            return;
                        }
                        DANMAKU_PREFETCHING.add(directKey);
                        DM_NO_NEGATIVE_CACHE.set(Boolean.TRUE);
                        try {
                            String[] src = new String[1];
                            String r = fetchDanmakuDirectCached(
                                    direct, via, false, referer, ua, src);
                            int n = countTags(r);
                            System.err.println("[danmaku] prefetch direct " + via
                                    + " " + (r.isEmpty() ? "无结果" : "← " + n + " 条")
                                    + " (" + (System.currentTimeMillis() - t0) + "ms)");
                            // 直取失败才回退标题链；合法空 XML（r 非空）不回退，
                            // 避免把同名别的剧的弹幕串进来。
                            if (r.isEmpty() && !clean.isEmpty()) {
                                fetchDanmakuAutoPrefetch(clean, ep, year);
                            }
                        } finally {
                            DM_NO_NEGATIVE_CACHE.remove();
                            DANMAKU_PREFETCHING.remove(directKey);
                        }
                        return;
                    }
                    String r = fetchDanmakuAutoPrefetch(clean, ep, year);
                    if (r == null) {
                        // 主请求在跑 → 预取主动让路；这不是"没抓到结果"（日志 A13）
                        System.err.println("[danmaku] prefetch " + clean + " ep" + ep
                                + " 跳过（主请求进行中，由主请求写缓存）");
                        return;
                    }
                    int n = countTags(r);
                    /*
                     * 质量门：低于 120 条基本是残缺结果（正常剧集几千条）。
                     * 不删的话主请求会直接命中这份缓存并 return，后台补全也
                     * 因为“已有缓存”而不触发 —— 用户整集只有几十条弹幕。
                     */
                    if (n > 0 && n < 120) {
                        DANMAKU_CACHE.remove(cacheKey);
                        DANMAKU_SRC_CACHE.remove(cacheKey);
                        danmakuDiskRemove(cacheKey);
                        System.err.println("[danmaku] prefetch low-quality " + clean + " ep" + ep
                                + " (" + n + " 条) → 丢弃，主请求重抓");
                    } else {
                        System.err.println("[danmaku] prefetch " + clean + " ep" + ep
                                + (r == null || r.isEmpty() ? " 无结果" : " ← " + n + " 条")
                                + " (" + (System.currentTimeMillis() - t0) + "ms)");
                    }
                } finally {
                    DANMAKU_PREFETCH_SLOTS.release();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                // 预取失败不影响任何东西
            }
        }, "danmaku-prefetch-" + clean);
        t.setDaemon(true);
        t.start();
    }

    /**
     * 预取开关（policy.json 的 {@code danmakuPrefetch}，默认 **true**）。
     *
     * <p>为什么默认开：预取是纯优化，失败无副作用；关掉只是省一点点流量，
     * 而用户会在"切集后弹幕要等 1–3 秒"上明显感知到差别。
     */
    private static boolean isDanmakuPrefetchEnabled() {
        try {
            if (!core.DataPaths.exists("policy.json")) return true;
            String txt = core.DataPaths.read("policy.json");
            if (txt == null) return true;
            return new JSONObject(txt).optBoolean("danmakuPrefetch", true);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 预取提前量（秒），policy.json 的 {@code danmakuPrefetchLead}，默认 180。
     *
     * <p>为什么默认 180：danmu_api 首次抓一集实测 7–12 秒，内置源 1–3 秒。
     * 3 分钟给足了余量（连最慢的 danmu_api 都抓得完），又不会太早 ——
     * 太早会让"用户只是随便拖到片尾看看"也触发预取，浪费一次上游请求。
     *
     * <p>允许用户调小（比如 60 秒）：网络快、只用内置源时没必要等 3 分钟。
     * 下限 10 秒，避免"一进片尾就预取"变成事实上的立即抓取。
     */
    private static int danmakuPrefetchLeadSec() {
        try {
            if (!core.DataPaths.exists("policy.json")) return 180;
            String txt = core.DataPaths.read("policy.json");
            if (txt == null) return 180;
            int v = new JSONObject(txt).optInt("danmakuPrefetchLead", 180);
            if (v < 10) v = 10;
            if (v > 3600) v = 3600;
            return v;
        } catch (Exception e) {
            return 180;
        }
    }

    private static void handleDanmakuXml(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String id = q.getOrDefault("id", "");
        String xml = id.isEmpty() ? "" : loadDanmakuById(id);
        // 空 id / 未知源也要返回合法 XML，否则客户端会把空 body 当成网络错误
        if (xml == null || xml.trim().isEmpty()) xml = "<?xml version=\"1.0\"?><i></i>";
        sendText(ex, 200, xml, "text/xml; charset=utf-8");
    }

    /**
     * 从自家弹幕 url 里取出 id；不是自家路径返回 null。
     *
     * <p>只认 {@code /api/proxy/danmaku/xml?id=} 这一种形态。允许带协议和主机
     * （前端或 TV 可能传绝对地址），也允许带别的查询参数。
     */
    private static String extractSelfDanmakuId(String url) {
        if (url == null) return null;
        int p = url.indexOf("/api/proxy/danmaku/xml");
        if (p < 0) return null;
        int qm = url.indexOf('?', p);
        if (qm < 0) return null;
        String qs = url.substring(qm + 1);
        for (String kv : qs.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            if ("id".equals(kv.substring(0, eq))) {
                try {
                    return URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return kv.substring(eq + 1);
                }
            }
        }
        return null;
    }

    /**
     * 按 id 取弹幕 XML。{@code 源:资源ID:集数}。
     *
     * <p><b>爱奇艺必须传时长，不能传集数</b>：Bullet 分片是按 300 秒切的，
     * 分片数 = ceil(时长/300)。早先这里把集数（1）当成分片依据，导致
     * 只下第 1 个分片 → 只能拿到前 5 分钟，42 分钟的剧只有 1/8 的弹幕。
     * 现在通过 {@link #iqiyiDurationOf} 反查该集的真实时长。
     *
     * <p><b>腾讯的第三段有两种含义</b>（2026-11-02 加 360 之后）：
     * 来自 {@link #searchTencent} 的候选第二段是 <b>cid</b>（专辑 id，需过
     * float_vinfo2 转 vid）；来自 {@link #search360} 的候选第二段**已经是 vid**
     * （360 的 playlink URL 里直接带 {@code j4102tpddr4} 这种）。
     * 两者靠 id 前缀区分：vid 形如 {@code [a-z]\d{6,}}，cid 是纯数字。
     * 判错会拿到空 XML（vid 当 cid 请求 vinfo 返回 404 的那种静默失败）。
     */
    private static String loadDanmakuById(String id) {
        String[] parts = id.split(":");
        String src = parts.length > 0 ? parts[0] : "";
        if ("iqiyi".equals(src) && parts.length >= 3) {
            String tvId = parts[1];
            int ep = parseIntSafe(parts[2], 1);
            return fetchIqiyiBulletXml(tvId, iqiyiDurationOf(tvId, ep));
        }
        if ("tencent".equals(src) && parts.length >= 3) {
            String key = parts[1];
            int ep = parseIntSafe(parts[2], 1);
            /*
             * 已经是 vid（360 给的）→ 直接取；
             * 是 cid（腾讯搜索给的纯数字）→ 先转 vid。
             */
            if (looksLikeTencentVid(key)) return fetchTencentXml(key, ep);
            return fetchTencentByCid(key, ep);
        }
        return "<?xml version=\"1.0\"?><i></i>";
    }

    /**
     * 判断一个腾讯 id 是 vid 还是 cid。
     *
     * <p>vid 的形态是「一个小写字母 + 若干数字」，如 {@code j4102tpddr4}、
     * {@code k41020ir430}（也可能夹字母）；cid 是纯数字（13 位左右）。
     * 判据取「含字母」——纯数字一定是 cid，含字母一定不是 cid。
     */
    private static boolean looksLikeTencentVid(String s) {
        if (s == null || s.isEmpty()) return false;
        if (!s.matches("[A-Za-z0-9]{6,20}")) return false;
        return s.matches(".*[A-Za-z].*");
    }

    /**
     * 反查某集的真实时长（秒），用于算分片数。
     *
     * <p>正常情况下搜索阶段已经写进 {@link #IQIYI_DURATION}，这里只是兜底
     * （比如进程重启后缓存空了，用户直接从历史记录点进来）。
     *
     * <p>兜底手段：拿 tvId 去搜索接口反查。搜索是按片名查的，我们没有片名，
     * 所以换一条路——直接请求 Bullet 的第 2 个分片探活：
     * 能拿到内容说明时长 &gt; 300s，继续往后探；拿不到就停。
     * 这样最多多花几个 HEAD 请求，但不需要额外的 API 和签名。
     */
    private static int iqiyiDurationOf(String tvId, int ep) {
        Integer cached = IQIYI_DURATION.get(tvId);
        if (cached != null && cached > 0) return cached;
        // 探活：从第 2 片开始试，找到第一个不存在的分片。
        // ★ 必须有总截止时间：每片 connect/read 各 4s，29 片最坏 232s。
        //   手选弹幕走的就是这条同步路径，会把一个 HTTP 线程占几分钟，
        //   同时浏览器同源连接一直挂着 —— 视频分片和换线请求被拖死。
        long deadline = System.currentTimeMillis() + 8_000L;
        int frag = 2;
        while (frag <= 30 && System.currentTimeMillis() < deadline) {
            String u = iqiyiBulletUrl(tvId, frag);
            String probe = fetchBulletProbe(u);
            if (probe == null) break;
            frag++;
        }
        boolean complete = frag > 30 || System.currentTimeMillis() < deadline;
        int seconds = complete ? (frag - 1) * 300 : 45 * 60;
        if (seconds <= 0) seconds = 45 * 60;   // 探测全失败，保守默认 45 分钟
        // 超时拿到的不是真实分片数，不能写缓存（否则整部剧都按 45 分钟算）
        if (complete) IQIYI_DURATION.put(tvId, seconds);
        return seconds;
    }

    /** 只取响应体前几十字节判断分片是否存在（不下载整片）。 */
    private static String fetchBulletProbe(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4_000);
            c.setReadTimeout(4_000);
            c.setRequestProperty("Referer", IQIYI_REFERER);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36");
            int code = c.getResponseCode();
            if (code != 200) {
                c.disconnect();
                return null;
            }
            // 分片是 zlib 压缩的，读一小段就够判断非空
            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[64];
            int n = in.read(buf);
            in.close();
            c.disconnect();
            return n > 0 ? "ok" : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 自动抓取的统一入口（多源按优先级，带缓存）。
     *
     * <p>优先级见 {@link #DANMAKU_PRIORITY}：iqiyi → tencent → danmu_api → 肥猫联盟。
     * 前两个是官方直连（实测可用），后两个是聚合形态（覆盖面广但依赖第三方）。
     * 命中缓存直接返回，避免重复 14 秒下载。
     */
    private static String fetchDanmakuAuto(String clean, int ep) {
        return fetchDanmakuAuto(clean, ep, null, 0);
    }

    /** 带年份的重载：同名不同年的剧（三体 2022 动画 / 2023 剧版）靠它区分。 */
    private static String fetchDanmakuAuto(String clean, int ep, int year) {
        return fetchDanmakuAuto(clean, ep, null, year);
    }

    /**
     * 同 {@link #fetchDanmakuAuto(String, int)}，但把「哪个源命中」写进 {@code sourceOut[0]}。
     *
     * <p>为什么要回传来源：用户看不出这一集弹幕来自爱奇艺直连还是第三方聚合站，
     * 而两者质量差别很大（直连是平台原生的，聚合站可能缺集或串集）。
     * 播放器右上角显示来源，用户才能判断"这集弹幕少是源的问题还是本来就没弹幕"。
     *
     * <p>{@code sourceOut[0]} 的取值是 {@code iqiyi/tencent/danmu_api/aggregator}，
     * 空结果时写 {@code none}（与"没调用"区分开，后者保持 null）。
     */
    /**
     * 正在抓取的 key 集合（并发去重）。
     *
     * <p><b>为什么需要</b>：弹幕一次要打 3–5 个上游（iqiyi / danmu_api / 聚合站），
     * 慢的时候十几秒。这期间播放器很容易再发一次同样的请求 ——
     * seek 后重载清单、切回前台、用户手动点「重试」、前端空结果重试，
     * 任何一个都会让同一集被并发抓 N 遍，把上游打限流、也拖慢所有请求。
     *
     * <p>行为：后到的请求**短暂等待**先到的那个完成（最多 20 秒），
     * 然后直接读它写好的缓存。等待超时/先到者异常 → 自己抓一遍，不会卡死。
     */
    private static final java.util.Set<String> DANMAKU_INFLIGHT =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * 正在跑预取的 key（低优先级标记）。
     *
     * <p>主请求撞上它只等 1 秒（2×500ms）就自己抓，不陪预取跑满 20 秒；
     * 反向：预取看到主请求在跑就直接放弃——预取是顺手优化，不能挡用户。
     */
    private static final java.util.Set<String> DANMAKU_PREFETCHING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 全局预取并发上限：快速浏览多部剧时只保留少量后台预取，其余让路给用户真正点开的集。 */
    private static final java.util.concurrent.Semaphore DANMAKU_PREFETCH_SLOTS =
            new java.util.concurrent.Semaphore(2, true);
    /**
     * 预取线程不写负缓存。
     *
     * <p>实测（2026-11-19）：预取的 6 秒首屏预算内所有源都没返回时，
     * fetchDanmakuAuto0 会写 30 秒的空串负缓存；主请求 1 秒后自己抓，
     * 反而先命中这份空缓存 → 整集 0 条。预取是"顺手提前抓"，它没拿到
     * 不等于没有，不能替主请求做否定结论。
     */
    private static final ThreadLocal<Boolean> DM_NO_NEGATIVE_CACHE = new ThreadLocal<>();

    private static String fetchDanmakuAuto(String clean, int ep, String[] sourceOut) {
        return fetchDanmakuAuto(clean, ep, sourceOut, false, null, 0);
    }

    private static String fetchDanmakuAuto(String clean, int ep, String[] sourceOut, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, false, null, year);
    }

    /**
     * 带上/中下分段的重载：综艺一期拆两集时，同集号的上/下是**两个不同的弹幕集**
     * （缓存键、danmu_api 的 episode 列表匹配都靠它区分，2026-11-29）。
     * {@code part} 取 {@link #parseEpisodePart} 的结果；空串 = 未指定，行为同旧。
     */
    private static String fetchDanmakuAuto(String clean, int ep, String part) {
        return fetchDanmakuAuto(clean, ep, null, false, null, 0, part);
    }

    /**
     * 预取专用入口：低优先级。
     *
     * <p>已经有主请求在抓这一集 → 直接放弃（主请求会写缓存，预取再做一遍没意义）；
     * 自己开跑时打上 {@link #DANMAKU_PREFETCHING}，让后到的主请求别等满 20 秒。
     */
    private static String fetchDanmakuAutoPrefetch(String clean, int ep, int year) {
        String cacheKey = "dm|" + clean + "|" + ep;
        if (DANMAKU_INFLIGHT.contains(cacheKey)) {
            // null = 跳过（主请求在跑），调用方不要把它记成"无结果"
            System.err.println("[danmaku] prefetch skipped (main request running): "
                    + clean + " ep" + ep);
            return null;
        }
        DANMAKU_PREFETCHING.add(cacheKey);
        DM_NO_NEGATIVE_CACHE.set(Boolean.TRUE);
        try {
            // 与主请求同一组入参（含年份）：预取写的就是主请求要读的缓存键
            return fetchDanmakuAuto(clean, ep, null, false, null, year);
        } finally {
            DM_NO_NEGATIVE_CACHE.remove();
            DANMAKU_PREFETCHING.remove(cacheKey);
        }
    }

    /**
     * fresh=true：跳过内存/磁盘缓存与并发等待，强制向上游再抓一次。
     *
     * <p>为什么需要：客户端 12 秒后台补全检查如果只绕 IndexedDB，
     * 拿到的仍是后端 30 分钟缓存里的同一份，“后台补全”永远不会生效。
     * 这个参数让那次检查真正重抓；结果仍写回同一 cacheKey，后续请求直接受益。
     * 每集最多一次（客户端 dmUpgradeChecked 保证），不会放大上游压力。
     */
    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, null, 0);
    }

    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, null, year);
    }

    /**
     * @param prefer 用户上一集手选的平台（iqiyi/tencent/...），排在降级链最前。
     *               只影响官方源顺序；没有对应内置实现的平台（youku/mango）
     *               保持原顺序，由聚合源覆盖。
     * @param part   上/中/下分段（综艺一期拆两集，2026-11-29）。**进缓存键**——
     *               同集号的两段是不同的弹幕集；空串 = 未指定，键与旧版一致。
     */
    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, String prefer, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, prefer, year, "");
    }

    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, String prefer, int year,
            String part) {
        String cacheKey = "dm|" + clean + "|" + ep
                + (part == null || part.isEmpty() ? "" : "|" + part);
        // 只有真正 add 成功的那次请求才有权在 finally 里删标记
        boolean registered = false;
        if (!fresh) {
            String cached = DANMAKU_CACHE.get(cacheKey);
            if (cached != null) {
                /*
                 * ★ 内存命中也要补一次落盘。
                 *
                 * 踩过（2026-10-30 实测）：内存 TTL 是 30 分钟、磁盘是 30 天，
                 * 但原来内存命中就直接 return —— 于是"先在线看过这一集、再点缓存"
                 * 的路径永远不会写盘（那份内容只活在内存里）。用户以为缓存好了，
                 * 断网后弹幕是空的，而日志里预取明明"成功 15280 条"。
                 *
                 * 写盘是幂等的（同 key 覆盖同一文件），重复写一次只多几 KB IO，
                 * 比"看起来成功了其实没存"好得多。空串是负缓存，不写。
                 */
                if (!cached.isEmpty()) danmakuDiskPut(cacheKey, cached);
                // 缓存里成功的结果自带来源标记（见下面的写入逻辑）；失败项无标记
                if (sourceOut != null) {
                    sourceOut[0] = cached.isEmpty() ? "none" : cachedSource(cacheKey);
                }
                return cached;
            }
            // 内存未命中 → 查磁盘。断网时上游全失败，这一步是唯一还能出弹幕的来源。
            String onDisk = danmakuDiskGet(cacheKey);
            if (onDisk != null) {
                // 回填内存，避免同一集反复读盘
                DANMAKU_CACHE.put(cacheKey, onDisk, 30 * 60_000L);
                DANMAKU_SRC_CACHE.put(cacheKey, "disk", 30 * 60_000L);
                if (sourceOut != null) sourceOut[0] = "disk";
                return onDisk;
            }

            /*
             * 并发去重：同一集已经有人在抓就等它，不要重复打上游。
             * 等不到（超时/对方异常）就自己抓，宁可多打一次也不能卡住。
             */
            registered = DANMAKU_INFLIGHT.add(cacheKey);
            if (!registered) {
                /*
                 * 对方是预取时等满首屏预算（约 7 秒）再决定自己抓：
                 * 预取一般 1–6 秒落盘，等它写完缓存直接复用；原来只等 1 秒就
                 * 自己重抓，同一集可能重复打上游，切剧时更容易撞 danmu_api 限流。
                 */
                int maxLoops = DANMAKU_PREFETCHING.contains(cacheKey) ? 14 : 40;
                for (int i = 0; i < maxLoops; i++) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    String now = DANMAKU_CACHE.get(cacheKey);
                    if (now != null) {
                        if (sourceOut != null) {
                            sourceOut[0] = now.isEmpty() ? "none" : cachedSource(cacheKey);
                        }
                        return now;
                    }
                    if (!DANMAKU_INFLIGHT.contains(cacheKey)) break;   // 对方已结束但没写缓存
                }
            }
        }
        try {
            return fetchDanmakuAuto0(clean, ep, cacheKey, sourceOut, fresh, prefer, year, part);
        } finally {
            /*
             * 只删自己登记的标记。
             *
             * 旧实现无条件 remove：主请求等预取超时后自己抓，结束时会把
             * 预取还没完成的 inflight 标记删掉 → 第三个请求以为没人抓、
             * 又起一份。用 registered 区分“我登记的”才是正确语义。
             */
            if (registered) DANMAKU_INFLIGHT.remove(cacheKey);
        }
    }

    /**
     * 真正去各上游抓。抽出来是为了让 {@link #fetchDanmakuAuto} 能用
     * try/finally 保证 INFLIGHT 一定被清理（异常路径也不留死锁）。
     */
    /**
     * 自动抓取的降级链（顺序可由 policy.json 的 {@code danmakuOrder} 配置）。
     *
     * <p><b>为什么顺序要可配</b>（2026-11-02 用户要求）：
     * 内置直连（爱奇艺/腾讯）拿的是**官方原始弹幕**，但只覆盖两个平台；
     * 用户自建的 danmu_api 覆盖 20+ 平台、且对同一部剧常常有更全的分集与
     * 更准的标题匹配。谁先谁后取决于用户装了哪个——写死任何一方都不对。
     *
     * <p>可选值（逗号分隔，前面的先试）：
     * <pre>
     *   aggregator  自建 danmu_api / 聚合站（policy.json 的 danmakuApi + 内置镜像）
     *   iqiyi       爱奇艺官方直连
     *   tencent     腾讯官方直连（经 360 定位 vid）
     * </pre>
     * 缺省为 {@code iqiyi,tencent,aggregator}（保持旧行为）。
     * 用户在设置页配了 danmu_api 时，前端会把默认顺序改成
     * {@code aggregator,iqiyi,tencent}——这正是"自建更准就先用它"。
     *
     * <p>未列出的源**不参与**（比如只写 {@code aggregator} 就是"只用自建"）。
     * 写错的项直接跳过，不会让整条链失败。
     */
    /**
     * 并发抢先 + 后台补全（2026-11-02 用户要求「B 方案」）。
     *
     * <p><b>为什么不再按顺序串行</b>：自建 danmu_api 首次抓一集要
     * 7–10 秒（它要现抓多个上游并合并；实测 SOURCE_ORDER 有 8 个源、
     * 同平台串行且每个间隔 1 秒规避风控）。串行意味着"配了 API 优先就得
     * 先干等 7 秒"，而内置直连 1 秒就能出结果。
     *
     * <p><b>现在的行为</b>：
     * <ol>
     *   <li>把 {@code danmakuOrder()} 里所有源**同时发出去**（各占一个线程）</li>
     *   <li>**先到先用**：第一个非空结果立刻返回（一般是 iqiyi/tencent，1–3 秒）</li>
     *   <li>剩下的继续在后台跑；跑完若**比当前结果明显更全**（≥1.2 倍条数），
     *       写进缓存。下一次请求（seek / 切回 / 重进）就用上更全的那份</li>
     * </ol>
     *
     * <p><b>为什么不"返回后再替换"</b>：HTTP 是一问一答，响应已经发出去了
     * 就没法改。要"边播边换"得用 SSE/WebSocket，代价远大于收益
     * （弹幕会突然变多、位置跳动，用户观感更差）。所以做成
     * 「这次快，下次全」——用户实际感知是"点开就有弹幕"，不是"等了 7 秒"。
     *
     * <p><b>为什么要求 1.2 倍</b>：避免"7978 条 → 8100 条"这种无意义替换，
     * 那只会让弹幕位置抖动，而用户看不出区别。
     */
    /**
     * 并发抢先 + 后台补全（2026-11-02 用户要求「B 方案」）。
     *
     * <p><b>为什么不再按顺序串行</b>：自建 danmu_api 首次抓一集要 7–10 秒
     * （它要现抓多个上游并合并；实测 SOURCE_ORDER 有 8 个源、同平台串行
     * 且每个间隔 1 秒规避风控）。串行意味着"配了 API 优先就得先干等 7 秒"，
     * 而内置直连 1 秒就能出结果。
     *
     * <p><b>现在的行为</b>：
     * <ol>
     *   <li>{@code danmakuOrder()} 里所有源**同时发出去**（各占一个线程）</li>
     *   <li>**先到先用**：第一个非空结果立刻返回（一般是 iqiyi/tencent，1–3 秒）</li>
     *   <li>剩下的继续跑；跑完若**明显更全**（≥1.2 倍条数）就写进缓存，
     *       下一次请求（seek / 切回 / 重进）自动用上更全的那份</li>
     * </ol>
     *
     * <p><b>为什么不"边播边换"</b>：HTTP 一问一答，响应发出后改不了。
     * 真要边播边换得上 SSE/WebSocket，代价远大于收益 —— 弹幕会突然变多、
     * 位置跳动，观感比"慢"更糟。做成「这次快，下次全」，用户感知是
     * "点开就有弹幕"，而不是"等了 7 秒"。
     *
     * <p><b>首屏最多等 6 秒</b>：所有源都超过 6 秒还没结果时返回空，
     * 由调用方走负缓存 + 前端重试。6 秒是权衡：内置直连通常 1–3 秒，
     * 留一倍余量；再长用户已经在看转圈了，不如先给个空让界面别卡。
     */
    private static String fetchDanmakuAuto0(
            String clean, int ep, String cacheKey, String[] sourceOut, boolean skipCacheWrite,
            String prefer, int year, String part) {
        String[] order = danmakuOrder();
        /*
         * 手选源跨集沿用：上一集用户点了腾讯，这一集就把腾讯排到最前。
         * 只重排不删源 —— prefer 的平台没命中时仍然按原链兜底。
         */
        if (prefer != null && !prefer.isEmpty()) {
            String p = normDanmakuPlatform(prefer, null);
            if ("iqiyi".equals(p) || "tencent".equals(p)) {
                List<String> reordered = new ArrayList<>(order.length);
                reordered.add(p);
                for (String s : order) {
                    if (!s.equals(p)) reordered.add(s);
                }
                order = reordered.toArray(new String[0]);
                System.err.println("[danmaku] prefer " + p + " → order "
                        + java.util.Arrays.toString(order));
            }
        }
        /*
         * 异常退避：某一家刚抛过（风控/网络）就跳过 60 秒，别让每一集都
         * 先等它超时。全部都在冷却时回退原顺序——宁可试一次也不能没弹幕。
         */
        String[] filtered = filterCoolingSources(order);
        if (filtered.length > 0) order = filtered;
        // 单源不必起线程：少一层调度，也让日志更直白
        if (order.length == 1) {
            String only = order[0];
            String r = runDanmakuSource(only, clean, ep, year, part);
            if (skipCacheWrite) {
                if (sourceOut != null) {
                    sourceOut[0] = (r == null || r.isEmpty()) ? "none" : sourceTagOf(only);
                }
                return r == null ? "" : r;
            }
            return storeDanmaku(cacheKey, r, sourceTagOf(only), sourceOut);
        }

        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(order.length);
        List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
        List<String> srcNames = new ArrayList<>();
        for (String src : order) {
            srcNames.add(src);
            /*
             * 聚合源延迟 2 秒启动（除非它排第一）。
             *
             * 实测（2026-11-19）：三源同时发时，聚合的 7 个 host 并发抢带宽，
             * 腾讯 90 个分片从 4.7 秒拖到 10 秒+，主请求 10 秒预算落空返回 0 条，
             * 后台补全才写入 27,064 条。聚合本来就是"后台补全"角色（不排第一时
             * 用户没选它优先），晚 2 秒不影响最终结果，却能让首屏快一倍。
             */
            final boolean delayAgg = "aggregator".equals(src)
                    && !"aggregator".equals(order[0]);
            futures.add(pool.submit(() -> {
                if (delayAgg) {
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return runDanmakuSource(src, clean, ep, year, part);
            }));
        }
        /*
         * ★ 提交完立刻 shutdown()（不是 shutdownNow()）。
         *
         * 后台补全线程还要从 future 里取结果，shutdown() 不会取消已入队任务；
         * 任务跑完后 worker 才能退出。不调用时 newFixedThreadPool 的 core
         * 线程永不超时，线程池又被存活 worker 引用，GC 收不掉 —— 独立实例
         * A/B 实测：3 次 fresh（每次 3 个源）会多出 3 个池、共 9 个常驻线程
         * （jstack 可见 pool-3/5/6），30 秒后仍不回收。
         */
        pool.shutdown();

        /*
         * 按「谁先完成」收，不是按提交顺序。
         *
         * ★ 不能用 `for (f : futures) f.get()` —— 那是**按数组顺序阻塞**：
         *   第一个源（聚合站）慢就白等，等于没并发。必须轮询 isDone()。
         *   轮询间隔 50ms，对 1–10 秒量级的任务完全够（多花的那点 CPU
         *   远小于一次网络往返）。
         */
        String firstResult = "";
        String firstSrc = "";
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < futures.size(); i++) pending.add(i);
        long deadline = System.currentTimeMillis() + danmakuFirstScreenMs(order);
        while (!pending.isEmpty() && System.currentTimeMillis() < deadline) {
            boolean anyDone = false;
            for (int k = pending.size() - 1; k >= 0; k--) {
                int idx = pending.get(k);
                if (!futures.get(idx).isDone()) continue;
                pending.remove(k);
                anyDone = true;
                String r = null;
                try {
                    r = futures.get(idx).get(0, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                if (r != null && !r.isEmpty() && firstResult.isEmpty()) {
                    firstResult = r;
                    firstSrc = srcNames.get(idx);
                }
            }
            if (!firstResult.isEmpty()) break;   // 先到先用，剩下的交给后台
            if (!anyDone) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        String out;
        if (skipCacheWrite) {
            /*
             * ★ fresh 请求**只补空缓存，不覆盖已有内容**（2026-11-16 实测）。
             *
             * fresh 的本意是"这次强制重抓一份给调用方"，但它的 firstResult 是
             * **先到先用**的结果（通常腾讯）。如果照原样 storeDanmaku，就会把
             * 后台积累的更优缓存（聚合合并结果 42293）覆盖回腾讯 54535——
             * 前端 12 秒的缓存优先检查随即又能看到"变差"的一份，升级链断掉。
             *
             * 但缓存为空/负缓存时必须写：否则冷启动首抓失败后缓存永远为空，
             * 每次请求都重抓（前端 30s 重试也救不回来）。
             */
            String cachedNow = DANMAKU_CACHE.get(cacheKey);
            boolean cacheEmpty = cachedNow == null || cachedNow.isEmpty();
            if (cacheEmpty) {
                out = storeDanmaku(cacheKey, firstResult, sourceTagOf(firstSrc), sourceOut);
            } else {
                out = firstResult == null ? "" : firstResult;
                if (sourceOut != null) {
                    sourceOut[0] = (out.isEmpty()) ? "none" : sourceTagOf(firstSrc);
                }
            }
        } else {
            out = storeDanmaku(cacheKey, firstResult, sourceTagOf(firstSrc), sourceOut);
        }

        /*
         * 后台补全：没完成的源继续跑，只在"明显更全"时覆盖缓存。
         *
         * 用 daemon 线程：JVM 退出时不该被它拖住。线程池已在提交后
         * shutdown()，这里只是继续从 future 取结果；shutdown 不影响已入队
         * 任务，worker 会在任务跑完后退出。
         */
        if (!pending.isEmpty()) {
            final List<Integer> rest = new ArrayList<>(pending);
            final List<java.util.concurrent.Future<String>> fs = futures;
            final List<String> names = srcNames;
            // lambda 只能捕获 effectively-final，所以复制一份
            final String baseResult = firstResult;
            Thread t = new Thread(() -> {
                for (int idx : rest) {
                    try {
                        String r = fs.get(idx).get(30, java.util.concurrent.TimeUnit.SECONDS);
                        if (r == null || r.isEmpty()) continue;
                        tellLaterIfBetter(clean, ep, names.get(idx), r, baseResult);
                    } catch (Throwable ignored) {
                        // 单个源超时/异常不影响其它源
                    }
                }
            }, "danmaku-bg-" + clean);
            t.setDaemon(true);
            t.start();
        }
        return out;
    }

    /**
     * 后台补全写入：只有「明显更全」才覆盖缓存。
     *
     * <p>判据用条数比（≥1.2 倍）而不是"非空就覆盖"：
     * 内置直连与 danmu_api 对同一集常有几百条差异（不同源漏几集/多几段），
     * 为这点差异换一次缓存会让用户下次看到的位置对不上。
     *
     * <p><b>聚合源例外</b>（2026-11-16）：danmu_api 是**多站合并**结果，
     * 语义上就比任一单站更全（实测其内容包含腾讯 76.6% 的文本、另含
     * B站/优酷等独有弹幕），且时间轴通常与片长对齐。它比当前结果多就覆盖，
     * 不再要求 1.2 倍——否则「42293 vs 40000 = 1.06 倍」这种更干净的合并
     * 结果会被当成"差异不大"丢掉。
     *
     * @return 被采纳时返回新内容，否则 null
     */
    private static String tellLaterIfBetter(
            String clean, int ep, String src, String candidate, String current) {
        int cn = countTags(candidate);
        int cur = countTags(current);
        boolean isAgg = "aggregator".equals(src);
        String cacheKey = "dm|" + clean + "|" + ep;
        String curSrc = DANMAKU_SRC_CACHE.get(cacheKey);
        if (cur > 0) {
            if (isAgg) {
                /*
                 * 聚合源的下限放宽到 0.5 倍（2026-11-16 二轮）。
                 *
                 * 聚合结果的**有效条数**通常远高于单源（时间轴与片长对齐），
                 * 但 cap 提到 60000 后，单源的"总条数"可能反而更大——本集
                 * 腾讯 54535 条里 31% 超出片长（死数据），聚合 42293 条几乎
                 * 全在片长内。按总条数比，42293 < 54535 会被永远拒掉。
                 * 下限 0.5 倍防"聚合只返回几百条"时反向劣化。
                 */
                if (cn < (int) (cur * 0.5)) return null;
            } else if ("danmu_api".equals(curSrc)) {
                /*
                 * ★ 聚合结果不被单源覆盖（2026-11-16 复查）。
                 *
                 * 聚合是多站合并，语义上就比任一单源更全；而单源的"总条数"
                 * 里含大量超出片长的死数据。原来只按 1.2 倍总条数判，腾讯
                 * 54535 vs 聚合 42293（1.29 倍）会把聚合**覆盖回单源** →
                 * 同一集每次进来拿到的份都不一样（一次可用 42292，一次
                 * 28046），前端还会因"没更全"而不升级。
                 *
                 * 留 2 倍出口只是兜底"聚合异常地少"（比如只回几百条），
                 * 避免聚合一旦写入就永久锁死。
                 */
                if (cn < (int) (cur * 2.0)) return null;
            } else if (cn < (int) (cur * 1.2)) {
                return null;
            }
        } else if (cn <= 0) {
            return null;
        }
        DANMAKU_CACHE.put(cacheKey, candidate, 30 * 60_000L);
        DANMAKU_SRC_CACHE.put(cacheKey, sourceTagOf(src), 30 * 60_000L);
        danmakuDiskPut(cacheKey, candidate);
        System.err.println("[danmaku] bg-upgrade " + clean + " ep" + ep
                + " " + src + ": " + cur + " -> " + cn
                + (curSrc == null ? "" : " (was " + curSrc + ")"));
        return candidate;
    }

    /** 单集弹幕条数上限（2026-11-16 从 40000 提到 60000）。 */
    private static final int DANMAKU_CAP = 60_000;

    /**
     * 截断前的真实条数（`clean|ep` → total），供响应头 X-Danmaku-Total 用。
     * 只在本次抓取路径写入、响应时读走删除；缓存命中路径没有这个头（可接受）。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> DANMAKU_TOTAL =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 当前线程最近一次源抓取的"截断前总数"。
     *
     * <p>底层的分片解析函数（{@code fetchTencentXml} / {@code fetchIqiyiBulletXml}）
     * 手里只有 vid/tvId，没有 clean/ep；而 cap 发生在它们内部。用 ThreadLocal 把
     * 真实条数带回 {@link #runDanmakuSource}（同线程同步调用），由那里转存到
     * {@link #DANMAKU_TOTAL}。不改成传参是因为底层函数有 5 处调用点。
     */
    private static final ThreadLocal<int[]> DANMAKU_TOTAL_TL = new ThreadLocal<>();

    /**
     * 超上限时**按时间均匀采样**（输入已按时间升序）。
     *
     * <p>原来是直接截前 N 条——超长片会从某一分钟起整段没有弹幕（片尾全空）。
     * 均匀采样保证全片覆盖、密度按比例下降。
     */
    private static java.util.List<String[]> capDanmakuList(java.util.List<String[]> sorted) {
        int size = sorted.size();
        if (size <= DANMAKU_CAP) return sorted;
        java.util.List<String[]> out = new java.util.ArrayList<>(DANMAKU_CAP);
        for (int i = 0; i < DANMAKU_CAP; i++) {
            out.add(sorted.get((int) ((long) i * size / DANMAKU_CAP)));
        }
        return out;
    }

    /** 执行单个源。异常一律吞成空串，让并发抢先不会因一个源炸掉整条链。 */
    private static String runDanmakuSource(String src, String clean, int ep, int year, String part) {
        String r = "";
        /*
         * 入口先清空：底层解析函数（fetchTencentXml / fetchIqiyiBulletXml）还有
         * 4 处直连调用点（手动搜索面板、loadDanmakuById），那些路径 set 完没人
         * remove，会把这个值留在**线程池线程**上。不清的话，本线程下一次抓取
         * 若没触顶（size <= CAP）就会 get 到上一集的残留，把别人的总数当成
         * 这集的上报（X-Danmaku-Total 显示错数）。
         */
        DANMAKU_TOTAL_TL.remove();
        try {
            if ("aggregator".equals(src)) {
                r = fetchDanmakuFromAggregators(clean, ep, year, part);
            } else if ("iqiyi".equals(src)) {
                r = fetchIqiyiByTitle(clean, ep, year);
                if (r.isEmpty()) {
                    System.err.println("[danmaku] iqiyi returned empty for " + clean + " ep" + ep);
                } else {
                    System.err.println("[danmaku] iqiyi ok for " + clean + " ep" + ep
                            + " (" + r.length() + "B)");
                }
            } else if ("tencent".equals(src)) {
                // part 暂不参与腾讯选集（其列表内部是位置下标），行为与旧版一致
                r = fetchDanmakuFromTencent(clean, ep, year);
            }
        } catch (Throwable t) {
            if ("iqiyi".equals(src) || "tencent".equals(src)) markDanmakuSource(src, false);
            System.err.println("[danmaku] source " + src + " threw: " + t);
        }
        if (r != null && !r.isEmpty() && ("iqiyi".equals(src) || "tencent".equals(src))) {
            markDanmakuSource(src, true);
        }
        // 底层函数触顶截断时留下的真实总数 → 转存给响应头（X-Danmaku-Total）
        int[] trueTotal = DANMAKU_TOTAL_TL.get();
        DANMAKU_TOTAL_TL.remove();
        if (trueTotal != null && r != null && !r.isEmpty()) {
            // 分段进键：上/下两段并发抓时总数不能互相覆盖（2026-11-29）
            DANMAKU_TOTAL.merge(clean + "|" + ep
                    + (part == null || part.isEmpty() ? "" : "|" + part),
                    trueTotal[0], Math::max);
        }
        return r == null ? "" : r;
    }

    /** 源 key → 回传给前端的来源标记。 */
    private static String sourceTagOf(String src) {
        if ("aggregator".equals(src)) return "danmu_api";
        return src == null ? "" : src;
    }

    /** 写缓存 + 回填 sourceOut（原 fetchDanmakuAuto0 尾段的三行，抽出来复用）。 */
    private static String storeDanmaku(
            String cacheKey, String result, String hit, String[] sourceOut) {
        if (result != null && !result.isEmpty()) {
            DANMAKU_CACHE.put(cacheKey, result, 30 * 60_000L);
            DANMAKU_SRC_CACHE.put(cacheKey, hit == null || hit.isEmpty() ? "unknown" : hit,
                    30 * 60_000L);
            danmakuDiskPut(cacheKey, result);
        } else {
            /*
             * 预取失败不写负缓存：它的 6 秒预算内没拿到，不代表这一集没有；
             * 写了会让 1 秒后自己抓的主请求先命中空串（实测 2026-11-19：
             * 预取 ep2 空 → 主请求 0 条，而后台补全明明抓到了 1388806B）。
             */
            if (!Boolean.TRUE.equals(DM_NO_NEGATIVE_CACHE.get())) {
                DANMAKU_CACHE.put(cacheKey, "", 30_000L);
            }
            result = "";
        }
        if (sourceOut != null) {
            sourceOut[0] = result.isEmpty() ? "none" : (hit == null || hit.isEmpty() ? "unknown" : hit);
        }
        return result;
    }

    /** 过滤掉异常冷却中的官方源；aggregator 由 host 级冷却单独管理。 */
    private static String[] filterCoolingSources(String[] order) {
        List<String> out = new ArrayList<>(order.length);
        for (String s : order) {
            if (("iqiyi".equals(s) || "tencent".equals(s)) && danmakuSourceDown(s)) continue;
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 自动抓取的源顺序（policy.json 的 {@code danmakuOrder}）。
     *
     * <p>解析规则见 {@link #fetchDanmakuAuto0} 的注释。去重、去空、丢掉未知项。
     * 解析失败或全为未知项时回退到默认顺序——**永远不返回空数组**，
     * 否则一次手误的配置会让"自动播放没有弹幕"变成静默故障。
     */
    private static String[] danmakuOrder() {
        final String[] DEFAULT = {"iqiyi", "tencent", "aggregator"};
        JSONObject policy;
        try {
            policy = loadPolicy();
        } catch (Throwable t) {
            return DEFAULT;
        }
        List<String> out = new ArrayList<>();
        /*
         * 两种写法都支持：
         *   "danmakuOrder": ["aggregator","iqiyi","tencent"]   ← 设置页写的
         *   "danmakuOrder": "aggregator,iqiyi,tencent"         ← 手改 policy.json
         * 数组优先（设置页走这条）。
         */
        org.json.JSONArray arr = policy.optJSONArray("danmakuOrder");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim().toLowerCase();
                if (s.isEmpty()) continue;
                if (!s.equals("aggregator") && !s.equals("iqiyi") && !s.equals("tencent")) continue;
                if (!out.contains(s)) out.add(s);
            }
        } else {
            String raw = policy.optString("danmakuOrder", "").trim();
            if (!raw.isEmpty()) {
                for (String part : raw.split("[,;\\s]+")) {
                    String s = part.trim().toLowerCase();
                    if (s.isEmpty()) continue;
                    if (!s.equals("aggregator") && !s.equals("iqiyi") && !s.equals("tencent")) continue;
                    if (!out.contains(s)) out.add(s);
                }
            }
        }
        String[] ret = out.isEmpty() ? DEFAULT : out.toArray(new String[0]);
        // 诊断：顺序直接决定"自动播放先问谁"，配错了排查起来很费劲
        // （实测踩过：policy 读到了但没生效，最后发现是网关进程没重启）。
        System.err.println("[danmaku] order = " + java.util.Arrays.toString(ret));
        return ret;
    }

    /**
     * 首屏等待预算：从所有源被提交起，最多等多久就先把结果回给播放器。
     *
     * <p><b>为什么不能写死 6 秒</b>（2026-11-02 实测）：各源耗时差一个数量级——
     * iqiyi 直连 ~0.2s（搜不到就秒回）、腾讯分片 3–5s、danmu_api 聚合
     * **11–14s**（它要串行查多个平台，再并发拉几十个分片）。
     *
     * <p><b>但给聚合 12 秒也不对</b>：用户点了播放，12 秒画面里一条弹幕都没有，
     * 体感比"少一些弹幕"差得多。折中：
     * <ul>
     *   <li>聚合<b>排第一</b> → 10s。用户明确选了"弹幕 API 优先"，就该等它；
     *       10s 是从实测 11–14s 里取的保守下界（多数命中在 9–11s）。</li>
     *   <li>聚合排后面 → 10s（2026-11-19 从 6s 提高）。腾讯 360 链冷抓实测
     *       6.10s / 8.08s 两次都卡在更低的预算上返回 0 条，而分片本身只需
     *       3–5s；差的是 360 搜索的 1–3s。360 结果现已缓存 5 分钟。</li>
     *   <li>没有聚合（纯直连）→ 10s。</li>
     * </ul>
     */
    private static long danmakuFirstScreenMs(String[] order) {
        if (order.length > 0 && "aggregator".equals(order[0])) return 10_000L;
        /*
         * 10 秒（2026-11-19 实测）。
         *
         * 腾讯 360 链冷抓（360 搜索 1–3 秒 + 分片表 + 90 个分片 4 并发）
         * 实测到 8.08 秒仍未完成：6 秒预算返回 0 条、8 秒预算也落空，
         * 后台补全随后才写入 27,127 条。360 结果已做 5 分钟缓存，同剧连看
         * 时后续集只需分片（~5 秒）；首集仍可能 8 秒+，所以给 10 秒。
         * 弹幕是异步加载，不阻塞视频播放；真没弹幕时多等 2 秒可接受。
         */
        return 10_000L;
    }

    /**
     * 腾讯自动抓取：先问 360 要这一集的精确 vid，拿不到再回退老的 cid 路。
     *
     * <p>走 360 而不是 {@link #searchTencent}：360 的 seriesPlaylinks 直接给出
     * 每集的 vid（如 {@code j4102tpddr4}），省掉 cid → float_vinfo2 → vid
     * 这一步（额外一次请求，且对未上线/超前点播的集经常换不到）。
     *
     * <p>受 {@link #isTencentAutoEnabled()} 控制：用户在设置页取消勾选
     * 「腾讯自动抓取」时，这一档整个跳过（手动搜索里仍然有腾讯候选）。
     */
    private static String fetchDanmakuFromTencent(String clean, int ep, int year) {
        if (!isTencentAutoEnabled()) {
            System.err.println("[danmaku] tencent auto disabled by policy");
            return "";
        }
        try {
            String vid = tencentVidFrom360(clean, ep);
            if (vid != null && !vid.isEmpty()) {
                String s = fetchTencentXml(vid, ep);
                if (!s.isEmpty()) {
                    System.err.println("[danmaku] tencent(360) ok for " + clean + " ep" + ep
                            + " (" + s.length() + "B)");
                    return s;
                }
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent via 360 threw: " + t);
        }
        try {
            List<JSONObject> tx = searchTencent(clean, ep, year);
            for (JSONObject cand : tx) {
                String cid = cand.optString("id", "").split(":").length > 1
                        ? cand.optString("id", "").split(":")[1] : "";
                if (cid.isEmpty()) continue;
                String s = fetchTencentByCid(cid, ep);
                if (!s.isEmpty()) {
                    System.err.println("[danmaku] tencent ok (" + s.length() + "B)");
                    return s;
                }
            }
            if (!tx.isEmpty()) System.err.println("[danmaku] tencent empty for " + clean);
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent threw: " + t);
        }
        return "";
    }

    /**
     * 聚合站抓取（自建 danmu_api + 内置镜像），并发取最快成功的那个。
     *
     * <p>两个阶段：
     * <ol>
     *   <li>Fongmi 协议（{@code /api/v2/fongmi/danmaku} 先拿候选列表再取 XML）</li>
     *   <li>简单聚合接口兜底（直接返回 XML）</li>
     * </ol>
     */
    private static String fetchDanmakuFromAggregators(String clean, int ep, int year, String part) {
        String[] hosts = danmakuHosts();
        if (hosts.length == 0) {
            // 全部在冷却期：直接跳过这一档，别白等 9 秒预算
            System.err.println("[danmaku] all aggregator hosts in cooldown, skipped");
            return "";
        }
        /*
         * ★ 自建地址优先，且**所有**自建地址都参与（2026-11-09 修）。
         *
         * 旧实现只看 hosts[0]：用户配了多个自建镜像时，后面的会被静默忽略。
         * 现在把自建 host 全部放进池里并发试，先成功先用；只有没有任何自建
         * 地址时才用内置镜像（避免死镜像把整条链拖到 9 秒以上）。
         */
        List<String> customHosts = new ArrayList<>();
        for (String h : hosts) {
            if (isCustomDanmakuHost(h)) customHosts.add(h);
        }
        boolean isCustom = !customHosts.isEmpty();
        String[] pool = isCustom ? customHosts.toArray(new String[0]) : hosts;
        System.err.println("[danmaku] aggregator trying " + pool.length
                + (isCustom ? " (custom pool)" : " (builtin pool)") + ": "
                + java.util.Arrays.toString(pool));
        long t0 = System.currentTimeMillis();

        /*
         * ★ 只有一个 host 时**在当前线程直接跑**，绝不提交回 {@link #POOL}。
         *
         * 踩过（2026-11-02 实测，17 秒 miss）：`fetchDanmakuAuto0` 现在是并发抢占，
         * 它自己就跑在 POOL 的线程上、还占着 2~3 个槽。这里再往**同一个池**
         * 提交任务，池（12 线程）一旦被别的播放/搜索请求占满，新任务就永远
         * 排不上队 —— 外层等满 deadline 判 miss，日志是
         * 「aggregator miss after 17490ms」，而同一个 host 单独测只要 1.4 秒。
         * 这是典型的"池内提交同池任务"自锁：任务等的是自己占着的资源。
         *
         * 自建地址只有 1 个时本来也没有并发收益。
         */
        if (pool.length == 1) {
            String h = pool[0];
            try {
                // 带 {name}/{episode} 的模板（配置里的 danmaku 字段常见形态）
                // 不是弹弹play 三段式，必须走模板替换后直接取
                DM_LOCAL_RATE_SKIPPED.remove();
                String b = isDanmakuTemplate(h)
                        ? fetchDanmakuByTemplate(h, clean, ep)
                        : fetchDanmakuByProtocol(h, clean, ep, year, part);
                boolean locallySkipped = Boolean.TRUE.equals(DM_LOCAL_RATE_SKIPPED.get());
                DM_LOCAL_RATE_SKIPPED.remove();
                boolean ok = b != null && b.contains("<d ");
                if (!locallySkipped) markDanmakuHost(h, ok);
                if (ok) {
                    System.err.println("[danmaku] aggregator ok in "
                            + (System.currentTimeMillis() - t0) + "ms");
                    return b;
                }
            } catch (Throwable t) {
                DM_LOCAL_RATE_SKIPPED.remove();
                markDanmakuHost(h, false);
            }
            System.err.println("[danmaku] aggregator miss after "
                    + (System.currentTimeMillis() - t0) + "ms");
            return "";
        }

        List<java.util.concurrent.Future<String>> fs = new ArrayList<>();
        for (String h : pool) {
            final int epf = ep;
            fs.add(POOL.submit(() -> {
                try {
                    // 多个自建 host 里也可能混着模板地址（配置 danmaku 字段），
                    // 不能一律按弹弹play 三段式处理。
                    DM_LOCAL_RATE_SKIPPED.remove();
                    String b = isDanmakuTemplate(h)
                            ? fetchDanmakuByTemplate(h, clean, epf)
                            : fetchDanmakuByProtocol(h, clean, epf, year, part);
                    boolean locallySkipped = Boolean.TRUE.equals(DM_LOCAL_RATE_SKIPPED.get());
                    DM_LOCAL_RATE_SKIPPED.remove();
                    boolean ok = b != null && b.contains("<d ");
                    // 只记"被调用过且失败"。成功也记（清掉旧的失败标记）。
                    // 本地限流跳过不算 host 失败，否则会误冷却 5 分钟。
                    if (!locallySkipped) markDanmakuHost(h, ok);
                    return ok ? b : null;
                } catch (Throwable t) {
                    DM_LOCAL_RATE_SKIPPED.remove();
                    markDanmakuHost(h, false);
                    return null;
                }
            }));
        }
        /*
         * ★ 自建地址的 deadline 必须 ≥ 25 秒（2026-11-02 MuMu 实测）。
         *
         * 实测三段耗时（TV → OECT danmu_api）：
         *   /api/v2/search/anime  54ms
         *   /api/v2/bangumi       91ms   （累计 ~145ms）
         *   /api/v2/comment       **9375ms**  ← 大头在这
         * 合计 9.5 秒。原来 deadline 设 8 秒，正好把**已经有完整内容**的
         * 请求判成超时，于是降级链落到 iqiyi（7978 条 vs danmu_api 的
         * 15162 条）—— 现象是"配了 API 优先但用的还是内置"。
         *
         * 为什么 comment 这么慢：danmu_api 要现从上游（爱奇艺/腾讯/360…）
         * 抓取、合并、去重、转格式，1.1MB XML 是一边抓一边吐的。
         * 自建地址值得等——它是用户明确配置的、且内容更全。
         *
         * 内置镜像保持 9 秒：它们是"兜底"，慢的就该让位给内置直连。
         */
        long deadline = System.currentTimeMillis() + (isCustom ? 28_000L : 9_000L);
        /*
         * 按「谁先成功」收，不是按数组顺序阻塞。
         *
         * 旧实现 `for (f : fs) f.get(left)` 会先等 pool[0]：用户配的多个
         * 自建镜像里第一个很慢时，第二个即使 200ms 就返回也要陪着等。
         * 现在轮询 isDone()，先成功先用（2026-11-09）。
         */
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < fs.size(); i++) pending.add(i);
        while (!pending.isEmpty() && System.currentTimeMillis() < deadline) {
            boolean anyDone = false;
            for (int k = pending.size() - 1; k >= 0; k--) {
                int idx = pending.get(k);
                if (!fs.get(idx).isDone()) continue;
                pending.remove(k);
                anyDone = true;
                String b = null;
                try {
                    b = fs.get(idx).get(0, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                if (b != null && b.contains("<d ")) {
                    System.err.println("[danmaku] aggregator ok in "
                            + (System.currentTimeMillis() - t0) + "ms");
                    return b;
                }
            }
            if (!anyDone) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        System.err.println("[danmaku] aggregator miss after "
                + (System.currentTimeMillis() - t0) + "ms");
        return "";
    }

    /**
     * 这个 host 是不是用户配的（policy 的 danmakuApi 或 MEOW_DANMAKU_API）。
     *
     * <p>用来区分"自建地址"和"内置镜像"：前者通常 5ms 就返回，
     * 后者多为死域名、每个要等满超时。混在一起并发时，死镜像会把
     * 整条链拖到 9 秒以上，用户体感是"切集后弹幕半天不出来"。
     */
    private static boolean isCustomDanmakuHost(String host) {
        if (host == null || host.isEmpty()) return false;
        for (String builtin : DANMAKU_HOSTS) {
            if (builtin.equals(host)) return false;
        }
        return true;
    }

    /** 缓存命中时取回命中源；没有记录就返回 unknown（老缓存没这个字段）。 */
    private static String cachedSource(String cacheKey) {
        String s = DANMAKU_SRC_CACHE.get(cacheKey);
        return s == null || s.isEmpty() ? "unknown" : s;
    }

    /**
     * 简易 TTL 缓存：条数 + 字符数双预算，超过就清最旧的。
     *
     * <p>原实现只限 24 条。但同一个缓存同时存 `tx|vid` / `iq|tvId` / `dm|title|ep`，
     * 一集可能占 2–3 条；而一集 4.2 万条弹幕的 XML 是 4.19MB（约 3.2M 字符，
     * String 在 JVM 里 UTF-16 约 6.4MB）。24 条最坏可到 150–300MB，OECT
     * 512m 容器里很危险。现在按 8 条 / 16M 字符（约 32MB UTF-16）双限，
     * 约等于“最近 3–4 份大 XML”，够快速返回上一集，又不会把堆吃穿。
     */
    private static final class TtlCache {
        private final java.util.LinkedHashMap<String, Object[]> map =
                new java.util.LinkedHashMap<>(32, 0.75f, true);
        private final int maxEntries;
        private final long maxChars;
        /** 当前所有 value.length() 之和（字符数，非字节） */
        private long chars = 0;

        TtlCache() {
            this(24, Long.MAX_VALUE);
        }

        TtlCache(int maxEntries, long maxChars) {
            this.maxEntries = Math.max(1, maxEntries);
            this.maxChars = Math.max(1L, maxChars);
        }

        synchronized void put(String key, String value, long ttlMs) {
            Object[] old = map.put(key, new Object[]{value, System.currentTimeMillis() + ttlMs});
            if (old != null) chars -= ((String) old[0]).length();
            chars += value.length();
            /*
             * 双预算：任一条超了就淘汰最久未用的。单条 value 本身超过
             * maxChars 时，循环会把它自己淘汰掉（缓存不生效，但不会 OOM）。
             */
            while (map.size() > maxEntries || chars > maxChars) {
                /*
                 * 必须从 entrySet 迭代器直接取 value：这是 accessOrder=true 的
                 * LinkedHashMap，循环里再调 map.get(victimKey) 会把该键记一次
                 * “访问”并 modCount++，紧接着 it.remove() 就抛
                 * ConcurrentModificationException（实测 2026-11-19：put 32 次后
                 * size 仍是 31，淘汰从没生效过 → 缓存无上限增长）。
                 */
                java.util.Iterator<java.util.Map.Entry<String, Object[]>> it =
                        map.entrySet().iterator();
                if (!it.hasNext()) break;
                java.util.Map.Entry<String, Object[]> victim = it.next();
                chars -= ((String) victim.getValue()[0]).length();
                it.remove();
            }
        }

        /** 删除一个键（预取质量门用：低质量结果不能留着挡住主请求重抓）。 */
        synchronized void remove(String key) {
            Object[] old = map.remove(key);
            if (old != null) chars -= ((String) old[0]).length();
            if (chars < 0) chars = 0;
        }

        synchronized int size() {
            return map.size();
        }

        synchronized long chars() {
            return chars;
        }

        /**
         * 命中返回缓存值，未命中返回 {@code null}。
         *
         * <p><b>空串是有效值</b>：失败时写入的就是空串，当作"这次没弹幕"的负缓存。
         * 早先这里把空串当未命中返回 null，导致负缓存永远不生效——
         * 已死的源每次请求都会被重新打一遍（实测确认，工作流复核也抓到同一点）。
         * 调用方要区分"没缓存"和"缓存了空"，看返回值是否为 null 即可。
         */
        synchronized String get(String key) {
            Object[] v = map.get(key);
            if (v == null) return null;
            if ((Long) v[1] < System.currentTimeMillis()) {
                map.remove(key);
                chars -= ((String) v[0]).length();
                if (chars < 0) chars = 0;
                return null;
            }
            return (String) v[0];
        }
    }

    private static final TtlCache DANMAKU_CACHE = new TtlCache(8, 16_000_000L);

    // ---------------------------------------------------------------- 搜索结果缓存

    /**
     * 单源搜索结果缓存：{@code site + wd + pg} → spider 返回的原始 JSON。
     *
     * <p><b>为什么要缓存</b>（2026-10-30 实测依据）：同一个词连搜 3 轮，
     * 10 个源的返回**逐字节稳定**（Bili 17 条、Jpys 6 条、Gulu 3 条，
     * 三轮完全相同）。既然结果稳定，5 分钟内重复搜索没有任何理由
     * 再去打一遍 270 个底层源 —— 那既是 7~20 秒的等待，也是
     * OECT 上把 DNS / drpy 容器打爆的直接原因。
     *
     * <p><b>TTL 分两档</b>：
     * <ul>
     *   <li>有结果 → <b>2 小时</b>。片名搜索结果本身变化很慢，
     *       同一天反复搜同一部片是常见操作（换端、切换源、重新进播放页）。</li>
     *   <li>空结果 → <b>3 分钟</b>。空可能是"这个源此刻抖了"，
     *       长 TTL 会让它长时间不出结果；短 TTL 既减少白打、
     *       又保证源站恢复后能较快被重新发现。</li>
     * </ul>
     *
     * <p><b>为什么按"源"而不是按"整轮搜索"缓存</b>：按源缓存可以部分命中 ——
     * 用户加了新源、或某个源刚恢复时，只有缺的那几个会真跑，
     * 其余走缓存。整轮缓存一旦有一个源变了就整份失效，浪费大。
     *
     * <p><b>强制刷新</b>：请求带 {@code refresh:true} 时跳过读缓存
     * （仍会写回），对应前端的"重新搜索"动作。
     */
    private static final class SearchCache {
        /**
         * 有结果：默认 2 小时。
         *
         * <p>可被 `policy.json` 的 {@code searchCacheHitSec} 覆盖
         * （0 = 不缓存结果，每次真跑）。设置页有对应输入框。
         */
        /*
         * 类加载期只放默认值，**不读 policy.json**。
         * 静态初始化早于 main() 的 MainArgs.set(args)：此时 DataPaths.root()
         * 会先把 ./data 缓存下来，PC 的 --data-dir 就被静默忽略（实测）。
         * 真实值在 DataPaths 就绪后由 initAfterArgs() 调 reloadTtl() 载入。
         */
        static volatile long TTL_HIT = 2L * 3600 * 1000;
        /** 空结果：默认 3 分钟。可用 {@code searchCacheMissSec} 覆盖。 */
        static volatile long TTL_MISS = 180L * 1000;
        /**
         * 失败结果（运行时/网络错误）：默认 60 秒。
         * 可用 {@code searchCacheFailSec} 覆盖。**不建议调大**，理由见下。
         *
         * <p><b>为什么必须有这一档</b>（2026-10-30 OECT 实测）：
         * drpy 源失败时返回的是 `{"code":-1,"msg":"fetch failed"}` ——
         * 它是**非空字符串**，旧判据 `contains("\"list\"")` 之外的分支
         * 会把它算成"有结果"按 2 小时缓存。于是一次网络抖动 / 容器重启
         * 就把 226 个源锁死两小时：界面上一直没有它们，用户只能看到
         * "这次搜到的比昨天少"，而且怎么刷都刷不回来（缓存没到期）。
         *
         * <p>60 秒的取舍：足够挡住"同一轮里并发/重试反复打同一个坏源"，
         * 又能在容器恢复后一分钟内自动恢复。失败**必须短命**。
         */
        static volatile long TTL_FAIL = 60L * 1000;

        /** 从 policy.json 读秒数；缺失或非法用默认值。 */
        private static long resolveTtl(String key, long defSec) {
            try {
                long v = loadPolicy().optLong(key, defSec);
                return Math.max(0L, v) * 1000L;
            } catch (Throwable t) {
                return defSec * 1000L;
            }
        }

        /** 设置页改完 policy 后调用，让新 TTL 立刻生效（不必重启）。 */
        static void reloadTtl() {
            TTL_HIT = resolveTtl("searchCacheHitSec", 2L * 3600);
            TTL_MISS = resolveTtl("searchCacheMissSec", 180);
            TTL_FAIL = resolveTtl("searchCacheFailSec", 60);
        }
        /**
         * 容量上限（条数）。
         *
         * 270 个源 × 10 个热词 = 2700 条，每条原始 JSON 平均 2~5KB
         * → 最坏约 13MB。容器堆 512MB，这个占比可接受；
         * 再多就 LRU 淘汰最久未用的。
         *
         * 32 位 Android 压到 1000：那类设备 ART 的 abort 与 live set 大小相关，
         * 搜索缓存是纯内存常驻对象；1000 条仍覆盖 10 个热词 × 100 源，
         * 命中率略降但每次 GC 要标记的对象少一半以上。
         */
        private static final int MAX = is32BitAndroid() ? 1000 : 3000;

        private final java.util.LinkedHashMap<String, Object[]> map =
                new java.util.LinkedHashMap<>(256, 0.75f, true);

        /**
         * 这条返回是否是"失败"（不是源站真的没内容）。
         *
         * 判据只看结构化标记，不做自然语言猜测：
         *   - `"code":-1`：本项目所有错误返回的统一形状
         *     （见 callScriptRuntime 的各条 return）
         *   - `fetch failed` / `SocketTimeoutException` / `Connection refused`：
         *     drpy 容器与外网故障的典型文案
         *
         * 空 `{"list":[]}` **不算**失败 —— 那是源站正常答复"没有这部剧"，
         * 走 TTL_MISS 即可。
         */
        static boolean isFailure(String value) {
            if (value == null || value.isEmpty()) return true;
            if (value.contains("\"code\":-1") || value.contains("\"code\": -1")) return true;
            return value.contains("fetch failed")
                    || value.contains("SocketTimeoutException")
                    || value.contains("Connection refused")
                    || value.contains("jsRuntime 未配置")
                    || value.contains("js runtime HTTP");
        }

        synchronized void put(String site, String wd, String pg, String value) {
            long ttl;
            if (isFailure(value)) {
                ttl = TTL_FAIL;
            } else {
                boolean hit = value.contains("\"list\"") && !value.contains("\"list\":[]");
                ttl = hit ? TTL_HIT : TTL_MISS;
            }
            map.put(key(site, wd, pg),
                    new Object[]{value, System.currentTimeMillis() + ttl});
            while (map.size() > MAX) {
                java.util.Iterator<String> it = map.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }

        /** 命中返回原始 JSON；未命中返回 null。 */
        synchronized String get(String site, String wd, String pg) {
            String k = key(site, wd, pg);
            Object[] v = map.get(k);
            if (v == null) return null;
            if ((Long) v[1] < System.currentTimeMillis()) {
                map.remove(k);
                return null;
            }
            return (String) v[0];
        }

        /** 统计：条数与命中率（给 /api/health 诊断）。 */
        synchronized String stats() {
            return map.size() + "/" + MAX;
        }

        /**
         * 清空全部缓存，返回清掉的条数。
         *
         * <p>给设置页的「清空搜索缓存」按钮用：TTL 是有结果的 2 小时，
         * 用户在别处修了源、或只是想立刻看全量时需要一个主动丢弃的入口。
         */
        synchronized int clear() {
            int n = map.size();
            map.clear();
            return n;
        }

        /** 给 {@code GET /api/search/cache} 的统计体。 */
        synchronized String statsJson() {
            int fresh = 0, stale = 0;
            long now = System.currentTimeMillis();
            for (Object[] v : map.values()) {
                if ((Long) v[1] < now) stale++; else fresh++;
            }
            return "{\"size\":" + map.size() + ",\"max\":" + MAX
                    + ",\"fresh\":" + fresh + ",\"stale\":" + stale
                    + ",\"ttlHitSec\":" + (TTL_HIT / 1000)
                    + ",\"ttlMissSec\":" + (TTL_MISS / 1000)
                    + ",\"ttlFailSec\":" + (TTL_FAIL / 1000) + "}";
        }

        private static String key(String site, String wd, String pg) {
            return site + '\u0001' + wd + '\u0001' + pg;
        }
    }

    private static final SearchCache SEARCH_CACHE = new SearchCache();

    /**
     * 弹幕落盘缓存。
     *
     * <p>内存 TtlCache 进程重启就丢，而「断网可看」要求弹幕也在本地。
     * 落盘到 {@code <data>/cache/danmaku/}，按 key 的哈希命名（key 里有剧名/集数，
     * 直接当文件名会撞上非法字符与长度限制）。
     *
     * <p>读序：内存 → 磁盘 → 网络。只在拿到非空结果时写盘——空结果表示
     * "这集没弹幕"，存下来只会把磁盘塞满空文件。
     */
    private static final long DANMAKU_DISK_TTL_MS = core.VideoCache.DANMAKU_TTL_MS;

    /**
     * 弹幕缓存格式版本（2026-11-27 起）。
     *
     * <p>抓取/解析语义一变，磁盘里的旧 XML 就不再是"同一个东西"。本次修了腾讯
     * 分片时间轴（旧数据是「满 30 秒 / 空 30 秒」的错位版），而磁盘 TTL 是 30 天 ——
     * 不加版本门的话，老用户重看老剧仍拿错位弹幕，看起来像"修复没生效"。
     *
     * <p>做法：版本拼进**文件名**（md5(key|ver)），旧文件自然不命中，按 TTL/配额淘汰，
     * 不需要启动时扫目录删除（那会拖慢冷启动）。
     * 以后凡是改动「时间轴语义 / 候选选择」，都要递增这个版本。
     */
    private static final String DANMAKU_CACHE_VER = "v2";

    private static java.io.File danmakuCacheFile(String key) {
        try {
            java.nio.file.Path dir = core.DataPaths.dir("cache/danmaku");
            return dir.resolve(md5Hex(key + "|" + DANMAKU_CACHE_VER) + ".xml").toFile();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * 只判断"磁盘上有没有这一集的有效缓存"，**不动任何 LRU/active 状态**。
     *
     * <p>给预取端点用：它只是想知道"还差不差这一集"，如果复用
     * {@link #danmakuDiskGet}，探测本身就会刷新 lastModified 并把 activeKey
     * 改成被探测的那一集 —— 于是"检查下一集有没有缓存"这个纯读操作，
     * 反过来把正在播那集踢出保护范围。
     */
    private static boolean danmakuOnDiskUnread(String key) {
        java.io.File f = danmakuCacheFile(key);
        if (f == null || !f.isFile()) return false;
        if (System.currentTimeMillis() - f.lastModified() > DANMAKU_DISK_TTL_MS) return false;
        return f.length() > 0;
    }

    /** 磁盘缓存命中返回内容，否则 null。过期文件不在这里删（留给清理策略）。 */
    private static String danmakuDiskGet(String key) {
        java.io.File f = danmakuCacheFile(key);
        if (f == null || !f.isFile()) return null;
        if (System.currentTimeMillis() - f.lastModified() > DANMAKU_DISK_TTL_MS) return null;
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            if (s.isEmpty()) return null;
            /*
             * 命中即刷新 lastModified（LRU 的"最近用过"信号）+ 标记"正在播"，
             * 让 enforceDanmakuQuota 不会把这一集删掉（见那里的注释）。
             */
            core.VideoCache.touchDanmaku(key);
            core.VideoCache.touchDanmakuFile(f.toPath());
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    private static void danmakuDiskPut(String key, String xml) {
        if (xml == null || xml.isEmpty()) return;
        java.io.File f = danmakuCacheFile(key);
        if (f == null) return;
        try {
            java.nio.file.Files.write(f.toPath(), xml.getBytes(StandardCharsets.UTF_8));
            /*
             * 写完立刻检查配额（照搬视频缓存：写入点是唯一会让占用增长的地方，
             * 在这里检查最及时，不需要额外定时任务）。
             *
             * ★ 用 extraProtectKey 保住刚写完的这一份，**不要**调 touchDanmaku ——
             * 那会把它标成"正在播"，顶掉真正在播那集的保护。预取下一集时
             * 尤其致命：用户还在看 ep11，预取 ep12 却让 ep11 变成可淘汰，
             * 淘汰顺序恰好从最旧的 ep11 开始删（用户口径："别淘汰正在播那一集"）。
             */
            core.VideoCache.enforceDanmakuQuota(key);
        } catch (Exception e) {
            // 磁盘满/无权限只影响离线能力，绝不能影响在线播放
            System.out.println("[danmaku] 写盘失败 " + e.getClass().getSimpleName());
        }
    }

    /** 删除一集的磁盘缓存（预取质量门：低质量结果不能挡住主请求重抓）。 */
    private static void danmakuDiskRemove(String key) {
        try {
            java.io.File f = danmakuCacheFile(key);
            if (f != null && f.exists() && !f.delete()) {
                System.err.println("[danmaku] 低质量缓存删除失败: " + key);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 「这一集弹幕是哪个源给的」。与 DANMAKU_CACHE 同 key、同 TTL。
     *
     * <p>为什么单独一张表而不是塞进内容里：内容是给播放器吃的 XML，
     * 混进来源标记就破坏了 XML 格式；而且来源要能在缓存命中时仍然说出来。
     */
    // 来源标记只有几个字符：条数放宽，字符预算 1M 足够
    private static final TtlCache DANMAKU_SRC_CACHE = new TtlCache(256, 1_000_000L);

    /**
     * 爱奇艺 tvId → 时长（秒）。
     *
     * <p>取弹幕分片时必须有真实时长：分片数 = ceil(时长/300)。
     * 搜索阶段顺手把 {@code timeLength} 存进来，后续按 id 取弹幕就能命中；
     * 命中不了才去回查（见 {@code iqiyiDurationOf}）。
     */
    private static final Map<String, Integer> IQIYI_DURATION = new ConcurrentHashMap<>();

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    /**
     * 弹幕正文转成 XML 文本节点。
     *
     * 源站返回的正文可能已经带了 HTML 实体（实测腾讯会回 {@code &#128077;}），
     * 直接再转义 {@code &} 会变成 {@code &amp;#128077;}，前端 DOMParser 还原出的
     * 是一串字面量，屏幕上就显示成 {@code &#128077;} 而不是表情。
     * 所以先把已知实体解回字符，再统一转义一次；重复调用结果稳定（幂等）。
     */
    private static String escapeXmlText(String s) {
        if (s == null || s.isEmpty()) return "";
        String v = s;
        // 只解 XML 预定义实体和数字实体，其它自定义实体原样保留由下一步转义
        if (v.indexOf('&') >= 0) {
            v = v.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&");
            v = decodeNumericEntities(v);
        }
        return v.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 把 {@code &#123;} / {@code &#x1F44D;} 解成字符；越界或非法引用原样保留 */
    private static String decodeNumericEntities(String s) {
        int amp = s.indexOf("&#");
        if (amp < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '&' && i + 2 < s.length() && s.charAt(i + 1) == '#') {
                int start = i + 2;
                boolean hex = start < s.length() && (s.charAt(start) == 'x' || s.charAt(start) == 'X');
                int numStart = hex ? start + 1 : start;
                int j = numStart;
                while (j < s.length() && j - numStart < 8
                        && Character.digit(s.charAt(j), hex ? 16 : 10) >= 0) {
                    j++;
                }
                if (j > numStart && j < s.length() && s.charAt(j) == ';') {
                    try {
                        int cp = Integer.parseInt(s.substring(numStart, j), hex ? 16 : 10);
                        if (Character.isValidCodePoint(cp)
                                && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                            sb.appendCodePoint(cp);
                            i = j + 1;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            sb.append(s.charAt(i));
            i++;
        }
        return sb.toString();
    }

    /** 按片名走爱奇艺官方：搜索 → 取 tvId → Bullet 分片。 */
    private static String fetchIqiyiByTitle(String clean, int ep, int year) {
        try {
            String searchUrl = IQIYI_SEARCH + URLEncoder.encode(clean, "UTF-8");
            // ★ 12 秒 → 4 秒（2026-11-27）：与 searchIqiyi 同一个理由 ——
            // connect+read 各一份 = 最坏 8 秒；搜不到时它本来要 8.4 秒才回。
            String body = fetchText(searchUrl, 4_000, IQIYI_REFERER);
            if (body == null) {
                System.err.println("[danmaku] iqiyi search: null response");
                return "";
            }
            if (!body.trim().startsWith("{")) {
                System.err.println("[danmaku] iqiyi search: non-json " + body.length() + "B: "
                        + body.substring(0, Math.min(100, body.length())));
                return "";
            }
            JSONObject data = new JSONObject(body).optJSONObject("data");
            JSONArray docs = data == null ? null : data.optJSONArray("docinfos");
            if (docs == null) {
                System.err.println("[danmaku] iqiyi search: no docinfos");
                return "";
            }
            JSONObject best = null;
            JSONArray bestVids = null;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < docs.length(); i++) {
                JSONObject album = docs.optJSONObject(i).optJSONObject("albumDocInfo");
                if (album == null) continue;
                if (!IQIYI_CHANNEL.matcher(album.optString("channel", "")).matches()) continue;
                JSONArray vids = album.optJSONArray("videoinfos");
                if (vids == null || vids.length() == 0) continue;
                int score = danmakuTitleScore(clean, album.optString("albumTitle", clean),
                        vids.length(), ep, year);
                if (score > bestScore) {
                    bestScore = score;
                    best = album;
                    bestVids = vids;
                }
            }
            if (best == null || bestVids == null) return "";
            /*
             * ★ 优先按 itemNumber 匹配（2026-11-29）：综艺一期拆两集、合集里混花絮时
             *   列表下标 ≠ 集号 —— 位置下标会拿到上一期的「下」或花絮条目。
             *   itemNumber 是爱奇艺自己的集号；没有一条相符才退回位置下标
             *   （普通剧集 itemNumber 顺序 == 下标，结果一致）。
             */
            JSONObject v = null;
            for (int k = 0; k < bestVids.length(); k++) {
                JSONObject cand = bestVids.optJSONObject(k);
                if (cand != null && cand.optInt("itemNumber", -1) == ep) {
                    v = cand;
                    break;
                }
            }
            if (v == null) {
                if (ep < 1 || ep > bestVids.length()) {
                    System.err.println("[danmaku] iqiyi album " + best.optString("albumTitle", "")
                            + " has " + bestVids.length() + " eps, want " + ep
                            + " → skip candidate");
                    return "";
                }
                v = bestVids.optJSONObject(ep - 1);
            }
            if (v == null) return "";
            String tvId = String.valueOf(v.optLong("tvId", 0));
            if (tvId.length() < 8) return "";
            // 必须传真实时长：分片数 = ceil(时长/300)，传集数会只下 1 片
            int dur = v.optInt("timeLength", 0);
            return fetchIqiyiBulletXml(tvId, dur);
        } catch (Throwable t) {
            System.err.println("[danmaku] iqiyi by title: " + t);
        }
        return "";
    }

    /**
     * 腾讯弹幕：走 {@code dm.video.qq.com/barrage/} 的**分片**接口。
     *
     * <p>旧实现用 {@code mfm.video.qq.com/danmu?second=N} 翻页，实测 {@code second}
     * 完全不生效（每次都返回同一批 300 条、timepoint 全在 0~29 秒），
     * 拼出来是"全部堆在第 0 秒"，所以那条线一直被默认关闭。
     * 新实现按官方分片表逐片取，时间轴真实。
     *
     * <p>分片按 30 秒切（{@code segment_name} 形如 {@code t/v1/30000/60000}，
     * 单位毫秒）。{@code barrage_list[].time_offset} 是**片内**毫秒偏移，
     * 绝对秒 = 片起点/1000 + time_offset/1000。
     *
     * <p>并发 4：分片数可达 90+（45 分钟片），串行会把搜索拖到十几秒。
     * 只取"有内容"的分片，空片直接跳过——合集类视频常有大量空段。
     */
    /**
     * 腾讯 content_style（JSON 字符串）→ B 站模式：position 2=顶部→5、3=底部→4。
     *
     * <p><b>证据等级</b>：2/3 的语义来自 danmu_api 内置 dan-any 的
     * {@code mapPositionToMode}；我们自己抓的 34,602 条（《流浪地球2》60 个分片）
     * 只出现 position 缺失/1，没有 2/3，所以这条映射目前是**待观测**的。
     * position=1 与 track_type=1、gradient 颜色同时出现，更像"彩色普通弹幕"，
     * 不能当顶部；track_type 也不是位置（1 与渐变评论相关）。真遇到 2/3 再按
     * 实际渲染效果校准。
     */
    private static int tencentDanmakuMode(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return 1;
        try {
            int pos = new org.json.JSONObject(contentStyle).optInt("position", 0);
            if (pos == 2) return 5;
            if (pos == 3) return 4;
        } catch (Exception ignored) {
        }
        return 1;
    }

    /** 腾讯 content_style 里的颜色（"#RRGGBB" / "RRGGBB"），没有返回 null。 */
    private static String tencentStyleColor(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return null;
        try {
            String c = new org.json.JSONObject(contentStyle).optString("color", "");
            return c.isEmpty() ? null : c;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 腾讯 content_style 的 gradient_colors（数组）→ "RRGGBB,RRGGBB"；不足两色返回 null。 */
    private static String tencentStyleGradient(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONObject(contentStyle)
                    .optJSONArray("gradient_colors");
            if (arr == null || arr.length() < 2) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length() && i < 4; i++) {
                String c = arr.optString(i, "").trim();
                if (c.startsWith("#")) c = c.substring(1);
                if (!c.matches("(?i)[0-9a-f]{6}")) return null;
                if (sb.length() > 0) sb.append(',');
                sb.append(c.toUpperCase());
            }
            return sb.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 腾讯 vid → 正片时长（秒）；拿不到返回 0（调用方不过滤）。 */
    private static final Map<String, Integer> TENCENT_DURATION = new ConcurrentHashMap<>();

    private static int tencentDurationOf(String vid) {
        if (vid == null || vid.isEmpty()) return 0;
        Integer cached = TENCENT_DURATION.get(vid);
        if (cached != null) return cached;
        int sec = 0;
        String body = null;
        try {
            /*
             * 必须用 fetchText（DoH + Host 头），不能用 fetchTextPlain：
             * 本机挂 TUN（OpenClash）时 vv.video.qq.com 会被系统 DNS 解析成
             * 198.18.x 的 fake-ip，普通 HttpURLConnection 直接超时（实测
             * duration unknown，而同 URL 的 curl 正常）。
             */
            body = fetchText("https://vv.video.qq.com/getinfo?vids=" + vid
                    + "&platform=101001&charge=0&otype=json", 6_000, TENCENT_REFERER);
            if (body != null) {
                /*
                 * 响应是 JSONP（QZOutputJson={...};）。td 实测是**字符串**
                 * （"td":"2730.22"），不是数字——只匹配裸数字会让所有集都
                 * duration unknown（2026-11-19 实测踩过）。
                 */
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("\"td\"\\s*:\\s*\"?([0-9]+(?:\\.[0-9]+)?)")
                        .matcher(body);
                if (m.find()) sec = (int) Math.ceil(Double.parseDouble(m.group(1)));
            }
        } catch (Throwable ignored) {
        }
        if (sec > 0) {
            if (TENCENT_DURATION.size() > 512) TENCENT_DURATION.clear();
            TENCENT_DURATION.put(vid, sec);
        } else {
            System.err.println("[danmaku] tencent duration unknown for " + vid
                    + " body=" + (body == null ? "null"
                        : body.length() + ":" + body.substring(0, Math.min(120, body.length()))));
        }
        return sec;
    }

    private static String fetchTencentXml(String vid, int ep) {
        String cacheKey = "tx|" + vid;
        String cached = DANMAKU_CACHE.get(cacheKey);
        if (cached != null) return cached;

        // 1) 分片表
        String baseBody = fetchTextPlain(TENCENT_SEG_BASE + vid, 12_000, TENCENT_REFERER);
        if (baseBody == null) return "";
        int bst = baseBody.indexOf('{');
        if (bst < 0) return "";
        org.json.JSONObject base;
        org.json.JSONObject idx;
        try {
            base = new org.json.JSONObject(baseBody.substring(bst));
            idx = base.optJSONObject("segment_index");
        } catch (Exception e) {
            return "";
        }
        if (idx == null) return "";

        // 2) 按起点排序（JSON 对象无序，必须显式排序才能正确累加绝对时间）
        List<Object[]> segs = new ArrayList<>();
        java.util.Iterator<String> it = idx.keys();
        while (it.hasNext()) {
            String k = it.next();
            org.json.JSONObject s = idx.optJSONObject(k);
            if (s == null) continue;
            String name = s.optString("segment_name", "");
            if (name.isEmpty()) continue;
            long startMs = 0;
            try {
                startMs = Long.parseLong(k);
            } catch (Exception ignored) {
                // 键不是数字时退回 segment_start 字段
                try {
                    startMs = Long.parseLong(s.optString("segment_start", "0"));
                } catch (Exception ignored2) {
                }
            }
            segs.add(new Object[]{startMs, name});
        }
        if (segs.isEmpty()) return "";
        segs.sort((a, b) -> Long.compare((Long) a[0], (Long) b[0]));

        // 3) 并发取片（腾讯分片实测 90+ 片；并发 8 把 6.5s 压到 ~4s。
        //    爱奇艺那条仍是 4，别混——腾讯 dm.video.qq.com 没观察到限流）
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(8);
        List<String[]> all = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (Object[] s : segs) {
                final long startMs = (Long) s[0];
                final String name = (String) s[1];
                fs.add(pool.submit(() -> {
                    String body = fetchTextPlain(TENCENT_SEG_PART + vid + "/" + name,
                            10_000, TENCENT_REFERER);
                    if (body == null) return null;
                    int st = body.indexOf('{');
                    if (st < 0) return null;
                    try {
                        org.json.JSONArray list = new org.json.JSONObject(body.substring(st))
                                .optJSONArray("barrage_list");
                        if (list == null || list.length() == 0) return null;
                        /*
                         * 诊断（2026-11-02，2026-11-27 收口）：腾讯原始分片到底有没有
                         * 颜色字段？抓取层把颜色写死成白色 16777215，全站 4 万条全白。
                         *
                         * ★ 原来每个分片都打一整份 key 列表 + 320 字样本（实测一次
                         *   弹幕请求 91 行、约 64KB），属于典型的"调试打印忘了关"。
                         *   现在只在打开 MEOW_LOG_LEVEL=debug 时打一次，且进环形缓冲
                         *   （tag=danmaku），不再刷 stdout。
                         */
                        if (core.LogBuffer.debugEnabled()) {
                            org.json.JSONObject probe = list.optJSONObject(0);
                            if (probe != null) {
                                String s0 = probe.toString();
                                core.LogBuffer.debug("danmaku", "tencent seg keys = "
                                        + probe.names()
                                        + " | sample = " + s0.substring(0, Math.min(320, s0.length())));
                            }
                        }
                        /*
                         * ★ time_offset 是**整集绝对毫秒**，不是片内偏移（2026-11-27 实测）。
                         *
                         * 腾讯把一集切成 30 秒一片（45 分钟 = 91 片），每片硬顶 600 条；
                         * 第 2 片的 time_offset 范围就是 30000..59000，第 3 片 60000..89000。
                         * 旧代码写 {@code absMs = startMs + off}，等于**又加了一遍片起点**：
                         * <pre>
                         *   片1 (start=30s) 的弹幕 → 落到 60..89 秒
                         *   片2 (start=60s) 的弹幕 → 落到 120..149 秒
                         * </pre>
                         * 结果时间轴变成「有弹幕 30 秒 / 空 30 秒」规律交替 ——
                         * 用户看到的就是"弹幕潮汐"（实测 45 个 31 秒空窗）。
                         * 更糟的是一半弹幕被推到片长之外，被下面的 over-duration 砍掉
                         * （庆余年第二季 ep1：54,435 条只剩 27,550 条）。
                         *
                         * 兼容老格式：有的 vid 的 time_offset 确实是片内相对值
                         * （片 1 的 min≈0）。用「该片最小 time_offset 是否 >= 片起点」
                         * 判断语义，两种格式都能对。
                         */
                        long minOff = Long.MAX_VALUE;
                        for (int i = 0; i < list.length(); i++) {
                            org.json.JSONObject c0 = list.optJSONObject(i);
                            if (c0 == null) continue;
                            try {
                                long o0 = Long.parseLong(c0.optString("time_offset", "0"));
                                if (o0 >= 0 && o0 < minOff) minOff = o0;
                            } catch (Exception ignored) {
                            }
                        }
                        /*
                         * 判据取「最小值 ≥ 片起点的一半」而不是「≥ 片起点」：
                         * 腾讯的片**允许跨片重叠** —— 实测片 330s 里的 time_offset
                         * 从 310000 起（比片头早 20 秒）。用「≥ startMs」会把这种片
                         * 误判成相对格式，再叠一次片起点，那一整片弹幕就被推到 640 秒外。
                         */
                        final boolean offIsAbsolute = minOff == Long.MAX_VALUE
                                || minOff >= startMs / 2;
                        for (int i = 0; i < list.length(); i++) {
                            org.json.JSONObject c = list.optJSONObject(i);
                            if (c == null) continue;
                            String text = c.optString("content", "").trim();
                            if (text.isEmpty()) continue;
                            long off = 0;
                            try {
                                off = Long.parseLong(c.optString("time_offset", "0"));
                            } catch (Exception ignored) {
                            }
                            long absMs = offIsAbsolute ? off : startMs + off;
                            /*
                             * 颜色：优先读上游字段，读不到退回白色（16777215）。
                             *
                             * 腾讯分片对不同的 vid 返回的字段并不一致 —— 老接口用
                             * {@code color}，部分片用 {@code content_color} / {@code fontcolor}，
                             * 还有的干脆不带颜色。做成"多字段探测 + 白色兜底"，
                             * 有新字段时不用再改代码。
                             *
                             * 值域兼容三种写法：十进制 RGB（16777215）、"#RRGGBB"、
                             * 六位十六进制（ffffff）——统一归到十进制喂给 p 字段，
                             * 前端 parseDanmakuXml 直接 parseInt(...,10) 就能用。
                             */
                            String color = "16777215";
                            /*
                             * 位置（顶部/底部）只在 content_style 的 JSON 里：
                             * position 2=顶部、3=底部（0/缺省=滚动）。腾讯没有
                             * 独立的 mode 字段（track_type 在实测样本里恒 0，
                             * 不是位置）。这里转成 B 站约定：4=底部、5=顶部。
                             * 颜色也优先从同一段 JSON 取（content_style.color）。
                             */
                            String styleRaw = c.optString("content_style", "");
                            int mode = tencentDanmakuMode(styleRaw);
                            String styleColor = tencentStyleColor(styleRaw);
                            String styleGradient = tencentStyleGradient(styleRaw);
                            int weight = Math.max(0, Math.min(100_000, c.optInt("show_weight", 0)));
                            try {
                                String raw = styleColor;
                                if (raw == null || raw.isEmpty()) {
                                    for (String k : new String[]{
                                            "color", "content_color", "fontcolor", "font_color"}) {
                                        String v = c.optString(k, "");
                                        if (!v.isEmpty()) { raw = v; break; }
                                    }
                                }
                                if (raw != null) {
                                    raw = raw.trim();
                                    if (raw.startsWith("#")) raw = raw.substring(1);
                                    int rgb;
                                    if (raw.matches("(?i)[0-9a-f]{6}")) {
                                        rgb = Integer.parseInt(raw, 16);
                                    } else if (raw.matches("\\d+")) {
                                        rgb = Integer.parseInt(raw);
                                    } else {
                                        rgb = -1;
                                    }
                                    // 只接受合法 RGB 范围；0 是"纯黑"，在多数深色背景上
                                    // 等于看不见，按上游缺省处理成白色
                                    if (rgb > 0 && rgb <= 0xFFFFFF) {
                                        color = String.valueOf(rgb);
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                            /*
                             * 保留毫秒（absMs 本来就是毫秒）。原来整数除法会向下
                             * 取整到秒，弹幕最多提前 1 秒；腾讯分片自带
                             * time_offset 毫秒精度，没有理由丢掉。
                             * Double.toString 永远用 '.'，不受默认 Locale 影响。
                             */
                            all.add(new String[]{String.valueOf(absMs / 1000.0),
                                    color, escapeXmlText(text), String.valueOf(mode),
                                    styleGradient, weight > 0 ? String.valueOf(weight) : null});
                        }
                    } catch (Exception ignored) {
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                try {
                    f.get(12, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (all.isEmpty()) return "";

        List<String[]> sorted;
        synchronized (all) {
            sorted = new ArrayList<>(all);
        }
        // 时间现在是小数秒（保留毫秒），排序必须按 double，不能 Integer.parseInt
        sorted.sort((x, y) -> Double.compare(Double.parseDouble(x[0]), Double.parseDouble(y[0])));
        /*
         * 时长校验：腾讯分片里常见 30% 以上的弹幕时间超过正片长度
         * （花絮/预告/其他版本的死数据）。前端 filterByDuration 会过滤，
         * 但后端缓存里留着会白占内存/带宽，还会让 tellLaterIfBetter 的
         * 总条数比较被死数据带偏。拿到真实时长后在这里先删掉。
         * getinfo 失败（0）就不过滤，保持原行为。
         */
        int durSec = tencentDurationOf(vid);
        if (durSec > 0 && !sorted.isEmpty()) {
            final int limit = durSec + 5;
            int before = sorted.size();
            /*
             * 先计数再决定删不删：td 理论上可能是预告/片段/花絮的时长，
             * 一旦拿到 30 秒的 td，removeIf 会把整集 27k 条全删光。
             * 正常正片保留率实测约 50%（54,535 → 27,549）；低于 20%
             * 说明这个 td 不可信，整段过滤放弃，宁可留死数据也不能没弹幕。
             */
            int over = 0;
            for (String[] x : sorted) {
                if (Double.parseDouble(x[0]) > limit) over++;
            }
            if (over > 0 && before - over < before * 0.2) {
                System.err.println("[danmaku] tencent " + vid + " duration rejected"
                        + " (td=" + durSec + "s, would drop " + over + "/" + before + ")");
            } else if (over > 0) {
                sorted.removeIf(x -> Double.parseDouble(x[0]) > limit);
                System.err.println("[danmaku] tencent " + vid + " dropped " + over
                        + " over-duration (" + durSec + "s)");
            }
        }
        java.util.List<String[]> capped = capDanmakuList(sorted);
        if (capped.size() < sorted.size()) {
            // 截断前的真实条数 → ThreadLocal 带回 runDanmakuSource（本函数没有 clean/ep）
            DANMAKU_TOTAL_TL.set(new int[]{sorted.size()});
        }
        StringBuilder sb = new StringBuilder(capped.size() * 48 + 64);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>");
        for (String[] b : capped) {
            sb.append("<d p=\"").append(b[0]).append(",").append(b[3]).append(",25,")
                    .append(b[1]).append(",0,0,0,0\"");
            // 可选属性：g=渐变（逗号分隔 RRGGBB）、w=权重（同屏满时淘汰用）
            if (b.length > 4 && b[4] != null) sb.append(" g=\"").append(b[4]).append('"');
            if (b.length > 5 && b[5] != null) sb.append(" w=\"").append(b[5]).append('"');
            sb.append('>').append(b[2]).append("</d>");
        }
        sb.append("</i>");
        String xml = sb.toString();
        DANMAKU_CACHE.put(cacheKey, xml, 30 * 60_000L);
        return xml;
    }

    /**
     * 腾讯自动抓取开关（policy.json 的 {@code danmakuTencent}）。
     *
     * <p><b>默认值从 false 改成 true</b>（2026-11-02）：老实现用
     * {@code mfm.video.qq.com/danmu?second=N} 翻页，{@code second} 实测无效，
     * 拿到的弹幕全堆在第 0 秒 —— 那时默认关闭是对的。
     * 现在换成 {@code dm.video.qq.com/barrage/} 分片接口（见
     * {@link #fetchTencentXml}），时间轴实测覆盖 0~3983 秒、每 5 分钟约
     * 3000 条，可以放心参与自动抓取。
     *
     * <p>仍然保留开关：极少数片子的腾讯源是"预告/花絮"（分片表为空），
     * 关掉能少一次无效请求。显式写 {@code false} 才关，缺省即开。
     */
    private static boolean isTencentAutoEnabled() {
        try {
            // 走 DataPaths 而不是相对路径：容器工作目录是 /、PC 是安装目录，
            // 相对路径会读到"碰巧存在"的别人的 policy.json，表现为"开关时灵时不灵"。
            if (!core.DataPaths.exists("policy.json")) return true;
            String txt = core.DataPaths.read("policy.json");
            if (txt == null) return true;
            return new JSONObject(txt).optBoolean("danmakuTencent", true);
        } catch (Exception e) {
            return true;
        }
    }

    /** 朴素 GET（不经过 openStream 的 DoH/SSL 分支），返回文本。 */
    private static String fetchTextPlain(String url, int timeout, String referer) {
        HttpURLConnection c = null;
        try {
            url = idnUrl(url);
            c = (HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            if (referer != null) c.setRequestProperty("Referer", referer);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 8 * 1024 * 1024) break;
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 通用 POST JSON（腾讯搜索用）。 */
    private static String postJson(String url, String json, String referer, int timeout) {
        try {
            HttpURLConnection c = openStream(url, referer, "Mozilla/5.0", true);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null) c.setRequestProperty("Referer", referer);
            try (OutputStream os = c.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 8 * 1024 * 1024) break;
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从请求里推断对外基址（给 /list 与 m3u8 分片改写生成绝对 url 用）。
     *
     * <p>协议按 X-Forwarded-Proto 判断：容器里 nginx 反代时对外可能是 https，
     * 若这里硬编码 http，播放器会把分片请求发到 https 页面的 http 地址上，
     * 被浏览器当混合内容拦掉。
     */
    private static String baseUrlFor(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null || host.isEmpty()) host = "127.0.0.1:9979";
        String proto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
        if (proto == null || proto.trim().isEmpty()) proto = "http";
        // 飞牛微应用（fnOS）经网关把 /app/meow/... 转到 unix socket，此时 Host 是
        // NAS:5666，真正入口却在 /app/meow 下；不补前缀，m3u8 分片会被改写成站点根
        // 地址（不属于本应用），播放必坏。TCP 直连没有该头，行为不变。
        //
        // ★ 同一层网关还常把端口丢掉（nginx `proxy_set_header Host $host` 只给主机名）。
        // 实测 fnOS 5666：Host=nas.local（无端口）→ 分片被改写成 http://nas.local/app/meow/...
        // → 打到 80 端口变成登录页 302，播放永远起不来。浏览器请求自带的 Origin/Referer
        // 是带端口的，主机名一致时优先用它（只换 authority，路径前缀仍走上面的头）。
        return externalOrigin(ex, host, proto) + forwardedPrefix(ex);
    }

    /** 取请求里更可信的外部源（含端口）；主机名必须与 Host 一致，避免被 Referer 带到别的主机。 */
    private static String externalOrigin(HttpExchange ex, String host, String proto) {
        String fallback = proto.trim().toLowerCase() + "://" + host;
        String want = authorityHost(host);
        if (want.isEmpty()) return fallback;
        String forwarded = ex.getRequestHeaders().getFirst("X-Forwarded-Host");
        if (forwarded != null && forwarded.contains(",")) forwarded = forwarded.split(",", 2)[0].trim();
        // 顺序有讲究：浏览器自带的 Origin/Referer 一定带端口；X-Forwarded-Host
        // 可能和 Host 一样被网关写成无端口，所以只在它们不可用时兜底。
        String[] candidates = {
                ex.getRequestHeaders().getFirst("Origin"),
                ex.getRequestHeaders().getFirst("Referer"),
                forwarded
        };
        for (String raw : candidates) {
            if (raw == null) continue;
            String v = raw.trim();
            if (v.isEmpty() || "null".equalsIgnoreCase(v)) continue;
            try {
                URI u = new URI(v);
                String scheme = u.getScheme();
                if (scheme == null) continue;
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) continue;
                String h = u.getHost();
                if (h == null || !h.equalsIgnoreCase(want)) continue;
                int port = u.getPort();
                return scheme.toLowerCase() + "://" + h + (port > 0 ? ":" + port : "");
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }

    private static String authorityHost(String authority) {
        try {
            String h = new URI("http://" + authority).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 读 `X-Forwarded-Prefix`。只接受「以 / 开头、无空白 / `..` / `://`」的路径前缀，
     * 其余一律忽略——这个头来自客户端可见的请求头，不校验会变成任意跳转。
     */
    private static String forwardedPrefix(HttpExchange ex) {
        String raw = ex.getRequestHeaders().getFirst("X-Forwarded-Prefix");
        if (raw == null) return "";
        String p = raw.trim();
        if (p.isEmpty() || p.charAt(0) != '/') return "";
        if (p.contains("..") || p.contains("://")) return "";
        for (int i = 0; i < p.length(); i++) {
            if (Character.isWhitespace(p.charAt(i))) return "";
        }
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    /**
     * 豆瓣演职员/评分代理（2026-11-30）。只读、无副作用，失败回 ok:false。
     *
     * <p>上游：frodo 移动端 API（与 jar 内 csp_Douban 同一套），
     * 需要普通浏览器 UA —— 缺 UA 会 418。
     */
    private static void handleDoubanCredits(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String id = q.getOrDefault("id", "").trim();
        String payload = "{\"ok\":false}";
        try {
            if (id.matches("\\d{4,12}")) {
                String url = "https://frodo.douban.com/api/v2/movie/" + id
                        + "?apikey=0ac44ae016490db2204ce0a042db2916";
                /*
                 * 头必须与 jar 内 csp_Douban 一致（2026-11-30 实测）：
                 * frodo 对 Referer/UA 做来源校验，普通浏览器 UA 直接 400
                 * （invalid_request_997）；微信小程序那套头才放行。
                 */
                String body = fetchText(url, 8_000,
                        "https://servicewechat.com/wx2f9b06c1de1ccfca/84/page-frame.html",
                        "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) "
                                + "Chrome/53.0.2785.143 Safari/537.36 MicroMessenger/7.0.9.501 "
                                + "NetType/WIFI MiniProgramEnv/Windows WindowsWechat");
                if (body != null && body.startsWith("{")) {
                    JSONObject d = new JSONObject(body);
                    JSONArray actors = new JSONArray();
                    JSONArray src = d.optJSONArray("actors");
                    if (src != null) {
                        for (int i = 0; i < src.length() && actors.length() < 20; i++) {
                            JSONObject a = src.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "").trim();
                            if (name.isEmpty()) continue;
                            JSONObject av = a.optJSONObject("avatar");
                            String pic = av == null ? "" : av.optString("large",
                                    av.optString("normal", av.optString("small", "")));
                            actors.put(new JSONObject().put("name", name).put("avatar", pic));
                        }
                    }
                    JSONArray directors = new JSONArray();
                    JSONArray ds = d.optJSONArray("directors");
                    if (ds != null) {
                        for (int i = 0; i < ds.length() && directors.length() < 10; i++) {
                            JSONObject a = ds.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "").trim();
                            if (!name.isEmpty()) directors.put(name);
                        }
                    }
                    String rating = "";
                    JSONObject rt = d.optJSONObject("rating");
                    if (rt != null) rating = rt.optString("value", "");
                    /*
                     * 顺带把「类型 / 片长 / 语言」也带回去（2026-11-30）：
                     * 这些是大厂详情页元信息行的标准项，而 CatVod 契约里
                     * 没有对应字段；豆瓣上游同一次请求就有，不额外打接口。
                     */
                    String duration = "";
                    JSONArray durs = d.optJSONArray("durations");
                    if (durs != null && durs.length() > 0) duration = durs.optString(0, "").trim();
                    String language = "";
                    JSONArray langs = d.optJSONArray("languages");
                    if (langs != null && langs.length() > 0) language = langs.optString(0, "").trim();
                    StringBuilder genreSb = new StringBuilder();
                    JSONArray genres = d.optJSONArray("genres");
                    if (genres != null) {
                        for (int i = 0; i < genres.length() && i < 3; i++) {
                            String g = genres.optString(i, "").trim();
                            if (g.isEmpty()) continue;
                            if (genreSb.length() > 0) genreSb.append(" / ");
                            genreSb.append(g);
                        }
                    }
                    payload = new JSONObject()
                            .put("ok", actors.length() > 0 || directors.length() > 0)
                            .put("actors", actors)
                            .put("directors", directors)
                            .put("rating", rating)
                            .put("duration", duration)
                            .put("language", language)
                            .put("genre", genreSb.toString())
                            .toString();
                }
            }
        } catch (Exception ignore) {
            /* 上游结构变化/限流都走空结构，前端不显示这一块 */
        }
        sendJson(ex, 200, payload);
    }

    private static void handleDanmaku(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String name = q.getOrDefault("name", "");
        String episode = q.getOrDefault("episode", "1");
        // 优先用 spider 自带的精确弹幕地址（如 BiliGuard 的 B 站 ?oid=...），
        // 直取失败/为空且带了片名时再回退按片名搜索链。
        String direct = q.getOrDefault("url", "").trim();
        if (!direct.isEmpty()) {
            handleDanmakuDirect(ex, q, direct, name, episode);
            return;
        }
        if (name.isEmpty()) {
            sendText(ex, 200, EMPTY_DANMAKU_XML, "text/xml; charset=utf-8");
            return;
        }
        String clean = cleanName(name);
        int epNo;
        try {
            epNo = parseEpisodeNo(episode);
        } catch (Exception e) {
            epNo = 1;
        }

        // 统一走多源优先级链（iqiyi → danmu_api → 联盟），带 TTL 缓存。
        // 顺序见 DANMAKU_PRIORITY；14 秒的旧串行路径已改为分片并行，命中缓存 ~0ms。
        // fresh=1：客户端 12 秒后台补全检查用，跳过缓存强制重抓一次。
        boolean fresh = "1".equals(q.getOrDefault("fresh", ""));
        // 上一集手选过平台 → 这一集优先同平台（前端 dmManualSource 透传）
        String prefer = q.getOrDefault("prefer", "").trim();
        /*
         * 年份（可选）：同名不同年的剧靠它区分（三体 2022 动画 / 2023 剧版、
         * 凡人修仙传 2020 动漫 / 2025 真人剧）。来源两处：
         *   1) 前端从详情页 vod_year 透传的 {@code year}
         *   2) 片名自带 `(2023)` —— cleanName 会剥掉括号，所以从未清洗的 name 里补
         * 只作为打分依据，**不进缓存键**：未知（0）时该维度不生效，行为与以前一致。
         */
        int year = parseIntSafe(q.getOrDefault("year", "").trim(), 0);
        if (year <= 0) year = parseYearOf(name);
        /*
         * 上/中下分段：episode 参数是**原始集名**（"第3期 下"），分段就藏在里面。
         * 前端 proxyDanmaku 传的是 epName（播放列表里的集名），所以这里一定拿得到；
         * 解不出（普通剧集名）就是空串，链路行为与旧版一致（2026-11-29）。
         */
        String dmPart = parseEpisodePart(episode);
        String[] src = new String[1];
        String xml = fetchDanmakuAuto(clean, epNo, src, fresh, prefer, year, dmPart);
        String from = src[0] == null ? "unknown" : src[0];

        /*
         * ★ 主播放路径显式声明"这一集正在播"，配额淘汰时必须跳过它。
         *
         * 为什么放在这里而不是只靠写盘：预取也会写盘，两条路都会走
         * danmakuDiskPut，从写入侧分不出"用户在看"还是"顺手提前抓"。
         * 只有这个 handler 是播放器真正来取弹幕的入口。
         */
        if (!clean.isEmpty()) core.VideoCache.touchDanmaku("dm|" + clean + "|" + epNo);

        if (xml.isEmpty()) {
            System.err.println("[danmaku] all sources failed: " + clean + " ep" + epNo
                    + " hosts=" + Arrays.toString(danmakuHosts()));
            xml = EMPTY_DANMAKU_XML;
        }
        // 来源与空态都以响应头下发。
        // 为什么不塞进 XML：XML 是给人吃的格式（播放器 DOMParser），
        // 加自定义节点会破坏 `<i><d/></i>` 的约定；
        // 而响应头对播放器透明，前端却能在 fetch 后读到。
        ex.getResponseHeaders().set("X-Danmaku-Source", from);
        ex.getResponseHeaders().set("X-Danmaku-Count", String.valueOf(countTags(xml)));
        /*
         * 触发本次抓取用到的参数，原样回给前端（2026-11-29 用户要求：
         * 「补充弹幕来源、触发弹幕搜索所用的参数，便于定位弹幕对齐问题」）。
         *
         * 为什么走响应头而不是新增接口：播放器已经在这一条响应里拿到了
         * 来源/条数/空态，诊断信息跟着同一份数据走，不存在"面板读的和
         * 播放的不是同一次抓取"这种错位。头值必须是 ISO-8859-1，
         * 片名与分段都是中文，统一 URL 编码后交给前端 decode。
         */
        ex.getResponseHeaders().set("X-Danmaku-Params",
                "q=" + urlEnc(clean) + "&ep=" + epNo
                        + "&part=" + urlEnc(dmPart)
                        + "&year=" + year
                        + "&prefer=" + urlEnc(prefer)
                        + "&fresh=" + (fresh ? 1 : 0));
        // 触顶截断时告诉前端"真实总数"（前端据此把数字显示成 60000+）
        Integer trueTotal = DANMAKU_TOTAL.remove(clean + "|" + epNo);
        if (trueTotal != null && trueTotal > countTags(xml)) {
            ex.getResponseHeaders().set("X-Danmaku-Total", String.valueOf(trueTotal));
        }
        if (xml.isEmpty() || EMPTY_DANMAKU_XML.equals(xml)) {
            ex.getResponseHeaders().set("X-Danmaku-Empty", "1");
            // 自动标题搜索链全部空 = 抓取/匹配失败（不是“源站明确表示无弹幕”），
            // 前端据此进入 30 秒重试，而不是直接判定本集暂无弹幕。
            ex.getResponseHeaders().set("X-Danmaku-Empty-Kind", "failed");
            ex.getResponseHeaders().set("X-Danmaku-Reason", "all-sources-empty");
        }
        sendText(ex, 200, xml, "text/xml; charset=utf-8");
        return;
    }

    /**
     * 直取分支：优先使用 spider 自带的精确弹幕地址（例如 BiliGuard 的 B 站 ?oid=），
     * 并补齐缓存 / 响应头 / 空态标记；直取失败且带了片名时回退标题搜索链。
     */
    private static void handleDanmakuDirect(
            HttpExchange ex, Map<String, String> q, String direct,
            String name, String episode) throws IOException {
        String viaRaw = q.getOrDefault("via", "").trim().toLowerCase(java.util.Locale.ROOT);
        String via = "spider".equals(viaRaw) ? "spider" : "direct";
        String self = extractSelfDanmakuId(direct);
        if (self != null) {
            String xml = loadDanmakuById(self);
            String raw = xml == null ? "" : xml.trim();
            boolean hasData = countTags(raw) > 0;
            boolean validEmpty = !hasData && !raw.isEmpty();
            sendDanmakuXml(ex, xml, via, "via=" + via + "&self=1",
                    hasData ? "" : (validEmpty ? "no-data" : "failed"),
                    hasData ? "" : (validEmpty ? "source-empty" : "self-load-failed"));
            return;
        }
        boolean fresh = "1".equals(q.getOrDefault("fresh", ""));
        String xml = "";
        String source = via;
        String referer = safeDmHeaderParam(q.get("referer"));
        String ua = safeDmHeaderParam(q.get("ua"));
        String params = "via=" + via + "&direct=1";
        final String clean = name.isEmpty() ? "" : cleanName(name);
        int yearRaw = parseIntSafe(q.getOrDefault("year", "").trim(), 0);
        if (yearRaw <= 0 && !name.isEmpty()) yearRaw = parseYearOf(name);
        final int year = yearRaw;
        int epRaw;
        try {
            epRaw = parseEpisodeNo(episode);
        } catch (Exception e) {
            epRaw = 1;
        }
        final int epNo = epRaw;
        final String part = parseEpisodePart(episode);
        // 沿用用户在上一集手选的平台偏好（腾讯/爱奇艺），直取失败回退时不能丢。
        final String prefer = q.getOrDefault("prefer", "").trim();
        final boolean directHttp = direct.startsWith("http://") || direct.startsWith("https://");
        /*
         * 直取失败回退标题搜索原来串行：直取最坏等 10 秒，失败后才开始
         * 6–12 秒的标题搜索 → 用户十几秒没弹幕。
         * 现在直取超时缩短到 4 秒；超过 1.5 秒还没回来且带了片名时，后台
         * 并行起标题搜索（hedge），直取一旦成功/合法空仍以直取结果为准，
         * 只有直取失败才消费并行结果。
         */
        final java.util.concurrent.atomic.AtomicBoolean directDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean hedgeStarted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch hedgeDone =
                new java.util.concurrent.CountDownLatch(1);
        final String[] hedgeXml = new String[1];
        final String[] hedgeSrc = new String[1];
        final boolean canHedge = directHttp && !clean.isEmpty();
        if (canHedge) {
            Thread hedge = new Thread(() -> {
                try {
                    Thread.sleep(DANMAKU_DIRECT_HEDGE_DELAY_MS);
                    if (directDone.get()) return;
                    hedgeStarted.set(true);
                    String[] src = new String[1];
                    hedgeXml[0] = fetchDanmakuAuto(clean, epNo, src, false, prefer, year, part);
                    hedgeSrc[0] = src[0];
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable ignored) {
                    // 预判回退失败不影响直取主路径
                } finally {
                    hedgeDone.countDown();
                }
            }, "danmaku-direct-hedge");
            hedge.setDaemon(true);
            hedge.start();
        }
        if (directHttp) {
            String[] src = new String[1];
            xml = fetchDanmakuDirectCached(direct, via, fresh, referer, ua, src);
            directDone.set(true);
            source = src[0] == null ? "none" : src[0];
            try {
                params += "&host=" + urlEnc(new java.net.URL(direct).getHost());
            } catch (Throwable ignored) {
            }
        } else {
            directDone.set(true);
        }
        boolean fallbackUsed = false;
        if (xml.isEmpty() && !clean.isEmpty()) {
            fallbackUsed = true;
            if (hedgeStarted.get()) {
                try {
                    hedgeDone.await(DANMAKU_DIRECT_HEDGE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (hedgeXml[0] != null) xml = hedgeXml[0];
                source = hedgeSrc[0] == null || hedgeSrc[0].isEmpty() ? "none" : hedgeSrc[0];
            } else {
                // 直取快速失败（<1.5s）或本身不是 http：不用等 hedge 延迟，立即走标题链
                String[] src = new String[1];
                xml = fetchDanmakuAuto(clean, epNo, src, false, prefer, year, part);
                source = src[0] == null ? "none" : src[0];
            }
            params += "&fallback=1&q=" + urlEnc(clean) + "&ep=" + epNo;
            if (!part.isEmpty()) params += "&part=" + urlEnc(part);
            if (year > 0) params += "&year=" + year;
            if (!prefer.isEmpty()) params += "&prefer=" + urlEnc(prefer);
        }
        String rawOut = xml == null ? "" : xml.trim();
        boolean hasData = countTags(rawOut) > 0;
        // 合法空 XML（源站明确返回 <i></i>）≠ 抓取失败：前者直接展示“暂无弹幕”，
        // 后者才进入 30 秒重试；原因随响应头给诊断面板。
        boolean validEmpty = !hasData && !rawOut.isEmpty();
        sendDanmakuXml(ex, xml, source, params,
                hasData ? "" : (validEmpty ? "no-data" : "failed"),
                hasData ? "" : (validEmpty ? "source-empty"
                        : (fallbackUsed ? "fallback-no-match" : "direct-failed")));
    }

    private static String safeDmHeaderParam(String raw) {
        if (raw == null) return "";
        String v = raw.trim();
        if (v.isEmpty() || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) return "";
        return v.length() > 512 ? v.substring(0, 512) : v;
    }

    private static final int DANMAKU_DIRECT_TIMEOUT_MS = 4_000;
    private static final long DANMAKU_DIRECT_HEDGE_DELAY_MS = 1_500L;
    private static final long DANMAKU_DIRECT_HEDGE_WAIT_MS = 9_000L;

    private static final String BILI_DANMAKU_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36";

    private static String fetchSpiderDanmakuXml(String url, String referer, String ua) {
        String low = url.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("bilibili.com")) {
            if (referer.isEmpty()) referer = "https://www.bilibili.com";
            if (ua.isEmpty() || "Mozilla/5.0".equals(ua)) ua = BILI_DANMAKU_UA;
        } else if (ua.isEmpty()) {
            ua = "Mozilla/5.0";
        }
        String body = fetchText(url, DANMAKU_DIRECT_TIMEOUT_MS, referer.isEmpty() ? null : referer, ua);
        if (body == null) return "";
        String t = body.trim();
        if (!t.contains("<i") || !t.contains("</i>")) return "";
        // 合法 XML 但 0 条弹幕也要原样返回（区别于网络/解析失败）：
        // 这样直取分支不会误触发标题搜索，避免把别的剧的同名集弹幕串进来。
        return t;
    }

    private static String fetchDanmakuDirectCached(
            String url, String srcTag, boolean fresh, String referer, String ua, String[] sourceOut) {
        String cacheKey = "dmu|" + md5Hex(url);
        if (!fresh) {
            String cached = DANMAKU_CACHE.get(cacheKey);
            if (cached != null) {
                if (!cached.isEmpty()) danmakuDiskPut(cacheKey, cached);
                if (sourceOut != null) sourceOut[0] = cached.isEmpty() ? "none" : cachedSource(cacheKey);
                return cached;
            }
            String onDisk = danmakuDiskGet(cacheKey);
            if (onDisk != null) {
                DANMAKU_CACHE.put(cacheKey, onDisk, 30 * 60_000L);
                DANMAKU_SRC_CACHE.put(cacheKey, "disk", 30 * 60_000L);
                if (sourceOut != null) sourceOut[0] = "disk";
                return onDisk;
            }
            boolean registered = DANMAKU_INFLIGHT.add(cacheKey);
            if (!registered) {
                for (int i = 0; i < 20; i++) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    String now = DANMAKU_CACHE.get(cacheKey);
                    if (now != null) {
                        if (sourceOut != null) sourceOut[0] = now.isEmpty() ? "none" : cachedSource(cacheKey);
                        return now;
                    }
                    if (!DANMAKU_INFLIGHT.contains(cacheKey)) break;
                }
            } else {
                try {
                    return fetchDanmakuDirectStore(cacheKey, srcTag, url, referer, ua, sourceOut);
                } finally {
                    DANMAKU_INFLIGHT.remove(cacheKey);
                }
            }
        }
        return fetchDanmakuDirectStore(cacheKey, srcTag, url, referer, ua, sourceOut);
    }

    private static String fetchDanmakuDirectStore(
            String cacheKey, String srcTag, String url, String referer, String ua, String[] sourceOut) {
        String xml = fetchSpiderDanmakuXml(url, referer, ua);
        if (!xml.isEmpty()) {
            boolean hasData = countTags(xml) > 0;
            DANMAKU_CACHE.put(cacheKey, xml, hasData ? 30 * 60_000L : 30_000L);
            DANMAKU_SRC_CACHE.put(cacheKey, srcTag, hasData ? 30 * 60_000L : 30_000L);
            if (hasData) danmakuDiskPut(cacheKey, xml);
            if (sourceOut != null) sourceOut[0] = srcTag;
            return xml;
        }
        if (!Boolean.TRUE.equals(DM_NO_NEGATIVE_CACHE.get())) {
            DANMAKU_CACHE.put(cacheKey, "", 30_000L);
        }
        if (sourceOut != null) sourceOut[0] = "none";
        return "";
    }

    private static void sendDanmakuXml(
            HttpExchange ex, String xml, String source, String params) throws IOException {
        sendDanmakuXml(ex, xml, source, params, "", "");
    }

    private static void sendDanmakuXml(
            HttpExchange ex, String xml, String source, String params,
            String emptyKind, String reason) throws IOException {
        String out = xml == null ? "" : xml.trim();
        boolean empty = out.isEmpty() || countTags(out) == 0;
        if (empty) out = EMPTY_DANMAKU_XML;
        ex.getResponseHeaders().set("X-Danmaku-Source", source == null || source.isEmpty() ? "none" : source);
        ex.getResponseHeaders().set("X-Danmaku-Count", String.valueOf(countTags(out)));
        if (params != null && !params.isEmpty()) ex.getResponseHeaders().set("X-Danmaku-Params", params);
        if (empty) {
            ex.getResponseHeaders().set("X-Danmaku-Empty", "1");
            ex.getResponseHeaders().set("X-Danmaku-Empty-Kind",
                    emptyKind == null || emptyKind.isEmpty() ? "failed" : emptyKind);
            if (reason != null && !reason.isEmpty()) {
                ex.getResponseHeaders().set("X-Danmaku-Reason", reason);
            }
        }
        sendText(ex, 200, out, "text/xml; charset=utf-8");
    }

    /** 空弹幕的标准回包。抽成常量：要能被"是不是空"的判断按值比较。 */
    private static final String EMPTY_DANMAKU_XML = "<?xml version=\"1.0\"?><i></i>";

    /**
     * 响应头用的 URL 编码：头值只允许 ISO-8859-1，中文必须转义。
     * 编码失败按空串处理 —— 诊断信息缺失不能影响弹幕本身。
     */
    private static String urlEnc(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 数 `<d ` 出现次数——不解析 XML，仅用于给前端一个总条数（省得它自己数 DOM）。 */
    private static int countTags(String xml) {
        if (xml == null || xml.isEmpty()) return 0;
        int n = 0, i = 0;
        while ((i = xml.indexOf("<d ", i)) >= 0) {
            n++;
            i += 3;
        }
        return n;
    }

    /** 旧的多级降级链（保留作参考，当前不再调用）。 */
    private static void handleDanmakuLegacyChain(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String name = q.getOrDefault("name", "");
        String clean = cleanName(name);
        int epNo = 1;
        String xml = "";

        // 方案 A（肥猫主路径）：弹弹play 三段式协议，带 Referer。
        for (String host : xml.isEmpty() ? danmakuHosts() : new String[0]) {
            String body = fetchDanmakuByProtocol(host, clean, epNo, 0, "");
            if (body != null && body.contains("<d ")) {
                xml = body;
                break;
            }
        }

        // 方案 B（兜底）：聚合站的 /api/v2/fongmi/danmaku 简化接口。
        outer:
        for (int round = 0; xml.isEmpty() && round < 2; round++) {
            for (String host : danmakuHosts()) {
                try {
                    String searchUrl = danmakuUrl(
                            host,
                            URLEncoder.encode(clean, "UTF-8"),
                            String.valueOf(epNo),
                            "xml");
                    String find = fetchText(searchUrl, 12_000, DANMAKU_REFERER);
                    if (find == null || find.isEmpty()) continue;
                    if (find.contains("<d ")) {
                        xml = find;
                        break outer;
                    }
                    if (!find.trim().startsWith("[")) continue;
                    JSONArray arr = new JSONArray(find);
                    // 一次搜索可能返回多个候选，逐个试
                    for (int i = 0; i < Math.min(arr.length(), 5); i++) {
                        String target = arr.optJSONObject(i).optString("url", "");
                        if (target.isEmpty()) continue;
                        String body = fetchText(target, 15_000, DANMAKU_REFERER);
                        if (body != null && body.contains("<d ")) {
                            xml = body;
                            break outer;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (xml.isEmpty()) {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (xml.isEmpty()) {
            System.err.println("[danmaku] ALL sources failed for: " + clean + " ep" + epNo
                    + " hosts=" + Arrays.toString(danmakuHosts()));
            xml = "<?xml version=\"1.0\"?><i></i>";
        } else {
            System.err.println("[danmaku] ok: " + clean + " ep" + epNo + " -> "
                    + xml.length() + "B, d-count=" + countOccurrences(xml, "<d "));
        }
        sendText(ex, 200, xml, "text/xml; charset=utf-8");
    }

    private static int countOccurrences(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    /**
     * 从剧集名里提取集号。
     *
     * <p><b>不能直接 {@code replaceAll("[^0-9]","")}</b>：剧集名常带年份/季数，
     * 「2026 第5集」会被拼成 20265，后端去找第 20265 集 → 搜不到 → 回退到第 1 集，
     * 表现是"弹幕和画面对不上"（实测踩过）。
     *
     * <p>优先取「第N集/话/期」里的 N；其次取末尾的纯数字；都没有才退回整串数字。
     */
    static int parseEpisodeNo(String episode) {
        if (episode == null || episode.trim().isEmpty()) return 1;
        String s = episode.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d{1,4})\\s*[集话話期]").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        m = java.util.regex.Pattern.compile("(?i)(?:\\d{1,2}|^|[\\s._-])E(?:P)?\\s*(\\d{1,4})\\b").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        m = java.util.regex.Pattern.compile("(\\d{1,4})\\s*$").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        String digits = s.replaceAll("[^0-9]", "");
        if (digits.length() > 4) digits = digits.substring(digits.length() - 2);
        return Math.max(1, parseIntSafe(digits, 1));
    }

    private static String cleanName(String s) {
        /*
         * 复合串兜底（2026-11-27）：有的源把整条 item 编码进片名，
         * 形如 `576064$$$两京十五日$$$https://img.shangesheng.com/...webp$$$0`。
         * 直接拿去搜索必然 0 结果 —— 实测同一部片用干净片名的入口一次命中
         * （iqiyi 784996B），用脏片名的入口 4 次全灭。
         * 这里按 `$$$` 拆开，取第一段"像片名"的：跳过纯数字、跳过 URL。
         */
        if (s.contains("$$$")) {
            for (String part : s.split("\\$\\$\\$", -1)) {
                String t = part.trim();
                if (t.isEmpty() || t.matches("\\d+") || t.startsWith("http")) continue;
                s = t;
                break;
            }
        }
        /*
         * 第二种脏形态（2026-11-27 实测）：搜索结果标题把**集数范围和副标题**
         * 也塞进 vod_name —— `【我的有罪之人】 第1-12集 未删减 reaction`。
         * 整串去搜索必然 0 结果（线上日志原样打出过这句，同一部片的一集
         * 连续 4 次 all sources failed）。
         * 规则：从「第N集 / 第N-M集 / 全N集 / 更新至N集」处**截断**，
         * 再把【】[]包装剥掉（只剥符号，不动内容）。
         * 片名本身带这种集数标记的极少，正则限定得比较死，误伤概率低。
         */
        java.util.regex.Matcher epMark = java.util.regex.Pattern
                .compile("第\\s*\\d+(?:\\s*-\\s*\\d+)?\\s*集|全\\s*\\d+\\s*集|更新至\\s*\\d+\\s*集")
                .matcher(s);
        if (epMark.find() && epMark.start() > 0) s = s.substring(0, epMark.start());
        s = s.replaceAll("[【】\\[\\]]", "").trim();
        // 不要用 `[（(].*?[）)]`：无括号时它会匹配空串，把整个片名吞掉。
        String r = s
                .replaceAll("[\\(（]\\s*(?:19|20)\\d{2}\\s*[\\)）]", "")
                .replaceAll("第\\s*\\d+\\s*季", "")
                .replaceAll("[\\(（][^\\)）]{0,20}[\\)）]", "")
                .trim();
        /*
         * 空格归一（2026-11-16）：不同源把同一部片写成「庆余年 第二季」/
         * 「庆余年·第二季」/「庆余年第二季」，缓存 key 因此分成三份、各抓一遍
         * （内容完全一样）。这里只删**中文语境**的空格与常见连接符。
         *
         * ★ 英文单词之间的空格必须保留：「The Last of Us」删成
         *   「TheLastofUs」会让腾讯/爱奇艺的片名搜索直接搜不到。
         */
        r = r.replaceAll("[\\u3000·・:：_/\\\\|]+", "")
                .replaceAll("(?<=[^A-Za-z0-9])[ \\t]+|[ \\t]+(?=[^A-Za-z0-9])", "");
        return r.isEmpty() ? s.trim() : r;
    }

    private static String fetchText(String url, int timeout) {
        return fetchText(url, timeout, null);
    }

    /**
     * 带 Referer 的抓取。
     *
     * 弹幕源的鉴别只在 referer 上：肥猫 merge/P/m.java 里 m.h() 固定带
     * `Referer: https://www.iqiyi.com/`，不带就会被当成爬虫挡掉。
     *
     * 连接走 openStream() 而不是直接 openConnection()：本机挂 TUN 代理时，
     * 系统 DNS 会把弹幕站解析成 198.18.x.x 的 fake-ip，curl/HttpURLConnection
     * 连这个地址只会超时——这是"弹幕全挂"的真正原因，和源站是否存活无关。
     * openStream 用 DoH 拿真实 IP，再用 Host 头回指域名。
     */
    private static String fetchText(String url, int timeout, String referer) {
        return fetchText(url, timeout, referer, "Mozilla/5.0");
    }

    /**
     * 带 Referer <b>和自定义 UA</b> 的抓取。
     *
     * <p>为什么需要单独一个 UA 参数：360 看的站内搜索对 UA 极敏感 ——
     * 传默认的 {@code "Mozilla/5.0"} 会返回 {@code rows: []}（HTTP 200、
     * 结构正常，只是没数据），必须用桌面 Chrome 的完整 UA 才有结果。
     * 这类"静默空结果"最难定位，所以显式留一个入口。
     */
    /**
     * fetchText 的结果：文本 + "连接层是否失败"。
     *
     * <p>为什么要这个标记：配置抓取会对同一地址换 UA 重试（少数站只认浏览器 UA）。
     * 但**超时 / DNS / TLS 全挂**属于连接层失败，换 UA 只会再等一轮超时
     * （2026-12-09：4 候选 × 2 UA × 15s = 120s，正好撞前端超时）。
     * HTTP 4xx 才是"UA 被挡"的信号，那种才值得换 UA 重试。
     */
    private static final class FetchOut {
        final String text;
        final boolean netFail;

        FetchOut(String text, boolean netFail) {
            this.text = text;
            this.netFail = netFail;
        }
    }

    private static String fetchText(String url, int timeout, String referer, String ua) {
        return fetchTextOut(url, timeout, referer, ua).text;
    }

    /** 同协议 3xx 由 HttpURLConnection 自己跟；这里只兜手动跟跳转的上限。 */
    private static final int MAX_REDIRECT_HOPS = 10;

    /**
     * 把 3xx 的 Location 解析成下一跳的绝对地址（相对路径 / 协议相对都接）。
     * 解析不了或协议不是 http(s) 返回 null。
     */
    private static String resolveRedirect(String base, String loc) {
        try {
            if (loc == null) return null;
            String l = loc.trim();
            if (l.isEmpty()) return null;
            l = l.replace(" ", "%20");
            java.net.URL next = new java.net.URL(new java.net.URL(idnUrl(base)), l);
            String p = next.getProtocol();
            if (!"http".equalsIgnoreCase(p) && !"https".equalsIgnoreCase(p)) return null;
            return idnUrl(next.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private static FetchOut fetchTextOut(String url, int timeout, String referer, String ua) {
        String cur = idnUrl(url);
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            if (cur == null || !seen.add(cur)) break;
            try {
                // 强制 DoH：弹幕站被系统 DNS 解析成 TUN 的 fake-ip（198.18.x.x）时
                // 直连必然超时，与源的存活状态无关。这里不看 safeDns 开关。
                HttpURLConnection c = openStream(cur, referer, ua, true);
                c.setConnectTimeout(timeout);
                c.setReadTimeout(timeout);
                c.setRequestProperty("User-Agent", ua);
                c.setRequestProperty("Accept", "*/*");
                c.setRequestProperty("Accept-Encoding", "gzip, deflate");
                if (referer != null) c.setRequestProperty("Referer", referer);
                int code;
                try {
                    code = c.getResponseCode();
                } catch (javax.net.ssl.SSLException sslErr) {
                    /*
                     * ★ DoH 直连节点的证书链老 Android 构建不出来时
                     * （Let's Encrypt 新根 YR2 → Root YR → 跨签名 X1），
                     * 握手阶段直接抛异常 —— 此时一个字节都没读到，回退最安全。
                     *
                     * 退回域名直连再试一次：让系统 DNS / 代理 / fake-ip 参与进来，
                     * 常常是另一个节点、TLS 正常（实测 2026-11-28，XGIMI Android 9：
                     * safeDns 直连 25 个 IP 全 Handshake failed，系统 DNS 走代理
                     * 同一个地址立刻 200）。超时不回退 —— 那多半是节点真挂了。
                     */
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                    HttpURLConnection fb = (HttpURLConnection) new URL(cur).openConnection();
                    fb.setConnectTimeout(timeout);
                    fb.setReadTimeout(timeout);
                    fb.setRequestProperty("User-Agent", ua);
                    fb.setRequestProperty("Accept", "*/*");
                    fb.setRequestProperty("Accept-Encoding", "gzip, deflate");
                    if (referer != null) fb.setRequestProperty("Referer", referer);
                    c = fb;
                    code = c.getResponseCode();
                }
                /*
                 * ★ 3xx 自己跟，包括跨协议（http→https）。
                 *
                 * JDK 的 HttpURLConnection 不跟「协议变化」的跳转（http→https 直接
                 * 当最终响应返回），而它的 301 正文是 `<html><head><title>301 Moved
                 * Permanently</title>...`。以前把这段 HTML 当配置内容读出来 →
                 * "not a JSON config: Value <html> of type java.lang.String cannot
                 * be converted to JSONObject"（2026-12-16 实测：肥猫 http://肥猫.net
                 * 301 到 https://xn--z7x900a.net/，hub 多仓里的「肥猫单仓 / 肥猫多仓」
                 * 整仓识别失败）。
                 * 新地址重新走 openStream：跳转后的 host 一样有 DoH / SNI / 代理。
                 */
                if (code == 300 || code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    String next = resolveRedirect(cur, loc);
                    if (next == null) {
                        System.out.println("[fetch] redirect without usable location: " + cur
                                + " (code " + code + ", location=" + loc + ")");
                        return new FetchOut(null, false);
                    }
                    System.out.println("[fetch] redirect " + code + ": " + cur + " -> " + next);
                    cur = next;
                    continue;
                }
                if (code >= 300) {
                    c.disconnect();
                    // HTTP 错误不是连接层失败：换 UA 有可能拿到 200（UA 分流站点）
                    return new FetchOut(null, false);
                }
                InputStream in = c.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                in.close();
                String enc = c.getContentEncoding();
                c.disconnect();
                byte[] body = out.toByteArray();
                try {
                    body = decodeHttpBody(body, enc);
                } catch (Exception decodeErr) {
                    // 解压失败且没有编码声明时保留原文；声明了编码却解不开说明内容坏了
                    if (enc != null && !enc.trim().isEmpty()) throw decodeErr;
                }
                return new FetchOut(new String(body, StandardCharsets.UTF_8), false);
            } catch (Exception e) {
                System.out.println("[fetch] " + cur + " -> " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
                return new FetchOut(null, true);
            }
        }
        System.out.println("[fetch] too many redirects: " + url);
        return new FetchOut(null, false);
    }

    private static byte[] readHttpStream(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) != -1) bos.write(b, 0, n);
        return bos.toByteArray();
    }

    /** 解码 HTTP Content-Encoding（gzip / deflate）；与 OkHttp/Fongmi 的透明解压对齐。 */
    private static byte[] decodeHttpBody(byte[] data, String encoding) throws Exception {
        if (data == null || data.length == 0 || encoding == null) return data;
        String e = encoding.trim().toLowerCase(java.util.Locale.ROOT);
        if (e.contains("gzip")) {
            try (java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(
                    new java.io.ByteArrayInputStream(data))) {
                return readHttpStream(gz);
            }
        }
        if (e.contains("deflate")) {
            try (java.util.zip.InflaterInputStream z = new java.util.zip.InflaterInputStream(
                    new java.io.ByteArrayInputStream(data))) {
                return readHttpStream(z);
            } catch (Exception zerr) {
                try (java.util.zip.InflaterInputStream raw = new java.util.zip.InflaterInputStream(
                        new java.io.ByteArrayInputStream(data), new java.util.zip.Inflater(true))) {
                    return readHttpStream(raw);
                }
            }
        }
        return data;
    }

    // ------------------------------------------------------------ GitHub 加速（配置导入）

    /** 请求体里的 proxies 数组（只接受 https、最多 8 个）。 */
    private static List<String> proxiesFromBody(JSONObject in) {
        List<String> out = new ArrayList<>();
        JSONArray arr = in == null ? null : in.optJSONArray("proxies");
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 8; i++) {
            String s = arr.optString(i, "").trim();
            if (s.startsWith("https://") && s.indexOf(' ') < 0) out.add(s);
        }
        return out;
    }

    /** 只有公开 GitHub 文件地址才挂代理；api.github.com（token 路径）不挂。 */
    private static boolean isConfigAccelHost(String url) {
        try {
            String host = new URL(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase();
            if ("raw.githubusercontent.com".equals(host)
                    || "gist.githubusercontent.com".equals(host)) return true;
            if ("github.com".equals(host)) {
                return url.contains("/releases/download/") || url.contains("/releases/latest/download/");
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String applyProxyPrefix(String prefix, String url) {
        String p = prefix == null ? "" : prefix.trim();
        if (!p.startsWith("https://") || p.indexOf(' ') >= 0) return null;
        if (p.contains("{url}")) return p.replace("{url}", url);
        return p.endsWith("/") ? p + url : p + "/" + url;
    }

    /**
     * 配置导入的抓取：GitHub 公开 host 先直连，失败按 proxies 依次换。
     * 仍然走 fetchText/openStream（强制 DoH），不另造一套 HTTP 客户端。
     */
    /**
     * 配置抓取：先按 OkHttp/APK 客户端 UA 请求，再解 2423/图片伪装。
     *
     * <p>肥猫这类接口按 UA 分流：浏览器 UA 返回 HTML 首页，OkHttp UA 才返回
     * `2423...` 的 Hex+AES 配置（Fongmi 的 Decoder 就是这么做的）。只带
     * `Mozilla/5.0` 会永远导入失败，且报错看起来像“网页不是 JSON”。
     */
    private static String fetchConfigText(String url, int timeout) {
        FetchOut t = fetchTextOut(url, timeout, null, "okhttp/3.12.0");
        String tt = decodeConfigText(t.text);
        if (looksLikeJson(tt)) return tt;
        /*
         * 连接层失败（超时 / DNS / TLS）换 UA 不会改变结果，直接返回，
         * 省掉一轮 15 秒 —— 4 候选 × 2 UA = 120 秒就是这么叠出来的
         * （2026-12-09 真机：正好撞上前端 120s 超时 → Broken pipe）。
         * HTTP 4xx 才可能是"APK UA 被挡"，那种继续换浏览器 UA 试。
         */
        if (t.netFail) return tt;
        // 少数站反过来：APK UA 被挡，浏览器 UA 才给 JSON/普通配置。各试一次。
        FetchOut b = fetchTextOut(url, timeout, null, "Mozilla/5.0");
        String bb = decodeConfigText(b.text);
        if (looksLikeJson(bb)) return bb;
        return tt != null && !tt.trim().isEmpty() ? tt : bb;
    }

    private static boolean looksLikeJson(String s) {
        return core.ConfigText.looksJson(s);
    }

    private static String decodeConfigText(String raw) {
        return core.ConfigText.decode(raw);
    }

    private static String fetchTextAccel(String url, int timeout, List<String> proxies) {
        if (proxies == null || proxies.isEmpty() || !isConfigAccelHost(url)) {
            return fetchConfigText(url, timeout);
        }
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<>();
        cands.add(url);
        for (String p : proxies) {
            String u = applyProxyPrefix(p, url);
            if (u != null) cands.add(u);
        }
        String last = "";
        for (String u : cands) {
            String t = fetchConfigText(u, timeout);
            if (t != null && !t.trim().isEmpty()) {
                if (!u.equals(url)) System.out.println("[config] accel hit: " + u);
                return t;
            }
            last = u;
        }
        System.out.println("[config] all candidates failed: " + url + " (last " + last + ")");
        return null;
    }

    /**
     * 拉一份配置正文，返回 {@code {正文, 实际生效的地址}}；正文为 null 表示连接层失败。
     *
     * <p>内容像网页（HTML）且地址没有路径时，自动补一次 {@code /tv} 重试——
     * 肥猫这类站把首页做成网页、配置放在 {@code /tv}。
     * 以前只有「导入第一层」有这个兜底，多仓第二层（切仓 / 多仓里的子仓）、
     * 多仓探测、检查更新都只 fetchTextAccel 一次，遇到 HTML 就报
     * 「不是 JSON（可能是加密/二进制内容）」，把像肥猫这样 301 到首页的仓
     * 认成坏仓（2026-12-16 实测：肥猫单仓 / 肥猫多仓）。统一走这里。
     */
    private static String[] fetchConfigSmart(String url, List<String> proxies) {
        String raw = fetchTextAccel(url, IMPORT_TIMEOUT_MS, proxies);
        String eff = url;
        if (looksLikeHtml(raw)) {
            String alt = appendTvPath(url);
            if (!alt.equals(url)) {
                String retry = fetchTextAccel(alt, IMPORT_TIMEOUT_MS, proxies);
                if (retry != null && !retry.trim().isEmpty() && !looksLikeHtml(retry)) {
                    System.out.println("[config] html at " + url + ", retry with " + alt);
                    raw = retry;
                    eff = alt;
                }
            }
        }
        return new String[]{raw, eff};
    }

    /** 弹幕请求统一用的 Referer（肥猫实测值） */
    private static final String DANMAKU_REFERER = "https://www.iqiyi.com/";

    /** 爱奇艺官方搜刮（肥猫 m.g() 第 2 级降级）。 */
    private static final String IQIYI_REFERER = "https://www.iqiyi.com/";
    private static final String IQIYI_SEARCH =
            "https://search.video.iqiyi.com/o?if=html5&pageNum=1&pos=1&pageSize=10&site=iqiyi&key=";

    /**
     * 腾讯视频搜索（肥猫 {@code merge/p016q/J.k()}）。
     * POST JSON：{"query":"片名","sceneId":21,"platform":"23",...} → data.normalList.itemList[].doc.id
     */
    private static final String TENCENT_SEARCH =
            "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.HttpMobileRecall/MbSearchHttp";
    private static final String TENCENT_REFERER = "https://v.qq.com";

    /** 腾讯视频弹幕：按 video_id 分段拉取（peroid=30 秒一段）。 */
    private static final String TENCENT_DANMU = "https://mfm.video.qq.com/danmu";

    /**
     * 腾讯弹幕的**分片**接口（2026-11-02 实测后改用，替代上面的 {@link #TENCENT_DANMU}）。
     *
     * <p><b>为什么必须换</b>：{@code mfm.video.qq.com/danmu} 的 {@code second}
     * 参数**完全不生效** —— 实测传 0/30/60/120/300 返回的都是同一批 300 条
     * {@code timepoint} 落在 0~29 秒的弹幕（{@code count} 也被服务端锁死 300）。
     * 用它拼出来的 XML 是「3 万条全堆在第 0 秒」，播放时屏幕上糊成一片、
     * 后面 44 分钟一条没有。这正是老代码把腾讯线默认关掉的原因
     * （注释写"timepoint 恒为 0"）。
     *
     * <p>正确姿势（对齐 danmu_api 的 tencent.js）：
     * <pre>
     * GET https://dm.video.qq.com/barrage/base/{vid}
     *   → segment_index: { "0": {segment_name:"t/v1/0/30000"}, "30000": {...}, ... }
     * GET https://dm.video.qq.com/barrage/segment/{vid}/{segment_name}
     *   → barrage_list: [{ content, time_offset, ... }]
     * </pre>
     * 分片按 30 秒切（一集 45 分钟 = 91 片，每片硬顶 600 条）。{@code time_offset}
     * 实测是**整集绝对毫秒**（第 2 片就是 30000..59000），旧注释写的"片内偏移"
     * 是错的 —— 照那个理解去 {@code startMs + off} 会把弹幕往后推一个片长，
     * 时间轴出现 30 秒空窗交替（详见 {@code fetchTencentXml} 里的注释）。
     */
    private static final String TENCENT_SEG_BASE = "https://dm.video.qq.com/barrage/base/";
    private static final String TENCENT_SEG_PART = "https://dm.video.qq.com/barrage/segment/";

    /** 腾讯 float_vinfo2：cid（专辑 id）→ video_ids（每集的 video_id）。 */
    private static final String TENCENT_VINFO =
            "https://node.video.qq.com/x/api/float_vinfo2?cid=";
    /**
     * 正片 channel 白名单（肥猫 m.java 的 `.*,(1|2|3|4|6|15)$`）。
     * 形如 "电视剧,2" / "电影,1" / "综艺,6" / "动漫,4" / "纪录片,15"。
     * 不加这层过滤会把"花絮/解读/预告"当成正片，拿到的是错的 tvId。
     */
    private static final java.util.regex.Pattern IQIYI_CHANNEL =
            java.util.regex.Pattern.compile(".*,(1|2|3|4|6|15)$");
    /**
     * Bullet 分片里的一条弹幕。
     *
     * <p>原来是一条大正则按固定顺序跨字段匹配；现在先按 {@code <bulletInfo>}
     * 切块，再逐字段取 —— 这样 {@code position} 无论排在 content 前还是后都能读到，
     * 不会因为上游改字段顺序就丢弹幕。
     *
     * <p>位置实测：0=滚动、100/108=顶部（含角色）、200/208=底部（含角色）；
     * 转成 B 站约定 1/5/4。
     */
    private static final java.util.regex.Pattern IQIYI_BULLET_BLOCK =
            java.util.regex.Pattern.compile("<bulletInfo>([\\s\\S]*?)</bulletInfo>");
    private static final java.util.regex.Pattern IQIYI_CONTENT_ID =
            java.util.regex.Pattern.compile("<contentId>(\\d+)</contentId>");
    private static final java.util.regex.Pattern IQIYI_SHOW_TIME =
            java.util.regex.Pattern.compile("<showTime>(\\d+)</showTime>");
    private static final java.util.regex.Pattern IQIYI_COLOR =
            java.util.regex.Pattern.compile("<color>([0-9a-fA-F]{6})</color>");
    private static final java.util.regex.Pattern IQIYI_CONTENT =
            java.util.regex.Pattern.compile("<content>(.*?)</content>");
    private static final java.util.regex.Pattern IQIYI_POSITION =
            java.util.regex.Pattern.compile("<position>(\\d+)</position>");

    private static final java.util.regex.Pattern IQIYI_LIKE =
            java.util.regex.Pattern.compile("<likeCount>(\\d+)</likeCount>");
    private static final java.util.regex.Pattern IQIYI_PLUS =
            java.util.regex.Pattern.compile("<plusCount>(\\d+)</plusCount>");
    private static final java.util.regex.Pattern IQIYI_DISS =
            java.util.regex.Pattern.compile("<dissCount>(\\d+)</dissCount>");

    private static String iqiyiField(java.util.regex.Pattern p, String block) {
        java.util.regex.Matcher m = p.matcher(block);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 按弹弹play 协议取一集的弹幕（肥猫 merge/P/m.java 的 m.j() 逻辑）。
     *
     * 之前我们只调 `/api/v2/fongmi/danmaku`，那是聚合站自己的简化接口；
     * 肥猫实际走的是官方三段式：
     *   1. {host}/api/v2/search/anime?keyword=<片名>   -> animes[0].animeId
     *   2. {host}/api/v2/bangumi/<animeId>             -> bangumi.episodes[ep-1].episodeId
     *   3. {host}/api/v2/comment/<episodeId>?format=xml&withRelated=true&chConvert=1
     * 三步都要带 Referer，缺了会 403。
     */
    /**
     * 爱奇艺官方搜刮 —— 肥猫 {@code m.g()} 第 2 级降级的完整复刻。
     *
     * <p>这是目前唯一实测可用的官方入口（联盟三源已 402 / usage_exceeded）。
     * 链路：
     * <pre>
     * 1. https://search.video.iqiyi.com/o?if=html5&pageNum=1&pos=1&pageSize=10&site=iqiyi&key=片名
     *      → data.docinfos[].albumDocInfo
     *      → 按 channel 正则 {@code .*,(1|2|3|4|6|15)$} 过滤（剧/影/综/漫/纪录片等），
     *        能排除花絮、解读、预告这类干扰项
     * 2. 取 videoinfos[ep-1] 的 tvId 与 timeLength（秒）
     * 3. 按每片 300 秒算分片数，并发下载：
     *      https://cmts.iqiyi.com/bullet/{tvId末4取2}/{tvId末2}/{tvId}_300_{n}.z
     *      （注意是 段目录/末2位/完整tvId 三级，少了中间那层会 404）
     * 4. zlib 解压（注意用 wbits=15，即带 zlib 头的标准 zlib，不是 raw deflate）
     * 5. 解析 &lt;bulletInfo&gt; 的 content/showTime，转成 B 站式 XML
     * </pre>
     *
     * @return 成功返回 B 站式 XML；失败返回空串（调用方继续降级）
     */
    private static String fetchIqiyiOfficial(String name, int episode) {
        try {
            // 1) 搜索
            String searchUrl = IQIYI_SEARCH + URLEncoder.encode(name, "UTF-8");
            String body = fetchText(searchUrl, 15_000, IQIYI_REFERER);
            if (body == null || !body.trim().startsWith("{")) {
                System.err.println("[danmaku] iqiyi search bad response: "
                        + (body == null ? "null" : body.length() + "B " + body.substring(0, Math.min(60, body.length()))));
                return "";
            }

            JSONObject docinfos = new JSONObject(body).optJSONObject("data");
            JSONArray docs = docinfos == null ? null : docinfos.optJSONArray("docinfos");
            if (docs == null || docs.length() == 0) {
                System.err.println("[danmaku] iqiyi no docinfos");
                return "";
            }

            // 2) 按 channel 过滤，取第一个正片
            JSONObject album = null;
            StringBuilder chs = new StringBuilder();
            for (int i = 0; i < docs.length(); i++) {
                JSONObject a = docs.optJSONObject(i).optJSONObject("albumDocInfo");
                if (a == null) continue;
                String channel = a.optString("channel", "");
                chs.append('[').append(channel).append(']');
                if (IQIYI_CHANNEL.matcher(channel).matches()) {
                    album = a;
                    break;
                }
            }
            if (album == null) {
                System.err.println("[danmaku] iqiyi no channel match, seen=" + chs);
                return "";
            }

            JSONArray vids = album.optJSONArray("videoinfos");
            if (vids == null || vids.length() == 0) return "";
            if (episode < 1 || episode > vids.length()) {
                System.err.println("[danmaku] iqiyi album has " + vids.length()
                        + " eps, want " + episode + " → skip candidate");
                return "";
            }
            JSONObject vid = vids.optJSONObject(episode - 1);
            if (vid == null) return "";

            String tvId = String.valueOf(vid.optLong("tvId", 0));
            int duration = vid.optInt("timeLength", 0);
            if (tvId.length() < 8 || duration <= 0) return "";

            // 3) 分片并行下载（每片 300 秒）
            return fetchIqiyiBulletXml(tvId, duration);
        } catch (Throwable t) {
            System.err.println("[danmaku] iqiyi official failed: " + t);
            return "";
        }
    }

    /**
     * 下载某个 tvId 的全部 Bullet 分片并拼成 XML。
     *
     * <p><b>并行是关键</b>：42 分钟的剧有 9 个分片，串行下载实测 13.9 秒，
     * 改成 4 线程并发后约 4~5 秒。肥猫在 {@code m.d()} 里用的是 3 线程 + 28 秒超时。
     *
     * @param tvId      爱奇艺视频 id
     * @param durationS 时长（秒）；为 0 时按 1 片处理
     */
    /**
     * 爱奇艺 Bullet 分片地址。
     *
     * <p>路径是三级：{@code 末4取2 / 末2 / 完整tvId_300_N.z}。
     * 少了中间那层会 404。抽出来是因为分片探测（{@link #iqiyiDurationOf}）
     * 和正式下载要拼同一个地址。
     */
    private static String iqiyiBulletUrl(String tvId, int frag) {
        return "https://cmts.iqiyi.com/bullet/"
                + tvId.substring(tvId.length() - 4, tvId.length() - 2) + "/"
                + tvId.substring(tvId.length() - 2) + "/"
                + tvId + "_300_" + frag + ".z";
    }

    private static String fetchIqiyiBulletXml(String tvId, int durationS) {
        String cacheKey = "iq|" + tvId;
        String cached = DANMAKU_CACHE.get(cacheKey);
        if (cached != null) return cached;

        int frags = Math.max(1, (Math.max(durationS, 1) + 299) / 300);

        List<String> raws = new ArrayList<>();
        // 并发数必须小：爱奇艺 CDN 对新建 TLS 连接有限流，实测 4 并发会大面积
        // SSLException(internal_error)。肥猫 m.d() 用的是 3 线程，这里取 2 更稳。
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<String>> fs = new ArrayList<>(frags);
            for (int n = 1; n <= frags; n++) {
                final String u = iqiyiBulletUrl(tvId, n);
                fs.add(pool.submit(() -> fetchBulletWithRetry(u)));
            }
            for (java.util.concurrent.Future<String> f : fs) {
                try {
                    String r = f.get(25, java.util.concurrent.TimeUnit.SECONDS);
                    if (r != null) raws.add(r);
                } catch (Exception ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }

        List<String[]> all = new ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        for (String raw : raws) parseIqiyiBullets(raw, all, seenIds);
        if (all.isEmpty()) {
            System.err.println("[danmaku] iqiyi bullet: 0 items (tvId=" + tvId
                    + " frags=" + frags + " got=" + raws.size() + "/" + frags + ")");
            return "";
        }

        all.sort((x, y) -> Integer.compare(Integer.parseInt(x[0]), Integer.parseInt(y[0])));
        java.util.List<String[]> capped = capDanmakuList(all);
        if (capped.size() < all.size()) {
            DANMAKU_TOTAL_TL.set(new int[]{all.size()});
        }
        StringBuilder sb = new StringBuilder(capped.size() * 48 + 64);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>");
        for (String[] b : capped) {
            sb.append("<d p=\"").append(b[0]).append(",").append(b[3]).append(",25,")
                    .append(b[1]).append(",0,0,0,0\"");
            if (b.length > 4 && b[4] != null) sb.append(" g=\"").append(b[4]).append('"');
            if (b.length > 5 && b[5] != null) sb.append(" w=\"").append(b[5]).append('"');
            sb.append('>').append(b[2]).append("</d>");
        }
        sb.append("</i>");
        String xml = sb.toString();
        DANMAKU_CACHE.put(cacheKey, xml, 30 * 60_000L);
        return xml;
    }


    /** 未使用的旧 catch 分支占位（保持方法结构完整）。 */
    /** 下载单个 Bullet 分片并解压；失败返回 null。 */
    /**
     * 带重试的分片下载。
     *
     * <p>爱奇艺 CDN 对同时新建的 TLS 连接有限流，偶发
     * {@code SSLException: Received fatal alert: internal_error}。
     * 重试时加递增退避，把瞬时拒绝挡掉。
     */
    private static String fetchBulletWithRetry(String url) {
        for (int attempt = 0; attempt < 3; attempt++) {
            String r = fetchBullet(url);
            if (r != null) return r;
            try {
                Thread.sleep(200L * (attempt + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static String fetchBullet(String url) {
        HttpURLConnection c = null;
        try {
            // 不用 openStream：它的 DoH/自定义 SSL 分支在 cmts.iqiyi.com 上会触发
            // SSLException(internal_error)。这里用最朴素的直连，与 Python urllib 行为一致。
            java.net.URL u = new java.net.URL(url);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12_000);
            c.setReadTimeout(20_000);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            c.setRequestProperty("Referer", IQIYI_REFERER);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            if (code != 200) {
                System.err.println("[danmaku] bullet http " + code + ": ..."
                        + url.substring(Math.max(0, url.length() - 28)));
                return null;
            }
            try (InputStream in = c.getInputStream();
                 java.util.zip.InflaterInputStream z =
                         new java.util.zip.InflaterInputStream(in)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
                byte[] buf = new byte[8192];
                int n;
                while ((n = z.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 16 * 1024 * 1024) return null;   // 防御
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] bullet fail: " + t.getClass().getSimpleName()
                    + " @ ..." + url.substring(Math.max(0, url.length() - 22)));
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 从 Bullet XML 里抠出 contentId/showTime/color/content/position，转成 [time, colorDec, escapedText, mode]。 */
    private static void parseIqiyiBullets(String xml, List<String[]> out, java.util.Set<String> seen) {
        java.util.regex.Matcher m = IQIYI_BULLET_BLOCK.matcher(xml);
        while (m.find()) {
            String block = m.group(1);
            String contentId = iqiyiField(IQIYI_CONTENT_ID, block);
            String showTime = iqiyiField(IQIYI_SHOW_TIME, block);
            String colorHex = iqiyiField(IQIYI_COLOR, block);
            String content = iqiyiField(IQIYI_CONTENT, block);
            if (content == null) continue;
            content = content.trim();
            if (content.isEmpty()) continue;
            // 分片边界可能重复（实测同一 tvId 各片 contentId 不重叠，但不同线路的
            // 分片会有交集），用 contentId 兜底去重。
            if (contentId != null && !contentId.isEmpty() && !seen.add(contentId)) continue;
            int t;
            try {
                t = Integer.parseInt(showTime);
            } catch (Exception e) {
                continue;
            }
            String color = "16777215";
            try {
                if (colorHex != null && colorHex.length() == 6) {
                    color = String.valueOf(Integer.parseInt(colorHex, 16));
                }
            } catch (Exception ignored) {
            }
            /*
             * position：实测《狂飙》分片 0×1895 / 1×164 / 100×15 / 200×7 /
             * 8×4 / 108×1 —— 顶部/底部是 100/108 和 200/208（含角色弹幕），
             * 不是接口注释里写的 1/2。1 的语义未确认且大量出现，按滚动处理
             * （误判成顶部会把 8% 的普通弹幕钉在顶上）。
             */
            int mode = 1;
            try {
                int pos = Integer.parseInt(iqiyiField(IQIYI_POSITION, block));
                if (pos == 100 || pos == 108) mode = 5;
                else if (pos == 200 || pos == 208) mode = 4;
            } catch (Exception ignored) {
            }
            // 权重：赞/顶 - 踩（负分归零）；同屏满时低权重先被淘汰
            int weight = 0;
            try {
                int like = Integer.parseInt(iqiyiField(IQIYI_LIKE, block));
                int plus = Integer.parseInt(iqiyiField(IQIYI_PLUS, block));
                int diss = Integer.parseInt(iqiyiField(IQIYI_DISS, block));
                weight = Math.max(0, Math.min(100_000, like + plus - diss));
            } catch (Exception ignored) {
            }
            String text = escapeXmlText(content);
            out.add(new String[]{String.valueOf(t), color, text, String.valueOf(mode),
                    null, weight > 0 ? String.valueOf(weight) : null});
        }
    }

    /**
     * 按 URL 模板取弹幕（Fongmi `DanmakuApi.getCall` 的等价物）。
     *
     * <p>配置里的 {@code danmaku} 常写成
     * {@code http://127.0.0.1:2525/danmu?name={name}&epid={episode}}，
     * 替换占位符后**直接 GET**，而不是当弹弹play 的 host 去拼三段式路径
     * （那样会拼出 `...?name=..{episode}/api/v2/search/anime` 这种垃圾 URL）。
     *
     * <p>两种返回都认：
     * <ul>
     *   <li>直接是 XML（含 {@code <d }）→ 用它</li>
     *   <li>候选列表 JSON（{@code [{"name","url"}]}）→ 顺着前几个 url 取 XML</li>
     * </ul>
     */
    private static String fetchDanmakuByTemplate(String tpl, String name, int episode) {
        try {
            String url = tpl
                    .replace("{name}", URLEncoder.encode(name, "UTF-8"))
                    .replace("{episode}", String.valueOf(episode))
                    .replace("{epid}", String.valueOf(episode));
            String body = fetchText(url, 12_000, DANMAKU_REFERER);
            if (body == null || body.isEmpty()) return null;
            if (body.contains("<d ")) return body;
            String t = body.trim();
            if (!t.startsWith("[")) return null;
            /*
             * Fongmi 两段式：先给候选列表，再逐个取 XML。
             *
             * ★ 但不取第一个 —— 实测 danmu_api 对「三体」给的首个候选是
             * 「我的三体 第四季(2024)」（另一部片子，只有 10 条），而正片
             * 「三体(2022)」排在第 2 个（上万条）。Fongmi 的 search() 直接
             * findFirst()，所以它也会挑错；这里按片名匹配优先。
             */
            JSONArray arr = new JSONArray(t);
            /*
             * 候选打分（越小越好）：
             *   0 = 候选名**以片名开头**（"三体(2022)"）
             *   1 = 只是**包含**片名（"我的三体 第四季" —— 实测会抢走 0 分位）
             *   2 = 都不沾
             * 同分时名字更短的优先（剧名后面挂的字越少越可能是正片）。
             */
            String want = name.replace(" ", "").trim();
            int best = 0;
            int bestScore = Integer.MAX_VALUE;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i < Math.min(arr.length(), 8); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String cn = o.optString("name", "").replace(" ", "").trim();
                if (cn.isEmpty()) continue;
                int score = cn.startsWith(want) ? 0 : (cn.contains(want) ? 1 : 2);
                if (score < bestScore || (score == bestScore && cn.length() < bestLen)) {
                    best = i;
                    bestScore = score;
                    bestLen = cn.length();
                }
            }
            // 先试命中的那个，失败再依次试其余（最多 3 个，别把预算耗尽）
            int[] order = new int[Math.min(arr.length(), 3)];
            int n = 0;
            order[n++] = best;
            for (int i = 0; i < Math.min(arr.length(), 3) && n < order.length; i++) {
                if (i != best) order[n++] = i;
            }
            for (int k = 0; k < n; k++) {
                JSONObject o = arr.optJSONObject(order[k]);
                if (o == null) continue;
                String target = o.optString("url", "").trim();
                if (target.isEmpty()) continue;
                String xml = fetchText(target, 15_000, DANMAKU_REFERER);
                if (xml != null && xml.contains("<d ")) return xml;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fetchDanmakuByProtocol(String host, String name, int episode, int year,
            String part) {
        try {
            // 1) 搜动画，关键词做几种归一化后逐个试（去括号年份 / 去第N季 / 去括号内容）
            //    命中结果缓存 30 分钟：同一部剧切集时省掉这次请求（见 DM_ANIME_CACHE 注释）
            String aKey = "an|" + host + "|" + name;
            JSONArray animes = null;
            String aCached = DM_ANIME_CACHE.get(aKey);
            if (aCached != null) {
                try {
                    animes = new JSONArray(aCached);
                } catch (Exception ignored) {
                    animes = null;
                }
            }
            if (animes == null || animes.length() == 0) {
                animes = null;
                for (String kw : keywordVariants(name)) {
                    String u = host + "/api/v2/search/anime?keyword=" + URLEncoder.encode(kw, "UTF-8");
                    String find = fetchDanmakuAggText(host, u, 12_000);
                    if (find == null || !find.trim().startsWith("{")) continue;
                    JSONArray a = new JSONObject(find).optJSONArray("animes");
                    if (a == null || a.length() == 0) continue;
                    animes = a;
                    break;
                }
                if (animes != null && animes.length() > 0) {
                    DM_ANIME_CACHE.put(aKey, animes.toString(), 30 * 60_000L);
                }
            }
            if (animes == null) return null;

            /*
             * ★ 不能直接取 animes[0]（2026-11-09 修）。
             *
             * danmu_api 的搜索结果是按 SOURCE_ORDER 合并的，第一条不一定是正片：
             * 实测「三体」第一条可能是「我的三体 第四季」（另一部片子，只有
             * 10 条），正片「三体(2022)」排在后面。这里按片名打分后再试：
             *   0 = 以片名开头，1 = 包含片名，2 = 不沾；同分取短名。
             * 先试最高分，失败再依次试最多 2 个备选（不把预算耗尽）。
             */
            int[] order = pickAnimeOrder(animes, name, episode, year);
            /*
             * 记下最终排序的前三名（片名 + 分 + 集数）。没有这行日志时，
             * "为什么选了错的版本"只能靠弹幕条数反推 —— 2026-11-27 排查
             * 「三体」拿到 24 条时就是靠人工猜的。一行日志省掉那次往返。
             */
            StringBuilder picks = new StringBuilder();
            for (int k = 0; k < order.length; k++) {
                JSONObject o = animes.optJSONObject(order[k]);
                if (o == null) continue;
                if (picks.length() > 0) picks.append(" | ");
                picks.append(animeTitleOf(o)).append(" score=")
                        .append(danmakuCandidateScore(name, o, episode, year))
                        .append(" eps=").append(o.optInt("episodeCount", 0));
            }
            System.err.println("[danmaku] aggregator pick for [" + name + "] ep" + episode
                    + ": " + picks);
            for (int idx : order) {
                JSONObject o = animes.optJSONObject(idx);
                if (o == null) continue;
                String animeId = o.optString("animeId", "");
                if (animeId.isEmpty()) continue;
                String xml = fetchDanmakuForAnime(host, animeId, episode, part);
                if (xml != null) return xml;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取某部番的某一集弹幕（弹弹play 三段的后两段）。 */
    private static String fetchDanmakuForAnime(String host, String animeId, int episode, String part) {
        try {
            // bangumi（episodes 列表）同样缓存：它对同一 animeId 是稳定的，
            // 缓存后切集只需打 comment 一次，避免撞 danmu_api 的 3 次/分钟限流。
            String bKey = "bg|" + host + "|" + animeId;
            String bg = DM_BANGUMI_CACHE.get(bKey);
            if (bg == null) {
                bg = fetchDanmakuAggText(host, host + "/api/v2/bangumi/" + URLEncoder.encode(animeId, "UTF-8"),
                        12_000);
                if (bg == null) return null;
                DM_BANGUMI_CACHE.put(bKey, bg, 30 * 60_000L);
            }
            JSONObject bo = new JSONObject(bg).optJSONObject("bangumi");
            if (bo == null) return null;
            JSONArray eps = bo.optJSONArray("episodes");
            if (eps == null || eps.length() == 0) return null;
            /*
             * ★ 不能把越界集号夹到最后一集（2026-11-27 修）。
             *
             * 旧代码 `min(episode-1, len-1)`：用户看第 20 集、候选只有 15 集时
             * 静默返回**第 15 集**的弹幕 —— 表现为"弹幕有，但一条都对不上画面"，
             * 比"没有弹幕"更难排查（用户以为是我们时间轴错）。
             * 现在越界直接失败，让上层换下一个候选（下一个候选可能是集数够的正片）。
             *
             * ★ 位置下标只对"一集一条"的番剧成立（2026-11-29 修）：综艺一期拆
             *   两集时，episodes 里是 [第1期上, 第1期下, 第2期上, …]，位置下标
             *   会整体错位 —— 想要第 1 期拿到的永远可能是「上」，要第 2 期拿到
             *   的却是「第 1 期下」。改为**先按集名里的集号 + 上/下分段匹配**，
             *   匹配不到才退回位置下标（普通番剧集名就是 第N集，结果一致）。
             */
            int idx = -1;
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null) continue;
                String title = e.optString("episodeTitle", "");
                if (title.isEmpty()) continue;
                int n = parseEpisodeNo(title);
                if (n != episode) continue;
                String p = parseEpisodePart(title);
                // 分段都未知 → 第一条集号相符的；都已知 → 必须相等
                if (part == null || part.isEmpty() || p.isEmpty() || p.equals(part)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                if (episode < 1 || episode > eps.length()) {
                    System.err.println("[danmaku] anime " + animeId + " has " + eps.length()
                            + " eps, want " + episode
                            + (part == null || part.isEmpty() ? "" : part)
                            + " → skip candidate");
                    return null;
                }
                idx = episode - 1;
            }
            int epId = eps.optJSONObject(idx).optInt("episodeId", -1);
            if (epId < 0) return null;
            String xml = fetchDanmakuAggText(host, host + "/api/v2/comment/" + epId
                            + "?format=xml&withRelated=true&chConvert=1",
                    20_000);
            if (xml == null || !xml.contains("<d ") || !xml.contains("</i>")) return null;
            return xml;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 对搜索结果按片名打分，返回最多 3 个候选下标（优先正片）。
     *
     * <p><b>为什么不再只用「前缀/包含/短名」三档</b>（2026-11-27 实测）：
     * danmu_api 的 `/api/v2/search/anime` 对「三体」会同时给出
     * <pre>
     *   三体(2023)【电视剧】 30 集   ← 用户要的
     *   三体(2022)【动漫】   15 集   ← 名字一样长、同样"以片名开头"，旧排序随机胜出
     *   我的三体 第四季(2024) 9 集   ← 另一部片子
     *   三体(2016)【电影】   1 集
     * </pre>
     * 旧逻辑下前三者分数完全相同，靠"名字更短"选到动漫 → 弹幕只有 24 条且时间轴对不上。
     * 现在把候选自带的 {@code type / episodeCount / startDate} 和片名里的
     * 【类型】、from 来源一起纳入打分，见 {@link #danmakuCandidateScore}。
     */
    private static int[] pickAnimeOrder(JSONArray animes, String name, int wantEp, int wantYear) {
        int n = Math.min(animes.length(), 8);
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> {
            JSONObject oa = animes.optJSONObject(a);
            JSONObject ob = animes.optJSONObject(b);
            int sa = danmakuCandidateScore(name, oa, wantEp, wantYear);
            int sb = danmakuCandidateScore(name, ob, wantEp, wantYear);
            if (sa != sb) return Integer.compare(sb, sa);   // 分高在前
            // 同分：名字短的在前面（剧名后面挂的字越少越可能是正片）
            int la = candidateNameKey(animeTitleOf(oa)).length();
            int lb = candidateNameKey(animeTitleOf(ob)).length();
            if (la != lb) return Integer.compare(la, lb);
            // 再同分：集数多的更可能是正片
            return Integer.compare(ob == null ? 0 : ob.optInt("episodeCount", 0),
                    oa == null ? 0 : oa.optInt("episodeCount", 0));
        });
        int m = Math.min(3, n);
        int[] out = new int[m];
        for (int i = 0; i < m; i++) out[i] = idx[i];
        return out;
    }

    /**
     * 单个候选的匹配分（越大越好）。出局返回 {@code -1000}。
     *
     * <p>维度与权重（每条都对应一次实测误判）：
     * <ul>
     *   <li><b>片名档位</b>：相等 120 / 前缀 90 / 包含 55 / 反向包含 30。
     *       「后宫甄嬛传」是反向包含（我们传的是「甄嬛传」），不能和相等同分。</li>
     *   <li><b>非正片</b>（解说/预告/花絮/揭秘/规则怪谈/晚会…）−260：这些站会给同名的综艺、
     *       切片、解说，集数少且时间轴完全不对。</li>
     *   <li><b>版本变体</b>（美版/日版/韩版/翻拍/新版）−80：它们是**另一个剪辑**，
     *       留着会让「甄嬛传（美版）」凭"相等"压过真正的「后宫甄嬛传」。</li>
     *   <li><b>集数覆盖</b>：候选集数 &lt; 请求集号 → −320（拿不到这一集，别当首选）；
     *       覆盖得上 +45。这条同时修掉"用户看第 20 集、候选只有 15 集"被静默夹到最后一集的问题。</li>
     *   <li><b>类型先验</b>：电视剧 +60 / 动漫 +20 / 电影 −60 / 综艺 −120。
     *       取舍说明：真人剧占绝大多数，所以电视剧优先；看动漫的用户若被剧版抢走，
     *       靠"集数覆盖"（动漫往往几百集、真人剧几十集）或手动搜索纠正。</li>
     *   <li><b>startDate 不作为主判据</b>：三体的正片是 2023 剧版而不是 2016 电影，
     *       「最早即正片」在跨形态同名作品上不成立；只有类型、集数都打平时才用于稳定排序。</li>
     * </ul>
     */
    private static int danmakuCandidateScore(String clean, JSONObject anime, int wantEp, int wantYear) {
        if (anime == null) return -1000;
        String rawTitle = animeTitleOf(anime);
        String a = candidateNameKey(clean);
        String b = candidateNameKey(rawTitle);
        if (a.isEmpty() || b.isEmpty()) return -1000;

        int score;
        if (a.equals(b)) score = 120;
        else if (b.startsWith(a)) {
            /*
             * 「我们的名字」是候选的前缀，但要区分两种：
             *   三体·周年纪念版   → 同剧精编，留在 90 档
             *   甄嬛传之鸾凤还巢 → **衍生剧**（另一个故事、另一个时间轴）
             * 实测（2026-11-27）：不区分时「甄嬛传之鸾凤还巢」(12 集) 以 195 分
             * 压过正片「后宫甄嬛传」(76 集, 160 分) —— 用户拿到的是衍生剧的弹幕。
             */
            score = isDerivativeRest(b.substring(a.length())) ? 55 : 90;
        } else if (b.contains(a)) score = 55;
        else if (a.contains(b) && b.length() >= 2) {
            /*
             * 反向包含：「后宫甄嬛传」这种**多了前缀**的命名，与"包含"同档 55。
             * 原来给 30，会让它输给任何带前缀的衍生剧；同档后靠
             * 「名字更短 + 集数更多」两条 tiebreak 决出正片。
             */
            score = 55;
        } else {
            // 别名/翻译名差异不做硬杀，但完全不沾的不该进前三
            int common = longestCommonLen(a, b);
            if (common < Math.max(2, Math.min(4, a.length()))) return -1000;
            score = common * 6;
        }

        if (isSpinoffAnime(rawTitle)) score -= 260;
        if (isVariantAnime(rawTitle)) score -= 80;

        int cnt = anime.optInt("episodeCount", 0);
        if (cnt > 0) score += cnt < wantEp ? -320 : 45;

        /*
         * 年份：同名不同年的两部剧（三体 2022 动画 / 2023 剧版），名字档位、集数
         * 覆盖、类型全都可能打平，只有年份能一锤定音。候选的年份两处可取：
         * 标题里的 `(2023)`，或 danmu_api 的 `startDate`（2023-01-01T00:00:00Z）。
         * 我们自己的 wantYear 来自详情页 vod_year 或片名括号；取不到就跳过这一维。
         */
        if (wantYear > 0) {
            int gotYear = parseYearOf(rawTitle);
            if (gotYear <= 0) gotYear = parseYearOf(anime.optString("startDate", ""));
            if (gotYear > 0) score += (gotYear == wantYear) ? 80 : -150;
        }

        String type = anime.optString("type", "");
        if (type.isEmpty()) type = animeTypeFromTitle(rawTitle);
        if ("电视剧".equals(type)) score += 60;
        else if ("动漫".equals(type)) score += 20;
        else if ("电影".equals(type)) score -= 60;
        else if ("综艺".equals(type)) score -= 120;
        return score;
    }

    /** 候选名去掉 `【类型】`、`from 平台` 这类元信息，保留年份供比较键处理。 */
    private static String stripAnimeMeta(String raw) {
        if (raw == null) return "";
        String t = raw;
        int i = t.indexOf("【");
        if (i > 0) t = t.substring(0, i);
        int j = t.indexOf(" from ");
        if (j > 0) t = t.substring(0, j);
        return t.trim();
    }

    /**
     * 候选名的比较键。
     *
     * <p>**不能直接复用 {@link #normTitleKey}**：它会把任意括号内容一起删掉，
     * 「甄嬛传（美版）(2018)」于是变成「甄嬛传」，与目标串**完全相等**，
     * 反而压过真正的「后宫甄嬛传」。这里只删**年份括号**和季数，
     * 版本标记（美版/粤语版）留在键里，让包含关系和变体惩罚都能生效。
     */
    private static String candidateNameKey(String title) {
        if (title == null) return "";
        String t = stripAnimeMeta(title);
        t = t.replaceAll("[\\(（]\\s*(?:19|20)\\d{2}\\s*[\\)）]", "");
        t = t.replaceAll("第\\s*[一二三四五六七八九十\\d]+\\s*[季部]", "");
        t = t.replaceAll("(?i)\\bseason\\s*\\d+\\b", "");
        t = t.replaceAll("[《》\\[\\]【】:：·,，.。!！?？\\-—_/\\\\|\\s]", "");
        return t.trim();
    }

    /** 标题里的【类型】（danmu_api 的 animeTitle 带这个标记）。 */
    private static String animeTypeFromTitle(String raw) {
        if (raw == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("【([^】]{1,6})】").matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 明显不是正片：解说/预告/花絮/切片/盘点这类。
     * 只用于**降权**，不硬杀（片名本身可能真含这些词，极少）。
     */
    private static boolean isSpinoffAnime(String raw) {
        if (raw == null) return false;
        String[] bad = {"解说", "预告", "花絮", "特辑", "揭秘", "规则怪谈", "学者",
                "晚会", "混剪", "盘点", "速看", "合集", "片段", "彩蛋", "吐槽",
                "影评", "反应", "reaction", "幕后", "采访", "发布会"};
        for (String b : bad) if (raw.contains(b)) return true;
        return false;
    }

    /** 同名但不同剪辑的版本（美版/日版/翻拍…）：时间轴大概率对不上。 */
    private static boolean isVariantAnime(String raw) {
        if (raw == null) return false;
        String[] v = {"美版", "日版", "韩版", "泰版", "港版", "台版", "翻拍", "新版", "重制版"};
        for (String s : v) if (raw.contains(s)) return true;
        return false;
    }

    /**
     * 「我们的片名」之后剩余的那段是不是**衍生剧**标记（另一个故事，不是同一部片）。
     *
     * <p>只看"之/番外/外传/续集/前传"这类强标记；「·周年纪念版」这类同剧精编不在此列，
     * 它留在高分组是正确的（集数接近、内容同一部）。
     */
    private static boolean isDerivativeRest(String rest) {
        if (rest == null || rest.isEmpty()) return false;
        if (rest.startsWith("之")) return true;
        String[] marks = {"番外", "外传", "续集", "前传", "特别篇", "衍生"};
        for (String m : marks) if (rest.contains(m)) return true;
        return false;
    }

    /** 最长公共子串长度（a/b 都是已归一的名字，长度通常 < 30，O(n²) 足够）。 */
    private static int longestCommonLen(String a, String b) {
        int best = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = i + best + 1; j <= a.length(); j++) {
                if (b.contains(a.substring(i, j))) best = j - i;
                else break;
            }
        }
        return best;
    }

    /** dandanplay 搜索结果的标题字段（不同镜像可能用 animeTitle / title / name）。 */
    private static String animeTitleOf(JSONObject o) {
        if (o == null) return "";
        String t = o.optString("animeTitle", "");
        if (t.isEmpty()) t = o.optString("title", "");
        if (t.isEmpty()) t = o.optString("name", "");
        return t == null ? "" : t;
    }

    private static int animeTitleScore(String title, String want) {
        if (title == null || title.isEmpty() || want.isEmpty()) return 2;
        if (title.startsWith(want)) return 0;
        if (title.contains(want)) return 1;
        return 2;
    }

    /** 片名归一化变体（对应肥猫 m.o()） */
    private static List<String> keywordVariants(String name) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        set.add(name);
        set.add(name.replaceAll("[（(]?(?:19|20)\\d{2}[）)]?", "").trim());
        set.add(name.replaceAll("第\\s*\\d+\\s*季", "").trim());
        set.add(name.replaceAll("[（(].*?[）)]", "").trim());
        set.remove("");
        return new ArrayList<>(set);
    }

    // ---------------------------------------------------------------- policy

    /**
     * 客户端偏好。目前只存安全 DNS，持久化到 host/policy.json，
     * 这样重启后端不用前端重新下发。
     */
    /**
     * 策略文件位置。
     *
     * <p>v1 用 {@code new File(user.dir, "policy.json")}，容器里工作目录是 {@code /}，
     * 配置会写到根目录、容器重建即丢。改用 {@link core.DataPaths}：
     * {@code MEOW_DATA} 环境变量 &gt; {@code --data-dir=} &gt; {@code ./data}。
     */
    private static java.io.File policyFile() {
        return core.DataPaths.file("policy.json");
    }

    private static JSONObject loadPolicy() {
        try {
            String s = core.DataPaths.read("policy.json");
            if (s == null || s.trim().isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void savePolicy(JSONObject p) {
        try {
            core.DataPaths.write("policy.json", p.toString(2));
            /*
             * 缓存 TTL 是启动时读一次存进 volatile 的（避免每次 put 都读盘）。
             * 这里改完 policy 必须立刻重算，否则用户在设置页调了
             * "缓存多久"要重启后端才生效 —— 那是典型的"控件没有真实行为"。
             */
            SearchCache.reloadTtl();
            // 代理配置可能刚改：清 Outbound 缓存，并通知 TV local 重注入 selector。
            core.Outbound.notifyChanged();
        } catch (Exception ignored) {
        }
    }

    private static void handlePolicy(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            /*
             * ★ 回给前端前把 authToken 摘掉（2026-10-30 安全审计 H15 实测）。
             *
             * 原来 GET 是原样 `loadPolicy().toString()`，于是**任何能连上端口
             * 的人**（GET 不做鉴权）都能读到 authToken 本身 ——
             * 令牌保护了写操作，却把它自己明文广播出去，等于没保护。
             *
             * 前端也不需要这个值：设置页只显示"是否要求令牌"，改令牌走
             * POST（那个需要令牌）。所以这里只回 authRequired。
             */
            JSONObject p = loadPolicy();
            boolean authOn = !authTokenExpected().isEmpty();
            p.remove("authToken");
            p.put("authRequired", authOn);
            /*
             * 代理 URL 可能带 user:pass@；GET 不做鉴权，不能原样广播凭据
             * （与 authToken 同一条教训）。只回脱敏形态，前端保存时若值未改
             * 就不要把 *** 写回 policy（handlePolicy 的 POST 分支也会兜底忽略）。
             */
            JSONObject po = p.optJSONObject("proxy");
            if (po != null) {
                String rawUrl = po.optString("url", "");
                po.put("url", core.Outbound.maskUrl(rawUrl));
                po.put("passwordSet", core.Outbound.hasPassword(rawUrl));
            }
            sendJson(ex, 200, p.toString());
            return;
        }
        String body = read(ex.getRequestBody());
        try {
            JSONObject in = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            /*
             * 前端拿到的是脱敏 URL（密码 ***）。若它原样提交回来，
             * 说明用户没改代理——直接丢掉这个字段，避免把 *** 写成真密码。
             */
            JSONObject inProxy = in.optJSONObject("proxy");
            if (inProxy != null && inProxy.optString("url", "").contains("***")) {
                in.remove("proxy");
            }
            JSONObject cur = loadPolicy();
            java.util.Iterator<String> it = in.keys();
            while (it.hasNext()) {
                String k = it.next();
                cur.put(k, in.opt(k));
            }
            savePolicy(cur);
            sendJson(ex, 200, cur.toString());
        } catch (Exception e) {
            sendJson(ex, 400, new JSONObject().put("code", -1)
                    .put("msg", "bad policy: " + e).toString());
        }
    }

    // ---------------------------------------------------------------- 局域网调试（iOS）

    /**
     * `GET /api/_debug/lan` 读状态；`POST` 开/关。
     *
     * <p>只为 iOS 提供：默认网关只绑回环，这个开关把它暴露到局域网，并生成 16 位令牌。
     * 令牌只在**回环请求**的响应里下发（别的设备知道 URL 也拿不到令牌）。
     * 关闭动作也只接受回环请求，防止局域网里的设备把开关关掉。
     */
    private static void handleLanDebug(HttpExchange ex) throws Exception {
        if (!IS_IOS) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not ios\"}");
            return;
        }
        String method = ex.getRequestMethod();
        boolean loop = isLoopbackRequest(ex);
        if ("GET".equalsIgnoreCase(method)) {
            sendJson(ex, 200, lanDebugStateJson(loop).toString());
            return;
        }
        if (!loop) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"loopback only\"}");
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        boolean on = in.optBoolean("enabled", false);
        JSONObject p = loadPolicy();
        if (on) {
            if (LAN_DEBUG_TOKEN == null || LAN_DEBUG_TOKEN.isEmpty()) LAN_DEBUG_TOKEN = newLanToken();
            LAN_DEBUG_ENABLED = true;
            p.put("lanDebug", true);
            p.put("lanToken", LAN_DEBUG_TOKEN);
            savePolicy(p);
            // 先把响应发出去，再延迟重绑 —— 先 stop 旧监听会把这次响应也掐掉。
            sendJson(ex, 200, lanDebugStateJson(true).toString());
            applyLanBind("0.0.0.0");
        } else {
            LAN_DEBUG_ENABLED = false;
            LAN_DEBUG_TOKEN = "";
            p.put("lanDebug", false);
            p.remove("lanToken");
            savePolicy(p);
            sendJson(ex, 200, lanDebugStateJson(true).toString());
            applyLanBind("127.0.0.1");
        }
    }

    private static JSONObject lanDebugStateJson(boolean includeToken) throws org.json.JSONException {
        JSONObject o = new JSONObject()
                .put("enabled", LAN_DEBUG_ENABLED)
                .put("port", port)
                .put("url", LAN_DEBUG_ENABLED ? lanUrl() : "");
        if (includeToken && LAN_DEBUG_ENABLED) o.put("token", LAN_DEBUG_TOKEN);
        return o;
    }

    /** 回环请求才下发令牌；局域网设备即使猜中端点也拿不到。 */
    private static boolean isLoopbackRequest(HttpExchange ex) {
        try {
            java.net.InetAddress a = ex.getRemoteAddress().getAddress();
            return a != null && a.isLoopbackAddress();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean lanTokenMatches(HttpExchange ex) throws IOException {
        String want = normalizeLanToken(LAN_DEBUG_TOKEN);
        if (want.isEmpty()) return false;
        String got = ex.getRequestHeaders().getFirst("X-Meow-Token");
        if (got == null || got.trim().isEmpty()) got = query(ex).get("token");
        if (got == null) return false;
        return java.security.MessageDigest.isEqual(
                want.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                normalizeLanToken(got).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 令牌归一化：去掉分隔符（`-`/空格）、统一小写。
     *
     * <p>界面上按 `ddf9-d08b-1396-b687` 分组显示（{@code groupToken()} 只是排版），
     * UI 文案也写了「分隔符可省略」—— 但服务端一直逐字节比较，带 `-` 直接 401
     * （2026-11-25 现场实测）。两边都归一化后，抄写/解码两种格式都认。
     */
    private static String normalizeLanToken(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '-' || c == ' ' || c == '\t' || c == '\n' || c == '\r') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static String newLanToken() {
        byte[] b = new byte[8];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(16);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** 局域网里能访问到本机的地址（优先 en0，排除 utun/awdl/bridge 等虚拟网卡）。 */
    private static String lanUrl() {
        String enAddr = null;
        String anyAddr = null;
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(java.util.Locale.ROOT);
                if (name.startsWith("utun") || name.startsWith("awdl") || name.startsWith("llw")
                        || name.startsWith("bridge") || name.startsWith("anpi")
                        || name.startsWith("pdp_ip")) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        String u = "http://" + a.getHostAddress() + ":" + port;
                        if ("en0".equals(name)) return u;
                        if (name.startsWith("en") && enAddr == null) enAddr = u;
                        if (anyAddr == null) anyAddr = u;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return enAddr != null ? enAddr : (anyAddr != null ? anyAddr : "");
    }

    /** 换绑地址：延迟 200ms 让当前响应先写完，再 stop 旧监听重建。 */
    private static void applyLanBind(String bind) {
        if (bind.equals(BIND_ADDR)) return;
        BIND_ADDR = bind;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignored) {
            }
            rebindListener(port, LISTEN_THREADS);
        }, "lan-debug-rebind");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- dns

    /**
     * 安全 DNS（DoH）解析。
     *
     * 走 DoH 而不是本地 DNS，是因为本机常挂 TUN 代理，本地解析会拿到
     * fake-ip（198.18.0.0/15），此时视频 CDN 的连接出口会和源站签发的
     * 客户端 IP 不一致，触发 "the source ip is forbidden"。用 DoH 拿到
     * 真实 IP 后可以固定连接，避开 fake-ip。
     *
     * GET /api/dns/resolve?host=xxx[&provider=ali|dnspub|google]
     */
    private static final Map<String, String> DOH_PROVIDERS = new LinkedHashMap<>();
    static {
        DOH_PROVIDERS.put("ali", "https://223.5.5.5/resolve");
        DOH_PROVIDERS.put("dnspub", "https://doh.pub/dns-query");
        DOH_PROVIDERS.put("360", "https://doh.360.cn/resolve");
        DOH_PROVIDERS.put("google", "https://dns.google/resolve");
        DOH_PROVIDERS.put("cloudflare", "https://cloudflare-dns.com/dns-query");
    }

    private static final Map<String, Object[]> DNS_CACHE = new ConcurrentHashMap<>();

    /**
     * 解析 A 记录。**实现已收口到 {@link core.Doh}**——原来这里有一份私有拷贝，
     * 而 {@code core.UrlSafety}（SSRF 判定）和 {@code core.Scrape}（刮削）各自
     * 直接用系统 DNS，于是系统 DNS 一坏，两处同时静默失败、只有视频代理是好的。
     * 保留这个方法只是为了不改调用点。
     */
    private static String dohResolve(String host, String provider) throws Exception {
        return core.Doh.resolve(host, provider);
    }

    private static void handleDnsResolve(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String host = q.getOrDefault("host", "");
        String provider = q.getOrDefault("provider", "ali");
        if (host.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"host required\"}");
            return;
        }
        /*
         * detail=1：自检口径，返回"系统解析 / DoH / 谁被采信 / 各自耗时"。
         *
         * 诊断中心的「网络」页签要靠它给出人话结论。**不复用下面的缓存路径**：
         * 缓存只存 DoH 结果，回答不了"这台机器是不是在 TUN 里"。
         */
        if (!q.getOrDefault("detail", "").isEmpty()) {
            sendJson(ex, 200, core.Doh.probe(host, provider).toString());
            return;
        }
        String key = provider + "|" + host;
        Object[] hit = DNS_CACHE.get(key);
        long now = System.currentTimeMillis();
        if (hit != null && now - (Long) hit[1] < 300_000L) {
            sendJson(ex, 200, new JSONObject().put("host", host).put("ip", hit[0])
                    .put("provider", provider).put("cached", true).toString());
            return;
        }
        try {
            String ip = dohResolve(host, provider);
            if (ip == null) {
                sendJson(ex, 200, new JSONObject().put("host", host).put("ip", "")
                        .put("provider", provider).put("msg", "no A record").toString());
                return;
            }
            DNS_CACHE.put(key, new Object[]{ip, now});
            sendJson(ex, 200, new JSONObject().put("host", host).put("ip", ip)
                    .put("provider", provider).put("cached", false).toString());
        } catch (Exception e) {
            sendJson(ex, 200, new JSONObject().put("host", host).put("ip", "")
                    .put("msg", String.valueOf(e)).toString());
        }
    }

    // ---------------------------------------------------------------- 网络画像

    /**
     * `GET /api/net`：这台后端"实际生效"的网络画像。
     *
     * <p><b>为什么需要它</b>：以前前端只能看到 policy.json 里用户填了什么，
     * 分不清这三件事——①代理填了但没生效（scheme/端口/密码解析失败）；
     * ②后端在本机还是远端；③原生播放会不会也经代理。三条都直接影响
     * "为什么搜索能通、播放不能播"，而它们只能由后端回答。
     *
     * <p>`clientLoopback=true` 表示这个请求来自本机（TV/PC 的本机网关、
     * iOS 的端内网关）。这种形态下"原生播放走中转"是环回，成本几乎为零，
     * 前端据此可以默认开启；而后端在 NAS 上时中转要过局域网，得用户自己选。
     *
     * <p>带 `egress=1` 会真出一次网（默认 gstatic 的 204），最多 5 秒。
     * 不带就只回静态画像——诊断页打开时不该被一次网络探测卡住。
     */
    private static void handleNet(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        JSONObject p = loadPolicy();
        JSONObject o = new JSONObject();

        JSONObject backend = new JSONObject();
        boolean loop = false;
        try {
            loop = ex.getRemoteAddress() != null
                    && ex.getRemoteAddress().getAddress() != null
                    && ex.getRemoteAddress().getAddress().isLoopbackAddress();
        } catch (Throwable ignored) {
        }
        backend.put("clientLoopback", loop);
        backend.put("version", VERSION);
        o.put("backend", backend);

        o.put("proxy", core.Outbound.describe());

        JSONObject dns = core.Doh.describe(p.optString("dnsProvider", "dnspub"));
        dns.put("safeDns", p.optBoolean("safeDns", false));
        o.put("dns", dns);

        JSONObject play = new JSONObject();
        /*
         * 与前端同一套三态（PlayView.playNativeUrl）：policy 没写这个键 →
         * 跟随代理开关；显式 true/false → 尊重用户。
         *
         * ★ 这里必须复刻前端的推导，不能直接 optBoolean(...,false)：
         *   真机实测（2026-12-15）代理已开、前端也在中转，而 /api/net 却报
         *   nativeViaProxy=false —— 诊断页会把用户引向"播放没走代理"的错误结论。
         */
        boolean viaProxy = p.has("playViaProxy")
                ? p.optBoolean("playViaProxy", false)
                : core.Outbound.enabled();
        play.put("viaProxy", viaProxy);
        /*
         * 原生播放默认直连（ExoPlayer / VLCKit 自己建连）。三端一致的判据：
         * 配了代理 + 开了中转 → 一定经后端；否则一定直连。中间态不存在，
         * 前端不需要猜，也不会出现"网页能播、原生不能播"这种半生效。
         */
        play.put("nativeViaProxy", core.Outbound.enabled() && viaProxy);
        o.put("play", play);

        String egress = q.getOrDefault("egress", "");
        if (!egress.isEmpty()) {
            o.put("egress", core.Outbound.egressTest(q.get("url")));
        }
        sendJson(ex, 200, o.toString());
    }

    // ---------------------------------------------------------------- stream

    /**
     * 打开视频连接。开启安全 DNS 时，先把域名解析成 DoH 拿到的真实 IP，
     * 再让 HttpURLConnection 直连该 IP（Host 头仍用域名，SNI 不变）。
     *
     * 这样做的原因：本机若挂 TUN 代理，系统解析会返回 198.18.x.x 的 fake-ip，
     * 视频 CDN 的实际出口 IP 与源站签发时的客户端 IP 不同，会被
     * "the source ip is forbidden" 拦掉。
     */
    /**
     * 把 URL 里的 Unicode 域名转成 punycode。
     *
     * <p>Java 的 {@code URL}/{@code URI} 对中文域名不会自动做 IDN 转换：
     * {@code new URL("http://肥猫.net").openConnection()} 实测直接
     * {@code SocketException: Unexpected end of file from server}，而
     * {@code http://xn--z7x900a.net} 正常 200。所有抓取入口统一在这里归一化，
     * 否则「肥猫/饭太硬」这类中文域名的配置永远报 502 fetch failed。
     */
    private static String idnUrl(String url) {
        return core.ConfigText.idnUrl(url);
    }

    private static HttpURLConnection openStream(String url, String referer, String ua)
            throws IOException {
        return openStream(url, referer, ua, loadPolicy().optBoolean("safeDns", false));
    }

    /** forceDoh=true 时无视 safeDns 开关强制走 DoH（弹幕抓取用） */
    private static HttpURLConnection openStream(String url, String referer, String ua,
                                                boolean forceDoh) throws IOException {
        url = idnUrl(url);
        JSONObject policy = loadPolicy();
        /*
         * 代理启用时 safeDns 必须让位：DoH 分支会直接连解析出的 IP，
         * 等于把代理绕过（"配了代理还是不通"的头号原因）。解析交给代理。
         */
        boolean safeDns = !core.Outbound.enabled()
                && (forceDoh || policy.optBoolean("safeDns", false));
        // provider 可以是内置名（ali/tencent/...），也可以是配置 doh 表里给的完整 URL。
        // 用户明确指定 DoH 就说明他所在网络下公共 DoH 可能不通，优先用他的。
        String provider = policy.optString("dnsProvider", "").trim();
        if (provider.isEmpty()) {
            String fromTable = dohProviderFromTable();
            provider = fromTable.isEmpty() ? "ali" : fromTable;
        }
        URL u = new URL(url);
        // hosts 表覆盖（仅 http，理由见 tableHostOverride）
        String hostHeader = "";
        if ("http".equalsIgnoreCase(u.getProtocol())) {
            String[] mapped = tableHostOverride(u);
            if (mapped != null) {
                u = new URL(mapped[0]);
                hostHeader = mapped[1];
            }
        }
        if (!safeDns || !"https".equalsIgnoreCase(u.getProtocol())) {
            HttpURLConnection plain = (HttpURLConnection) core.Outbound.open(u);
            if (!hostHeader.isEmpty()) plain.setRequestProperty("Host", hostHeader);
            core.Outbound.applyTimeout(plain);
            return plain;
        }
        try {
            String ip = dohResolve(u.getHost(), provider);
            if (ip == null || ip.isEmpty()) return (HttpURLConnection) core.Outbound.open(u);
            /*
             * ★ 保留域名做 TLS SNI，不能把 URL 换成纯 IP 了事。
             *
             * 踩过（2026-10-30，实测）：只改 URL + 设 Host 头时，JVM 的 TLS
             * 层拿到的连接目标是 IP，于是 ClientHello 里的 SNI 也是 IP。
             * Cloudflare 这类前置（gh-proxy.com 就是）看到 IP 形式的 SNI 直接回
             * `SSLHandshakeException: Received fatal alert: handshake_failure`，
             * 表现为"配置导入永远拉取失败"，而本机 curl 完全正常——
             * 因为 curl 走系统 DNS，SNI 是对的。
             *
             * 正解是自定义 SSLSocketFactory：TCP 连 IP，握手时把 SNI 与
             * 主机名校验都用原域名。这样 DoH 的意义（绕开被污染的
             * 系统 DNS）和 TLS 的完整性校验都还在。
             */
            javax.net.ssl.SSLSocketFactory base =
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            final String hostName = u.getHost();
            final int port = u.getPort() > 0 ? u.getPort() : 443;
            final javax.net.ssl.SSLSocketFactory sniFactory =
                    new SniSocketFactory(base, hostName, port);
            String mapped = u.getProtocol() + "://" + ip
                    + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getFile();
            javax.net.ssl.HttpsURLConnection c =
                    (javax.net.ssl.HttpsURLConnection) new URL(mapped).openConnection();
            c.setSSLSocketFactory(sniFactory);
            c.setRequestProperty("Host", hostName);
            core.Outbound.trace(u.toString(), "doh");
            /*
             * 主机名校验用**捕获的原域名**显式做（见 verifierFor）：
             * URL 已被换成 IP，交给 TLS 层自动校验会拿 IP 去比证书 SAN，
             * 老 Android（Conscrypt）上必失败——这就是"整机 HTTPS 全挂"的根因。
             */
            c.setHostnameVerifier(verifierFor(hostName));
            return c;
        } catch (Exception e) {
            return (HttpURLConnection) core.Outbound.open(u);
        }
    }

    /**
     * 用**原域名**校验服务器证书（RFC 2818 规则）。
     *
     * <p><b>为什么需要它</b>：{@link SniSocketFactory} 连的是 IP（URL 已被
     * 换成 IP 以绕开坏 CDN 节点），TLS 层的自动主机名校验拿到的 peerHost
     * 也是 IP —— 证书 SAN 里只有域名，因此老 Android（Conscrypt）必然失败
     * （见 SniSocketFactory.wrap 的实测记录）。这里改成调用方显式校验，
     * hostname 由闭包捕获，与底层实现无关。
     *
     * <p><b>规则</b>：有 SAN 只看 SAN（DNS 只做一级通配 `*.example.com`），
     * 无 SAN 时回退 CN —— 与改动前 JDK {@code HostnameChecker} 的行为一致，
     * 不因为这次修复把原本能通的目标变严格（国内仍有少数只有 CN 的老证书）。
     * IP 字面量不做 CN 回退（CN 里不可能是 IP，回退只会误放行）。
     *
     * <p><b>安全性</b>：比 2026-10-30 之前的 `(h,session) -> true` 严格得多
     * （那个等于完全关闭校验，任意有效证书都能冒充图床），也和浏览器一致。
     */
    static javax.net.ssl.HostnameVerifier verifierFor(String host) {
        return (ignoredPeerHost, session) -> {
            try {
                java.security.cert.Certificate[] chain = session.getPeerCertificates();
                if (chain == null || chain.length == 0) {
                    System.out.println("[tls] verify no-certs host=" + host);
                    return false;
                }
                boolean ok = certMatchesHost((java.security.cert.X509Certificate) chain[0], host);
                if (!ok) {
                    System.out.println("[tls] verify FAILED host=" + host
                            + " peer=" + ignoredPeerHost);
                }
                return ok;
            } catch (Exception e) {
                System.out.println("[tls] verify error host=" + host
                        + " peer=" + ignoredPeerHost + " -> " + e);
                return false;
            }
        };
    }

    private static boolean certMatchesHost(java.security.cert.X509Certificate cert, String host) {
        if (host == null || host.isEmpty()) return false;
        try {
            java.util.Collection<java.util.List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans == null || sans.isEmpty()) {
                if (isIpLiteral(host)) return false;
                String cn = commonNameOf(cert);
                return cn != null && dnsNameMatches(host, cn);
            }
            boolean hostIsIp = isIpLiteral(host);
            for (java.util.List<?> san : sans) {
                if (san == null || san.size() < 2) continue;
                Object typeObj = san.get(0);
                Object valueObj = san.get(1);
                if (!(typeObj instanceof Integer) || !(valueObj instanceof String)) continue;
                int type = (Integer) typeObj;
                String value = (String) valueObj;
                if (hostIsIp) {
                    // type 7 = IP Address（证书里存的是点分/IPv6 文本）
                    if (type == 7 && value.equalsIgnoreCase(host)) return true;
                } else {
                    // type 2 = DNS
                    if (type == 2 && dnsNameMatches(host, value)) return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 纯字面 IP（IPv4 点分或含冒号的 IPv6），不是域名。 */
    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if ((ch < '0' || ch > '9') && ch != '.') return false;
        }
        return true;
    }

    /** DNS 名匹配：大小写无关；`*.` 只覆盖一级子域（与浏览器一致）。 */
    private static boolean dnsNameMatches(String host, String pattern) {
        String h = host.toLowerCase(java.util.Locale.ROOT);
        String p = pattern.toLowerCase(java.util.Locale.ROOT);
        if (p.startsWith("*.")) {
            int dot = h.indexOf('.');
            return dot > 0 && h.substring(dot + 1).equals(p.substring(2));
        }
        return h.equals(p);
    }

    /**
     * 从 subject DN 里取 CN，仅用于「无 SAN 的老证书」回退。
     *
     * <p>不用 {@code LdapName}：只需要一个字段，而 Android 上 javax.naming 的
     * 实现随版本差异较大。这里按 RFC2253 的转义规则处理 {@code \,} 与 {@code \\}。
     */
    private static String commonNameOf(java.security.cert.X509Certificate cert) {
        try {
            String dn = cert.getSubjectX500Principal()
                    .getName(javax.security.auth.x500.X500Principal.RFC2253);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:^|,)\\s*CN=((?:[^,\\\\]|\\\\.)*)",
                            java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(dn);
            if (!m.find()) return null;
            return m.group(1).replace("\\,", ",").replace("\\\\", "\\");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 连 IP、但握手时用指定域名的 SNI。
     *
     * <p>只包装 {@code createSocket}：默认工厂已经建好到 IP 的连接，
     * 这里在握手前把 {@code SSLParameters.serverNames} 换成真实域名。
     * 少了这一步，Cloudflare 前置会直接拒绝（见调用点的实测记录）。
     */
    private static final class SniSocketFactory extends javax.net.ssl.SSLSocketFactory {
        private final javax.net.ssl.SSLSocketFactory base;
        private final javax.net.ssl.SNIHostName sni;
        private final int port;

        SniSocketFactory(javax.net.ssl.SSLSocketFactory base, String host, int port) {
            this.base = base;
            this.sni = new javax.net.ssl.SNIHostName(host);
            this.port = port;
        }

        private java.net.Socket wrap(java.net.Socket s) throws java.io.IOException {
            javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) s;
            javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(sni));
            /*
             * ★ 这里**故意不设** endpointIdentificationAlgorithm（2026-11-28 实测）。
             *
             * 2026-10-30 的安全审计（H12）曾用它把主机名校验交给 TLS 层，
             * JVM 上没问题；但它的校验 hostname 来自**底层实现的 peerHost**，
             * 而 Android 9（Conscrypt / SDK 28）用的是连接的 **IP**（不是我们
             * createSocket 时传进去的域名）—— 证书 SAN 里只有域名，于是必然抛
             * {@code SSLHandshakeException: No subjectAltNames on the certificate match}。
             *
             * 实测（XGIMI 投影仪 Android 9）：开启时**整机所有 HTTPS 全挂**
             * —— 海报、弹幕、播放流同时失败，而 HTTP 80 全部正常；连
             * {@code https://192.168.1.1/}（烽火光猫，证书 SAN 里恰好带 IP）
             * 都能通。Android 15 与 JVM 都不复现，所以只在老 TV 盒子上炸，
             * 极易被误判成"源挂了 / 网络问题"。
             *
             * 现在 TLS 层只管 SNI，主机名校验交给调用方的
             * {@link #verifierFor(String)} —— 那里用**捕获的原域名**校验，
             * 不依赖底层 peerHost，三端行为一致，而且比原来的
             * `(h,session) -> true` 严格得多（那个等于没有校验）。
             */
            ssl.setSSLParameters(p);
            return ssl;
        }

        @Override
        public java.net.Socket createSocket(java.net.Socket s, String host, int port, boolean autoClose)
                throws java.io.IOException {
            /*
             * ★ host 是**解析后的 IP**（URL 已被换成 IP），不能原样交给 TLS。
             *
             * 踩过（2026-11-25 真机日志，iqiyi/360kan）：
             * `No subject alternative names matching IP address 111.13.235.191 found`。
             * 原因：JSSE 的主机名校验用 layered socket 的 peer host ——
             * 传 IP 进去就按 IP 校验证书 SAN，而证书只有域名 SAN，必然失败。
             * 这里忽略传入的 host，改用构造时保存的原域名，SNI 与校验都对。
             */
            return wrap(base.createSocket(s, this.sni.getAsciiName(), this.port, autoClose));
        }

        /*
         * ★ 下面四个重载保持原样交给 base（2026-11-28 定）。
         *
         * 曾改成「自己建 TCP 连 IP + TLS 层用域名」，用来救 Android 9 的
         * hostname 校验；但主机名校验现在由调用方的 {@link #verifierFor(String)}
         * 用**闭包捕获的原域名**显式完成，TLS 层不再依赖 peerHost，
         * 这一步就没有必要了。自己建连反而带来两个隐性回归：
         *   · 连接阶段被固定超时截断，上层 setConnectTimeout(timeout) 失效
         *   · 额外承担 localAddress 绑定的语义
         * 所以回退：URL 里是什么地址就交给 base 连什么，SNI 由 wrap() 换成域名，
         * 主机名校验由 verifier 负责 —— 三端行为一致。
         */
        @Override
        public java.net.Socket createSocket(String host, int port)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(String host, int port,
                                            java.net.InetAddress localHost, int localPort)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port, localHost, localPort));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress host, int port)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress address, int port,
                                            java.net.InetAddress localAddress, int localPort)
                throws java.io.IOException {
            return wrap(base.createSocket(address, port, localAddress, localPort));
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return base.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return base.getSupportedCipherSuites();
        }
    }

    /**
     * 视频代理。解决：
     *  - 源站 Referer/UA 校验（浏览器改不了）
     *  - CORS
     *  - m3u8 内部分片 URL 需要同样代理
     * 支持 Range（拖动进度条必需）。
     */
    /** 代理最多跟随几跳重定向；超过就报错，避免被 302 环拖住。 */
    private static final int MAX_PROXY_REDIRECTS = 5;

    /**
     * 同时在跑的分片代理上限。
     *
     * <p>24（2026-12-05，原 12）：HTTP 工作线程有 48 个，12 只等于浏览器同源
     * 并发 6 的 2 倍——多标签页 + hls 超时重试（0 延迟，一次慢片能瞬间叠 4 个
     * 请求）会把 12 个槽瞬间打满，503 风暴又放大成换线。仍低于线程数，
     * API/清单/弹幕永远有余量。
     *
     * <p>超过就直接 503——让播放器重试，而不是让所有请求在无界队列里排队
     * 等满整个读超时。
     */
    private static final java.util.concurrent.Semaphore STREAM_SLOTS =
            new java.util.concurrent.Semaphore(24, true);
    /** 503 日志节流：槽位打满时每 10 秒最多记一条，避免刷爆环形缓冲。 */
    private static volatile long STREAM_BUSY_LOGGED_AT = 0;

    // ---------------------------------------------------------------- 广告分片

    /** 一份改写后的播放清单，附带护栏要用的计数。 */
    private static final class PlaylistOut {
        String body = "";
        /** 保留下来的分片数（非 # 行） */
        int segs;
        /** 保留分片的总时长（秒） */
        double keptDur;
    }

    /**
     * 规则里纯数字的条目 = 要整对删除的 EXTINF 时长；含 {@code #EXT} 的条目
     * 是整段正则，由 {@link #applyAdTextRules} 处理。
     *
     * <p><b>为什么不能复用 {@code ruleVerdict}</b>：那张表在嗅探链路里是 Fongmi
     * Sniffer 语义（{@code mediaUrl.contains(regex)}，用来否决"这个 URL 像不像视频"）。
     * 配置作者写的是**播放器语义**——同一张表两套语义必须走两条代码路径，
     * 否则 {@code "15.1666"} 这种时长规则会被当成 URL 子串，永远匹配不到。
     */
    private static java.util.Set<Double> adDurations(SniffRule r) {
        java.util.Set<Double> out = new java.util.HashSet<>();
        if (r == null) return out;
        for (String rx : r.regex) {
            String s = rx == null ? "" : rx.trim();
            if (s.isEmpty() || s.contains("#")) continue;
            try {
                out.add(Double.parseDouble(s));
            } catch (NumberFormatException ignored) {
                /* 既不是时长也不是 #EXT：不是给我们用的，跳过 */
            }
        }
        return out;
    }

    /**
     * 整段正则（含 {@code #EXT} 的条目）。
     *
     * <p>单条写错只跳过它，不能中断整份清单：配置来自网上，一条坏正则
     * 不该让用户整集播不了（踩过的同类形态见 `fmt` 表按行解析）。
     */
    private static String applyAdTextRules(String text, SniffRule r) {
        String out = text;
        if (r == null) return out;
        for (String rx : r.regex) {
            String s = rx == null ? "" : rx.trim();
            if (s.isEmpty() || !s.contains("#")) continue;
            try {
                out = java.util.regex.Pattern.compile(s, java.util.regex.Pattern.DOTALL)
                        .matcher(out).replaceAll("");
            } catch (Throwable t) {
                core.LogBuffer.warn("ads", "坏正则已跳过：" + core.LogBuffer.scrub(s));
            }
        }
        return out;
    }

    /**
     * 本清单适用哪条规则：m3u8 host 或任一分片 host 命中 hosts 表即算。
     *
     * <p>分片 host 也要参与匹配——配置里的 `ffzy`/`lz` 这类是 CDN 分片域名，
     * 而 m3u8 常在另一个域名上。只比清单 host 会让大部分规则永远不生效。
     */
    private static SniffRule playbackAdRule(String playlistUrl, String text, String baseUrl) {
        java.util.List<SniffRule> rules = loadRules();
        if (rules.isEmpty()) return null;
        StringBuilder hosts = new StringBuilder();
        try {
            String h = new URL(playlistUrl).getHost();
            if (h != null) hosts.append(h.toLowerCase());
        } catch (Exception ignored) {
            /* 相对地址或解析失败：只靠分片 host 也能判 */
        }
        int distinct = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            try {
                String h = new URL(resolveUrl(baseUrl, t)).getHost();
                if (h != null && hosts.indexOf(h.toLowerCase()) < 0) {
                    hosts.append(',').append(h.toLowerCase());
                    // 够判定了就停：上千个分片全解析一遍纯属浪费
                    if (++distinct >= 8) break;
                }
            } catch (Exception ignored) {
            }
        }
        String h = hosts.toString().toLowerCase();
        for (SniffRule r : rules) {
            for (String want : r.hosts) {
                if (matchHost(h, want)) return r;
            }
        }
        return null;
    }

    private static double playlistDuration(String text) {
        double sum = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("#EXTINF:")) continue;
            int comma = t.indexOf(',');
            String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
            try {
                sum += Double.parseDouble(d.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return sum;
    }

    private static int playlistSegments(String text) {
        int n = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) n++;
        }
        return n;
    }

    /**
     * 把清单里的分片/KEY 地址改写成代理地址，并按需跳过广告分片。
     *
     * <p>必须是"索引循环 + EXTINF 预读"：广告规则删的是
     * {@code #EXTINF} **和它下面那条 URI** 一对，单遍无状态循环做不到。
     *
     * @param adDur 要整对删除的 EXTINF 时长；null = 不按规则删
     */
    private static PlaylistOut buildProxiedPlaylist(String text, String baseUrl, String referer,
                                                    String ua, String selfBase,
                                                    String extraHeaders,
                                                    java.util.Set<Double> adDur) throws IOException {
        PlaylistOut out = new PlaylistOut();
        StringBuilder sb = new StringBuilder(text.length() + 256);
        boolean skipUri = false;
        double pendingDur = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                if (t.startsWith("#EXTINF:") && adDur != null && !adDur.isEmpty()) {
                    int comma = t.indexOf(',');
                    String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
                    boolean hit = false;
                    try {
                        double dur = Double.parseDouble(d.trim());
                        for (double want : adDur) {
                            // 0.02 与上游一致：EXTINF 常带 6 位小数，精确比较永远不相等
                            if (Math.abs(dur - want) <= 0.02) {
                                hit = true;
                                break;
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                    if (hit) {
                        skipUri = true;
                        continue;
                    }
                    pendingDur = parseExtinf(t);
                }
                // EXT-X-KEY / EXT-X-MAP 里的 URI 也要代理
                if (t.contains("URI=\"")) {
                    int a = t.indexOf("URI=\"") + 5;
                    int b = t.indexOf('"', a);
                    if (b > a) {
                        String inner = t.substring(a, b);
                        // 必须按 URL 规则解析：直接 baseUrl+inner 在 inner 以 "/" 开头时
                        // 会把路径拼坏（实测荐片的 AES key 变成 normal/1649851//api/...）
                        String abs = resolveUrl(baseUrl, inner);
                        t = t.substring(0, a)
                                + proxyUrl(abs, referer, ua, selfBase, extraHeaders)
                                + t.substring(b);
                    }
                }
                sb.append(t).append('\n');
                continue;
            }
            if (skipUri) {
                skipUri = false;
                pendingDur = 0;
                continue;
            }
            String abs = resolveUrl(baseUrl, t);
            // ads 表过滤（默认关闭，policy.filterAds=true 才生效）。
            //
            // 澄清语义：上游的 `ads` 只用于 WebView 嗅探器防广告跳转
            //（WebViewRules.shouldIgnore），不是媒体黑名单。拿它过滤分片
            // 是我们自己的用法——配置里若把整条 CDN 写进 ads 会误杀，
            // 所以必须显式开启，不能默认套用。
            if (filterAdsEnabled() && isAdHost(abs)) {
                pendingDur = 0;
                continue;
            }
            out.keptDur += pendingDur;
            pendingDur = 0;
            out.segs++;
            sb.append(proxyUrl(abs, referer, ua, selfBase, extraHeaders)).append('\n');
        }
        out.body = sb.toString();
        return out;
    }

    private static double parseExtinf(String t) {
        int comma = t.indexOf(',');
        String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
        try {
            return Double.parseDouble(d.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 请求头透传

    /**
     * 由代理自己决定的头：调用方给了也不能覆盖。
     *
     * <p>`Range` 尤其不能透传——分片请求的 Range 由播放器每一跳各自给，
     * 透传一个旧的会让上游返回 416。
     */
    private static final java.util.Set<String> FORBIDDEN_HEADERS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "host", "connection", "content-length", "content-type",
                    "transfer-encoding", "range", "accept-encoding", "te",
                    "upgrade", "proxy-authorization", "proxy-connection"));

    /**
     * 解析 `headers` 参数（JSON 对象）。
     *
     * <p>存在的原因：源站的鉴权头不止 Referer/UA，Cookie、Origin、自定义 token
     * 都是常见形态。原生播放器（ExoPlayer）拿的是**全部头**，代理只转
     * Referer/UA 的话这类源会在 Web 端永久 403——"原生能播、我们播不了"。
     */
    private static java.util.Map<String, String> parseHeaderMap(String json) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONObject o = new JSONObject(json);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String kl = k == null ? "" : k.trim().toLowerCase();
                if (kl.isEmpty() || FORBIDDEN_HEADERS.contains(kl)) continue;
                String v = o.optString(k, "");
                // 换行等于请求头注入，直接丢
                if (v == null || v.isEmpty() || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) continue;
                out.put(k.trim(), v);
                if (out.size() >= 24) break;
            }
        } catch (Throwable ignored) {
            /* 坏 JSON 就当没有额外头，不影响正常播放 */
        }
        return out;
    }

    /** 规范化成可回写进分片 URL 的 JSON 串；太长/为空返回 ""。 */
    private static String normalizeExtraHeaders(String raw) {
        java.util.Map<String, String> m = parseHeaderMap(raw);
        if (m.isEmpty()) return "";
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, String> e : m.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            String s = o.toString();
            return s.length() > 2048 ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    private static void applyExtraHeaders(HttpURLConnection c, java.util.Map<String, String> h) {
        for (java.util.Map.Entry<String, String> e : h.entrySet()) {
            try {
                c.setRequestProperty(e.getKey(), e.getValue());
            } catch (Throwable ignored) {
                /* 非法头名（含空格等）跳过，不影响其余头 */
            }
        }
    }

    /* ------------------------------------------------------------------
     * 分片预取（2026-12-05）
     *
     * 为什么在服务端做：hls.js 每个 level 同时只有一个分片在加载（串行），
     * 客户端没法"多请求并发"；而源站常见的是**单连接限速**——服务端开
     * 两条连接去拉"当前片 + 下一片"，总吞吐就能翻倍，还把下一片的
     * 首字节延迟清零。客户端开 slow=1 才预取，避免快源白占内存。
     * ------------------------------------------------------------------ */

    /** 预取缓存上限（字节）；单片 >8MB 不缓存（4K 片也可能这么大，别撑爆） */
    private static final int PREFETCH_MAX_BYTES = 64 * 1024 * 1024;
    private static final int PREFETCH_MAX_ITEM_BYTES = 8 * 1024 * 1024;
    /** 预取总量计数（PREFETCH 淘汰时同步扣减） */
    private static final java.util.concurrent.atomic.AtomicLong PREFETCH_BYTES =
            new java.util.concurrent.atomic.AtomicLong();

    /** LRU：访问序淘汰，get/put 都要走同一把锁（synchronizedMap 保证） */
    private static final java.util.Map<String, byte[]> PREFETCH =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, byte[]>(
                    64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, byte[]> e) {
                    if (PREFETCH_BYTES.get() <= PREFETCH_MAX_BYTES) return false;
                    PREFETCH_BYTES.addAndGet(-(long) e.getValue().length);
                    return true;
                }
            });

    /** 预取只用 2 条后台连接：再多就开始和当前播放抢带宽了 */
    private static final java.util.concurrent.ExecutorService PREFETCH_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "frag-prefetch");
                t.setDaemon(true);
                return t;
            });

    private static void prefetchPut(String url, byte[] data) {
        if (data == null || data.length == 0 || data.length > PREFETCH_MAX_ITEM_BYTES) return;
        byte[] old = PREFETCH.put(url, data);
        if (old != null) PREFETCH_BYTES.addAndGet((long) data.length - old.length);
        else PREFETCH_BYTES.addAndGet((long) data.length);
    }

    /** 取走（一次性）：预取的字节就是为这一次请求准备的 */
    private static byte[] prefetchTake(String url) {
        byte[] d = PREFETCH.remove(url);
        if (d != null) PREFETCH_BYTES.addAndGet(-(long) d.length);
        return d;
    }

    /** 分片响应的 Content-Type（预取命中时本地拼，不再问上游） */
    private static String fragContentType(String url) {
        String p = url.toLowerCase();
        int q = p.indexOf('?');
        if (q > 0) p = p.substring(0, q);
        if (p.endsWith(".ts")) return "video/mp2t";
        return "video/mp4";
    }

    /**
     * 后台拉一片进 LRU。失败静默：预取只是加速，失败就当没这回事，
     * 播放器到时候正常走 /api/proxy/stream。
     */
    private static void prefetchOne(String url, String referer, String ua, String extraHeaders) {
        try {
            if (PREFETCH.containsKey(url)) return;
            HttpURLConnection c = openStream(url, referer, ua);
            c.setConnectTimeout(12_000);
            c.setReadTimeout(20_000);
            applyExtraHeaders(c, parseHeaderMap(extraHeaders));
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                c.disconnect();
                return;
            }
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16_384];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > PREFETCH_MAX_ITEM_BYTES) break;
            }
            in.close();
            c.disconnect();
            prefetchPut(url, bos.toByteArray());
        } catch (Exception e) {
            core.LogBuffer.warn("stream", "prefetch fail " + core.LogBuffer.scrub(url)
                    + " " + e.getClass().getSimpleName());
        }
    }

    /**
     * GET /api/proxy/prefetch?url=...&url2=...&referer=&ua=&headers=
     *
     * <p>客户端在慢源模式里，每播完一片就把下一片的地址递过来；
     * 这条端点把预取排队后立刻返回，不占分片代理的槽（拉片在 PREFETCH_POOL）。
     */
    private static void handleFragPrefetch(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String url = q.get("url");
        if (url == null || url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!core.UrlSafety.isSafeMediaUrl(url)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        // 只有明确的视频分片才值得预取：清单/密钥请求会被立即消费，预取纯浪费
        if (!looksVideoUrl(url)) {
            sendJson(ex, 200, "{\"code\":0,\"msg\":\"not a fragment, skipped\"}");
            return;
        }
        String referer = q.getOrDefault("referer", "");
        String ua = q.getOrDefault("ua", "");
        if (referer.isEmpty()) referer = defaultHeader("Referer");
        if (ua.isEmpty()) ua = defaultHeader("User-Agent");
        if (ua.isEmpty()) ua = "Mozilla/5.0";
        String extraHeaders = normalizeExtraHeaders(q.get("headers"));
        String url2 = q.getOrDefault("url2", "");
        // lambda 只捕 effectively-final：上面给过默认值的变量要复制一份
        final String fr = referer;
        final String fu = ua;
        final String fu2 = url2;
        final String fh = extraHeaders;
        boolean hit = PREFETCH.containsKey(url);
        if (!hit) {
            PREFETCH_POOL.execute(() -> prefetchOne(url, fr, fu, fh));
        }
        if (!url2.isEmpty() && core.UrlSafety.isSafeMediaUrl(url2)
                && looksVideoUrl(url2) && !PREFETCH.containsKey(url2)) {
            PREFETCH_POOL.execute(() -> prefetchOne(url2, fr, fu, fh));
        }
        sendJson(ex, 200, "{\"code\":0,\"hit\":" + hit
                + ",\"cached\":" + PREFETCH.size()
                + ",\"bytes\":" + PREFETCH_BYTES.get() + "}");
    }

    /**
     * POST /api/proxy/test：用当前代理配置请求一个目标，回出口结果。
     *
     * <p>只回"代理配置 + 目标响应码"，不回响应体——它要能在设置页安全地
     * 反复点，也不该把任意 URL 的内容带进诊断包。
     */
    private static void handleProxyTest(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        String target = "https://www.baidu.com/";
        try {
            JSONObject in = new JSONObject(body);
            String u = in.optString("url", "").trim();
            if (!u.isEmpty()) target = u;
        } catch (Throwable ignored) {
        }
        /*
         * 目标由调用方给，必须挡掉内网/回环：这个端点只回状态码与错误，
         * 但仍是一个"盲 SSRF"入口（可被拿来探端口/云元数据）。
         * 先按字面 host 判，再做一次系统 DNS 解析复核（防 DNS rebinding）；
         * 解析失败时放行——配代理的常见原因正是本机 DNS 不可用，
         * 这时应由代理服务器去解析。
         */
        String reject = null;
        if (target.length() > 2048) {
            reject = "目标地址过长";
        } else {
            try {
                java.net.URI tu = new java.net.URI(target);
                String scheme = tu.getScheme() == null ? "" : tu.getScheme().toLowerCase(java.util.Locale.ROOT);
                String host = tu.getHost();
                String bare = host != null && host.startsWith("[") && host.endsWith("]")
                        ? host.substring(1, host.length() - 1) : host;
                if (!("http".equals(scheme) || "https".equals(scheme))) {
                    reject = "只支持 http(s) 目标";
                } else if (bare == null || bare.isEmpty()
                        || isLoopbackHost(host) || isPrivateHost(host)
                        || "0.0.0.0".equals(bare) || "::1".equals(bare)) {
                    reject = "目标必须是公网地址";
                } else {
                    try {
                        for (java.net.InetAddress a : java.net.InetAddress.getAllByName(bare)) {
                            /*
                             * 只挡真正的内网/回环/链路本地。不能直接用
                             * UrlSafety.isBlockedAddress：它还挡 198.18/15
                             * （fake-ip）与 100.64/10（CGNAT），而用户开了
                             * OpenClash / Tailscale 时正是这些段——会把
                             * 正常的公网域名误判成内网（实测 baidu 正常、
                             * test-streams.mux.dev 被判 198.18.x）。
                             */
                            if (a.isAnyLocalAddress() || a.isLoopbackAddress()
                                    || a.isLinkLocalAddress() || a.isSiteLocalAddress()) {
                                reject = "目标必须是公网地址";
                                break;
                            }
                        }
                    } catch (java.net.UnknownHostException dnsFail) {
                        // DNS 不可用（可能正需要代理）：交给代理侧解析
                    }
                }
            } catch (Throwable bad) {
                reject = "目标地址不合法";
            }
        }
        if (reject != null) {
            sendJson(ex, 400, new JSONObject().put("ok", false).put("error", reject).toString());
            return;
        }
        core.Outbound.Config cfg = core.Outbound.config();
        JSONObject out = new JSONObject();
        out.put("proxyEnabled", cfg.enabled);
        out.put("proxyType", cfg.enabled ? (cfg.socks ? "socks5" : "http") : "");
        out.put("proxyHost", cfg.host);
        out.put("proxyPort", cfg.port);
        out.put("target", target);
        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) core.Outbound.open(new URL(target));
            c.setConnectTimeout(cfg.enabled ? cfg.connectTimeoutMs : 8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "meow-proxy-test/1");
            int code = c.getResponseCode();
            out.put("ok", true);
            out.put("code", code);
        } catch (Throwable t) {
            out.put("ok", false);
            out.put("error", core.Outbound.scrub(String.valueOf(t)));
        } finally {
            if (c != null) c.disconnect();
            out.put("ms", System.currentTimeMillis() - t0);
        }
        sendJson(ex, 200, out.toString());
    }

    private static void handleStream(HttpExchange ex) throws IOException {
        /*
         * 多包：分片代理的 headers/hosts/ads/rules 按站点所属包取。
         * 前端在代理 URL 上带 site；老客户端不带 → 顶层表，行为不变。
         */
        Map<String, String> q0 = query(ex);
        String site = q0.getOrDefault("site", "");
        core.SiteCtx.set(site, packOf(site));
        try {
            handleStreamInner(ex);
        } finally {
            core.SiteCtx.clear();
        }
    }

    private static void handleStreamInner(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String url = q.get("url");
        if (url == null || url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        // hosts 表映射必须在 SSRF 校验**之前**：校验的应该是真正要连的地址。
        // 反过来的话 `fake.local=192.168.1.2` 这种映射永远过不了校验
        // （域名解析不出来 → 判不安全），表现为"配了 hosts 却没生效"。
        String[] mappedEntry = mapHost(url);
        url = mappedEntry[0];
        // SSRF 入口校验：目标完全由调用方给，不挡就等于开放正向代理。
        // 用宽松档（允许局域网），因为自建片源在 192.168/10.x 上是真实场景；
        // 回环与链路本地（云元数据 169.254.169.254）仍然拒绝。
        /*
         * 内置红果源：/hongguo/stream 可能在 127.0.0.1:<runtime port>（PC/TV/iOS）
         * 或 docker 服务名 drpy:9330（Docker），必须放行「正好是自家 Node 运行时」
         * 的回环/内网地址；其余回环照旧被 SSRF 防线拒。
         */
        boolean runtimeOwn = isRuntimeOwnUrl(url);
        if (!runtimeOwn && !core.UrlSafety.isSafeMediaUrl(url)) {
            // 记一条 warn：诊断层要靠它判「分片被 SSRF 防线挡了」。
            // url 先 scrub 再落库，避免把带 token 的源地址写进日志面板。
            core.LogBuffer.warn("stream", "blocked ssrf " + core.LogBuffer.scrub(url));
            /*
             * 451 而不是 403（2026-12-15）。
             *
             * 前端 playError 以前把 403 归一到「这条线路已被源站拒绝，大概率已失效」，
             * 于是每次 SSRF 误挡都把一个能播的地址报成"源站拒绝"——诊断方向
             * 完全指向错误的方向，真正的解决办法（换原生播放器 / 关掉代理）就藏起来了。
             * 451 = 本机策略拦截，前端单独给文案。
             */
            ex.getResponseHeaders().set("X-Meow-Block", "ssrf");
            sendJson(ex, 451, "{\"code\":\"ssrf_blocked\",\"msg\":\"本机安全策略拦截了这个地址\",\"ok\":false}");
            return;
        }
        String referer = q.getOrDefault("referer", "");
        String ua = q.getOrDefault("ua", "");
        // headers 表只做兜底：调用方（spider → 前端 → 这里）给的永远优先
        if (referer.isEmpty()) referer = defaultHeader("Referer");
        if (ua.isEmpty()) ua = defaultHeader("User-Agent");
        if (ua.isEmpty()) ua = "Mozilla/5.0";
        String range = ex.getRequestHeaders().getFirst("Range");
        /*
         * 额外请求头（JSON）。Referer/UA 单独走参数是为了兼容老地址；
         * 其余（Cookie / Origin / 自定义 token）从这里透传。
         * 只保留白名单外的普通头，长度上限 2KB，换行直接丢。
         */
        String extraHeaders = normalizeExtraHeaders(q.get("headers"));
        java.util.Map<String, String> extraMap = parseHeaderMap(extraHeaders);

        /*
         * 分片预取命中（2026-12-05）：内存直吐，TTFB≈0。
         * 只对"无 Range 的视频分片"生效——mp4 按 Range 拉的部分请求，内存里
         * 那份整片数据对不上偏移，宁可回源也别给错数据。
         */
        if (range == null && looksVideoUrl(url)) {
            byte[] pre = prefetchTake(url);
            if (pre != null) {
                core.Trace.count("stream.prefetch", true, 1, null);
                applyCors(ex);
                Headers preOut = ex.getResponseHeaders();
                preOut.set("Content-Type", fragContentType(url));
                preOut.set("Accept-Ranges", "bytes");
                ex.sendResponseHeaders(200, pre.length);
                ex.getResponseBody().write(pre);
                ex.close();
                return;
            }
        }

        // 手动跟随重定向，而不是让 HttpURLConnection 自己跟：
        // 自动跟随的连接目标不经任何检查，一个公网 URL 跳 302 到
        // http://169.254.169.254/ 就能读到云凭据。每一跳都用严格档复核。
        HttpURLConnection c;
        int code;
        String current = url;
        int hop = 0;
        /*
         * 红果门面 /hongguo/stream 会先整集下载 + 解密 + 减壳再回头（首字节可能要
         * 几十秒到几分钟），普通源站的 20s 等头护栏会把它当死源掐掉。只对
         * 「正好指向自家 Node 运行时」的地址放宽：等头 5 分钟、正文 2 分钟。
         */
        final int headReadMs = runtimeOwn ? 300_000 : 20_000;
        final int bodyReadMs = runtimeOwn ? 120_000 : 30_000;
        try {
            while (true) {
                String[] mapped = mapHost(current);
                c = openStream(mapped[0], referer, ua);
                if (!mapped[1].isEmpty()) c.setRequestProperty("Host", mapped[1]);
                c.setInstanceFollowRedirects(false);
                /*
                 * 首字节护栏（2026-12-05）：connect 12s / 等头 20s。
                 * 客户端 TTFB 是 15s——它先超时就会掐断连接，但**槽还在我们手里**，
                 * 上游慢时这个槽要被白占 30~45s。把头阶段压到 20s（拿不到头就
                 * 504 释放），正文阶段在拿到响应码后再放宽到 30s。
                 */
                c.setConnectTimeout(12_000);
                c.setReadTimeout(headReadMs);
                c.setRequestProperty("User-Agent", ua);
                if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                if (range != null) c.setRequestProperty("Range", range);
                applyExtraHeaders(c, extraMap);

                try {
                    code = c.getResponseCode();
                } catch (java.io.IOException sslErr) {
                    /*
                     * ★ 握手阶段就失败时，下面那段"按状态码回退"根本走不到
                     * （实测 2026-11-28，XGIMI 投影仪 Android 9）。
                     *
                     * DoH 拿到的是直连节点；它若已换成 Let's Encrypt 新根链
                     * （YR2 → Root YR → 跨签名 X1），老 Android 的根证书库构建
                     * 不出这条链，getResponseCode() 直接抛
                     * `SSLHandshakeException: Handshake failed`。而同一时刻系统
                     * DNS 走代理/fake-ip 连的是另一个节点，TLS 反而正常
                     * （实测 safeDns=false 时同一个 m3u8 立刻 200）。
                     *
                     * 所以 SSL 类失败 + 开着 safeDns 时退回域名直连重试一次；
                     * 超时不回退——那多半是节点真挂了，回退只会多耗一轮。
                     */
                    if (!(sslErr instanceof javax.net.ssl.SSLException)
                            || !loadPolicy().optBoolean("safeDns", false)) {
                        throw sslErr;
                    }
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                    c = (HttpURLConnection) new URL(current).openConnection();
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(12_000);
                    c.setReadTimeout(headReadMs);
                    c.setRequestProperty("User-Agent", ua);
                    if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                    if (range != null) c.setRequestProperty("Range", range);
                    applyExtraHeaders(c, extraMap);
                    code = c.getResponseCode();
                }
                // 安全 DNS 把域名换成 IP 直连，某些 CDN（如 mux.dev）依赖 SNI 做路由，
                // 会返回 421。这种情况下退回正常解析重试一次，避免安全 DNS 反而弄坏别的站点。
                if (code == 421 || code == 400 || code == 502 || code == 503) {
                    JSONObject policy = loadPolicy();
                    if (policy.optBoolean("safeDns", false)) {
                        try {
                            c.disconnect();
                        } catch (Exception ignored) {
                        }
                        c = (HttpURLConnection) new URL(current).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(12_000);
                        c.setReadTimeout(headReadMs);
                        c.setRequestProperty("User-Agent", ua);
                        if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                        if (range != null) c.setRequestProperty("Range", range);
                        applyExtraHeaders(c, extraMap);
                        try {
                            code = c.getResponseCode();
                        } catch (IOException e) {
                            code = 502;
                        }
                    }
                }

                boolean redirect = code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308;
                if (!redirect) break;

                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":\"redirect without location\"}");
                    return;
                }
                if (hop++ >= MAX_PROXY_REDIRECTS) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":\"too many redirects\"}");
                    return;
                }
                String next = resolveUrl(current, loc);
                if (!core.UrlSafety.isSafeHttpUrl(next)) {
                    core.LogBuffer.warn("proxy", "blocked redirect " + core.LogBuffer.scrub(current) + " -> " + core.LogBuffer.scrub(next));
                    // 451 见上面 ssrf 分支的注释：这个是"本机拦截"，不是源站拒绝
                    ex.getResponseHeaders().set("X-Meow-Block", "redirect");
                    sendJson(ex, 451, "{\"code\":\"ssrf_blocked\",\"msg\":\"本机安全策略拦截了跳转目标\",\"ok\":false}");
                    return;
                }
                current = next;
            }
        } catch (IOException e) {
            // 代理失败必须留痕：否则"偶尔进不去播放页"永远查不到原因
            core.LogBuffer.warn("stream", "代理失败 " + core.LogBuffer.scrub(url) + " -> " + e);
            // 播放/直播拉流也按 host:port 记一笔：这两个场景的"黑屏"最容易被
            // 误判成播放器问题，其实常常是出站端口被拦（见 EgressStats 的注释）
            core.EgressStats.recordFromUrl(current, e, "播放");
            sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(String.valueOf(e)) + "}");
            return;
        }
        Headers out = ex.getResponseHeaders();
        // 头阶段已过（首字节护栏解除）→ 正文放宽到 30s：慢源一片 30s 内
        // 字节间隔是正常的，只在真正断流 30s 时才放弃
        try {
            c.setReadTimeout(bodyReadMs);
        } catch (Exception ignored) {
            /* 连接可能已被对端关闭 */
        }
        String ct = c.getContentType();
        // 用最终地址（跟随重定向之后）判断与解析相对路径：
        // 源站常见 302 到另一个主机/目录，拿最初的 url 当基准会把分片拼错。
        String lower = current.toLowerCase();
        boolean looksM3u8 = lower.contains(".m3u8") || (ct != null && ct.contains("mpegurl"));

        if (looksM3u8 && code < 400) {
            // m3u8：读出内容，把分片/子清单 URL 改写成本代理
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();
            c.disconnect();

            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            // 有些"源"返回 HTML 或广告占位（甚至 ASCII 艺术），不是真 m3u8。
            // 真清单必须以 #EXTM3U 开头；否则原样透传，避免把垃圾当清单重写。
            if (!text.trim().startsWith("#EXTM3U")) {
                byte[] raw = bos.toByteArray();
                out.set("Content-Type", ct == null ? "text/plain; charset=utf-8" : ct);
                applyCors(ex);
                ex.sendResponseHeaders(200, raw.length);
                ex.getResponseBody().write(raw);
                ex.close();
                return;
            }

            String baseUrl = current.substring(0, current.lastIndexOf('/') + 1);
            /*
             * 子清单/分片一律改写成「以 / 开头的路径」，由播放器按清单自身 URL 解析。
             *
             * 不能拼外部绝对基址：基址只能靠 Host/Referer/X-Forwarded-Proto 猜，而飞牛
             * App 走外网访问中继时三者互相矛盾——实测 Host 被改写成内网 IP
             * （192.168.1.20）、X-Forwarded-Proto 写 http，Referer 却还是
             * https://office.xxx:58223/。猜错的结果是 http://192.168.1.20/app/meow/…
             * 打到 80 端口（无人监听），症状是 master 200、子清单/分片一条都不发
             * （hls.js levelLoadError），PC 浏览器走局域网 http 却正常。
             *
             * 只取网关注入的 X-Forwarded-Prefix：直连 30010 → /api/proxy/stream?…，
             * 网关 → /app/meow/api/proxy/stream?…；协议/域名/端口全继承清单 URL，
             * https 页面也就不会再拿到 http 子地址。
             */
            String selfBase = forwardedPrefix(ex);

            PlaylistOut po = buildProxiedPlaylist(text, baseUrl, referer, ua, selfBase,
                    extraHeaders, null);

            /*
             * 广告分片（TVBox `rules` 表的**播放器语义**）。
             *
             * 只有显式开了 filterAds 才动：规则来自网上，配置作者写的正则
             * 一旦过宽就能把整集删空，所以默认不启用。
             *
             * 两条护栏缺一不可（配置写错是最常见的广告 bug）：
             *   · 一个分片都不剩 → 回退原文
             *   · 删掉超过一半时长 → 回退原文
             * 没有护栏时用户看到的是 hls.js 的"没有可播档位"，
             * 根本不会想到是去广告规则干的。
             */
            if (filterAdsEnabled()) {
                SniffRule ad = playbackAdRule(current, text, baseUrl);
                if (ad != null) {
                    String work = applyAdTextRules(text, ad);
                    PlaylistOut cut = buildProxiedPlaylist(work, baseUrl, referer, ua, selfBase,
                            extraHeaders, adDurations(ad));
                    double orig = playlistDuration(text);
                    int removed = playlistSegments(text) - cut.segs;
                    if (cut.segs == 0 || (orig > 0 && cut.keptDur < orig * 0.5)) {
                        core.LogBuffer.warn("ads", "规则「" + ad.name + "」删得过多（剩 "
                                + cut.segs + " 片 / " + Math.round(cut.keptDur)
                                + "s），已回退原清单");
                    } else if (removed > 0) {
                        po = cut;
                        core.LogBuffer.info("ads", "规则「" + ad.name + "」删除 " + removed
                                + " 个分片（保留 " + Math.round(cut.keptDur) + "s）");
                    }
                }
            }
            byte[] data = po.body.getBytes(StandardCharsets.UTF_8);
            out.set("Content-Type", "application/vnd.apple.mpegurl");
            applyCors(ex);
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
            return;
        }

        // 普通二进制流（mp4 / ts / key）：透传，保留 Range 语义
        //
        // ★ 「假流」识别：请求的是视频分片，上游却回 image/*。
        //
        // 实测（AppRJ 的 603 个分片）：清单本身完全合法，但每个 .ts 打开都是
        // 一张 PNG 占位图（首字节 0x89）。播放器侧表现是"能加载清单、起播就
        // 解码失败"，用户看到的只是一句"解码错误"，完全不知道是源站在放广告图。
        // 这里直接判死并给出可读原因，前端据此把这条线路记为失败、自动换线
        // （比让它慢慢解码失败快得多，也不会白占带宽）。
        //
        // 判据用请求的扩展名而不是"猜内容"：只有 .ts/.m4s/.mp4 这类**明确是视频**
        // 的请求才做这个检查，避免把正常的海报请求误判。
        if (ct != null && ct.toLowerCase().startsWith("image/") && looksVideoUrl(current)) {
            core.LogBuffer.warn("proxy", "fake stream: " + core.LogBuffer.scrub(current)
                    + " -> " + ct);
            // 手工拼 JSON：android-json 的 put 抛受检 JSONException，
            // 在这条 path 上再加 try/catch 只会把代码弄乱（sendError 同理）。
            applyCors(ex);
            ex.getResponseHeaders().set("X-Meow-Fake-Stream", "1");
            ex.getResponseHeaders().set("Access-Control-Expose-Headers", "X-Meow-Fake-Stream");
            sendText(ex, 502, "{\"code\":-1,\"fakeStream\":true,\"msg\":"
                    + JSONObject.quote("该线路返回的不是视频（" + ct + "），请换线路") + "}",
                    "application/json; charset=utf-8");
            c.disconnect();
            return;
        }
        applyCors(ex);
        out.set("Access-Control-Expose-Headers",
                "Content-Length,Content-Range,Accept-Ranges,"
                        + "X-Danmaku-Source,X-Danmaku-Count,X-Danmaku-Total,X-Danmaku-Empty,"
                        + "X-Danmaku-Empty-Kind,X-Danmaku-Reason,X-Danmaku-Params");
        if (ct != null) out.set("Content-Type", ct);
        /*
         * DLNA 严格端（实测 Windows Media Player 类 DMR）会先看这两个头再决定
         * 要不要起播：缺 contentFeatures 时只把 URI 存下来，NrTracks 保持 0、
         * 永远不取流。只对视频二进制加，m3u8 不走这里。
         */
        if (ct != null && ct.toLowerCase().startsWith("video/")) {
            out.set("contentFeatures.dlna.org",
                    "DLNA.ORG_OP=01;DLNA.ORG_CI=0;"
                            + "DLNA.ORG_FLAGS=01700000000000000000000000000000");
            out.set("transferMode.dlna.org", "Streaming");
        }
        String cr = c.getHeaderField("Content-Range");
        if (cr != null) out.set("Content-Range", cr);
        out.set("Accept-Ranges", "bytes");
        String cl = c.getHeaderField("Content-Length");
        long len = cl == null ? -1 : Long.parseLong(cl);
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ex.sendResponseHeaders(code, len > 0 ? len : 0);
        OutputStream os = ex.getResponseBody();
        if (in != null) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            in.close();
        }
        os.close();
        c.disconnect();
    }

    /**
     * URL 是否明确指向视频分片。
     *
     * <p>只看路径扩展名，不看 query（分片地址普遍带 `?sign=…&t=…`）。
     * 用于「假流检测」：只有可能是视频的请求才值得校验上有没有谎报类型。
     */
    private static boolean looksVideoUrl(String url) {
        if (url == null) return false;
        String path = url;
        int q = path.indexOf('?');
        if (q > 0) path = path.substring(0, q);
        String p = path.toLowerCase();
        return p.endsWith(".ts") || p.endsWith(".m4s") || p.endsWith(".mp4")
                || p.endsWith(".m4v") || p.endsWith(".flv") || p.endsWith(".mkv")
                || p.endsWith(".webm") || p.endsWith(".mov") || p.endsWith(".aac")
                || p.endsWith(".m4a") || p.endsWith(".mp3");
    }

    /**
     * 把清单里的相对 URI 解析成绝对 URL。
     *
     * 不能直接 baseUrl + uri：当 uri 以 "/" 开头时（很多源这样写密钥地址），     * 必须替换掉整个 path，否则会拼成 `normal/1649851//api/v2/...` 这种坏路径。
     */
    private static String resolveUrl(String baseUrl, String uri) {
        if (uri == null || uri.isEmpty()) return baseUrl;
        String ref = uri.trim();
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        try {
            int sep = baseUrl.indexOf("://");
            if (sep < 0) return baseUrl + ref;
            String scheme = baseUrl.substring(0, sep + 3);
            int authStart = sep + 3;
            int i = authStart;
            while (i < baseUrl.length()) {
                char ch = baseUrl.charAt(i);
                if (ch == '/' || ch == '?' || ch == '#') break;
                i++;
            }
            if (ref.startsWith("//")) return baseUrl.substring(0, sep + 1) + ref;
            String authority = baseUrl.substring(authStart, i);
            String baseRest = baseUrl.substring(i);
            int cut = baseRest.length();
            int q = baseRest.indexOf('?');
            int f = baseRest.indexOf('#');
            if (q >= 0) cut = Math.min(cut, q);
            if (f >= 0) cut = Math.min(cut, f);
            String basePath = baseRest.substring(0, cut);
            String suffix = "";
            int qr = ref.indexOf('?');
            int fr = ref.indexOf('#');
            int endRef = ref.length();
            if (qr >= 0) endRef = Math.min(endRef, qr);
            if (fr >= 0) endRef = Math.min(endRef, fr);
            String refPath = ref.substring(0, endRef);
            suffix = ref.substring(endRef);
            String path;
            if (refPath.startsWith("/")) {
                path = refPath;
            } else {
                int lastSlash = basePath.lastIndexOf('/');
                String dir = lastSlash >= 0 ? basePath.substring(0, lastSlash + 1) : "/";
                path = dir + refPath;
            }
            return scheme + authority + normalizeUrlPath(path) + suffix;
        } catch (Exception e) {
            return baseUrl + ref;
        }
    }

    private static String normalizeUrlPath(String path) {
        boolean leading = path.startsWith("/");
        boolean trailing = path.endsWith("/");
        java.util.List<String> segs = new java.util.ArrayList<>();
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!segs.isEmpty()) segs.remove(segs.size() - 1);
                continue;
            }
            segs.add(seg);
        }
        StringBuilder sb = new StringBuilder();
        if (leading) sb.append('/');
        sb.append(String.join("/", segs));
        if (trailing && sb.length() > 0 && sb.charAt(sb.length() - 1) != '/') sb.append('/');
        if (sb.length() == 0) return "/";
        return sb.toString();
    }

    /**
     * 把绝对地址包成"经本代理"的地址。
     *
     * <p><b>必须是绝对地址</b>（实测踩过）：早期返回相对路径
     * {@code /api/proxy/stream?...}，而 m3u8 里的分片行会被播放器
     * <b>以清单自身的 URL 为基准</b>解析，于是
     * {@code https://cdn.example/movie/index.m3u8} 里的
     * {@code /api/proxy/stream?...} 被解析成
     * {@code https://cdn.example/api/proxy/stream?...} —— 打到源站必然 404。
     * 表现是"清单能拿到、一播就失败"，且多个源同时中招
     * （Gulu / AppRJ / Jianpian 实测均如此）。
     *
     * @param selfBase 外部可达的本服务基址，如 {@code http://192.168.1.10:30010}
     * @param extraHeaders 额外请求头的 JSON 串（可空）；分片请求必须一起带上，
     *                     否则首片用 Cookie 拿到了、后续分片又 403
     */
    private static String proxyUrl(String abs, String referer, String ua, String selfBase,
                                   String extraHeaders)
            throws IOException {
        StringBuilder sb = new StringBuilder(selfBase).append("/api/proxy/stream?url=")
                .append(URLEncoder.encode(abs, "UTF-8"));
        if (referer != null && !referer.isEmpty())
            sb.append("&referer=").append(URLEncoder.encode(referer, "UTF-8"));
        if (ua != null && !ua.isEmpty())
            sb.append("&ua=").append(URLEncoder.encode(ua, "UTF-8"));
        if (extraHeaders != null && !extraHeaders.isEmpty())
            sb.append("&headers=").append(URLEncoder.encode(extraHeaders, "UTF-8"));
        return sb.toString();
    }

    // ---------------------------------------------------------------- image

    /**
     * 图片代理。
     *
     * CatVod 的 vod_pic 常见形态：
     *   https://img3.doubanio.com/xxx.jpg@Referer=https://api.douban.com/@User-Agent=Mozilla/5.0 ...
     * 即 URL 后面用 @ 挂自定义请求头。浏览器直接请求会被防盗链拦，所以这里
     * 解析出真实 URL 和 header 后代理，并做本地缓存。
     */
    // ---------------------------------------------------------------- webdav

    // ---------------------------------------------------------------- library

    // ---------------------------------------------------------------- cache

    /**
     * 正在合并的集（id → 开始时间）。
     *
     * <p>作用有二：① 同一集被两个请求同时导出时，第二个不要重复跑 ffmpeg
     * （媒体文件动辄几百 MB，两个进程同时写同一目录会互相拖慢甚至写坏）；
     * ② 已经合了很久还没完成，说明卡住了，告诉调用方稍后再试而不是一直等。
     *
     * <p>用 ConcurrentHashMap + 时间戳而不是锁：导出是长任务（可能几十秒），
     * 持锁会让其它集的导出全部排队。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> MERGING =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 超过这个时长还占着，视为上一次合并异常退出（进程被杀/断电），允许重新开始。 */
    private static final long MERGE_STALE_MS = 10 * 60 * 1000L;

    /**
     * ffmpeg 合并的超时（秒）。
     *
     * <p>只做 {@code -c copy} 不转码，速度是磁盘带宽级别：1 小时 1080p 约
     * 5–15 秒。给 3 分钟足够任何正常情况；超过说明卡住了，必须杀掉——
     * 否则请求永久挂起、后端线程被占死。
     */
    private static final int FFMPEG_TIMEOUT_SEC = 180;

    private static java.nio.file.Path dir(java.nio.file.Path p) {
        return p.getParent();
    }

    /** 真正跑 ffmpeg 的部分；调用方负责 MERGING 的登记与清理。 */
    /** 导出文件名：剧名 + 集名，去掉文件系统不允许的字符。 */
    /** 同名文件不覆盖：追加 (2)(3)…，避免用户导出两次把上次的删掉。 */
    /** RFC 5987 形式的中文文件名；同时给一个 ASCII 兜底名。 */
    // ---------------------------------------------------------------- scrape

    /**
     * 刮削：把片名换成海报与年份。
     *
     * <p>GET  {@code /api/scrape?title=白夜追凶&year=2017}  单条
     * <br>POST {@code /api/scrape}  {@code {"groups":[{title,year}]}}  批量
     * <br>DELETE {@code /api/scrape}                       清空缓存
     *
     * <p><b>失败必须退化成文件名</b>：内网/离线环境刮不到是常态，
     * 刮削只是"更好看"，不能变成"打不开"。任何异常都返回 ok=false 但保留 title。
     */
    /**
     * DLNA 投屏。
     *
     * <p>GET  {@code /api/cast}                          发现设备
     * <br>POST {@code /api/cast}  {action, device, url, title, seconds}
     *
     * <p><b>为什么不缓存设备列表</b>：电视刚开机时 SSDP 响应可能慢半拍，
     * 缓存住"上次的列表"会让用户找不到刚打开的设备。发现本身只要 2.5 秒。
     */
    private static void handleCast(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            int timeout = 2500;
            try {
                timeout = Integer.parseInt(trimToEmpty(q.getOrDefault("timeout", "2500")));
            } catch (NumberFormatException ignored) {
            }
            List<core.Cast.Device> list = core.Cast.discover(Math.min(8000, Math.max(800, timeout)));
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("devices", core.Cast.toJson(list))
                    .put("count", list.size()).toString());
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        String action = trimToEmpty(in.optString("action", "play"));
        JSONObject devJson = in.optJSONObject("device");
        if (devJson == null) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"device required\"}");
            return;
        }
        core.Cast.Device d = core.Cast.fromJson(devJson);
        if (d.controlUrl.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"device 缺少 controlUrl，请重新发现\"}");
            return;
        }
        JSONObject r;
        switch (action) {
            case "pause":
                r = core.Cast.pause(d);
                break;
            case "stop":
                r = core.Cast.stop(d);
                break;
            case "seek":
                r = core.Cast.seek(d, Math.max(0, in.optInt("seconds", 0)));
                break;
            case "status":
                r = core.Cast.status(d);
                break;
            case "protocols":
                r = new JSONObject().put("ok", true).put("sink", core.Cast.protocols(d));
                break;
            case "play":
                /*
                 * 不带 url 的 play = 从暂停继续（前端 castToggle 的续播）；
                 * 带 url 仍走下面的推送逻辑，兼容老前端"重推当前集"的用法。
                 * 续播如果也 SetAVTransportURI，设备会回到 0 重新缓冲（实测乐播）。
                 */
                if (trimToEmpty(in.optString("url", "")).isEmpty()) {
                    r = core.Cast.resume(d);
                    break;
                }
                // fall through：带 url 的就是一次新的推送
            default: {
                String url = trimToEmpty(in.optString("url", ""));
                if (url.isEmpty()) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
                    return;
                }
                /*
                 * 老客户端 / PC 本机后端会把 127.0.0.1 的代理地址直接投出去，
                 * 而 UrlSafety 拒绝回环。这里先尝试改写成局域网旁路地址
                 * （白名单 + ct 令牌），改不了再交给校验给出拒绝。
                 */
                String peer = trimToEmpty(devJson.optString("host", ""));
                if (core.CastLan.port() <= 0) {
                    try {
                        startCastLan();
                    } catch (Exception ignored) {
                    }
                }
                String fixed = core.CastLan.rewriteLoopback(url, peer);
                if (!fixed.isEmpty()) url = fixed;
                // 只允许投我们自己的地址或局域网 http：让后端把任意 URL 推给电视，
                // 等于给了它一个"让内网设备去访问任意地址"的能力（SSRF 的变种）。
                if (!core.UrlSafety.isSafeMediaUrl(url)) {
                    sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
                    return;
                }
                r = core.Cast.play(d, url, trimToEmpty(in.optString("title", "")));
            }
        }
        sendJson(ex, 200, r.toString());
    }

    /**
     * 刮削端点。
     *
     * <pre>
     * POST   /api/scrape           {"groups":[{title,year}]}  批量补元数据
     * GET    /api/scrape?title=&amp;year=                         单条查询（走缓存）
     * GET    /api/scrape?title=&amp;year=&amp;refresh=1               单条强制重查（跳过缓存）
     * DELETE /api/scrape?title=&amp;year=                         解除这一条的绑定
     * DELETE /api/scrape                                     清空整个缓存
     * </pre>
     *
     * <p>带 title 的 DELETE 是「解除绑定」：删掉这条片名到豆瓣条目的映射，
     * 下次列目录会重新匹配。不带 title 才是原来的"清空全部"——
     * 两者共用一个方法，靠 title 是否为空区分，避免再加一个端点。
     */
    private static void handleScrape(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        String title = trimToEmpty(q.get("title"));
        // 片库 id：让缓存 key 带上库维度（两个库各有《教父》时不能共用一条）。
        // **可省略**——省略就是旧的全局条目，老客户端不受影响。
        String lib = trimToEmpty(q.get("lib"));
        int year = 0;
        try {
            year = Integer.parseInt(trimToEmpty(q.get("year")));
        } catch (Exception ignored) {
        }

        if ("DELETE".equalsIgnoreCase(method)) {
            if (title.isEmpty()) {
                sendJson(ex, 200, new JSONObject().put("ok", core.Scrape.clear()).toString());
                return;
            }
            boolean ok = core.Scrape.unbind(lib, title, year);
            sendJson(ex, 200, new JSONObject().put("ok", ok).put("title", title).toString());
            return;
        }
        if ("POST".equalsIgnoreCase(method)) {
            String body = read(ex.getRequestBody());
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            JSONArray groups = in.optJSONArray("groups");
            if (groups == null) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"groups required\"}");
                return;
            }
            // force 让「重新搜刮」不用先 DELETE 再 GET：一次请求拿到新结果，
            // 中途失败也不会留下"删了旧的、没拿到新的"的空窗。
            boolean force = in.optBoolean("refresh", false) || in.optBoolean("force", false);
            // lib 优先取 body（批量时前端一次带上），退到 query
            String postLib = trimToEmpty(in.optString("lib", ""));
            if (postLib.isEmpty()) postLib = lib;
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("items", core.Scrape.enrich(postLib, groups, force)).toString());
            return;
        }
        if (title.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"title required\"}");
            return;
        }
        boolean refresh = "1".equals(q.get("refresh")) || "true".equalsIgnoreCase(q.get("refresh"));
        sendJson(ex, 200, core.Scrape.lookup(lib, title, year, refresh).toString());
    }

    // ---------------------------------------------------------------- transcode

    /**
     * 起播前线路预检（#16）：GET {@code /api/line/probe?url=...&header=...}。
     *
     * <p>为什么不在浏览器里直接 fetch：源站基本都不给 CORS，跨域请求一律
     * TypeError，分不出"死链"和"没带 CORS 的活链"。由后端探活才准。
     *
     * <p>只做一件事：GET + {@code Range: bytes=0-1}，2 秒超时。
     *   · 2xx/3xx → ok（206 也正常，HLS 分片服务器常回 206）
     *   · 4xx/5xx → dead（403/404 换个线路更快，别等播放器 20 秒）
     *   · 连接失败/超时 → dead（2 秒都连不上，播放器也起不来）
     *   · 私网/非法 URL → unknown（不放行 SSRF，也不判死）
     *
     * <p>不跟 302：预检只判断"这个地址活着"，跟随会白拉一次跳转目标；
     * 播放器自己会跟。也不解析播放列表，只看状态码。
     */
    private static void handleLineProbe(HttpExchange ex) throws Exception {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        Map<String, String> q = query(ex);
        String url = trimToEmpty(q.get("url"));
        String header = trimToEmpty(q.get("header"));
        JSONObject out = new JSONObject();
        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            out.put("ok", false).put("state", "unknown").put("reason", "scheme");
            sendJson(ex, 200, out.toString());
            return;
        }
        // 与转码同一条 SSRF 防线：公网部署不允许借后端探内网。
        if (!core.UrlSafety.isSafeMediaUrl(url)
                && !Boolean.getBoolean("meow.test.allowLoopbackCache")) {
            out.put("ok", true).put("state", "unknown").put("reason", "unsafe");
            sendJson(ex, 200, out.toString());
            return;
        }
        long t0 = System.currentTimeMillis();
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            c.setRequestMethod("GET");
            c.setRequestProperty("Range", "bytes=0-1");
            c.setRequestProperty("Accept", "*/*");
            // 源站要的 UA/Referer（与转码同一份头；只取白名单键）
            applyProbeHeaders(c, header);
            int code = c.getResponseCode();
            long ms = System.currentTimeMillis() - t0;
            // 416 = 资源在、只是 Range 起点过了文件尾，照样算活着
            boolean ok = (code >= 200 && code < 400) || code == 416;
            out.put("ok", ok).put("state", ok ? "ok" : "dead")
                    .put("status", code).put("ms", ms);
            sendJson(ex, 200, out.toString());
        } catch (java.net.SocketTimeoutException te) {
            /*
             * 超时 ≠ 死链（2026-11-26 .34 实测：同源偶尔 20% 起播失败）。
             *
             * 日志里 `/api/line/probe` 有 7–8 秒的样本：移动网络/并发拉分片时，
             * 2 秒的 connect/read 超时会被**本来可用**的线路撞上。判 dead 就会
             * 触发"线路不可用，已切换"，几条线同时慢就是全灭 —— 用户感知是
             * "同一个源偶尔播不了"。判 unknown，前端照常播放，真死了让播放器报错。
             */
            long ms = System.currentTimeMillis() - t0;
            out.put("ok", true).put("state", "unknown").put("ms", ms)
                    .put("reason", "timeout");
            sendJson(ex, 200, out.toString());
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            out.put("ok", false).put("state", "dead").put("ms", ms)
                    .put("reason", e.getClass().getSimpleName());
            sendJson(ex, 200, out.toString());
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 预检请求头：只透传播放链路上常见的防盗链键（与代理/转码白名单同口径）。 */
    private static void applyProbeHeaders(java.net.HttpURLConnection c, String headerJson) {
        if (headerJson == null || headerJson.isEmpty()) return;
        try {
            JSONObject h = new JSONObject(headerJson);
            java.util.Iterator<String> it = h.keys();
            while (it.hasNext()) {
                String k = it.next();
                String lower = k.toLowerCase();
                if (!(lower.equals("user-agent") || lower.equals("referer")
                        || lower.equals("cookie") || lower.equals("origin")
                        || lower.equals("authorization") || lower.equals("accept"))) continue;
                String v = h.optString(k, "");
                if (!v.isEmpty()) c.setRequestProperty(k, v);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 按需转码。浏览器放不了的格式（MKV 容器 / HEVC / DTS 音轨）由 ffmpeg 现转 HLS。
     *
     * <p>GET  {@code /api/transcode?src=...}        查询/启动（幂等）
     * <br>GET  {@code /api/transcode/status?src=...} 只查状态
     * <br>GET  {@code /api/transcode/{id}/index.m3u8} 转码清单
     * <br>GET  {@code /api/transcode/{id}/{seg}}     转码分片
     * <br>DELETE {@code /api/transcode?id=...}       取消
     *
     * <p><b>为什么转 HLS 而不是 MP4</b>：MP4 要等 moov 写完（整片转完）才能播，
     * HLS 是增量的——前几个分片出来就能起播。实测 H.264 转码约 6.7 倍速。
     *
     * <p><b>为什么不改用户的文件</b>：产物写在这里的缓存目录，
     * 源文件只读。
     */
    private static void handleTranscode(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        String src = trimToEmpty(q.get("src"));
        /*
         * 源站请求头（JSON）。点播线路大量依赖 UA/Referer，转码由后端自己拉流，
         * 不带这份头就是"浏览器能播、转码 404"（2026-11-23 咕噜4K 实报）。
         */
        String srcHeader = trimToEmpty(q.get("header"));
        String id = trimToEmpty(q.get("id"));
        String delLib = trimToEmpty(q.get("lib"));
        String delPath = trimToEmpty(q.get("path"));
        /*
         * 模式（copy / repair）参与幂等键（2026-11-24）：同一个源可能既有普通
         * 转码产物又有修复产物，status / DELETE / start 必须用同一个模式算 id，
         * 否则轮询会查到别的任务、取消会停错进程。
         */
        boolean preferCopy = "1".equals(q.get("copy"));
        boolean repair = "1".equals(q.get("repair"));
        // 客户端能否解 HEVC（新前端按端侧实测传；旧客户端不传 = true，保持原行为）
        boolean allowHevc = !"0".equals(q.get("hev"));

        if ("DELETE".equalsIgnoreCase(method)) {
            /*
             * 也接受 src / lib+path：前端在"切集/换线/离开页面"时只知道源坐标，
             * 拿不到后端生成的 job id。按同一套幂等键反推 id，才能真的停掉
             * 那个已经没人等的 ffmpeg（否则它会白转到看门狗 10 分钟）。
             */
            String cid = id;
            int delStart = queryStartSec(q);
            if (cid.isEmpty() && !src.isEmpty()) {
                cid = core.Transcode.idFor(src, preferCopy, repair, delStart);
            }
            if (cid.isEmpty() && !delLib.isEmpty() && !delPath.isEmpty()) {
                cid = core.Transcode.idFor("lib|" + delLib + "|" + delPath, preferCopy, repair, delStart);
            }
            boolean ok = !cid.isEmpty() && core.Transcode.cancel(cid);
            sendJson(ex, ok ? 200 : 404, new JSONObject().put("ok", ok).toString());
            return;
        }
        // 能力探测（前端选路用）：ffmpeg 可用性 / 硬编 / tonemap / 最大输出高度
        if ("caps".equals(q.get("action"))) {
            sendJson(ex, 200, core.Transcode.caps().toString());
            return;
        }
        /*
         * 任务清单（2026-11-27）：AI / 设置页回答"为什么一直转不完""谁在占 4K"。
         * 必须排在 src 判空之前 —— 否则会被当成"探测 ffmpeg 是否可用"直接返回。
         */
        if ("list".equals(q.get("action"))) {
            sendJson(ex, 200, core.Transcode.listJson().toString());
            return;
        }
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        // 片库来源（lib=xxx&path=yyy）：不走 URL 校验，也不用 HTTP 回环。
        // 本地目录直接把绝对路径给 ffmpeg；SMB 由后端读出来喂临时文件。
        // **必须排在 src 判空之前**：片库请求本来就不带 src，先判空会把它当成
        // "探测 ffmpeg 是否可用"直接返回，转码请求看起来毫无反应。
        String libId = trimToEmpty(q.get("lib"));
        String libPath = trimToEmpty(q.get("path"));
        if (!libId.isEmpty() && !libPath.isEmpty()) {
            routes.LibraryRoutes.handleLibraryTranscode(ex, q, libId, libPath);
            return;
        }
        if (src.isEmpty()) {
            // 不带 src：报 ffmpeg 是否可用 + 当前占用，前端据此决定是否显示"转码播放"
            String ff = core.Transcode.ffmpegPath();
            sendJson(ex, 200, new JSONObject()
                    .put("ok", true)
                    .put("available", !ff.isEmpty())
                    .put("bytes", core.Transcode.totalBytes())
                    .toString());
            return;
        }
        if (!core.UrlSafety.isSafeMediaUrl(src) && !isRuntimeOwnUrl(src)
                && !Boolean.getBoolean("meow.test.allowLoopbackCache")) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        boolean statusOnly = "status".equalsIgnoreCase(q.getOrDefault("mode", ""))
                || "/api/transcode/status".equals(ex.getRequestURI().getPath());
        // start=N：从源的第 N 秒起转（repair 的中途修复 / 普通转码的拖动 seek 超界）。
        // 它参与幂等键，所以状态查询与取消必须带同一个值，否则会查到另一个任务。
        int startSec = queryStartSec(q);
        if (statusOnly) {
            core.Transcode.Job j = core.Transcode.status(
                    core.Transcode.idFor(src, preferCopy, repair, startSec));
            if (j == null) {
                sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "idle").toString());
                return;
            }
            sendJson(ex, 200, core.Transcode.toJson(j).toString());
            return;
        }
        core.Transcode.Job j = core.Transcode.ensure(src, false, srcHeader, preferCopy, repair,
                startSec, allowHevc);
        sendJson(ex, 200, core.Transcode.toJson(j).toString());
    }

    /** 转码 query 里的 start（秒），非法/缺省为 0，上限 24 小时。 */
    private static int queryStartSec(Map<String, String> q) {
        try {
            int v = Integer.parseInt(trimToEmpty(q.get("start")));
            return Math.max(0, Math.min(v, 24 * 3600));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 转码产物（清单与分片）。路径只允许单段，防穿越。 */
    private static void handleTranscodeFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String rest = path.substring("/api/transcode/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        String id = URLDecoder.decode(rest.substring(0, slash), "UTF-8");
        String file = URLDecoder.decode(rest.substring(slash + 1), "UTF-8");
        if (id.isEmpty() || file.isEmpty() || id.contains("..") || file.contains("..")
                || id.contains("/") || id.contains("\\")
                || file.contains("/") || file.contains("\\")) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        java.nio.file.Path p = core.Transcode.fileOf(id, file);
        if (p == null || !java.nio.file.Files.isRegularFile(p)) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not ready\"}");
            return;
        }
        /*
         * 记一次"正在播"（S4，2026-11-17）：转码产物的生命周期清理靠这个判断
         * ——读分片不更新文件 mtime，没有这个刷新，正在看的那集会被当空闲删掉。
         */
        core.Transcode.touch(id);
        byte[] data = java.nio.file.Files.readAllBytes(p);
        Headers out = ex.getResponseHeaders();
        applyCors(ex);
        out.set("Content-Type", file.endsWith(".m3u8")
                ? "application/vnd.apple.mpegurl" : "video/mp2t");
        out.set("Accept-Ranges", "bytes");
        // 清单不能长缓存：转码过程中它一直在追加分片
        out.set("Cache-Control", file.endsWith(".m3u8")
                ? "no-cache" : "public, max-age=31536000, immutable");
        ex.sendResponseHeaders(200, data.length);
        ex.getResponseBody().write(data);
        ex.close();
    }

    // ---------------------------------------------------------------- state

    /*
     * 出口 C：三端共享状态（播放进度 + 收藏）。
     *
     * 为什么不复用 /api/webdav：那条通道是「整份 history.json 覆盖式 PUT」，
     * 两台设备同时在线时后写的把先写的整份冲掉。这里按 (site, vod_id) 做并集，
     * 两个通道并存——用户已经配好的 WebDAV 不能因为新增 state 就失效。
     */

    /** 容量上限。个人自用场景，超限静默淘汰最旧，不值得让用户看到错误。 */
    /** 启动全量拉取只给 500 条：一次灌进 localStorage，再多也没人看。 */
    /**
     * 串行化「读-改-写」整段。
     *
     * <p>DataPaths.write 的临时文件名是固定的（state-progress.json.tmp），两个
     * POST 并发会撞 AccessDenied / NoSuchFileException（与 IMPORT_LOCK 同一个坑，
     * 实测 10 并发写挂 4 个）。两个文件共用一个锁即可——量小，串行没有代价。
     */
    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    /** query 里的影片 id：驼峰 vodId 优先，其次下划线 vod_id。 */
    /** 取字符串字段；android-json 的 optString 对 JSON null 会返回字面量 "null"。 */
    /** 按数值键倒序，超出 max 的尾部丢弃（淘汰最旧）。顺带过滤非对象元素。 */
    /** 进度项对外形状：8 个键固定齐全，前端不用逐个判 undefined。 */
    /** 收藏项对外形状：三个可选字段为空时整个键不出现（与 docs/25 的契约一致）。 */
    /**
     * 设置同步（只同步 account 级字段）。
     *
     * <p>为什么不整份 Prefs 一起同步：音量/静音/倍速是每台设备自己的状态，
     * 同步过去会互相打架——手机调小音量，PC 打开就变小声，这不是用户想要的。
     * 画面缩放、壁纸同理（屏幕比例不同、壁纸是本地资源）。
     *
     * <p>WebDAV 地址与密码不在 Prefs 里（单独存），所以天然不会被同步；
     * 这里再显式列一遍黑名单，防止以后有人把凭据塞进 Prefs。
     */
    /** 可同步的键（account 级）：内容偏好、检索行为、弹幕、连播、跳过、主题。 */
    /** 明确不同步的键：设备本地状态 + 凭据。写出来是为了让"为什么不同步"可查。 */
    /** 读设置文件；缺失/损坏都返回空对象（首次启动就是没有文件）。 */
    /** 请求里带了该字段就用新的，否则沿用已存值（避免只改备注的其他字段被清空）。 */
    /**
     * 按图床域名猜 Referer。
     *
     * <p><b>为什么需要</b>：豆瓣、B 站等图床校验 Referer，裸请求直接 418/403。
     * 实测豆瓣 {@code img3.doubanio.com} 无 Referer 返回 418，而海报地址只从
     * 上游拿得到、前端不知道该配什么 Referer，于是所有卡片都没图。
     *
     * <p>只列已知需要的那几个，猜不到返回 null（不带 Referer，行为同以前）。
     */
    private static String defaultRefererFor(String url) {
        try {
            String host = new URL(url).getHost();
            if (host == null) return null;
            String h = host.toLowerCase();
            if (h.endsWith("doubanio.com") || h.endsWith("douban.com")) {
                return "https://movie.douban.com/";
            }
            if (h.endsWith("hdslb.com") || h.endsWith("bilibili.com")) {
                return "https://www.bilibili.com/";
            }
            if (h.contains("qpic.cn") || h.contains("gtimg.com") || h.contains("qq.com")) {
                return "https://v.qq.com/";
            }
            if (h.contains("iqiyipic.com") || h.contains("iqiyi.com")) {
                return "https://www.iqiyi.com/";
            }
            if (h.contains("youku.com")) return "https://www.youku.com/";
            if (h.contains("mgtv.com")) return "https://www.mgtv.com/";
            if (h.contains("sohu.com")) return "https://www.sohu.com/";
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 按指定 IP 打开连接（Host 头保持域名、SNI 不变、补主机名校验）。
     *
     * <p>为什么不用 {@code openStream}：它内部只钉**第一个** IP。阿里 CDN 的
     * {@code img3.doubanio.com} 一次返回 16 个 IP，而某台 NAS 到其中一部分会
     * 超时 10–26 秒、到另一部分 0.2 秒就通。只钉第一个 = 那张海报必然裂。
     *
     * <p>主机名校验必须自己做：HttpURLConnection 连的是 IP，不会校验证书里的
     * 域名，不补这一步等于关掉了校验（可被中间人利用）。
     */
    private static HttpURLConnection openAgainst(String url, String ip, String referer, String ua)
            throws IOException {
        // 与 openStream 同口径：IDN + 中文 path percent-encode 后才能拼 IP 直连
        url = idnUrl(url);
        URL u = new URL(url);
        String mapped = u.getProtocol() + "://" + ip
                + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getFile();
        HttpURLConnection c = (HttpURLConnection) new URL(mapped).openConnection();
        c.setRequestProperty("Host", u.getHost());
        if (c instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) c;
            /*
             * 必须换成 SNI 工厂（2026-10-30 安全审计 H12）。
             *
             * 这里连的是 IP，URL 里没有域名 —— 所以：
             *   · 不发 SNI，Cloudflare 这类前置直接 handshake_failure
             *   · JSSE 的主机名校验会拿 **IP** 去比证书，必然失败
             * 原实现在这里装了个"永远返回 true"的 HostnameVerifier 来绕过
             * 第二条，副作用是**彻底关掉了主机名校验**（任何有效证书都能冒充
             * 图床，实测拿 Cloudflare IP + 不相干 Host 头能通）。
             *
             * 现在用同一个 SniSocketFactory：TCP 连 IP，握手时用原域名的 SNI；
             * 主机名校验由 verifierFor 用同一个域明显式做（TLS 层自动校验在
             * 老 Android 上会拿 IP 去比 SAN，见 SniSocketFactory.wrap 的实测）。
             */
            hc.setSSLSocketFactory(new SniSocketFactory(
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault(),
                    u.getHost(),
                    u.getPort() > 0 ? u.getPort() : 443));
            hc.setHostnameVerifier(verifierFor(u.getHost()));
        }
        if (referer != null) c.setRequestProperty("Referer", referer);
        if (ua != null) c.setRequestProperty("User-Agent", ua);
        return c;
    }

    private static void handleImage(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String raw = q.get("url");
        if (raw == null || raw.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        String realUrl = raw;
        String referer = null;
        String ua = "Mozilla/5.0";
        // 解析 @Referer=xxx@User-Agent=yyy 尾巴
        int at = raw.indexOf('@');
        if (at > 0) {
            realUrl = raw.substring(0, at);
            String rest = raw.substring(at + 1);
            for (String part : rest.split("@")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String k = part.substring(0, eq).trim();
                String v = part.substring(eq + 1).trim();
                if ("Referer".equalsIgnoreCase(k)) referer = v;
                else if ("User-Agent".equalsIgnoreCase(k)) ua = v;
            }
        }
        if (q.containsKey("referer")) referer = q.get("referer");
        if (q.containsKey("ua")) ua = q.get("ua");

        // 与 /api/proxy/stream 同一个漏洞面：URL 由调用方给。
        // 图片用宽松档（本地海报/自建图床在局域网是合理场景），回环与云元数据仍拒绝。
        if (!core.UrlSafety.isSafeMediaUrl(realUrl)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }

        // ★ 先查本地落盘的海报（core/PosterStore）。
        //   命中就**完全不走网络**——这是"局域网脱网访问"能不能成立的关键：
        //   前端只靠浏览器缓存（max-age=86400）的话，断网超过一天整面墙都裂，
        //   而 TV 的 WebView 缓存还可能被系统清理。
        byte[] cachedBytes = core.PosterStore.get(realUrl);
        if (cachedBytes != null) {
            String cReal = core.PosterStore.sniffOrNull(cachedBytes);
            ex.getResponseHeaders().set("Content-Type",
                    cReal == null ? "image/jpeg" : ("image/" + cReal));
            // 本地文件是稳定副本，可以给长缓存
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=604800");
            ex.getResponseHeaders().set("X-Meow-Poster", "disk");
            applyCors(ex);
            ex.sendResponseHeaders(200, cachedBytes.length);
            ex.getResponseBody().write(cachedBytes);
            ex.close();
            return;
        }

        // ★ 多 IP 逐个重试，而不是让 openStream 只钉第一个 IP。
        //
        //   实测踩过：img3.doubanio.com（阿里 CDN）一次返回 16 个 A 记录，
        //   而这台 NAS 到其中一部分 IP 连接**超时 10–26 秒**、到另一部分 0.2 秒就通。
        //   只钉第一个 IP 时，只要那一个不通，整面海报墙就是裂的——而同一时刻从
        //   别的机器直连同样的 URL 全都正常，看起来像"豆瓣挂了"，极难定位。
        //
        //   做法：DoH 拿全部候选 IP，按顺序试，连上就用（Host 头保持域名，
        //   SNI 不变，并补主机名校验）。safeDns 关闭时退回单连接（保持原行为）。
        // ★ 同 URL 并发合并（single-flight）：详情海报与卡片墙常同时要同一张图。
        java.util.concurrent.CompletableFuture<byte[]> flight = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<byte[]> ahead = IMAGE_INFLIGHT.putIfAbsent(realUrl, flight);
        boolean flightLeader = ahead == null;
        if (ahead != null) {
            try {
                byte[] b = ahead.get(30, java.util.concurrent.TimeUnit.SECONDS);
                if (b != null && b.length > 0) {
                    // 复用 leader 拉到的字节（格式过滤已在 leader 做过）
                    writeImageResponse(ex, realUrl, b, null, null);
                    return;
                }
            } catch (Exception ignored) {
                /* 等不到（超时/leader 失败）就自己拉 */
            }
        }
        //
        // ★ 图片上游拉取限流（2026-11-30 性能批）：和 API 共用监听线程，
        //   慢图床最多占 16 个线程；缓存命中不走这里，不受影响。
        IMAGE_UPSTREAM.acquireUninterruptibly();
        try {
        HttpURLConnection c = null;
        IOException lastErr = null;
        // 多 IP 分支在 getResponseCode() 前就把请求头设完了；单路径分支在下面补。
        boolean headersDone = false;
        java.util.List<String> hosts = core.UrlSafety.mirrorCandidates(realUrl);
        if (hosts.isEmpty()) {
            // safeDns 未开 / 解析失败：走原来的单路径
            try {
                c = openStream(realUrl, referer != null ? referer : defaultRefererFor(realUrl), ua);
            } catch (IOException e) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(String.valueOf(e)) + "}");
                return;
            }
        } else {
            String useReferer = referer != null ? referer : defaultRefererFor(realUrl);
            for (String ip : hosts) {
                HttpURLConnection cand = null;
                try {
                    cand = openAgainst(realUrl, ip, useReferer, ua);
                    // ★ 所有请求头必须在 getResponseCode() **之前**设好：
                    //   一旦发了请求，HttpURLConnection 就锁定，再 setRequestProperty
                    //   会抛 IllegalStateException: Already connected（实测踩过）。
                    cand.setInstanceFollowRedirects(false);
                    cand.setConnectTimeout(6_000);   // 单个 IP 别等太久，不通就换
                    cand.setReadTimeout(15_000);
                    cand.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
                    // 触发连接：连不上会抛，换下一个 IP
                    cand.getResponseCode();
                    c = cand;
                    break;
                } catch (IOException e) {
                    lastErr = e;
                    if (cand != null) {
                        try {
                            cand.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                    /*
                     * ★ SSL 握手失败**不再试后面的 IP**（2026-11-28 实测）。
                     *
                     * 这类失败是**域名/环境级**的（典型：这个 CDN 在中国大陆的
                     * 节点全换成 Let's Encrypt 新根链，而老 Android 的根证书库
                     * 构建不出链），同一域名的 25 个 A 记录会一个不落地全失败。
                     * 全试一遍要 8 秒（实测 8.46s），海报墙会明显卡住。
                     *
                     * 因此首个 SSL 失败就退出循环，交给下面的"回退域名直连"——
                     * 那条路径往往一次就通（走系统 DNS/代理，连的是另一个节点）。
                     * 超时/连接拒绝仍然逐个换 IP：那才是"单个节点坏了"的形态，
                     * 多 IP 重试本来就是为了它。
                     */
                    if (e instanceof javax.net.ssl.SSLException) break;
                }
            }
            if (c == null) {
                /*
                 * ★ SSL 类失败时回退「域名直连」（2026-11-28 实测，XGIMI Android 9）。
                 *
                 * DoH 拿到的是**直连节点**，而这类节点可能已换成 Let's Encrypt
                 * 新根链（`YR2 → Root YR → 跨签名 X1`）；老 Android 的根证书库
                 * 构建不出这条链，于是所有 IP 都是
                 * `SSLHandshakeException: Handshake failed`。同一时刻系统 DNS
                 * 走代理/fake-ip 连的是另一个节点，TLS 反而正常 —— 实测
                 * safeDns=false 时同一个 m3u8 立刻 200。
                 *
                 * 所以只在 **SSL 失败**（不是超时）时再走一次域名直连，让系统
                 * DNS / 代理 / fake-ip 这些环境能力参与进来。超时不回退：那多半
                 * 是节点真挂了，回退只会多耗一轮。
                 */
                if (lastErr instanceof javax.net.ssl.SSLException) {
                    try {
                        HttpURLConnection fb = (HttpURLConnection)
                                new URL(idnUrl(realUrl)).openConnection();
                        fb.setInstanceFollowRedirects(false);
                        fb.setConnectTimeout(6_000);
                        fb.setReadTimeout(15_000);
                        fb.setRequestProperty("User-Agent", ua);
                        if (useReferer != null) fb.setRequestProperty("Referer", useReferer);
                        fb.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
                        fb.getResponseCode();
                        c = fb;
                        headersDone = true;
                    } catch (Exception e2) {
                        // 回退也失败：仍按 DoH 那次的错误上报，别把两层错误混在一起
                    }
                }
                if (c == null) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("all " + hosts.size() + " IPs failed: " + lastErr) + "}");
                    return;
                }
            }
            // 下面那段"补 UA/Referer/Accept"只给单路径分支用：多 IP 分支在
            // getResponseCode() 之前已经把三个头都设好了，再设会抛
            // IllegalStateException: Already connected。
            headersDone = true;
        }
        if (!headersDone) {
            // 图片不做手动跳转跟随：不跟随等于直接拒绝跳到内网，
            // 而正常图床的跳转极少；若确有需要再按 stream 的写法补。
            c.setInstanceFollowRedirects(false);
            /*
             * ★ 单路径也要设 connectTimeout（2026-11-25 真机日志）。
             *
             * 踩过：多 IP 分支有 6s，单路径只有 readTimeout —— 坏图床（或 TUN
             * 下的黑洞地址）会卡在三次握手，实测 `[slow] /api/proxy/image` 出现过
             * 229~275s，同时 HTTP 线程池 48 个被海报墙占满。
             * 连接阶段就该 6s 失败：坏图换源/占位，别拖住整个池。
             */
            c.setConnectTimeout(6_000);
            c.setReadTimeout(15_000);
            c.setRequestProperty("User-Agent", ua);
            // 防盗链图床要 Referer，而调用方（前端 PosterImage）不会知道该填什么。
            // 实测豆瓣图床不带 Referer 返回 418 / 403，海报全裂——这是"卡片没图"的根因。
            // 按域名兜底：只在调用方没显式给时才补，避免覆盖源站要求的特定值。
            if (referer == null) referer = defaultRefererFor(realUrl);
            if (referer != null) c.setRequestProperty("Referer", referer);
            // ★ 绝不能声明 avif：Chrome 85+ 才支持，而 TV 内核实测是 Chrome 66。
            //   原来写 image/avif,image/webp,... → 腾讯图床（vcover-vt-pic.qpic.cn）
            //   返回 image/avif → 这里原样透传 → 投影仪海报区只剩占位图标。
            //   只声明 webp 及以下：webp 自 Chrome 32 支持，是安全下限。
            c.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
        }

        int code = c.getResponseCode();
        if (code >= 400) {
            sendJson(ex, code, "{\"code\":-1,\"msg\":\"upstream " + code + "\"}");
            c.disconnect();
            return;
        }
        String ct = c.getContentType();
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        in.close();
        c.disconnect();
        byte[] data = bos.toByteArray();

        // 按魔数判真实格式，不信任 Content-Type。
        //
        // ★ 实测的三种坏 MIME（都是"图本身没坏，只是头写错了"）：
        //   · Jpys    返回 binary/octet-stream，实际是 WEBP
        //   · AppYQK  返回 application/octet-stream，实际是 JPEG
        //   浏览器遇到非 image/* 的 Content-Type 直接不当图片渲染，
        //   而 PosterImage 只看到 onerror —— 表现为"这个源海报不显示"。
        String real = sniffImageType(data);
        String ctLower = ct == null ? "" : ct.toLowerCase();

        // AVIF/HEIC：老内核（TV Chrome 66，实测）解不了。必须在**声明格式**和
        //   **魔数**两处都拦——有的图床 Content-Type 写 octet-stream 但内容仍是 avif。
        boolean avif = ctLower.contains("avif") || ctLower.contains("heic")
                || ctLower.contains("heif") || "avif".equals(real) || "heic".equals(real);
        if (avif) {
            core.LogBuffer.warn("image", "unsupported format " + ct + " from " + core.LogBuffer.scrub(realUrl));
            sendJson(ex, 415, "{\"code\":-1,\"msg\":\"upstream image format not supported: " + ct + "\"}");
            return;
        }

        // 能识别就按真实格式下发；识别不出才退回上游的 Content-Type。
        // 只认浏览器都支持的四种（jpeg/png/gif/webp），webp 自 Chrome 32 起支持。
        writeImageResponse(ex, realUrl, data, real, ct);
        if (flightLeader) flight.complete(data);
        } finally {
            IMAGE_UPSTREAM.release();
            if (flightLeader) {
                // success 时已在上面 complete(data)，这里的 null 是 no-op
                flight.complete(null);
                IMAGE_INFLIGHT.remove(realUrl, flight);
            }
        }
    }

    /** 统一的图片成功响应（上游拉取 / single-flight 跟随者共用）。 */
    private static void writeImageResponse(HttpExchange ex, String realUrl, byte[] data,
                                           String sniffed, String upstreamCt) throws IOException {
        String real = sniffed != null ? sniffed : sniffImageType(data);
        String outCt = real == null
                ? (upstreamCt == null ? "image/jpeg" : upstreamCt)
                : ("image/" + real);
        ex.getResponseHeaders().set("Content-Type", outCt);
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        applyCors(ex);
        ex.sendResponseHeaders(200, data.length);
        ex.getResponseBody().write(data);
        ex.close();
        // 响应先发，落盘/索引交后台线程（PosterStore.putAsync，2026-11-30 性能批）
        core.PosterStore.putAsync(realUrl, data, real);
    }

    /**
     * 按魔数判断图片真实格式，认不出返回 {@code null}。
     *
     * <p><b>为什么不信任 Content-Type</b>：实测两个源把图床返回的
     * {@code image/webp} / {@code image/jpeg} 标成了 {@code application/octet-stream}，
     * 浏览器见到非 image/* 直接不渲染 —— 表现为"这个源海报不显示"，
     * 但图本身完全正常。按字节头重写 Content-Type 就能救回来。
     *
     * <p>只认四种（jpeg/png/gif/webp）：这是全平台（含 TV 的 Chrome 66）都能解的集合。
     * avif/heic 单独识别出来，由调用方拒绝——不是纠正 MIME 能解决的，那是解码能力问题。
     */
    private static String sniffImageType(byte[] d) {
        if (d == null || d.length < 12) return null;
        // JPEG: FF D8 FF
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8 && (d[2] & 0xFF) == 0xFF) return "jpeg";
        // PNG: 89 50 4E 47
        if ((d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') return "png";
        // GIF: GIF8
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') return "gif";
        // WEBP: "RIFF" .... "WEBP"
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return "webp";
        // ISOBMFF 家族：...ftyp<brand>。avif / heic 都在这里，返回固定标记由调用方拒绝。
        if (d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p') {
            String brand = new String(d, 8, 4, StandardCharsets.US_ASCII).toLowerCase();
            if (brand.startsWith("avi")) return "avif";
            if (brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("msf")) return "heic";
        }
        return null;
    }

    /**
     * jar 内 Proxy 类的握手 + 转发端点。
     *
     * <p>{@code do=ck} 是端口探测握手，正文必须恰为 {@code "ok"}：javap 反编译可见
     * Proxy.a() 用 {@code String.equals} 精确比较返回值，多一个换行它就不认宿主。
     */
    private static void handleJarProxy(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String d = q.getOrDefault("do", "");

        if ("ck".equals(d)) {
            sendText(ex, 200, "ok", "text/plain; charset=utf-8");
            return;
        }

        Object[] r = null;
        boolean anyProxy = false;
        Throwable lastErr = null;
        /*
         * 多包：每个包的主 jar 可能各带自己的 Proxy。按包依次尝试，
         * 哪个返回非 null 就用哪个；都对 do 返回 null 才报“没这个处理器”。
         */
        List<Class<?>> proxies = new ArrayList<>(core.Jars.proxyClasses());
        if (proxies.isEmpty()) {
            try {
                proxies.add(platform.Bridge.loadClass("com.github.catvod.spider.Proxy"));
            } catch (Throwable ignored) {
            }
        }
        for (Class<?> c : proxies) {
            anyProxy = true;
            try {
                // Proxy.proxy 是 static 方法，返回 Object[]{code, contentType, InputStream}，
                // 与 SpiderHost.proxy 的约定一致（server/host/src/SpiderHost.java:223 起）。
                Method m = c.getMethod("proxy", Map.class);
                Object[] rr = (Object[]) m.invoke(null, q);
                if (rr != null) {
                    r = rr;
                    break;
                }
            } catch (Throwable t) {
                lastErr = t;
            }
        }
        if (r == null && !anyProxy) {
            // 501 而不是 500：这是宿主能力缺失（jar 版本不匹配），不是源站失效。
            // 500 在约定里代表"这个源/服务出错"，容易被前端当成站点挂了。
            sendJson(ex, 501, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                    "jar proxy unavailable: " + (lastErr == null ? "no jar" : lastErr)) + "}");
            return;
        }

        if (r == null) {
            // 实测（Probe2 反射调用）：jar 对未实现的 do 直接返回 null，不抛异常。
            // 这同样是能力缺失而非上游故障，跟反射失败一样走 501，避免被当成源失效。
            String why = lastErr != null ? String.valueOf(lastErr)
                    : "jar proxy has no handler for do=" + d;
            sendJson(ex, 501, "{\"code\":-1,\"msg\":" + JSONObject.quote(why) + "}");
            return;
        }
        if (r.length < 3 || !(r[2] instanceof InputStream)) {
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"jar proxy returned no body\"}");
            return;
        }

        int code = r[0] instanceof Number ? ((Number) r[0]).intValue() : 200;
        String ct = r[1] == null ? "application/octet-stream" : String.valueOf(r[1]);
        /*
         * BiliGuard 的 /proxy?do=bili&...&type=mpd 返回 DASH MPD；里面的
         * <BaseURL> 是 B 站 CDN 直链，后续分片请求必须带 Referer/UA（实测
         * 裸请求 403）。浏览器 dash.js 无法给跨域分片加 Referer，因此这里
         * 把 MPD 的 BaseURL 改写成走本机 /api/proxy/stream，由后端注入头。
         */
        if ("bili".equals(d) && ct.toLowerCase(java.util.Locale.ROOT).contains("dash")) {
            byte[] rawBytes = readProxyBody((InputStream) r[2], 4 * 1024 * 1024);
            String xml = new String(rawBytes, java.nio.charset.StandardCharsets.UTF_8);
            String patched = rewriteDashBaseUrls(xml);
            byte[] outBytes = patched.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", ct);
            applyCors(ex);
            ex.sendResponseHeaders(code, outBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(outBytes);
            }
            return;
        }
        ex.getResponseHeaders().set("Content-Type", ct);
        applyCors(ex);
        ex.sendResponseHeaders(code, 0);
        try (InputStream in = (InputStream) r[2]; OutputStream os = ex.getResponseBody()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private static byte[] readProxyBody(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > max) throw new IOException("body too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 把 DASH MPD 里的 B 站 CDN BaseURL 代理化，避免浏览器直连被 403。 */
    private static String rewriteDashBaseUrls(String xml) {
        if (xml == null || xml.isEmpty()) return xml;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<BaseURL>(.*?)</BaseURL>", java.util.regex.Pattern.DOTALL)
                    .matcher(xml);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String raw = m.group(1) == null ? "" : m.group(1).trim();
                String url = raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                String proxy = "/api/proxy/stream?url="
                        + java.net.URLEncoder.encode(url, "UTF-8")
                        + "&referer=" + java.net.URLEncoder.encode("https://www.bilibili.com", "UTF-8")
                        + "&ua=" + java.net.URLEncoder.encode(
                                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
                                "UTF-8");
                String escaped = proxy.replace("&", "&amp;");
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("<BaseURL>" + escaped + "</BaseURL>"));
            }
            m.appendTail(sb);
            return sb.toString();
        } catch (Throwable ignored) {
            return xml;
        }
    }

    // ------------------------------------------------- CatVod 出口（TV 端）

    /**
     * spider jar 的 md5 缓存。
     *
     * <p>必须与 {@code /spider-latest.jar} 实际吐出的字节一致：Fongmi 的
     * {@code JarLoader.parseJar} 拿这里写的 md5 跟本地缓存文件比对（
     * {@code Crypto.equals(Path.jar(jar), md5)}），一致才复用缓存、不一致就重新下载。
     * 所以 md5 若和文件对不上，用户每次启动都会白下载一次 jar；
     * 反过来 jar 换了而这里不重算（缓存写死），用户会永远停留在旧缓存。
     * 因此缓存以「文件最新修改时间 + 长度」为 key，jar 一变就失效重算。
     */
    private static volatile String spiderJarMd5;
    private static volatile long spiderJarMd5Key = -1L;

    /** 当前 spider jar 文件；找不到时返回 null。 */
    private static File findSpiderJar() {
        // 优先问 classpath：CodeSource 给出的是实际被加载的那份 jar，
        // 天然覆盖 libs/spider.jar（Windows 反斜杠）与 Docker 的 libs/*（正斜杠）两种布局。
        //
        // Android 上 getProtectionDomain 取不到 CodeSource（dex 没有 jar 的 file: 位置，
        // 而且可能直接抛 SecurityException），会被下面的 catch 兜住走候选路径。
        try {
            Class<?> c = platform.Bridge.loadClass("com.github.catvod.spider.Proxy");
            java.security.CodeSource cs = c.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null && "file".equals(cs.getLocation().getProtocol())) {
                File f = new File(cs.getLocation().toURI());
                if (f.isFile()) return f;
            }
        } catch (Throwable ignored) {
            // 落到下面的候选路径
        }
        // 兜底：按启动脚本的相对位置找。classes 与 libs 是兄弟目录（见 start-api.bat / Dockerfile.apiserver）。
        for (String p : new String[]{"libs/spider.jar", "host/libs/spider.jar", "../libs/spider.jar"}) {
            File f = new File(p);
            if (f.isFile()) return f;
        }
        return null;
    }

    /**
     * 要下发给客户端的 spider jar —— 优先 dex 形态。
     *
     * <p><b>为什么不能直接下发 classpath 那份</b>：本仓库的 {@code libs/spider.jar}
     * 是 883 个 {@code .class} 的 JVM jar，而这个端点同时服务于
     * <b>Android 客户端</b>（Fongmi / TVBox 系 / 我们自己的 TV 壳）。它们靠
     * {@code DexClassLoader} 加载，<b>只认 ZIP 里的 classes.dex</b>，拿到 class 版
     * 一律报「jar 里没有类 Xxx」。
     *
     * <p>实测：电视台 TV 用本后端 /config.json 能导入 39/40 站，但每次 play 都失败，
     * 原因就是下发的 jar 是 class 形态。换成 dex 形态后同一批站点立刻可用。
     *
     * <p>判据是<b>读中央目录看有没有 classes.dex</b>，不是看文件名——
     * 文件名两边都叫 spider*.jar，光看名字分不出来。
     *
     * <p>候选顺序：优先 patched（带 Init/goproxy 补丁，避开那套联网下载），
     * 其次未打补丁的；都没有才回落到 classpath 那份（PC 端插件仍需要它）。
     */
    private static File findSpiderJarForClient() {
        File dex = findDexSpiderJar();
        return dex != null ? dex : findSpiderJar();
    }

    /** dex 形态的 spider jar（能给 Android DexClassLoader 用）；没有返回 null。 */
    private static File findDexSpiderJar() {
        String[] candidates = {
                "server/build/dist/spider-complete-latest-patched.jar",
                "build/dist/spider-complete-latest-patched.jar",
                "../build/dist/spider-complete-latest-patched.jar",
                "server/build/dist/spider-complete-latest.jar",
                "build/dist/spider-complete-latest.jar",
                "../build/dist/spider-complete-latest.jar",
                "server/build/dist/spider-latest-patched.jar",
                "build/dist/spider-latest-patched.jar",
                "dist/spider-complete-latest-patched.jar",
        };
        for (String p : candidates) {
            File f = new File(p);
            if (f.isFile() && hasClassesDex(f)) return f;
        }
        // 兜底：扫 dist 目录，取第一个含 classes.dex 的
        for (String dirPath : new String[]{"server/build/dist", "build/dist", "dist", "../build/dist"}) {
            File dir = new File(dirPath);
            File[] fs = dir.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(".jar") && hasClassesDex(f)) return f;
            }
        }
        return null;
    }

    /** jar 里有没有 classes.dex —— Android 能不能加载的唯一判据。 */
    private static boolean hasClassesDex(File jar) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            return zf.getEntry("classes.dex") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** md5 of 要下发的 spider jar；缓存命中返回旧值，文件变了自动重算。 */
    private static String spiderJarMd5() {
        File f = findSpiderJarForClient();
        if (f == null) return "";
        long key = f.lastModified() * 31L + f.length();
        String cached = spiderJarMd5;
        if (cached != null && key == spiderJarMd5Key) return cached;
        synchronized (ApiServer.class) {
            if (spiderJarMd5 != null && key == spiderJarMd5Key) return spiderJarMd5;
            try (InputStream in = new FileInputStream(f)) {
                MessageDigest md = MessageDigest.getInstance("MD5");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) sb.append(String.format("%02x", b));
                spiderJarMd5 = sb.toString();
                spiderJarMd5Key = key;
                return spiderJarMd5;
            } catch (Exception e) {
                System.out.println("[api] spider jar md5 failed: " + e);
                return "";
            }
        }
    }

    /**
     * CatVod 形状的完整配置（九项）。
     *
     * <p>数据来自数据目录的 {@code config.sites.json}，刻意不读仓库里的
     * {@code reverse/artifacts/config.json}——那是逆向参照物，不进分发。
     * 文件缺席时各表输出空数组：TV 端拿到空 parses/ads 仍能播，报错就整份配置加载失败。
     */
    private static String catVodConfigJson(HttpExchange ex) throws Exception {
        JSONObject root = new JSONObject();
        String base = baseUrlFor(ex);
        String md5 = spiderJarMd5();
        // 拿不到 jar 就不写 md5：Fongmi 对空 md5 会走"总是下载"，比写个错的稳。
        root.put("spider", md5.isEmpty()
                ? base + "/spider-latest.jar"
                : base + "/spider-latest.jar;md5;" + md5);

        JSONObject cfg = loadConfigSites();
        root.put("sites", sitesForCatVod(cfg));
        for (String table : new String[]{"parses", "lives", "rules", "ads", "proxy", "hosts", "doh", "headers"}) {
            root.put(table, tableOrEmpty(cfg, table));
        }
        return root.toString();
    }

    /** 读数据目录的 config.sites.json；不存在或坏了都返回空对象（各表退化成空数组）。 */
    private static JSONObject loadConfigSites() {
        try {
            File f = core.DataPaths.file("config.sites.json");
            if (!f.isFile()) return new JSONObject();
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            return new JSONObject(txt);
        } catch (Throwable t) {
            System.out.println("[api] config.sites.json unreadable for /config.json: " + t);
            return new JSONObject();
        }
    }

    private static JSONArray tableOrEmpty(JSONObject cfg, String name) {
        JSONArray a = cfg.optJSONArray(name);
        return a == null ? new JSONArray() : a;
    }

    /**
     * sites 转 CatVod 形状。
     *
     * <p>type 用配置里的原值而不是硬编码 3：type=1 是苹果CMS 直连（api 就是 http 地址），
     * 写成 3 会让 TV 端按 csp_ 类名去 jar 里找类，直接找不到而整站消失。
     * ext 原样透传——它可能是字符串也可能是对象，转成 String 会破坏 {@code {"json":...}} 这类结构。
     *
     * <p><b>为什么要补 jar 字段</b>：我们自己的 TV 端（LocalSites.importFrom）只收
     * "api 是 csp_ <b>且</b>配了 jar" 的站点，靠 jar 才能 DexClassLoader 出实现类。
     * 而 config.sites.json 里的 csp_ 站点一个 jar 都没写——它们本来是给"jar 在 classpath 上"
     * 的场景用的。不补这一字段，TV 导入结果是 {@code 已导入 0/235 站}，
     * 界面表现就是"填了地址什么都不加载"。补的是相对路径，客户端按配置地址补全。
     */
    private static JSONArray sitesForCatVod(JSONObject cfg) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray arr = cfg.optJSONArray("sites");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "");
            String key = s.optString("key", "");
            if (api.isEmpty() && key.isEmpty()) continue;

            JSONObject o = new JSONObject();
            o.put("key", key.isEmpty() ? api : key);
            o.put("name", s.optString("name", o.optString("key")));
            o.put("type", s.optInt("type", 3));
            o.put("api", api);
            Object ext = s.opt("ext");
            if (ext != null && ext != JSONObject.NULL) o.put("ext", ext);
            // 透传这些可选字段：TV 端靠 searchable/filterable/playerType 决定是否发搜索请求、
            // 是否显示筛选、用哪个播放器。丢了表现为"能进站点但搜不到/筛选栏空"。
            for (String k : new String[]{"searchable", "filterable", "changeable", "playerType", "timeout", "jar", "style"}) {
                Object v = s.opt(k);
                if (v != null && v != JSONObject.NULL) o.put(k, v);
            }
            // csp_ 站点靠 jar 里的类才能执行；配置没写 jar 时补上我们自己的那份。
            // 相对路径由客户端按配置地址补全（LocalSites.absolutize），
            // 写死绝对地址会在"外网域名 / 内网 IP 访问同一后端"时指向错误的主机。
            if (api.startsWith("csp_") && !o.has("jar")) {
                o.put("jar", "./spider-latest.jar");
            }
            out.put(o);
        }
        return out;
    }

    /**
     * 提供 spider jar 本体。
     *
     * <p>ETag 用 md5：Fongmi 的 Download 会带 {@code If-None-Match}，命中就 304，
     * 避免每次启动重下 1.7MB。注意 ETag 必须加引号——RFC 7232 要求，不加有的客户端不认。
     */
    private static void handleSpiderJar(HttpExchange ex) throws IOException {
        // 下发 dex 形态（Android 客户端只认 classes.dex）；没有才回落到 class 版
        File f = findSpiderJarForClient();
        if (f == null || !f.isFile()) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"spider jar not found\"}");
            return;
        }
        String md5 = spiderJarMd5();
        String etag = "\"" + md5 + "\"";
        Headers h = ex.getResponseHeaders();

        // 必须读请求头：getResponseHeaders() 只有响应侧，在它上面读 If-None-Match 恒为 null，
        // 304 就永远不会触发。
        String inm = ex.getRequestHeaders().getFirst("If-None-Match");
        if (inm != null && !md5.isEmpty() && inm.replace("\"", "").trim().equalsIgnoreCase(md5)) {
            h.set("ETag", etag);
            h.set("Cache-Control", "public, max-age=0, must-revalidate");
            ex.sendResponseHeaders(304, -1);
            ex.close();
            return;
        }

        h.set("Content-Type", "application/java-archive");
        h.set("ETag", etag);
        h.set("Last-Modified", java.time.Instant.ofEpochMilli(f.lastModified()).toString());
        h.set("Cache-Control", "public, max-age=0, must-revalidate");
        applyCors(ex);
        // 长度给 0 = chunked，避免把 1.7MB 整个读进堆；客户端本来就按流式下载。
        ex.sendResponseHeaders(200, 0);
        try (InputStream in = new FileInputStream(f); OutputStream os = ex.getResponseBody()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    // ------------------------------------------------- 导入外部 CatVod 配置

    /** 启动时的基线站点表。导入前用它复位，避免反复导入只增不减、越滚越脏。 */
    private static volatile Map<String, String> sitesBaseline;
    private static volatile Map<String, String> extBaseline;

    /** 最近一次导入的摘要，供 GET /api/config/import 展示。 */
    private static volatile JSONObject lastImport;

    /**
     * 预览过的配置原文暂存：{url, raw, atMillis}。
     *
     * <p>预览和确认是两次请求，若都去下载同一份配置就是白等一轮
     * （公网源实测 2–10s，肥猫那种 200KB 的能到十几秒）。
     * 只留最近一次、60 秒过期、用完即弃 —— 用户改了源配置再重来
     * 也不会拿到陈旧的字节。
     */
    private static volatile String[] importPreviewSlot;

    /**
     * 计算导入计划：合并后的 sites + 给用户看的 diff。
     *
     * <p>**站点身份用 `key + api`**：同 key 同 api = 同一条（更新别名/ext），
     * 同 key 不同 api 才算冲突。只按 key 比会把 csp_ 的多实例（文件里两条都是
     * key=Bili、api=csp_Bili）误判成冲突。
     *
     * <p>两种模式：
     * <ul>
     *   <li>{@code replace}：结果就是导入的那份（现有全丢，diff 里报 removed）</li>
     *   <li>{@code merge}：现有全部保留，导入的新增/更新；冲突按 onConflict 处理
     *       （keep 留现有 / replace 用导入的 / both 另起 key#N）</li>
     * </ul>
     *
     * @return {@code {sites: 合并结果, diff: {toAdd,toUpdate,conflicts,unchanged,removed,total}}}
     */
    private static JSONObject planSites(JSONArray existing, JSONArray incoming,
                                        boolean merge, String onConflict) throws Exception {
        JSONArray toAdd = new JSONArray();
        JSONArray toUpdate = new JSONArray();
        JSONArray conflicts = new JSONArray();
        JSONArray removed = new JSONArray();
        int unchanged = 0;

        // 现有站点：保持原顺序，同时按 key 建索引（同 key 可能有 csp_ 多实例）
        java.util.List<JSONObject> result = new java.util.ArrayList<>();
        java.util.Map<String, java.util.List<JSONObject>> byKey = new java.util.LinkedHashMap<>();
        for (int i = 0; i < existing.length(); i++) {
            JSONObject s = existing.optJSONObject(i);
            if (s == null) continue;
            result.add(s);
            byKey.computeIfAbsent(s.optString("key", ""), k -> new java.util.ArrayList<>()).add(s);
        }

        for (int i = 0; i < incoming.length(); i++) {
            JSONObject in = incoming.optJSONObject(i);
            if (in == null) continue;
            String key = in.optString("key", "");
            String api = in.optString("api", "");
            java.util.List<JSONObject> olds = byKey.get(key);

            JSONObject sameApi = null;
            if (olds != null) {
                for (JSONObject o : olds) {
                    if (api.equals(o.optString("api", ""))) {
                        sameApi = o;
                        break;
                    }
                }
            }

            if (sameApi != null) {
                /*
                 * 同 key 同 api：可能是"完全一样"（重复导入同一份配置），
                 * 也可能是别名/ext 变了。前者算「不变」，后者才算「更新」——
                 * 原来一律记成 toUpdate，于是第二次预览显示成
                 * "更新 239 / 不变 239"，看着像表里有 478 条。
                 */
                JSONObject next = new JSONObject(sameApi.toString());
                next.put("name", in.optString("name", key));
                if (in.has("ext")) next.put("ext", in.opt("ext"));
                boolean changed = !next.toString().equals(sameApi.toString());
                if (changed) {
                    toUpdate.put(in);
                    if (merge) {
                        int idx = result.indexOf(sameApi);
                        result.set(idx, next);
                        java.util.List<JSONObject> slot = byKey.get(key);
                        slot.set(slot.indexOf(sameApi), next);
                    }
                } else {
                    unchanged++;
                }
                continue;
            }

            if (olds != null && !olds.isEmpty()) {
                // 同 key 不同 api = 冲突
                conflicts.put(new JSONObject()
                        .put("key", key)
                        .put("existing", olds.get(0))
                        .put("incoming", in));
                if (!merge) continue;   // replace 模式下导入的自然顶掉，不用额外处理
                if ("replace".equals(onConflict)) {
                    int idx = result.indexOf(olds.get(0));
                    result.set(idx, in);
                    java.util.List<JSONObject> slot = byKey.get(key);
                    slot.set(0, in);
                    toUpdate.put(in);
                } else if ("both".equals(onConflict)) {
                    JSONObject copy = new JSONObject(in.toString());
                    /*
                     * csp_ 站的运行时 key 取的是类名（api.substring(4)），
                     * 配置里那个 key 只是显示名 —— 两条 api 不同的 csp_ 天然
                     * 就能共存，给它编号反而会写进一个运行时不认的名字
                     * （文件里 "豆瓣#2"，跑起来却叫 FirstAid，用户对不上）。
                     * 只有非 csp_ 站才需要另起 key，它们的 key 就是运行时键。
                     */
                    if (!api.startsWith("csp_")) {
                        String nk = key + "#2";
                        for (int n = 2; byKey.containsKey(nk); n++) nk = key + "#" + (n + 1);
                        copy.put("key", nk);
                        java.util.List<JSONObject> one = new java.util.ArrayList<>();
                        one.add(copy);
                        byKey.put(nk, one);
                    }
                    result.add(copy);
                    toAdd.put(copy);
                }
                // keep：什么都不做（保留现有）
                continue;
            }

            // 全新站点
            toAdd.put(in);
            if (merge) {
                result.add(in);
                java.util.List<JSONObject> one = new java.util.ArrayList<>();
                one.add(in);
                byKey.put(key, one);
            }
        }

        JSONArray finalSites = new JSONArray();
        if (merge) {
            for (JSONObject s : result) finalSites.put(s);
        } else {
            // replace：结果就是导入的那份；顺手报出"现有的哪些会消失"
            java.util.Set<String> incomingKeys = new java.util.HashSet<>();
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject s = incoming.optJSONObject(i);
                if (s != null) incomingKeys.add(s.optString("key", ""));
            }
            for (String k : byKey.keySet()) {
                if (!incomingKeys.contains(k)) removed.put(k);
            }
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject s = incoming.optJSONObject(i);
                if (s != null) finalSites.put(s);
            }
        }

        JSONObject diff = new JSONObject()
                .put("toAdd", toAdd)
                .put("toUpdate", toUpdate)
                .put("conflicts", conflicts)
                .put("unchanged", unchanged)
                .put("removed", removed)
                .put("total", finalSites.length());
        return new JSONObject().put("sites", finalSites).put("diff", diff);
    }

    /**
     * 站点表的**运行时**键集合（把 csp_ 多实例展开成 #2/#3）。
     *
     * <p>必须复刻 {@link #loadMultiInstances()} 的编号规则：site-health.json
     * 按运行时 key 存，文件里两条 key=Bili 在健康表里是 Bili / Bili#2。
     * 只按文件 key 比会把"导入后 Bili#2 消失"漏报。
     */
    private static java.util.Set<String> runtimeKeys(JSONArray sites) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        java.util.Map<String, Integer> seenCsp = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenOther = new java.util.HashMap<>();
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "");
            String key = s.optString("key", "");
            if (api.isEmpty() || key.isEmpty()) continue;
            if (api.startsWith("csp_")) {
                String cls = api.substring(4);
                int n = seenCsp.merge(cls, 1, Integer::sum);
                out.add(n == 1 ? cls : cls + "#" + n);
            } else {
                int n = seenOther.merge(key, 1, Integer::sum);
                out.add(n == 1 ? key : key + "#" + n);
            }
        }
        return out;
    }

    /** site-health.json 里有健康记录的站点 key（结构：{sites:{key:{...}}}）。 */
    private static java.util.Set<String> healthRecordKeys() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            File f = core.DataPaths.file("site-health.json");
            if (!f.isFile()) return out;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            JSONObject sites = new JSONObject(txt).optJSONObject("sites");
            if (sites != null) {
                // org.json 没有 keySet()，只能用 keys() 迭代
                java.util.Iterator<String> it = sites.keys();
                while (it.hasNext()) out.add(it.next());
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 这次导入会让哪些站点的健康/停用状态失效。
     *
     * <p>只在**站点从表里消失**时才算失效：保留下来的站 key 不变，状态继续有效。
     * 用户手动停用的站如果被换掉，下次它又"活"过来重新参与搜索，
     * 而界面上没有任何提示 —— 所以要提前告诉他。
     */
    private static JSONArray healthLostKeys(JSONArray before, JSONArray after) {
        JSONArray out = new JSONArray();
        try {
            java.util.Set<String> gone = runtimeKeys(before);
            gone.removeAll(runtimeKeys(after));
            if (gone.isEmpty()) return out;
            java.util.Set<String> withRecord = healthRecordKeys();
            for (String k : gone) {
                if (withRecord.contains(k)) out.put(k);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 运行时 key → api（与 runtimeKeys 同一套 #n 编号规则）。 */
    private static java.util.Map<String, String> runtimeKeyApis(JSONArray sites) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenCsp = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenOther = new java.util.HashMap<>();
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String key = s.optString("key", "");
            String api = s.optString("api", "");
            String rk;
            if (api.startsWith("csp_")) {
                int n = seenCsp.merge(key, 1, Integer::sum);
                rk = n == 1 ? key : key + "#" + n;
            } else {
                int n = seenOther.merge(key, 1, Integer::sum);
                rk = n == 1 ? key : key + "#" + n;
            }
            out.put(rk, api);
        }
        return out;
    }

    /**
     * 站点 key 还在、但 api 已经换了：旧的停用/健康记录不该继续压着新站。
     *
     * <p>同 key 同 api 的站原样保留（用户停用的继续停用）——这是 #7 的口径：
     * 只在 api 变化时清记录，避免"换了源还沿用旧结论"。
     */
    private static void pruneHealthForChangedApi(JSONArray before, JSONArray after) {
        try {
            java.util.Map<String, String> prev = runtimeKeyApis(before);
            java.util.Map<String, String> next = runtimeKeyApis(after);
            java.util.Set<String> changed = new java.util.HashSet<>();
            for (java.util.Map.Entry<String, String> e : next.entrySet()) {
                String old = prev.get(e.getKey());
                if (old != null && !old.equals(e.getValue())) changed.add(e.getKey());
            }
            pruneHealthKeys(changed);
        } catch (Throwable ignored) {
        }
    }

    /** 从 site-health.json 里删掉这些 key 的记录（不存在就什么都不做）。 */
    private static void pruneHealthKeys(java.util.Set<String> keys) {
        if (keys == null || keys.isEmpty()) return;
        try {
            File f = healthFile();
            if (!f.isFile() || f.length() == 0) return;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(txt);
            JSONObject sites = root.optJSONObject("sites");
            if (sites == null) return;
            boolean dirty = false;
            for (String k : keys) {
                if (sites.has(k)) {
                    sites.remove(k);
                    dirty = true;
                }
            }
            if (dirty) core.DataPaths.write("site-health.json", root.toString());
        } catch (Throwable ignored) {
        }
    }

    private static final int IMPORT_TIMEOUT_MS = 15_000;

    /**
     * 导入时允许从导入配置**补齐**的表（仅当本地为空）。
     *
     * <p>为什么需要：`loadConfigSites()` 保留原有表的逻辑假定本地已有一份
     * 完整基线；TV 端首次导入时本地是 `{}`，于是磁盘上只剩 sites，
     * doh/hosts/parses 全丢（实测：TV 网关导入后 doh 表为空，DoH 启不了，
     * Gulu/Gz360/AppRJ 一批源永远搜不到）。
     *
     * <p>为什么只在这些表上补：sites 由本函数重建；wallpaper/logo 这类
     * 单值项不属于"表"，由默认值或用户设置决定，不该被导入覆盖。
     */
    private static final String[] CONFIG_TABLES_TO_SEED = {
            "parses", "lives", "doh", "hosts", "headers", "rules", "ads", "proxy", "flags",
    };

    /**
     * 切换（replace）配置时可一并替换的表。
     *
     * <p>不含 lives：直播源有独立入口，不能被站点导入冲掉。
     * 也不含 sites（由导入本身重建）与 builtinLiveOff 这类单值项。
     */
    private static final String[] CONFIG_TABLES_TO_REPLACE_ON_SWITCH = {
            "parses", "doh", "hosts", "headers", "rules", "ads", "proxy", "flags",
    };

    /**
     * 引擎源页（"源脚本跟源链走"的三个顶层字段）：导入时同步脚本，导入后必须落盘，
     * 否则合并/重新加载/导出都会丢。见 import 里的注释。
     */
    private static final String[] ENGINE_SOURCE_KEYS = {"parkSources", "hgxSources", "hppSources"};

    /**
     * 内置的公共直播源（开盒即用）。
     *
     * <p>为什么要有：直播是"配置里没有就完全没有"的功能 —— 我们的 jar 里
     * 72 个类零个实现 {@code liveContent}，所以直播**只能**靠 IPTV 播放列表。
     * 不内置的话，新装的客户端打开直播页是一片黑，用户根本不知道
     * "去设置页填个 m3u 地址"这件事。
     *
     * <p><b>它是什么</b>：Guovin/iptv-api 每天自动更新的公开 m3u（837 个频道，
     * 实测 CCTV-1/5、卫视、地方台抽样 5/5 可播）。它只是**索引别人的流**，
     * 不托管内容。
     *
     * <p><b>为什么默认开着</b>：没有它，直播功能等于不存在。
     * 用户可以在设置页「直播源」里删掉它 —— 删掉之后不会自动加回来
     * （只有 lives 表为空、且是首次启动时才会补默认值）。
     *
     * <p><b>风险</b>：①第三方转播流，版权状况不明 ②这些是别人的服务器，
     * 挂了就是挂了 ③走 CDN/GitHub Pages，国内网络可能不稳。
     * 这三条都写进设置页的说明文字里。
     */
    private static final String[][] BUILTIN_LIVES = {
            /*
             * vbskycn 社区源（2026-12-03 加，飞牛论坛用户推荐）：
             * 实测 335 频道，抽样 48 个唯一频道 43% 可播——比 Guovin 那份
             * （实测 25 天没更新、死链率高）新鲜得多。走 gh-proxy 是因为
             * 原始 raw.githubusercontent.com 国内拉不到；这条 URL 解析 0.7s。
             * 分类是「央视/卫视/地方/纪录/电影…」中文体系，放第一位：
             * liveMerge 的分类归属由源顺序决定，看电视先看到央视。
             */
            { "直播源（每日更新·社区维护）", "https://gh-proxy.com/raw.githubusercontent.com/vbskycn/iptv/refs/heads/master/tv/iptv4.m3u" },
            { "公共直播源（每日更新）", "https://guovin.github.io/iptv-api/result.m3u" },
            /*
             * 用 **语言包** 而不是国家包（`countries/cn.m3u`）。
             *
             * 实测（2026-11-10）：zho 有 222 个唯一台，cn 只有 152，而 cn 的
             * 145/152 被 zho 覆盖 —— zho 独有 78 个（港澳台 + CCTV-4 各洲版 +
             * CGTN + 天映电影等海外中文台）。一条语言包顶替原来要加 cn+hk+tw
             * 三条国家包，分类结构也更简单。
             *
             * 解析耗时 0.7s（cn 是 0.15s），可接受。
             */
            { "iptv-org 中文台", "https://iptv-org.github.io/iptv/languages/zho.m3u" },
    };

    /** 某条 url 是不是内置源之一 */
    private static boolean isBuiltinLiveUrl(String url) {
        if (url == null) return false;
        for (String[] b : BUILTIN_LIVES) if (b[1].equals(url.trim())) return true;
        return false;
    }

    /**
     * 用户删过的内置源 URL 集合。
     *
     * <p>`builtinLiveOff` 的两种历史形态都要认：
     * <ul>
     *   <li>**布尔 true**（老数据）：当时只有一条内置源，true 就是"全关"→ 展开成全部 URL</li>
     *   <li>**URL 数组**（现在）：内置源有两条，用户可能只删其中一条，必须逐条记录</li>
     * </ul>
     */
    private static java.util.Set<String> disabledBuiltin() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            Object off = loadConfigSites().opt("builtinLiveOff");
            if (off instanceof Boolean) {
                if ((Boolean) off) for (String[] b : BUILTIN_LIVES) out.add(b[1]);
            } else if (off instanceof JSONArray) {
                JSONArray arr = (JSONArray) off;
                for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, "").trim());
            }
        } catch (Throwable ignore) {
            /* 配置读不出来就当没禁用过 */
        }
        return out;
    }

    /** 还没被删的内置源 URL（前端据此给设置页条目打「内置」标签） */
    private static JSONArray builtinLiveUrls() {
        JSONArray out = new JSONArray();
        java.util.Set<String> off = disabledBuiltin();
        for (String[] b : BUILTIN_LIVES) if (!off.contains(b[1])) out.put(b[1]);
        return out;
    }

    /**
     * 取直播源列表：内置的（未删的）排前面，用户自己的接在后面。
     *
     * <p>★ 内置源与用户自己的源**并存**，不是二选一：
     *   内置源是"开盒即用"的默认项，用户加了自己的源之后它仍然在列表里
     *   （可以逐条删）。二选一的话，用户加了源就等于悄悄丢掉默认源，反而更意外。
     *
     * <p>去重：表里已经有同一个 url 时不再补（保留用户在表里给的名字）。
     *
     * <p>顺序有意义：`liveMerge` 合并时**分类归属由源顺序决定**（先出现的
     *   分类在前），内置的两条一个中文分类体系、一个英文，把 Guovin 放前面
     *   更符合看电视的习惯。
     */
    private static JSONArray livesWithBuiltin() {
        try {
            JSONArray local = tableOrEmpty(loadConfigSites(), "lives");
            JSONArray out = new JSONArray();
            java.util.Set<String> present = new java.util.HashSet<>();
            for (int i = 0; i < local.length(); i++) {
                JSONObject l = local.optJSONObject(i);
                if (l == null) continue;
                /*
                 * 空 URL 条目不能出现在列表里（2026-12-04 用户报障：设置页有
                 * 一条空白直播源、而且删不掉 —— DELETE 按 url 匹配，空 url 直接
                 * 400）。这类条目可能来自配置作者写崩的 lives 表，按"坏数据跳过"
                 * 处理；下一次写 lives 时会被 saveLives 一并清掉。
                 */
                String u = l.optString("url", "").trim();
                if (u.isEmpty()) continue;
                out.put(l);
                present.add(u);
            }
            java.util.Set<String> off = disabledBuiltin();
            for (String[] b : BUILTIN_LIVES) {
                if (off.contains(b[1]) || present.contains(b[1])) continue;
                out.put(new JSONObject().put("name", b[0]).put("url", b[1]));
            }
            return out;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** 串行化「写配置文件 + 重建站点表」这一段，见 handleConfigImport 里的说明。 */
    private static final Object IMPORT_LOCK = new Object();

    /**
     * 后台导入的状态：idle | running | done | error。
     *
     * <p>只允许一个导入在跑（再点一次就返回 already，前端继续轮询同一份结果）。
     * 读写在 HTTP 线程与导入线程之间跨线程，所以是 volatile；状态本身只是
     * 一个枚举串，不需要加锁读。
     */
    private static volatile String importJobState = "idle";
    private static volatile long importJobStartedAt;

    /**
     * 最近一次后台任务的类型与结果：preview（读取预览）| import（确认导入）。
     *
     * <p>为什么单独存：预览以前是同步 POST，慢源下 WKWebView/网关先断开 →
     * Broken pipe（2026-12-09 真机报障「点读取完全没反应」）。改成后台任务后，
     * 轮询 GET 必须能拿到**预览**的结果；但不能覆盖 lastImport —— 那份是
     * "上次导入"摘要（设置页挂载时回显），被一次预览冲掉会让用户以为没导入过。
     */
    private static volatile String importJobKind = "";
    private static volatile JSONObject lastJobResult;

    /**
     * 后台导入当前在做什么（读配置 / 下载并转换源 jar / 写入配置）。
     *
     * <p>为什么要有：iOS 的 Zero 解释执行下，dex2jar 一次 1~2 分钟。只报
     * 「已 90 秒」用户不知道卡在哪；报出阶段至少能区分"网络慢"和"在转换"。
     */
    private static volatile String importJobPhase = "";

    /**
     * 端上还有一次「配置里的 dex jar 正在（或等待）转换」。
     *
     * <p>延迟转换（2026-11-24）：后台导入先把站点表落盘、立即回成功，jar 转换
     * 在同一个后台线程里继续。这段窗口里类还没加载，但站点**不能从列表里消失**
     * ——否则用户看到"导入成功但 0 站"。所以 {@link #siteImplemented} 在这个
     * 标志为真时，对配置里声明过的站点直接放行（真正调用失败时由报错兜底）。
     */
    private static volatile boolean importJarPending;

    /** 延迟转换用的配置基址（相对 jar 地址要按它补全）。 */
    private static volatile String importJobConfigBase = "";

    /** 导入前的配置快照文件名（只留一份，语义是"撤销上一次导入"）。 */
    private static final String CONFIG_BACKUP = "config.sites.json.bak";

    /**
     * 起一个后台导入线程并立刻返回。
     *
     * <p>内部复用同一个 {@link #handleConfigImport(HttpExchange)}：给它一个
     * {@link core.MemoryExchange} 当交换对象，响应写进内存缓冲区，再由本方法
     * 解析成 {@code lastImport}。这样导入逻辑只有一份，不存在"后台版"与
     * "同步版"行为漂移。
     *
     * @return 给客户端的应答：{@code {ok:true, pending:true}}，已有导入在跑时
     *         额外带 {@code already:true}
     */
    private static String startImportJob(String body) throws Exception {
        /*
         * 去掉 background 标记再进后台。
         *
         * 不去掉会自己调自己：handleConfigImport 读到 background=true 又转回
         * 本方法，看到状态是 running 就回 {pending:true, already:true} ——
         * 外层把它当成"成功"，state 变 done 而一样都没导入（实测踩到）。
         */
        String jobBody = body;
        boolean previewJob = false;
        try {
            JSONObject jb = new JSONObject(body);
            // dryRun 的任务是"读取预览"，结果进 lastJobResult，不碰 lastImport
            previewJob = jb.optBoolean("dryRun", false);
            jb.remove("background");
            /*
             * 标记"这批由后台线程处理"：handleConfigImport 看到它就把 jar 转换
             * 推迟到写盘之后（先让用户拿到站点表，转换在后台继续，界面显示
             * "转换中"）。同步客户端（CI / 老前端）不带这个标记，仍然一次做完。
             */
            jb.put("_deferred", true);
            jobBody = jb.toString();
        } catch (Exception ignored) {
            // body 不是 JSON：交给 handleConfigImport 报 400
        }
        final String effectiveBody = jobBody;
        final boolean isPreviewJob = previewJob;
        synchronized (IMPORT_LOCK) {
            if ("running".equals(importJobState)) {
                return new JSONObject().put("ok", true).put("pending", true)
                        .put("already", true).toString();
            }
            importJobState = "running";
            importJobKind = isPreviewJob ? "preview" : "import";
            importJobStartedAt = System.currentTimeMillis();
            importJobPhase = isPreviewJob ? "读取配置" : "读取配置";
        }
        Thread worker = new Thread(() -> {
            core.MemoryExchange mx = new core.MemoryExchange("/api/config/import", "POST", effectiveBody);
            try {
                handleConfigImport(mx);
                if (mx.responseCode() == 202) {
                    // 兜底：真进了"又开始一个后台任务"的死循环，别把它当成功
                    importJobState = "error";
                    JSONObject err = new JSONObject().put("ok", false)
                            .put("msg", "后台导入没有执行（background 标记未被清除）");
                    if (isPreviewJob) lastJobResult = err; else lastImport = err;
                    return;
                }
                JSONObject res = mx.responseJson();
                if (res == null) {
                    res = new JSONObject().put("ok", false)
                            .put("msg", "导入线程没有产出 JSON 响应（HTTP " + mx.responseCode() + "）");
                }
                /*
                 * 成功路径里 handleConfigImport 已经把 lastImport 设成完整结果；
                 * 失败路径（4xx/5xx）的响应体就是错误对象，也要让 GET 读得到。
                 * 预览任务一律进 lastJobResult：它没有 imported 字段，
                 * 不能覆盖"上次导入"摘要（设置页挂载时回显那份）。
                 */
                if (isPreviewJob) lastJobResult = res;
                else if (!res.optBoolean("ok")) lastImport = res;
                if (res.optBoolean("ok") && res.optBoolean("deferred")) {
                    // 站点表已经落盘；转换继续在**同一个后台线程**里跑完
                    importJobState = "converting";
                    runDeferredConversion();
                } else {
                    importJobState = res.optBoolean("ok") ? "done" : "error";
                }
                if (!res.optBoolean("ok")) {
                    platform.Bridge.log("[import] background failed: " + res.optString("msg", ""));
                }
            } catch (Throwable err) {
                importJobState = "error";
                try {
                    JSONObject e = new JSONObject().put("ok", false).put("msg", String.valueOf(err));
                    if (isPreviewJob) lastJobResult = e; else lastImport = e;
                } catch (Exception ignored) {
                    // org.json 的 put 声明了受检异常；这里已经在错误路径上，别再抛
                }
                platform.Bridge.log("[import] background threw: " + err);
            }
        }, "meow-import");
        worker.setDaemon(true);
        worker.start();
        return new JSONObject().put("ok", true).put("pending", true).toString();
    }

    /** 待转换标记文件：`<data>/import-jar.pending`（内容 = 配置基址）。 */
    private static java.io.File jarPendingMarker() {
        try {
            return core.DataPaths.file("import-jar.pending");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeJarPendingMarker(String base) {
        java.io.File f = jarPendingMarker();
        if (f == null) return;
        try {
            java.nio.file.Files.write(f.toPath(),
                    String.valueOf(base == null ? "" : base)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void clearJarPendingMarker() {
        java.io.File f = jarPendingMarker();
        if (f != null) f.delete();
    }

    /**
     * 延迟转换：把 config 里的 dex jar 转成 class 并挂回去。
     *
     * <p>为什么要延迟（2026-11-24 用户点单）：iOS 端内 dex2jar 一次 1~2 分钟。
     * 导入先把站点表落盘、立刻回成功，用户马上能用直连站/原生站；jar 站在转换
     * 完成后自动变得可用（转换窗口内站点不会从列表消失，见 importJarPending）。
     *
     * <p>转换失败不回滚配置：站点声明还在，重新导入（转换缓存命中）即可；
     * 状态里带 error + 原文，前端能看见。
     */
    private static void runDeferredConversion() {
        String base = importJobConfigBase == null ? "" : importJobConfigBase;
        importJobPhase = "解密并转换源 jar（约 1 分钟）";
        importJarPending = true;
        long t0 = System.currentTimeMillis();
        try {
            JSONObject d2j;
            synchronized (IMPORT_LOCK) {
                invalidateConfigTables();
                JSONObject cfg = loadConfigSites();
                d2j = core.Dex2Jvm.rewrite(cfg, base);
                if (!core.DataPaths.write("config.sites.json", cfg.toString())) {
                    throw new java.io.IOException("cannot write config.sites.json");
                }
                /*
                 * awaitGuard=true：导入是用户在等结果的后台任务（进度条在转），
                 * iOS 端这一等就把加密源的 dex→class 转换（实测 60s）一起做掉，
                 * 导入完成时源直接可用 —— 与 JVM 端一次到位对齐。
                 */
                core.Jars.reload(true);
                rebuildSites();
            }
            d2j.put("ms", System.currentTimeMillis() - t0);
            importJarPending = false;
            clearJarPendingMarker();
            JSONObject cur = lastImport == null ? new JSONObject() : new JSONObject(lastImport.toString());
            cur.put("dex2jvm", d2j);
            lastImport = cur;
            importJobState = "done";
            importJobPhase = "完成";
            System.out.println("[import] deferred conversion done in "
                    + (System.currentTimeMillis() - t0) + "ms");
            core.LogBuffer.info("dex2jvm", "deferred done: " + d2j);
        } catch (Throwable t) {
            importJobState = "error";
            importJarPending = false;
            clearJarPendingMarker();
            try {
                JSONObject cur = lastImport == null ? new JSONObject() : new JSONObject(lastImport.toString());
                cur.put("ok", false);
                cur.put("imported", true);
                cur.put("msg", "源 jar 转换失败：" + t);
                lastImport = cur;
            } catch (Exception ignored) {
                // org.json 的 put 声明了受检异常；错误路径上别再抛
            }
            platform.Bridge.log("[import] deferred conversion failed: " + t);
        }
    }

    /**
     * 上次跑到一半的延迟转换（App 被杀 / 崩溃）→ 启动后接着做。
     *
     * <p>判据是标记文件：只在「确实有配置写进去了、jar 还没转完」时存在。
     * 转完（成功或失败）都会删掉，所以正常启动不会多打一次转包。
     */
    private static void resumePendingJarConversion() {
        if (!core.Jars.isJvm()) return;
        java.io.File marker = jarPendingMarker();
        if (marker == null || !marker.isFile()) return;
        String base = "";
        try {
            base = new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
        }
        importJobConfigBase = base;
        importJobState = "converting";
        importJarPending = true;
        importJobPhase = "转换源 jar（上次未完成）";
        Thread t = new Thread(ApiServer::runDeferredConversion, "meow-import-resume");
        t.setDaemon(true);
        t.start();
        System.out.println("[import] resume pending jar conversion");
    }

    /**
     * 把当前 config.sites.json 存成备份。
     *
     * <p>当前文件不存在（全新安装）时什么都不做：那说明没有"旧配置"可保护，
     * 写一个空备份反而会让「恢复」按钮看起来可用、点了却清空一切。
     */
    private static void backupConfigBeforeImport() {
        try {
            java.io.File cur = core.DataPaths.file("config.sites.json");
            if (!cur.isFile() || cur.length() == 0) return;
            java.nio.file.Files.copy(cur.toPath(),
                    core.DataPaths.file(CONFIG_BACKUP).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            // 备份失败不能挡住导入本身（用户明确点了"导入"），但要留痕
            System.out.println("[config] 备份失败: " + t);
        }
    }

    /** 备份是否存在 + 什么时候备的 + 里面有多少站，供前端决定要不要显示「恢复」。 */
    private static JSONObject configBackupInfo() {
        JSONObject no = new JSONObject();
        try {
            no.put("exists", false);
        } catch (Throwable ignored) {
        }
        try {
            java.io.File f = core.DataPaths.file(CONFIG_BACKUP);
            if (!f.isFile() || f.length() == 0) return no;
            int sites = 0;
            try {
                JSONArray a = new JSONObject(new String(
                        java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8)).optJSONArray("sites");
                if (a != null) sites = a.length();
            } catch (Exception ignored) {
            }
            JSONObject out = new JSONObject();
            out.put("exists", true);
            out.put("at", f.lastModified());
            out.put("bytes", f.length());
            out.put("sites", sites);
            return out;
        } catch (Throwable t) {
            return no;
        }
    }

    /** 把备份文件覆盖回 config.sites.json 并重建站点表。 */
    private static boolean restoreConfigBackup() {
        try {
            java.io.File bak = core.DataPaths.file(CONFIG_BACKUP);
            if (!bak.isFile() || bak.length() == 0) return false;
            String txt = new String(java.nio.file.Files.readAllBytes(bak.toPath()),
                    StandardCharsets.UTF_8);
            // 先解析一次：坏掉的备份写回去等于把配置弄没
            new JSONObject(txt);
            synchronized (IMPORT_LOCK) {
                if (!core.DataPaths.write("config.sites.json", txt)) return false;
                invalidateConfigTables();
                rebuildSites();
            }
            return true;
        } catch (Throwable t) {
            System.out.println("[config] 恢复备份失败: " + t);
            return false;
        }
    }

    /**
     * 从配置里移除一个站点（内置站删不到：它们不在 config.sites.json 里）。
     *
     * <p>传入运行时 key（可能是 Bili#2）时按 base key 删整站 —— 多实例来自
     * 同一份配置条目，没法只删其中一个。
     *
     * @return 实际移除的配置条目数；0 = 没找到 / 写盘失败
     */
    private static int removeConfigSite(String rawKey) {
        try {
            String baseKey = rawKey.replaceAll("#\\d+$", "");
            synchronized (IMPORT_LOCK) {
                JSONObject cfg = loadConfigSites();
                JSONArray sites = cfg.optJSONArray("sites");
                if (sites == null || sites.length() == 0) return 0;
                JSONArray out = new JSONArray();
                int removed = 0;
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null) continue;
                    if (baseKey.equals(s.optString("key", ""))) {
                        removed++;
                        continue;
                    }
                    out.put(s);
                }
                if (removed == 0) return 0;
                backupConfigBeforeImport();
                java.util.Set<String> gone = runtimeKeys(sites);
                gone.removeAll(runtimeKeys(out));
                cfg.put("sites", out);
                if (!core.DataPaths.write("config.sites.json", cfg.toString())) return 0;
                pruneHealthKeys(gone);
                invalidateConfigTables();
                rebuildSites();
                return removed;
            }
        } catch (Throwable t) {
            System.out.println("[config] 移除站点失败: " + t);
            return 0;
        }
    }

    /**
     * jar 内所有顶层 spider 类名（不含 {@code $} 内部类）。
     *
     * <p>读取 jar 条目而不是硬编码类名：写死的名单一旦换 jar 就失效，
     * 而"api 里的 csp_X 在不在 jar 里"这个判断正是导入时跳过的依据。
     * 读不到（jar 不在 classpath）时返回 null，调用方据此退化为"试加载"。
     */
    private static java.util.Set<String> jarSpiderClasses() {
        File f = findSpiderJar();
        if (f == null) return null;
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(f)) {
            java.util.Set<String> out = new java.util.HashSet<>();
            String prefix = "com/github/catvod/spider/";
            java.util.Enumeration<java.util.jar.JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.startsWith(prefix) || !n.endsWith(".class")) continue;
                String cls = n.substring(prefix.length(), n.length() - 6);
                // 只要顶层类：内部类名里带 $，路径里还有 / 的是别的子包
                if (cls.indexOf('/') >= 0 || cls.indexOf('$') >= 0) continue;
                out.add(cls);
            }
            return out;
        } catch (Throwable t) {
            System.out.println("[import] jar entries unreadable: " + t);
            core.LogBuffer.warn("import", "jar entries unreadable: " + t);
            return null;
        }
    }

    /** 类名是否真的能被加载（jar 条目存在 ≠ 能实例化，但用来判断"有没有这个类"够了）。 */
    private static boolean spiderClassPresent(String cls, java.util.Set<String> fromJar) {
        if (fromJar != null) return fromJar.contains(cls);
        try {
            platform.Bridge.loadClass("com.github.catvod.spider." + cls);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 导入历史：最近成功导入过的配置地址。
     *
     * <p>为什么落盘而不是只留内存里的 {@code lastImport}：输入框里只有
     * "最后粘贴的那一条"，多仓切仓/换源之后想回到上一条地址就得重新找。
     * 历史文件重启后仍在，前端用一个历史按钮回填。
     */
    private static final String IMPORT_HISTORY = "config.import.history.json";
    /** 最多留 20 条：足够回溯，文件也不会大 */
    private static final int IMPORT_HISTORY_MAX = 20;

    /** 读历史（不存在/坏了都当空表，调用方不必判空）。 */
    private static JSONArray importHistoryRead() {
        try {
            java.io.File f = core.DataPaths.file(IMPORT_HISTORY);
            if (!f.isFile() || f.length() == 0) return new JSONArray();
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            if (s.trim().isEmpty()) return new JSONArray();
            JSONArray a = new JSONObject(s).optJSONArray("entries");
            return a == null ? new JSONArray() : a;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** 历史表 JSON 文本（拼装失败也回一个合法空表，前端不必判错）。 */
    private static String importHistoryJson() {
        try {
            JSONArray src = importHistoryRead();
            // 「使用中」判据：配置里记的 _activeUrl（导入时写、恢复备份时随备份恢复）。
            String active = loadConfigSites().optString("_activeUrl", "");
            JSONArray entries = new JSONArray();
            for (int i = 0; i < src.length(); i++) {
                JSONObject e = src.optJSONObject(i);
                if (e == null) continue;
                JSONObject o = new JSONObject(e.toString());
                if (!active.isEmpty()) {
                    o.put("active", active.equals(e.optString("url", "")));
                }
                entries.put(o);
            }
            return new JSONObject().put("ok", true).put("entries", entries).toString();
        } catch (Throwable t) {
            return "{\"ok\":true,\"entries\":[]}";
        }
    }

    /**
     * 删除一条导入历史（2026-12-07 用户反馈：历史面板没有删除入口）。
     *
     * <p>只重写 config.import.history.json；当前配置与 config.sites.json.bak
     * 都不动——删历史不等于回滚配置。url 不传/没命中时 removed=0，调用方
     * （前端）据此提示；文件坏了当空表处理，与读路径同口径。
     */
    private static String importHistoryRemove(String url) {
        try {
            if (url == null || url.trim().isEmpty()) {
                return new JSONObject().put("ok", false).put("removed", 0)
                        .put("msg", "缺少 url 参数").toString();
            }
            JSONArray old = importHistoryRead();
            JSONArray out = new JSONArray();
            int removed = 0;
            for (int i = 0; i < old.length(); i++) {
                JSONObject e = old.optJSONObject(i);
                if (e == null) continue;
                if (url.equals(e.optString("url", ""))) {
                    removed++;
                    continue;
                }
                out.put(e);
            }
            if (removed > 0) {
                core.DataPaths.write(IMPORT_HISTORY,
                        new JSONObject().put("entries", out).toString());
            }
            return new JSONObject().put("ok", true).put("removed", removed)
                    .put("entries", out).toString();
        } catch (Throwable t) {
            // 这份 org.json 的 JSONException 是受检异常，catch 里再 new JSONObject()
            // 会连锁报错——用 quote 拼字符串，与 importHistoryJson 的兜底同口径。
            return "{\"ok\":false,\"removed\":0,\"msg\":"
                    + JSONObject.quote("删除失败：" + t.getMessage()) + "}";
        }
    }

    /**
     * 记一条导入历史：同 URL 去重并提到最前（用户想找的总是最近那条）。
     *
     * <p>不因为写失败影响导入结果 —— 历史是便利功能，失败只是少一条记录。
     */
    private static void recordImportHistory(String url, int sites, int total, String mode) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            JSONArray old = importHistoryRead();
            JSONArray out = new JSONArray();
            out.put(new JSONObject()
                    .put("url", url)
                    .put("at", System.currentTimeMillis())
                    .put("sites", sites)
                    .put("total", total)
                    .put("mode", mode == null ? "" : mode));
            for (int i = 0; i < old.length() && out.length() < IMPORT_HISTORY_MAX; i++) {
                JSONObject e = old.optJSONObject(i);
                if (e == null) continue;
                // 同地址只留最新那条（时间/站数都是这次导入的结果）
                if (url.equals(e.optString("url", ""))) continue;
                out.put(e);
            }
            core.DataPaths.write(IMPORT_HISTORY,
                    new JSONObject().put("entries", out).toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 导入的地址是否已经不属于缓存里那份多仓。
     *
     * <p>判据：地址既不是索引本身、也不在仓列表里。命中说明用户换成了别的源，
     * 再摆出"当前仓：脚本源"是误导（那个仓早就不生效了）。
     */
    private static boolean depotForeign(String importedUrl) {
        JSONObject c = depotCacheRead();
        if (c == null || importedUrl == null || importedUrl.trim().isEmpty()) return false;
        if (sameRepoUrl(importedUrl, c.optString("index", ""))) return false;
        JSONArray entries = c.optJSONArray("entries");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && sameRepoUrl(importedUrl, e.optString("url", ""))) return false;
            }
        }
        return true;
    }

    /**
     * 两份仓地址是不是同一个仓。
     *
     * <p>为什么需要：导入时 {@code appendTvPath} 会把根地址补成 {@code /tv}
     * （用户填 {@code http://x.com}、配置实际在 {@code /tv}），而多仓索引里
     * 存的是原地址。直接字符串比较会把"同一个仓"判成"换了别的源"——
     * 切完仓多仓列表就整块消失（2026-12-04 用户报障）。
     * 比较时忽略查询串、尾斜杠、主机名大小写，并把 `/tv` 后缀视为等价。
     */
    private static boolean sameRepoUrl(String a, String b) {
        String x = repoKey(a);
        String y = repoKey(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        return x.equals(y + "/tv") || y.equals(x + "/tv");
    }

    /**
     * 仓地址归一化：IDN 转 punycode、scheme/host 小写、去查询串/尾斜杠。
     *
     * <p>★ IDN 这一步是必须的（2026-12-04 实测）：索引里写的是
     * {@code http://肥猫.net/tv}，导入时 {@code idnUrl()} 会把它转成
     * {@code http://xn--z7x900a.net/tv} 落进 active。不转就直接字符串比较，
     * 同一个仓会被判成两个 —— 切完仓多仓列表立刻 disappears（用户报障）。
     */
    private static String repoKey(String url) {
        if (url == null) return "";
        String s = core.ConfigText.idnUrl(url.trim());
        if (s.isEmpty()) return "";
        try {
            java.net.URI u = java.net.URI.create(s);
            String host = u.getHost();
            if (host != null) {
                String path = u.getPath() == null ? "" : u.getPath();
                while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
                int port = u.getPort();
                String scheme = u.getScheme() == null
                        ? "http" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
                return scheme + "://" + host.toLowerCase(java.util.Locale.ROOT)
                        + (port > 0 ? ":" + port : "") + path;
            }
        } catch (Throwable ignored) {
        }
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * 标记"缓存里的仓列表已经不代表当前配置"。
     *
     * <p>为什么落成缓存字段而不是每次现算：用户**重新探测**就是在主动要这份列表，
     * 那时要能重新显示（探测时写 false）。现算的话刷新页面又会被藏起来，
     * 用户会觉得"我刚探过，怎么又没了"。
     */
    private static void depotMarkDetached(boolean detached) {
        try {
            JSONObject c = depotCacheRead();
            if (c == null) return;
            c.put("detached", detached);
            depotCacheWrite(c);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 探测多仓索引：列出每个仓能不能用、有多少站我们**真的能加载**。
     *
     * <p><b>为什么做这个</b>：多仓索引（{@code {"urls":[{url,name}]}}）里十几个仓
     * 质量差异极大 —— 实测同一份索引里，有的仓 96 个 csp_ 站点全部能在我们的 jar 里
     * 找到对应类，有的仓 71 个里只有 8 个能对应上（其余是 CandyMuj 系列、网盘分享类，
     * jar 里根本没有这些类）。不带这一层判断就让用户随便挑，他很可能挑到一个
     * 导入后"站点数很多但全是跳过"的仓，然后以为功能坏了。
     *
     * <p><b>为什么不发搜索请求</b>：只判断"结构上能不能用"（可达 + JSON 合法 +
     * jar 里有这个类）。真正发一次搜索要十几秒乘以十几个仓，用户等不起；
     * 而且今天能搜不代表明天能搜，探测的目的只是筛掉明显不可用的。
     *
     * <p><b>只读</b>：不写 data 目录、不动运行时站点表。用户选定之后才走
     * /api/config/import。
     *
     * <p>POST body：{@code {"url":"<索引地址>"}}，返回
     * {@code {ok, entries:[{name,url,ok,error,sites,csp,inJar,reason}]}}。
     */
    private static void handleConfigDepot(HttpExchange ex) throws Exception {
        /*
         * GET = 读缓存（不传 url）：重启后设置页仍能列出已知仓库，不用重新探测。
         * 探测结果落 config.depot.json，带探测时间；超过 24h 标 stale（不自动删）。
         */
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            JSONObject c = depotCacheRead();
            JSONObject out = new JSONObject().put("ok", true);
            if (c == null) {
                out.put("cached", false).put("entries", new JSONArray());
            } else {
                long at = c.optLong("probedAt", 0);
                /*
                 * 运行时/源包指纹（2026-12-13 用户真机）：探测是**一瞬间**的判定，
                 * 缓存却留 24 小时。iOS 上 pyrt 比 drpy 晚起几秒，探测时
                 * jsRuntime 还指着 drpy（py:false），110 个 py 站就被写成
                 * 「要先装 Python 运行时」；等 pyrt 起来实际能跑，列表还挂着那句话。
                 * 这里每次读都和当前指纹比一次，变了就把旧结论标过期，
                 * 不让它冒充现状（老缓存没有 rtfp 字段时按没变处理，不误伤）。
                 */
                String rtfp = depotRuntimeFingerprint();
                boolean runtimeChanged = c.has("rtfp") && !rtfp.equals(c.optString("rtfp", ""));
                // 老口径缓存（没有 usable 字段）：前端判不了胶囊颜色，提示重探
                boolean legacy = c.optInt("v", 0) < DEPOT_CACHE_V;
                JSONArray entries = c.optJSONArray("entries") == null
                        ? new JSONArray() : c.optJSONArray("entries");
                if (runtimeChanged) {
                    /*
                     * 只打标记，不往每条 hint 尾巴上拼「运行时已变化」。
                     *
                     * 2026-12-14 用户：八个仓每行都挂这半句，行行超长换行，
                     * 反而看不出哪个仓真有问题。运行时是**全局**事实，说一次就够，
                     * 由前端摆到「重新探测」旁边（见 runtimeChanged）。
                     */
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject e = entries.optJSONObject(i);
                        if (e == null) continue;
                        e.put("staleRuntime", true);
                    }
                }
                out.put("cached", true)
                        .put("index", c.optString("index", ""))
                        .put("active", c.optString("active", ""))
                        // 当前仓的展示名：手机扫码页没法做 IDN 归一化，由后端算好
                        .put("activeName", depotActiveName(
                                c.optJSONArray("entries"), c.optString("active", "")))
                        .put("probedAt", at)
                        // 已经换成别的源了：列表留着但前端不摆出来（见 depotMarkDetached）
                        .put("detached", c.optBoolean("detached", false))
                        .put("runtimeChanged", runtimeChanged)
                        .put("legacy", legacy)
                        .put("stale", (at > 0 && System.currentTimeMillis() - at > 24 * 3600_000L)
                                || runtimeChanged || legacy)
                        .put("entries", entries);
            }
            sendJson(ex, 200, out.toString());
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        String url = in.optString("url", "").trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }
        final List<String> proxies = proxiesFromBody(in);
        JSONObject doc;
        if (isCatSourceUrl(url)) {
            try {
                doc = buildCatConfigDoc(url, catImportRemote(url));
            } catch (Exception e) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                        "猫源导入失败：" + String.valueOf(e.getMessage())) + "}");
                return;
            }
        } else {
            String[] smart = fetchConfigSmart(url, proxies);
            String raw = smart[0];
            String base = smart[1];
            if (raw == null || raw.trim().isEmpty()) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + url + "\"}");
                return;
            }
            try {
                doc = parseJsonLoose(raw, base);
            } catch (Exception e) {
                // 同上：JSONException 的 message 可能带整段二进制响应体
                sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                        friendlyProbeError(e)) + "}");
                return;
            }
        }
        JSONArray urls = doc.optJSONArray("urls");
        if (urls == null || urls.length() == 0) {
            /*
             * 不是多仓：它自己就是一份配置。直接回一条 entry，
             * 前端不必为"单仓地址"和"多仓索引"写两套流程。
             */
            /*
             * single=true：告诉前端"这是单仓配置，不是多仓索引"。
             * 前端据此不把它显示成"1 个仓的列表"、也不覆盖多仓缓存 ——
             * 否则用户探测完单仓，重启后列表又变回真多仓，前后端对不上
             * （2026-12-07 用户报"探测的内容还会显示/对不上"）。
             */
            sendJson(ex, 200, new JSONObject().put("ok", true).put("single", true)
                    .put("entries", new JSONArray().put(
                            probeOneRepo("当前地址", url, doc, proxies))).toString());
            return;
        }

        java.util.Set<String> jarClasses = jarSpiderClasses();
        final java.util.Set<String> known = jarClasses;
        // 并发探：十几个仓串行要一分多钟（每个都可能连不上、要等到超时）
        java.util.List<java.util.concurrent.Future<JSONObject>> futures = new ArrayList<>();
        java.util.List<String> names = new ArrayList<>();
        java.util.List<String> targets = new ArrayList<>();
        for (int i = 0; i < urls.length(); i++) {
            String[] repo = repoOf(urls, i, url);
            if (repo == null) continue;
            names.add(repo[0]);
            targets.add(repo[1]);
        }
        final JSONArray out = new JSONArray();
        /*
         * 并发度与等待预算（2026-12-04 实测修正）。
         *
         * 原来池子 6 线程 + 一个全局 deadline（15s + 8s）：16 个仓要分三轮，
         * 前两轮各吃满 15s 就把总预算耗尽，后面 8 个仓全被判 timeout ——
         * 前端显示成 8 行「? / timeout」（用户报的"乱码"就是这个）。
         * 现在每个仓有自己的等待上限，总预算按批次数算（ceil(n/并发) × 每批上限），
         * 只用来兜住整个池子卡死，不再一刀切掐掉排队中的仓。
         */
        final int workers = Math.max(1, Math.min(8, targets.size()));
        final long perRepoWait = IMPORT_TIMEOUT_MS + 6_000L;
        // 用一个独立的小池子做限流并发，不用 FANOUT：探测是 IO 等待型，
        // 扔进 FANOUT 会跟正在跑的搜索抢线程（那个池子只有 cores*2）。
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(workers);
        try {
            for (int i = 0; i < targets.size(); i++) {
                final String nm = names.get(i);
                final String uu = targets.get(i);
                futures.add(pool.submit(() -> probeOneRepo(nm, uu, null, proxies)));
            }
            long deadline = System.currentTimeMillis()
                    + ((targets.size() + workers - 1L) / workers) * perRepoWait;
            for (int i = 0; i < futures.size(); i++) {
                java.util.concurrent.Future<JSONObject> f = futures.get(i);
                long left = deadline - System.currentTimeMillis();
                JSONObject o;
                try {
                    if (left <= 0) throw new java.util.concurrent.TimeoutException();
                    o = f.get(left, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    // 名字在提交前就已知：超时也要带上，不能显示成「?」
                    o = new JSONObject()
                            .put("name", names.get(i))
                            .put("url", targets.get(i))
                            .put("ok", false)
                            .put("timeout", true)
                            .put("error", "响应太慢（超过 " + (perRepoWait / 1000) + " 秒），稍后重试");
                    try {
                        f.cancel(true);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    out.put(o);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
        // 按"能用的站数"降序：用户最可能直接选第一个
        JSONArray sorted = new JSONArray();
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < out.length(); i++) list.add(out.optJSONObject(i));
        list.removeIf(java.util.Objects::isNull);
        list.sort((a, b) -> Integer.compare(
                b.optInt("inJar", 0) * 1000 + (b.optBoolean("ok") ? 1 : 0),
                a.optInt("inJar", 0) * 1000 + (a.optBoolean("ok") ? 1 : 0)));
        for (JSONObject j : list) sorted.put(j);
        /*
         * 落盘（#多仓）：仓库列表 + 探测时间 + 当前仓。Fongmi 把每个仓存成
         * Config 行、切仓直接选；我们这里等价地存一份索引清单，重启后
         * 设置页直接列出来，不必重新探测。
         */
        JSONObject old = depotCacheRead();
        String active = "";
        if (old != null && url.equals(old.optString("index", ""))) {
            active = old.optString("active", "");
        }
        JSONObject cache = new JSONObject()
                .put("index", url)
                .put("probedAt", System.currentTimeMillis())
                .put("active", active)
                // 重新探测 = 用户主动要这份列表，之前的"已切走"标记作废
                .put("detached", false)
                // 这份结论是在什么运行时/源包状态下得出的（读缓存时比一次，见 GET 分支）
                .put("rtfp", depotRuntimeFingerprint())
                // 条目字段口径版本：+usable/evidence 后老缓存要提示"旧口径"（见 GET）
                .put("v", DEPOT_CACHE_V)
                .put("entries", sorted);
        depotCacheWrite(cache);
        sendJson(ex, 200, new JSONObject().put("ok", true)
                .put("index", url).put("active", active).put("probedAt", cache.optLong("probedAt"))
                .put("activeName", depotActiveName(sorted, active))
                .put("detached", false)
                .put("entries", sorted).toString());
    }

    /**
     * 本机的私有 IPv4 网段（/24 或更窄），给前端「扫描局域网」当候选网段。
     *
     * <p>过滤规则都是有踩坑依据的：
     * <ul>
     *   <li>回环 / 链路本地 / CGNAT（100.64/10）不报 —— 扫了没有意义；</li>
     *   <li>前缀 &lt;24 的跳过：Docker 默认 bridge（172.17/16、compose 的 172.18/16）
     *       和 VPN 都是大网段，扫 65534 个地址只会拖慢；家庭网通常是 /24；</li>
     *   <li>虚拟网卡按名字跳（docker/br-/veth/tun/tap/utun/virbr），
     *       这些网段上不会有别的猫窝后端。</li>
     * </ul>
     *
     * <p>只读，不需要任何权限；Android 上枚举网卡同样可用。
     */
    private static JSONObject lanSubnetsJson() throws Exception {
        java.util.List<String[]> found = localNicPairs();
        JSONArray addrs = new JSONArray();
        JSONArray subnets = new JSONArray();
        for (String[] e : found) {
            addrs.put(e[0]);
            subnets.put(e[1]);
        }
        return new JSONObject().put("ok", true).put("addrs", addrs).put("subnets", subnets);
    }

    /**
     * 本机的私有 /24 网段（已排序）。
     *
     * <p>先收集 (ip, subnet) 对再排序：虚拟机网卡（VMnet / VirtualBox host-only）
     * 通常把宿主机放在 .1，真实网卡是 DHCP 拿到的 .2~.254。
     * 前端最多只扫前两个网段，把 .1 的网段排后面，真实网段才不会被
     * VM 网段挤出候选（实测本机：192.168.192.1 / 192.168.2.1 是 VMnet，
     * 192.168.1.2 才是真网卡）。
     */
    private static java.util.List<String[]> localNicPairs() {
        java.util.List<String[]> found = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    /*
                     * ★ Windows 上 getName() 是 eth0/eth3 这种序号，虚拟网卡只体现在
                     *   getDisplayName()（"VMware Virtual Ethernet Adapter for VMnet1"）。
                     *   只看 name 会漏掉 VMnet/VirtualBox/Hyper-V 的 /24，前端就会把
                     *   VMnet 当成候选网段整段扫一遍 —— 2026-12-07 实测扫描慢一倍
                     *   （192.168.192.x 是 VMnet1，全程无命中）。
                     */
                    String n = (ni.getName() == null ? "" : ni.getName()).toLowerCase(java.util.Locale.ROOT);
                    String d = (ni.getDisplayName() == null ? "" : ni.getDisplayName())
                            .toLowerCase(java.util.Locale.ROOT);
                    if (n.startsWith("lo") || n.startsWith("docker") || n.startsWith("br-")
                            || n.startsWith("veth") || n.startsWith("tun") || n.startsWith("tap")
                            || n.startsWith("utun") || n.startsWith("virbr") || n.startsWith("vboxnet")
                            || virtualNicName(d)) {
                        continue;
                    }
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        java.net.InetAddress a = ia.getAddress();
                        if (!(a instanceof java.net.Inet4Address)) continue;
                        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                        if (ia.getNetworkPrefixLength() < 24) continue;
                        String ip = a.getHostAddress();
                        String[] p = ip == null ? null : ip.split("\\.");
                        if (p == null || p.length != 4) continue;
                        String sub = p[0] + "." + p[1] + "." + p[2];
                        if (!privateSubnet(sub)) continue;
                        if (seen.add(sub)) found.add(new String[]{ip, sub});
                    }
                } catch (Throwable ignored) {
                    /* 单块网卡读失败不影响其它网卡 */
                }
            }
        } catch (Throwable ignored) {
            /* 枚举不可用（受限运行时）：returns 空表，前端退回兜底网段 */
        }
        found.sort((x, y) -> Integer.compare(rankSubnet(x[0]), rankSubnet(y[0])));
        return found;
    }

    /** 扫描优先级：宿主 .1（多半是虚拟网卡）排后，其余按原顺序。 */
    private static int rankSubnet(String ip) {
        return ip != null && ip.endsWith(".1") ? 1 : 0;
    }

    /** 服务端代扫的端口：常规入口。30011 只在常规端口零命中时补扫。 */
    private static final int[] SCAN_PORTS = {30010, 9979};

    /**
     * 服务端代扫结果：socket 连通 + /api/health 复核。
     *
     * <p>只扫前两个网段（与前端口径一致）；命中后逐个拉 health（2s 超时）。
     * 有服务但 health 没应答的条目照样返回，让前端能标注。
     */
    private static JSONObject netScanJson() throws Exception {
        java.util.List<String[]> pairs = localNicPairs();
        JSONArray subnets = new JSONArray();
        java.util.List<String> targets = new java.util.ArrayList<>();
        int cap = Math.min(pairs.size(), 2);
        for (int i = 0; i < cap; i++) {
            String sub = pairs.get(i)[1];
            subnets.put(sub);
            for (int ip = 1; ip <= 254; ip++) {
                String host = sub + "." + ip;
                if (host.equals(pairs.get(i)[0])) continue;
                for (int port : SCAN_PORTS) targets.add("http://" + host + ":" + port);
            }
        }
        java.util.Set<String> alive =
                java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(64);
        try {
            java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
            for (String t : targets) fs.add(pool.submit(() -> tryConnect(t, alive)));
            for (java.util.concurrent.Future<?> f : fs) f.get();
            // 常规端口零命中：补扫 30011（APISERVER_BIND=0.0.0.0 的 Docker）
            if (alive.isEmpty() && cap > 0) {
                String sub = pairs.get(0)[1];
                for (int ip = 1; ip <= 254; ip++) {
                    String host = sub + "." + ip;
                    if (host.equals(pairs.get(0)[0])) continue;
                    String t = "http://" + host + ":30011";
                    fs.add(pool.submit(() -> tryConnect(t, alive)));
                }
                for (java.util.concurrent.Future<?> f : fs) f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        JSONArray out = new JSONArray();
        for (String t : alive) {
            JSONObject o = new JSONObject().put("url", t);
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(t + "/api/health").openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                try (java.io.InputStream in = c.getInputStream()) {
                    JSONObject j = new JSONObject(new String(
                            in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                    if (j.optBoolean("ok")) {
                        o.put("version", j.optString("version", ""))
                                .put("sites", j.optInt("sites", 0));
                    }
                }
            } catch (Throwable ignored) {
                /* health 没应答也列出 */
            }
            out.put(o);
        }
        return new JSONObject().put("ok", true).put("hits", out)
                .put("subnets", subnets).put("probed", targets.size());
    }

    private static void tryConnect(String target, java.util.Set<String> alive) {
        String host = target.replace("http://", "");
        int colon = host.indexOf(':');
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(
                    host.substring(0, colon), Integer.parseInt(host.substring(colon + 1))), 600);
            alive.add(target);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 按显示名识别虚拟网卡（Windows 上 getName 不体现）。
     *
     * <p>这些网段（VMnet / VirtualBox host-only / Hyper-V / Tailscale / VPN）
     * 上不会有猫窝后端，扫整段只是白等一轮。
     */
    private static boolean virtualNicName(String d) {
        if (d.isEmpty()) return false;
        return d.contains("vmware") || d.contains("vmnet")
                || d.contains("virtualbox") || d.contains("host-only")
                || d.contains("hyper-v") || d.contains("vethernet")
                || d.contains("tailscale") || d.contains("zerotier")
                || d.contains("openvpn") || d.contains("tap-windows")
                || d.contains("wireguard") || d.contains("loopback");
    }

    /** RFC1918 私有网段（只要前三段，调用方已确认是 /24 或更窄）。 */
    private static boolean privateSubnet(String sub) {
        if (sub.startsWith("192.168.") || sub.startsWith("10.")) return true;
        if (!sub.startsWith("172.")) return false;
        try {
            int second = Integer.parseInt(sub.split("\\.")[1]);
            return second >= 16 && second <= 31;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 多仓缓存

    private static final String DEPOT_CACHE = "config.depot.json";

    /**
     * 探测当时的「运行时 + 源包」指纹：用来判断缓存下来的结论还成不成立。
     *
     * <p>只放会改变结论的东西：jsRuntime / pyRuntimeAddr / pyrt 启动状态 /
     * parkRuntimeAddr，以及每个已挂载 jar 的名字+md5+是否成功。IP、时间这类
     * 噪声不放，否则每次读都"变化"，等于没有缓存。
     */
    private static String depotRuntimeFingerprint() {
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject p = loadPolicy();
            sb.append(p.optString("jsRuntime", "")).append('|')
                    .append(p.optString("pyRuntimeAddr", "")).append('|')
                    .append(p.optString("parkRuntimeAddr", "")).append('|');
            JSONObject pr = p.optJSONObject("pyRuntime");
            sb.append(pr == null ? "" : pr.optString("state", "")).append('|');
        } catch (Throwable ignored) {
            sb.append("|||");
        }
        JSONArray jars = jarsJsonSafe();
        for (int i = 0; i < jars.length(); i++) {
            JSONObject j = jars.optJSONObject(i);
            if (j == null) continue;
            sb.append(j.optString("name", "")).append(':')
                    .append(j.optString("md5Actual", "")).append(':')
                    .append(j.optBoolean("ok")).append(',');
        }
        return sb.toString();
    }

    /**
     * 多仓缓存里条目字段的口径版本。
     *
     * <p>v1 只有 hint 一句话；v2 起拆成 hint（短结论）+ usable（能用的站数）+
     * evidence（缺什么组件），前端据此定胶囊颜色。老缓存的条目没有 usable，
     * 前端没法判色调，所以 GET 里认出来就标 legacy，让用户重新探一次。
     */
    private static final int DEPOT_CACHE_V = 2;

    /** 读多仓缓存（不存在/坏了都返回 null，调用方按"没有"处理）。 */
    private static JSONObject depotCacheRead() {
        try {
            java.io.File f = core.DataPaths.file(DEPOT_CACHE);
            if (!f.isFile() || f.length() == 0) return null;
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            return s.trim().isEmpty() ? null : new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 同步 Park 源脚本：{base}/index.json 列文件名，逐个拉到 {appData}/park-sources。
     *
     * <p>与 jar 下载同一套语义（源服务提供、客户端落盘、重导即更新），
     * 不引入第二套分发机制。单个文件失败跳过，不阻断导入。
     */
    private static int syncParkSources(String base, List<String> proxies) {
        int ok = 0;
        try {
            String b = base.trim().replaceAll("/$", "");
            String idx = fetchTextAccel(b + "/index.json", 15000, proxies);
            if (idx == null || idx.trim().isEmpty()) return 0;
            JSONArray files = new JSONArray(idx);
            java.io.File dir = core.DataPaths.file("park-sources");
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;
            java.util.List<String> names = new ArrayList<>();
            for (int i = 0; i < files.length(); i++) {
                String name = files.optString(i, "").trim();
                // 只接受 <key>.js 与 sources.json：文件名白名单，防路径穿越
                boolean isJs = name.matches("[a-z0-9_-]+\\.js");
                if (!isJs && !"sources.json".equals(name)) continue;
                names.add(name);
            }
            if (names.isEmpty()) return 0;
            /*
             * 并发下载：84 个脚本串行 × 每个等超时 = 导入卡几分钟（实测 iOS）。
             *
             * 超时压到 3s：直连被墙时快速失败切 proxies（GitHub 加速），
             * 不再每个先白等 10s；8 线程把墙钟再压到 1/8。
             */
            final int workers = Math.min(8, names.size());
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            java.util.List<Future<Integer>> tasks = new ArrayList<>();
            for (String name : names) {
                tasks.add(pool.submit(() -> {
                    String txt = fetchTextAccel(b + "/" + name, 3000, proxies);
                    if (txt == null || txt.trim().isEmpty()) return 0;
                    if (name.endsWith(".js") && !txt.contains("Park.register")) return 0;
                    java.nio.file.Files.write(new java.io.File(dir, name).toPath(),
                            txt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return 1;
                }));
            }
            pool.shutdown();
            pool.awaitTermination(120, TimeUnit.SECONDS);
            for (Future<Integer> t : tasks) {
                try {
                    ok += t.get(1, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("import", "park-sources 同步失败：" + t);
        }
        return ok;
    }

    /**
     * 同步 HGhubX v1 源包：{base}/index.json 列包文件名，逐个拉到 {appData}/hgx-sources。
     *
     * <p>与 Park 同一套语义（源服务提供、客户端落盘、重导即更新）。差别是这里
     * 会先校验包结构：schemaVersion=1、manifest.id 与文件名一致、apiVersion="1"、
     * runtime 为 quickjs/inline、code 非空且 ≤2 MiB。校验失败只跳过该包并记日志
     * —— 一个坏包不应该让整次导入失败。
     *
     * <p>同 id 覆盖：源镜像上文件名就是 id，落盘直接覆盖（版本比较交给源镜像
     * 维护者；客户端按"最后一次导入的镜像"为准，避免两套版本判定规则）。
     */
    private static int syncHgxSources(String base, List<String> proxies) {
        int ok = 0;
        try {
            String b = base.trim().replaceAll("/$", "");
            String idx = fetchTextAccel(b + "/index.json", 15000, proxies);
            if (idx == null || idx.trim().isEmpty()) return 0;
            JSONArray files = new JSONArray(idx);
            java.io.File dir = core.DataPaths.file("hgx-sources");
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;
            for (int i = 0; i < files.length(); i++) {
                String name = files.optString(i, "").trim();
                // 文件名白名单：<id>.json，id 允许反向域名（点/下划线/连字符）
                if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.json")) continue;
                String txt = fetchTextAccel(b + "/" + name, 20000, proxies);
                if (txt == null || txt.trim().isEmpty()) continue;
                String id = name.substring(0, name.length() - 5);
                String bad = hgxPackProblem(id, txt);
                if (bad != null) {
                    core.LogBuffer.warn("import", "hgx 包 " + name + " 跳过：" + bad);
                    continue;
                }
                java.nio.file.Files.write(new java.io.File(dir, name).toPath(),
                        txt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                ok++;
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("import", "hgx-sources 同步失败：" + t);
        }
        return ok;
    }

    /** 校验一个 HGhubX v1 包；返回 null 表示可用，否则是跳过原因。 */
    private static String hgxPackProblem(String id, String text) {
        try {
            JSONObject doc = new JSONObject(text);
            if (doc.optInt("schemaVersion", 0) != 1) return "schemaVersion 不是 1";
            JSONObject m = doc.optJSONObject("manifest");
            if (m == null) return "缺少 manifest";
            if (!id.equals(m.optString("id", ""))) return "manifest.id 与文件名不一致";
            if (!"1".equals(m.optString("apiVersion", ""))) return "apiVersion 不是 \"1\"";
            JSONObject rt = m.optJSONObject("runtime");
            if (rt == null || !"quickjs".equals(rt.optString("kind", ""))) return "runtime.kind 不是 quickjs";
            String entry = rt.optString("entry", "inline");
            if (!"inline".equals(entry)) return "runtime.entry 不是 inline";
            String code = doc.optString("code", "");
            if (code.trim().isEmpty()) return "缺少内联 code";
            if (code.getBytes(StandardCharsets.UTF_8).length > 2 * 1024 * 1024) return "code 超过 2MiB";
            JSONObject net = m.optJSONObject("network");
            if (net != null && "browser".equals(net.optString("mode", ""))) {
                return "需要浏览器取页（browserFetch），当前不可用";
            }
            if (code.contains("browserFetch")) return "需要浏览器取页（browserFetch），当前不可用";
            return null;
        } catch (Throwable t) {
            return "解析失败：" + t;
        }
    }

    /**
     * 同步 HPP 插件。
     *
     * <p>两种源页形态都认（2026-12-17）：
     * <ol>
     *   <li><b>HPP 仓库 manifest</b>（HGhub 原生格式）：
     *       {@code {"name":..., "plugins":[{"id","name","version","url":"plugins/x.js"}]}}，
     *       地址形如 {@code https://raw.githubusercontent.com/<u>/<r>/main/manifest.json}。
     *       逐条按 {@code url} 下载（相对路径以 manifest 的 URL 为基准），落成 {@code <id>.js}。
     *       用户直接把上游插件仓库地址填进来即可，不用自己建 index.json。</li>
     *   <li><b>自建 index.json</b>：{@code ["a.js","b.js"]}，与 park/hgx 同一套语义。</li>
     * </ol>
     *
     * <p>判据：源页地址以 {@code .json} 结尾，或拉回来的内容是对象且带 {@code plugins} 数组，
     * 就按 manifest 处理；否则按 index 列表处理。两种都只做最轻的静态校验
     * （必须含 {@code export const meta} 与 {@code export default}），坏文件只跳过。
     */
    private static int syncHppSources(String base, List<String> proxies) {
        int ok = 0;
        try {
            String b = base.trim().replaceAll("/$", "");
            String low = b.toLowerCase();
            /*
             * 源页本身就指向 manifest：b 是完整文件地址，不再拼 /index.json。
             * 其它形态（目录）才去找 index.json。
             */
            boolean looksManifest = low.endsWith(".json") && !low.endsWith("/index.json");
            String idxUrl = looksManifest ? b : (b + "/index.json");
            String idxBase = looksManifest ? b.substring(0, b.lastIndexOf('/') + 1) : b + "/";
            String idx = fetchTextAccel(idxUrl, 15000, proxies);
            if (idx == null || idx.trim().isEmpty()) return 0;
            java.io.File dir = core.DataPaths.file("hpp-sources");
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;

            // 先试 manifest，再退回 index 列表
            JSONArray names = new JSONArray();      // 文件名（index 形态）
            JSONObject pmap = new JSONObject();     // 文件名 → 下载地址（manifest 形态）
            JSONObject parsed = null;
            try {
                parsed = new JSONObject(idx);
            } catch (Throwable ignored) {
                parsed = null;
            }
            if (parsed != null && parsed.optJSONArray("plugins") != null) {
                JSONArray pls = parsed.optJSONArray("plugins");
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject p = pls.optJSONObject(i);
                    if (p == null) continue;
                    String id = p.optString("id", "").trim();
                    String u = p.optString("url", "").trim();
                    if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) continue;
                    if (u.isEmpty()) u = "plugins/" + id + ".js";
                    // 相对路径以 manifest 地址为基准；绝对 http(s) 原样
                    String abs = (u.startsWith("http://") || u.startsWith("https://"))
                            ? u : resolveUrl(idxBase, u);
                    pmap.put(id + ".js", abs);
                }
            } else {
                JSONArray files = parsed != null ? null : new JSONArray(idx);
                if (files == null && parsed != null && parsed.optJSONArray("files") != null) {
                    files = parsed.optJSONArray("files");
                }
                if (files == null && parsed != null) {
                    // 有些自建源页是 {"sources":[...]} 或纯数组
                    // eslint 式的宽松处理：没有可识别字段就当空
                    files = new JSONArray();
                }
                if (files != null) {
                    for (int i = 0; i < files.length(); i++) names.put(files.optString(i, "").trim());
                }
            }

            java.util.List<String[]> todo = new java.util.ArrayList<>(); // {文件名, 下载地址}
            for (int i = 0; i < names.length(); i++) {
                String n = names.optString(i, "").trim();
                if (!n.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.js")) continue;
                todo.add(new String[]{n, idxBase + n});
            }
            java.util.Iterator<String> it = pmap.keys();
            while (it.hasNext()) {
                String n = it.next();
                todo.add(new String[]{n, pmap.optString(n, "")});
            }
            if (todo.isEmpty()) return 0;

            for (String[] one : todo) {
                String name = one[0];
                String txt = fetchTextAccel(one[1], 20000, proxies);
                if (txt == null || txt.trim().isEmpty()) continue;
                if (!txt.contains("export const meta") || !txt.contains("export default")) {
                    core.LogBuffer.warn("import", "hpp 插件 " + name + " 跳过：缺少 export const meta / export default");
                    continue;
                }
                java.nio.file.Files.write(new java.io.File(dir, name).toPath(),
                        txt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                ok++;
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("import", "hpp-sources 同步失败：" + t);
        }
        return ok;
    }

    /** 原子写缓存：先写 .tmp 再改名，避免半份 JSON 把列表读坏。 */
    private static void depotCacheWrite(JSONObject o) {        try {
            java.io.File f = core.DataPaths.file(DEPOT_CACHE);
            java.io.File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            java.io.File tmp = new java.io.File(f.getAbsolutePath() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    o.toString().getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 记录"当前使用的是哪个仓"。导入成功时调用（#多仓）。
     *
     * <p>只更新已有缓存：用户直接粘一个普通配置地址时不能凭空造出"多仓列表"。
     * 导入索引时若还没有缓存，则按索引里的仓列表建一份最小清单（无探测数据）。
     */
    private static void depotRemember(String importedUrl, boolean isDepot, String activeUrl,
                                      JSONArray repos) {
        try {
            JSONObject c = depotCacheRead();
            if (isDepot) {
                if (c == null) c = new JSONObject();
                // 归一化比较：`/tv` 自动补全、尾斜杠都不能把"同一份索引"判成新索引，
                // 否则每次导入都会把已探测的仓列表重置成"未探测"
                boolean sameIndex = sameRepoUrl(importedUrl, c.optString("index", ""));
                c.put("index", importedUrl);
                if (!sameIndex || c.optJSONArray("entries") == null) {
                    JSONArray entries = new JSONArray();
                    if (repos != null) {
                        for (int i = 0; i < repos.length(); i++) {
                            JSONObject r = repos.optJSONObject(i);
                            if (r == null) continue;
                            entries.put(new JSONObject()
                                    .put("name", r.optString("name", ""))
                                    .put("url", r.optString("url", "")));
                        }
                    }
                    c.put("entries", entries).put("probedAt", 0);
                }
                c.put("active", activeUrl == null ? "" : activeUrl);
                depotCacheWrite(c);
                return;
            }
            if (c == null) return;
            JSONArray entries = c.optJSONArray("entries");
            if (entries == null) return;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && sameRepoUrl(importedUrl, e.optString("url", ""))) {
                    c.put("active", e.optString("url", importedUrl));
                    depotCacheWrite(c);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 多仓索引的一项 → {@code [name, url]}；不是可用项返回 null。
     *
     * <p>生态里有两种写法，都要认（#7）：
     * <pre>
     *   {"urls":[{"url":"http://a/tv","name":"仓A"}, "http://b/tv"]}
     * </pre>
     */
    private static String[] repoOf(JSONArray urls, int i) {
        return repoOf(urls, i, null);
    }

    /**
     * 多仓索引项的解析。
     *
     * @param base 索引自身的地址；仓 url 是相对路径时按它解析成绝对地址。
     *
     * <p>★ 相对路径必须在这里解析（实测踩过）：源镜像与 GitHub raw 共用一份
     * 配置，仓地址写的是 {@code packs/x/config.all.json}。原来直接拿相对路径去
     * fetch，报 {@code fetch failed: packs/x/config.all.json} —— 导入多仓全挂。
     * {@link #resolveUrl} 对 http(s) 开头原样返回，绝对地址不受影响。
     */
    private static String[] repoOf(JSONArray urls, int i, String base) {
        if (urls == null || i < 0 || i >= urls.length()) return null;
        Object v = urls.opt(i);
        String u = null;
        String nm = "";
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            u = o.optString("url", "").trim();
            nm = o.optString("name", "").trim();
        } else if (v instanceof String) {
            u = ((String) v).trim();
        }
        if (u == null || u.isEmpty()) return null;
        if (base != null && !base.isEmpty()) u = resolveUrl(base, u);
        // 裸字符串项没有名字：用主机名，别再显示「仓 2」这种认不出的编号
        return new String[]{nm.isEmpty() ? repoNameOf(u) : nm, u};
    }

    /** 仓的默认展示名：URL 的主机名（取不到时退回整条 URL）。 */
    private static String repoNameOf(String url) {
        try {
            String h = java.net.URI.create(url).getHost();
            if (h != null && !h.isEmpty()) return h;
        } catch (Throwable ignored) {
        }
        return url;
    }

    /**
     * 当前仓的展示名（entries + active → name）。
     *
     * <p>为什么要后端算：手机扫码页是手写 ES5，做不了 IDN / 尾斜杠归一化，
     * 直接比较中文域名与 punycode 会判不出"当前仓"。
     */
    private static String depotActiveName(JSONArray entries, String active) {
        if (entries == null || active == null || active.trim().isEmpty()) return "";
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            if (sameRepoUrl(active, e.optString("url", ""))) return e.optString("name", "");
        }
        return "";
    }

    /**
     * 探一个仓。{@code preloaded} 非空时用它（省一次重复拉取）。
     *
     * <p>返回的 {@code inJar} 是"这个仓里有多少 csp_ 站点在我们的 jar 里有对应类"，
     * 这是判断"导入后能不能真用"的核心指标——站点数再大，类加载不到也是跳过。
     */
    private static JSONObject probeOneRepo(String name, String url, JSONObject preloaded, List<String> proxies) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("url", url);
            /*
             * 本地包条目（2026-12-07 肥猫多仓）：file:///TVBox/... 与
             * clan://localhost/... 是「影视仓/Fongmi 衍生版」的本地协议，
             * 依赖设备上预先放好的本地包目录。它们不是网络仓，
             * 报「连不上」会误导；这里明确说是本地包、当前构建不支持。
             */
            String lowerUrl = url == null ? "" : url.trim().toLowerCase(Locale.ROOT);
            if (lowerUrl.startsWith("file://") || lowerUrl.startsWith("clan://")) {
                o.put("ok", false).put("local", true)
                        .put("error", "本地包条目（需设备上放好本地包；猫窝暂不支持这种协议）");
                return o;
            }
            JSONObject doc = preloaded;
            if (doc == null) {
                if (isCatSourceUrl(url)) {
                    try {
                        JSONObject cr = catImportRemote(url);
                        doc = buildCatConfigDoc(url, cr);
                    } catch (Exception e) {
                        o.put("ok", false).put("error", "猫源导入失败：" + String.valueOf(e.getMessage()));
                        return o;
                    }
                } else {
                    String[] smart = fetchConfigSmart(url, proxies);
                    String raw = smart[0];
                    if (raw == null || raw.trim().isEmpty()) {
                        o.put("ok", false).put("error", "连不上这个仓（可能已失效或被网络拦截）");
                        return o;
                    }
                    if (looksLikeHtml(raw)) {
                        o.put("ok", false).put("error", HTML_CONFIG_ERROR);
                        return o;
                    }
                    doc = parseJsonLoose(raw, smart[1]);
                }
            }
            /*
             * 再套一层：仓里也可能又是多仓（嵌套索引）。这里只跟一层，
             * 与 import 的处理保持一致 —— 深挖三层以上没有实际收益，
             * 而每一层都是一个可能卡住的网络请求。
             */
            JSONArray nested = doc.optJSONArray("urls");
            if (nested != null && nested.length() > 0) {
                String[] r0 = repoOf(nested, 0, url);
                String uu = r0 == null ? "" : r0[1];
                if (uu.isEmpty()) {
                    o.put("ok", false).put("error", "索引里没有可用地址");
                    return o;
                }
                String[] smart2 = fetchConfigSmart(uu, proxies);
                String raw2 = smart2[0];
                if (raw2 == null || raw2.trim().isEmpty()) {
                    o.put("ok", false).put("error", "这个仓里面的地址也连不上");
                    return o;
                }
                if (looksLikeHtml(raw2)) {
                    o.put("ok", false).put("error", HTML_CONFIG_ERROR);
                    return o;
                }
                doc = parseJsonLoose(raw2, smart2[1]);
                o.put("nested", nested.length());
            }
            JSONArray sites = doc.optJSONArray("sites");
            if (sites == null) {
                o.put("ok", false).put("error", "没有 sites 数组");
                return o;
            }
            /*
             * 这个仓是否自带顶层源包。
             *
             * ★ 决定了下面「本机源包缺类」该怎么措辞（2026-12-07 用户报障）：
             *   inJar 是拿**本机当前**的 jar 算的，饭太硬/王二小这类仓的站点全在
             *   它自己的 spider 里，于是显示「只能用很少几站 / 一个都加载不了」，
             *   读起来像"仓坏了"，其实切过去会换成它自带的源包。
             *   但不能反过来许诺"切过去就全能用"——加密壳（Guard）在 PC 的
             *   amd64 JVM 上仍会失败，真正结论以导入后的 jars 结果为准。
             */
            boolean ownSpider = !doc.optString("spider", "").trim().isEmpty()
                    || !doc.optString("spiderJvm", "").trim().isEmpty();
            o.put("ownSpider", ownSpider);
            java.util.Set<String> known = jarSpiderClasses();
            int csp = 0, inJar = 0, dir = 0, script = 0, scriptPy = 0, park = 0, hgx = 0, hpp = 0, cat = 0;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String apiLow = api.toLowerCase();
                /*
                 * Park / HGhubX 引擎源（2026-12-13 用户真机报障）。
                 *
                 * api 是「运行时里的源 key」（park:xxx），既不是类名、也不是脚本
                 * 路径，以前落不进任何桶 → 四个计数全 0 → usable=0 → 前端输出
                 * 「这个仓的站点现在一个都加载不了」。用户据此把整个 Park 源当坏仓。
                 * 它们能不能用，只取决于端上有没有 Node 引擎（见 nodeEngineUsable）。
                 */
                if (apiLow.startsWith("park:")) {
                    park++;
                    continue;
                }
                if (apiLow.startsWith("hgx:")) {
                    hgx++;
                    continue;
                }
                if (apiLow.startsWith("hpp:")) {
                    hpp++;
                    continue;
                }
                if (apiLow.startsWith("cat:")) {
                    cat++;
                    continue;
                }
                if (apiLow.endsWith(".py")) {
                    script++;
                    scriptPy++;
                    continue;
                }
                if (apiLow.endsWith(".js")) {
                    /*
                     * 脚本源（py/js）不走类加载，能不能用取决于**脚本运行时**
                     * （pyrt / drpy）。以前这里既不进 inJar 也不进 dir，于是
                     * "可用 N 站" 把整仓脚本源算成 0 —— 一个 136 站的脚本仓
                     * 会显示"可用 12 站"，用户会以为仓坏了，其实只差一个运行时。
                     */
                    script++;
                    continue;
                }
                if (api.startsWith("csp_")) {
                    csp++;
                    String cls = api.substring(4);
                    /*
                     * known == null = 本机没有内置 jar，读不到类清单。
                     *
                     * ★ 这里**不能**把全部 csp 站算作命中（issue #9 实测）：
                     * 探测显示"有站点能加载"，导入后却 0 站可用 —— 同一事实
                     * 两个相反答案。现在给 jarKnown=false + inJar=-1（未知），
                     * 前端显示"无法判断（缺 jar）"，不参与"能用几站"的排序。
                     */
                    if (known == null) {
                        // 保持 inJar=0，由 jarKnown 表达"未知"，避免前端把 -1 当可用数
                    } else if (known.contains(cls)) {
                        inJar++;
                    }
                } else if (s.optInt("type", 3) == 1) {
                    dir++;
                }
            }
            o.put("ok", true);
            o.put("sites", sites.length());
            o.put("csp", csp);
            o.put("inJar", inJar);
            // false = 本机没有内置 jar，无法判断这些 csp 类能不能加载
            o.put("jarKnown", known != null);
            o.put("direct", dir);
            o.put("script", script);
            o.put("scriptPy", scriptPy);
            o.put("park", park);
            o.put("hgx", hgx);
            o.put("hpp", hpp);
            o.put("cat", cat);
            /*
             * 本端能不能解加密源包：iOS 恒 false（见 Jars.guardSupported）。
             * 前端/文案据此把「本端不支持」和「源包坏了」分开说。
             */
            boolean guardSupported = core.Jars.guardSupported();
            o.put("guardSupported", guardSupported);
            boolean rtUp = script > 0 && scriptRuntimeUsable();
            /*
             * 活着 ≠ 能跑 py。TV 的内置 QuickJS / iOS 的 drpy 只跑 .js，
             * /health 的 caps.py=false；把它们当成"py 也能跑"会让一个
             * 110 py + 14 js 的仓显示"全部可用"，用户点 py 站才发现全错。
             */
            /*
             * py 能力是两个引擎的并（2026-12-03 fpk 报障）：jsRuntime（drpy）的
             * /health 报 py:false 不代表 .py 跑不了 —— 独立 Python 引擎
             * （pyRuntimeAddr → pyrt）是另一条通道，执行路由早就支持直连。
             * 只看 runtimeSupportsPy 会让 110 个实际可用的 py 站被报成"只支持 js"。
             */
            boolean rtPy = rtUp && scriptPy > 0
                    && (runtimeSupportsPy() || pyRuntimeUsable());
            /*
             * park:/hgx:/hpp: 只认 Node 引擎（判据见 nodeEngineUsable）。
             * 以前这两类根本没进统计，摊上"四个桶全 0"就被读成"仓坏了"。
             */
            boolean engineUp = (park > 0 || hgx > 0 || hpp > 0 || cat > 0) && nodeEngineUsable();
            o.put("runtime", rtUp ? "up" : (script > 0 ? "down" : "na"));
            o.put("runtimePy", rtUp ? (rtPy ? "yes" : "no") : "unknown");
            o.put("nodeEngine", (park + hgx + hpp + cat) > 0 ? (engineUp ? "up" : "down") : "na");
            int scriptUsable = rtUp ? (script - scriptPy) + (rtPy ? scriptPy : 0) : 0;
            int engineUsable = engineUp ? park + hgx + hpp + cat : 0;
            int usable = inJar + dir + scriptUsable + engineUsable;
            /*
             * 给人看的一句话。用户不需要知道 csp_ 是什么，只需要知道
             * "这个仓导进去有多少站真能用"。
             *
             * 分两层（2026-12-14 用户：一行里塞太多，手机上挤成两三行还顶出卡片）：
             *   hint     = 一颗胶囊的短结论（"能用 26 站" / "0 站能用"）
             *   evidence = 需要补的信息，单独一行小字（"110 站缺 Python 运行时"）
             *   hintDetail = 长解释，留给 title
             */
            o.put("usable", usable);
            int needNode = (engineUp ? 0 : park + hgx + hpp + cat) + ((!rtUp && script > scriptPy) ? (script - scriptPy) : 0);
            int needPy = rtUp ? (rtPy ? 0 : scriptPy) : scriptPy;
            /*
             * 本机现用 jar 覆盖不到的类：切到这个仓会换成它自带的源包。
             *
             * 只在仓确实自带 spider 时才这么说；没有自带源包的仓（站点靠公共 jar）
             * 依旧按"本机加载不了"表述，否则会变成空头承诺。
             */
            boolean ownJarGap = ownSpider && csp > inJar;
            if (ownJarGap) {
                o.put("hintDetail", "现在用的源包里没有这个仓的站点程序（覆盖 " + inJar + "/" + csp
                        + "）；切到这个仓会换成它自带的源包。个别站点可能仍放不了，以切后实际为准");
            }
            /*
             * 端上已经有一份解不开的加密壳（iOS 实测），而这个仓的站点恰好又都在
             * 它自带的源包里 —— 那"切过去"必然还是 0 站。必须说出来，
             * 否则用户会在「重导演示→解密失败」之间反复打转（2026-12-13 用户真机）。
             */
            boolean guardBlocked = ownJarGap && !guardSupported && core.Jars.hasEncrypted();
            if (guardBlocked) {
                o.put("hostUnsupported", true);
                o.put("hintDetail", "这个仓的站点都在它自带的加密源包里，而本端不支持加密源包"
                        + "（需要 Android ELF / 子进程），切过去同样是 0 站");
            }
            java.util.List<String> gaps = new java.util.ArrayList<>();
            if (needNode > 0) gaps.add(needNode + " 站缺 Node 运行时");
            if (needPy > 0) gaps.add(needPy + " 站缺 Python 运行时");
            boolean nothingKnown = known == null && csp > 0
                    && dir == 0 && script == 0 && park == 0 && hgx == 0 && hpp == 0 && cat == 0;
            if (nothingKnown) {
                // 本机没有内置 jar，也没有任何能直接判定的站：老实说"不知道"
                o.put("hint", "判断不了（缺源包）");
                o.put("evidence", "装上这个仓的源包后才能判断能加载几站");
            } else if (usable > 0) {
                o.put("hint", usable >= 5
                        ? ("能用 " + usable + " 站")
                        : (ownJarGap ? ("按现在的源包只有 " + usable + " 站能用") : ("只有 " + usable + " 站能用")));
                if (!gaps.isEmpty()) o.put("evidence", String.join(" · ", gaps));
            } else if (guardBlocked) {
                o.put("hint", "0 站能用 · 本端不支持加密源包");
            } else if (ownJarGap) {
                o.put("hint", "按现在的源包 0 站能用");
            } else if (!gaps.isEmpty()) {
                // 缺组件 ≠ 仓坏了：别再说"一个都加载不了"，那会把用户推去换仓
                o.put("hint", "0 站能用");
                o.put("evidence", String.join(" · ", gaps));
            } else {
                o.put("hint", "这个仓一个都加载不了");
            }
            return o;
        } catch (Throwable t) {
            try {
                o.put("name", name);
                o.put("url", url);
                o.put("ok", false);
                o.put("error", friendlyProbeError(t));
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    /**
     * 把探测异常翻成一句人话。
     *
     * <p>踩过：某些仓返回的是 base64 / 二进制（实测两条仓的响应体是一大串十六进制），
     * org.json 抛的 JSONException 会把**整段内容**拼进 message。直接显示出来是
     * 两三百字乱码，用户看不懂，还把整行撑爆。
     */
    private static String friendlyProbeError(Throwable t) {
        String msg = t.getMessage() == null ? "" : t.getMessage();
        if (t instanceof org.json.JSONException
                || java.util.regex.Pattern.compile("Value\\s+[0-9a-f]{20,}",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg).find()) {
            return "返回的不是 JSON（可能是加密/二进制内容）";
        }
        if (t instanceof java.net.SocketTimeoutException
                || t instanceof java.net.ConnectException
                || t instanceof java.net.UnknownHostException) {
            return "连不上（超时 / 域名解析失败）";
        }
        String s = t.getClass().getSimpleName() + ": " + msg;
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }

    /** 内容像网页（而不是 JSON 配置）？只认标签开头，避免把 base64 伪装误判。 */
    private static boolean looksLikeHtml(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (!t.startsWith("<")) return false;
        String head = t.substring(0, Math.min(t.length(), 400)).toLowerCase(java.util.Locale.ROOT);
        return head.contains("<html") || head.contains("<!doctype")
                || head.contains("<body") || head.contains("<head");
    }

    /** 抓回来的还是网页 HTML 时的统一措辞（配置地址不应是网页）。 */
    private static final String HTML_CONFIG_ERROR =
            "返回的是网页（HTML）而不是配置 JSON（地址可能发生了跳转，或该仓已换入口/已失效）";

    /** `http://host` / `http://host/` → `http://host/tv`；已有路径的地址原样返回。 */
    private static String appendTvPath(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String path = u.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) return url;
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            return base + "/tv";
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * 导入外部 CatVod 配置。
     *
     * <p>多仓（{@code {"urls":[{url,name}]}}）只取第一个仓再拉一层，不聚合全部。
     * 这不是偷懒：Fongmi 的 {@code VodConfig.parseDepot} 也只 {@code load(configs.get(0))}，
     * 其余仓只存成列表供用户手动切换。多仓本质是"收藏夹"，聚合所有仓还会让
     * 同名站点互相覆盖、搜索目标翻几倍——与真实客户端行为反而不一致。
     *
     * <p>POST body: {@code {"url":"http://..."}}，返回
     * {@code {ok, sites, skipped:[{api,reason}], depot:[{url,name}]}}。
     */
    // ---------------------------------------------------------------- 多包追加（_packs）

    /** 追加包的稳定 id：配置地址的 SHA-256 前 12 位；同一地址重复追加幂等。 */
    private static String packIdFor(String url) {
        String u = url == null ? "" : url.trim();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(u.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("p");
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Throwable t) {
            return "p" + Integer.toHexString(u.hashCode());
        }
    }

    /** `url;md5;hash` 里的 URL 部分按配置地址补全，md5 后缀原样保留。 */
    private static String absolutizeSpec(String spec, String base) {
        String s = spec == null ? "" : spec.trim();
        if (s.isEmpty()) return s;
        int i = s.indexOf(";md5;");
        String u = i >= 0 ? s.substring(0, i) : s;
        String tail = i >= 0 ? s.substring(i) : "";
        if (u.startsWith("./") || u.startsWith("../")) {
            u = resolveUrl(base, u.substring(2));
        }
        return u + tail;
    }

    /** 包快照里的表项：只补有 URL 语义的字段（parses.url / lives.url / proxy.url）。 */
    private static void absolutizeTableUrls(JSONArray arr, String table, String base) {
        if (arr == null) return;
        boolean hasUrl = "parses".equals(table) || "lives".equals(table) || "proxy".equals(table);
        if (!hasUrl) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            if (u.startsWith("./") || u.startsWith("../")) {
                try {
                    o.put("url", resolveUrl(base, u.substring(2)));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 把一个源包（配置 doc）拍成 `_packs[id]` 快照。
     *
     * <p>表是**按包隔离**的：追加后该包的站点只看这份快照，不混入基础包的表，
     * 也不受后续别的包影响。URL 一律按该包的配置地址绝对化，避免多包共用一个
     * base 时相对路径解析错。
     */
    private static JSONObject snapshotPack(JSONObject doc, String url, String id) {
        JSONObject p = new JSONObject();
        try {
            p.put("url", url);
            String sp = absolutizeSpec(doc.optString("spider", ""), url);
            String spj = absolutizeSpec(doc.optString("spiderJvm", ""), url);
            if (!sp.isEmpty()) p.put("spider", sp);
            if (!spj.isEmpty()) p.put("spiderJvm", spj);
            if (sp.isEmpty() && !spj.isEmpty()) p.put("jvmOnly", true);
            String name = doc.optString("name", "").trim();
            if (name.isEmpty()) {
                // 包自己没写 name 时用配置地址的 host，避免下拉里显示 pXXXX
                try {
                    String h = new URL(url).getHost();
                    if (h != null) name = h;
                } catch (Throwable ignored) {
                }
            }
            if (!name.isEmpty()) p.put("name", name);
            JSONObject tables = new JSONObject();
            for (String table : CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                JSONArray arr = doc.optJSONArray(table);
                if (arr == null || arr.length() == 0) continue;
                JSONArray copy = new JSONArray(arr.toString());
                absolutizeTableUrls(copy, table, url);
                tables.put(table, copy);
            }
            if (tables.length() > 0) p.put("tables", tables);
            JSONArray lives = doc.optJSONArray("lives");
            if (lives != null && lives.length() > 0) {
                JSONArray copy = new JSONArray(lives.toString());
                absolutizeTableUrls(copy, "lives", url);
                p.put("lives", copy);
            }
        } catch (Throwable ignored) {
        }
        return p;
    }

    /**
     * 已并入的源包清单（基础包 + `_packs`），给设置页展示/卸载用。
     */
    private static JSONObject packsJson() throws Exception {
        JSONObject saved = loadConfigSites();
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray sites = saved.optJSONArray("sites");
        Map<String, Integer> counts = new HashMap<>();
        int baseSites = 0;
        if (sites != null) {
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String pk = s.optString("_pack", "");
                if (pk.isEmpty()) baseSites++;
                else counts.merge(pk, 1, Integer::sum);
            }
        }
        JSONArray arr = new JSONArray();
        if (packs != null) {
            java.util.Iterator<String> it = packs.keys();
            while (it.hasNext()) {
                String id = it.next();
                JSONObject p = packs.optJSONObject(id);
                if (p == null) continue;
                JSONObject o = new JSONObject()
                        .put("id", id)
                        .put("name", p.optString("name", id))
                        .put("url", p.optString("url", ""))
                        .put("order", p.optInt("order", 0))
                        .put("sites", counts.getOrDefault(id, 0))
                        .put("jvmOnly", p.optBoolean("jvmOnly", false));
                JSONObject t = p.optJSONObject("tables");
                if (t != null) o.put("tables", t.length());
                arr.put(o);
            }
        }
        return new JSONObject()
                .put("ok", true)
                .put("base", new JSONObject()
                        .put("id", "")
                        .put("name", "基础包")
                        .put("url", saved.optString("_baseUrl", saved.optString("_activeUrl", "")))
                        .put("sites", baseSites))
                .put("packs", arr);
    }

    /**
     * 卸载一个追加包：删它的站点 + `_packs` 条目，备份后写盘并重建。
     * 基础包（id 空）不允许；返回 null 表示没有这个包。
     */
    private static JSONObject removeConfigPack(String id) throws Exception {
        JSONObject saved = loadConfigSites();
        JSONObject packs = saved.optJSONObject("_packs");
        if (packs == null || packs.optJSONObject(id) == null) return null;
        JSONArray sites = saved.optJSONArray("sites");
        JSONArray kept = new JSONArray();
        int removed = 0;
        if (sites != null) {
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                if (id.equals(s.optString("_pack", ""))) {
                    removed++;
                } else {
                    kept.put(s);
                }
            }
        }
        saved.put("sites", kept);
        packs.remove(id);
        if (packs.length() == 0) saved.remove("_packs");
        else saved.put("_packs", packs);
        invalidateConfigTables();
        synchronized (IMPORT_LOCK) {
            backupConfigBeforeImport();
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                return new JSONObject().put("ok", false).put("msg", "cannot write config.sites.json");
            }
            rebuildSites();
        }
        /*
         * TV 端用 replace=true 整表同步：否则被删掉的站点会永远留在端上
         * LocalSites 里（端上表只增不减）。
         */
        platform.Bridge.notifyConfigImported(saved.toString(),
                saved.optString("_activeUrl", ""), true);
        return new JSONObject().put("ok", true).put("id", id)
                .put("removed", removed).put("sites", siteCount());
    }

    /** 把一份配置里的全局表（不含 sites）拷到目标对象。 */
    private static void copyConfigTables(JSONObject src, JSONObject dst) throws Exception {
        for (String t : CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
            JSONArray a = src.optJSONArray(t);
            if (a != null) dst.put(t, new JSONArray(a.toString()));
        }
        JSONArray lives = src.optJSONArray("lives");
        if (lives != null) dst.put("lives", new JSONArray(lives.toString()));
    }

    /**
     * 导出配置。
     *
     * <p>{@code pack} 为空 = 完整多包配置（含 `_packs`，只有猫窝自家端能按包取表）；
     * {@code base} = 只导出基础包；其它 = 只导出对应追加包。
     * 单包导出会把包自己的表/spider 顶到顶层，外部壳（Fongmi/TVBox）可以直接用。
     */
    private static JSONObject exportConfigJson(String pack) throws Exception {
        JSONObject saved = loadConfigSites();
        JSONArray sites = saved.optJSONArray("sites");
        if (pack == null || pack.trim().isEmpty()) {
            JSONObject out = new JSONObject(saved.toString());
            out.remove("_activeUrl");
            out.remove("_baseUrl");
            return out;
        }
        JSONObject out = new JSONObject();
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray picked = new JSONArray();
        if ("base".equals(pack)) {
            copyConfigTables(saved, out);
            String sp = saved.optString("spider", "");
            String spj = saved.optString("spiderJvm", "");
            if (!sp.isEmpty()) out.put("spider", sp);
            if (!spj.isEmpty()) out.put("spiderJvm", spj);
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null || !s.optString("_pack", "").isEmpty()) continue;
                    JSONObject copy = new JSONObject(s.toString());
                    copy.remove("_pack");
                    picked.put(copy);
                }
            }
        } else {
            JSONObject p = packs == null ? null : packs.optJSONObject(pack);
            if (p == null) return null;
            JSONObject tables = p.optJSONObject("tables");
            if (tables != null) {
                java.util.Iterator<String> it = tables.keys();
                while (it.hasNext()) {
                    String t = it.next();
                    JSONArray a = tables.optJSONArray(t);
                    if (a != null) out.put(t, new JSONArray(a.toString()));
                }
            }
            JSONArray lives = p.optJSONArray("lives");
            if (lives != null) out.put("lives", new JSONArray(lives.toString()));
            String sp = p.optString("spider", "");
            String spj = p.optString("spiderJvm", "");
            if (!sp.isEmpty()) out.put("spider", sp);
            if (!spj.isEmpty()) out.put("spiderJvm", spj);
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null || !pack.equals(s.optString("_pack", ""))) continue;
                    JSONObject copy = new JSONObject(s.toString());
                    copy.remove("_pack");
                    picked.put(copy);
                }
            }
        }
        out.put("sites", picked);
        return out;
    }

    private static int nextPackOrder(JSONObject packs) {
        int max = 0;
        if (packs != null) {
            java.util.Iterator<String> it = packs.keys();
            while (it.hasNext()) {
                JSONObject p = packs.optJSONObject(it.next());
                if (p != null) max = Math.max(max, p.optInt("order", 0));
            }
        }
        return max + 1;
    }

    /**
     * 追加写盘前把**所有**站点 jar 绝对化。
     *
     * <p>TV 同步用同一份配置、只有一个 configBase；A 包的老站点如果还是
     * `./spider.jar`，会被按 B 的地址解析。按站点 `_pack` 找回各自的包地址，
     * 基础包用 `_baseUrl`。替换路径不调用，保持逐字节不变。
     */
    private static void absolutizeSavedJars(JSONObject saved) {
        String base = saved.optString("_baseUrl", saved.optString("_activeUrl", ""));
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray sites = saved.optJSONArray("sites");
        if (sites == null) return;
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String jar = s.optString("jar", "");
            if (jar.isEmpty()) continue;
            String pack = s.optString("_pack", "");
            String b = base;
            if (!pack.isEmpty() && packs != null) {
                JSONObject p = packs.optJSONObject(pack);
                if (p != null) {
                    String pu = p.optString("url", "");
                    if (!pu.isEmpty()) b = pu;
                }
            }
            try {
                s.put("jar", absolutizeSpec(jar, b));
            } catch (Throwable ignored) {
            }
        }
    }

    private static void handleConfigImport(HttpExchange ex) throws Exception {
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            JSONObject cur = lastImport;
            /*
             * 读取预览也走后台任务（2026-12-09）：结果单独放 lastJobResult，
             * 不覆盖 lastImport（那份是"上次导入"摘要，挂载时回显）。
             *
             * 只有轮询方带 ?job=1 才读 lastJobResult：设置页挂载时的
             * getLastConfigImport 不带这个参数，仍拿 lastImport —— 否则一次
             * 预览就会让"上次导入"摘要消失（预览没有 imported 字段）。
             */
            Map<String, String> jq = query(ex);
            if ("1".equals(jq.get("job"))
                    && "preview".equals(importJobKind) && lastJobResult != null) {
                cur = lastJobResult;
            }
            JSONObject out = cur == null ? new JSONObject() : new JSONObject(cur.toString());
            if (cur == null) {
                out.put("ok", true);
                out.put("imported", false);
            }
            /*
             * 后台导入的进度：前端确认导入后轮询这里。
             * state = idle | running | done | error；pending=true 就继续等。
             * 老客户端不读这两个字段，行为不变。
             */
            out.put("state", importJobState);
            out.put("pending", "running".equals(importJobState));
            if ("running".equals(importJobState) || "converting".equals(importJobState)) {
                out.put("elapsedMs", System.currentTimeMillis() - importJobStartedAt);
                out.put("phase", importJobPhase);
            }
            sendJson(ex, 200, out.toString());
            return;
        }

        String body = read(ex.getRequestBody());

        /*
         * 后台导入：先回 202，导入在后台线程里跑，前端轮询 GET 取结果。
         *
         * 为什么必须分开：确认导入要下载源 jar + dex2jar 转换（见 Dex2Jvm），
         * iOS 的 Zero 解释执行一次 30s~2min，WKWebView 的 fetch 等不到那么久。
         * 同步路径下客户端一断，服务端写响应就抛 Broken pipe，用户看到"导入失败"，
         * 配置一个字节都没写（2026-11-24 真机实测 jvm.log 的栈就是这样）。
         * 预览（dryRun）不转换 jar，本来就快，不走后台。
         */
        boolean background = false;
        try {
            JSONObject peek = body == null || body.trim().isEmpty() ? null : new JSONObject(body);
            background = peek != null && peek.optBoolean("background", false);
        } catch (Exception ignored) {
            // body 不是 JSON：交给下面的正常路径去报 400
        }
        if (background) {
            sendJson(ex, 202, startImportJob(body));
            return;
        }
        String url;
        /*
         * 导入策略：
         *   mode       replace（默认，整表换掉）| merge（保留现有，把新的并进来）
         *   onConflict 只对 merge 有效：keep（默认，留现有的）| replace（用导入的）| both
         *   dryRun     true 时不写盘，只返回 diff —— 前端"预览"用
         *
         * 为什么要有 merge：导入是破坏性的，用户想"再补一份配置"时只能整表换掉，
         * 自己手加的站和另一份配置里独有的源全部消失，而且只有一次 .bak 可撤。
         */
        String mode = "replace";
        String onConflict = "keep";
        boolean dryRun = false;
        /**
         * 内部标记（只有 startImportJob 会写）：站点表先落盘，jar 转换留到写完之后。
         * 同步客户端不带它，一次做完（CI 与老前端行为不变）。
         */
        boolean deferred = false;
        List<String> proxiesParsed = new ArrayList<>();
        // 请求体是否明确带了 proxies：带了才更新 jar 的加速候选。
        // 老客户端不带这个字段，不能当成"用户关掉了加速"把已存配置清空。
        boolean hasProxies = false;
        // 是否用导入配置里的顶层 spider 覆盖本地已有的。
        // 默认 false（保护用户手改的 jar 地址）；安装源包时必须传 true ——
        // 老用户的本地 spider 可能指向已失效的上游 dex 包，不覆盖就永远
        // ClassNotFoundException（实测升级迁移场景）。
        boolean replaceSpider = false;
        /**
         * replace 模式下是否连 parses / rules / hosts / doh / headers / ads / proxy / flags
         * 一起换成导入配置里的（默认 false：保留本地手改；缺表仍按老规矩补空）。
         * lives 不在其中：直播源有独立入口，不能被站点导入冲掉。
         */
        boolean replaceTables = false;
        try {
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            url = in.optString("url", "");
            mode = "merge".equalsIgnoreCase(in.optString("mode", "")) ? "merge" : "replace";
            String oc = in.optString("onConflict", "");
            if ("replace".equalsIgnoreCase(oc) || "both".equalsIgnoreCase(oc)) {
                onConflict = oc.toLowerCase();
            }
            dryRun = in.optBoolean("dryRun", false);
            deferred = in.optBoolean("_deferred", false);
            proxiesParsed = proxiesFromBody(in);
            hasProxies = in.has("proxies");
            replaceSpider = in.optBoolean("replaceSpider", false);
            replaceTables = in.optBoolean("replaceTables", false);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        url = url.trim();
        url = idnUrl(url);
        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing url\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }
        final boolean isMerge = "merge".equals(mode);
        final String conflictMode = onConflict;
        final boolean preview = dryRun;
        final boolean catSource = isCatSourceUrl(url);
        final List<String> proxies = proxiesParsed;
        // 配置 JSON 抓取用 proxies（fetchTextAccel）；jar 下载也要用同一套候选，
        // 否则 spider 指向 raw.githubusercontent 时"配置能拉、jar 拉不下来"。
        if (hasProxies) core.Jars.setAccelProxies(proxies);

        String configBase = url;
        String raw = null;
        // 确认导入时优先复用刚刚预览拉下来的那份（60s 内、同一 url）
        String[] slot = importPreviewSlot;
        if (!preview && slot != null && url.equals(slot[0])) {
            try {
                if (System.currentTimeMillis() - Long.parseLong(slot[2]) < 60_000L) {
                    raw = slot[1];
                    System.out.println("[import] reuse preview payload, skip refetch: " + url);
                }
            } catch (Exception ignored) {
            }
        }
        if (raw == null) {
            if (catSource) {
                // 猫源 `.js.md5` 不是 JSON 配置：交给 drpy 猫源引擎下载壳+真身并展开站点，
                // 再合成一份标准 sites JSON，复用预览/diff/写入/多包快照整条链路。
                try {
                    JSONObject catRes = catImportRemote(url);
                    raw = buildCatConfigDoc(url, catRes).toString();
                    configBase = url;
                } catch (Exception e) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                            "猫源导入失败：" + String.valueOf(e.getMessage())) + "}");
                    return;
                }
            } else {
                /*
                 * 粘的是站点首页、不是配置文件时，自动补一次 `/tv` 再试
                 * （2026-11-24 真机：用户填 `http://肥猫.net`，首页是 HTML，
                 * 配置在 `/tv`）。只在「URL 没有路径 + 内容确实是网页」时补，
                 * 有路径的地址（用户已指明）一律不动。
                 */
                String[] smart = fetchConfigSmart(url, proxies);
                raw = smart[0];
                if (!url.equals(smart[1])) {
                    url = smart[1];
                    configBase = smart[1];
                }
            }
        }
        if (raw == null || raw.trim().isEmpty()) {
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + url + "\"}");
            return;
        }

        JSONObject doc;
        try {
            doc = parseJsonLoose(raw, configBase);
        } catch (Exception e) {
            // 伪装文件（base64 / 前后夹注释）在这里就要给出可读原因，
            // 否则前端只能看到 JSONException 的 "End of input"。
            // 抓回来仍然是网页（HTML）时也说清楚：这是地址跳转/入口不对，不是配置。
            String why = looksLikeHtml(raw) ? HTML_CONFIG_ERROR : e.getMessage();
            sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                    "not a JSON config: " + why) + "}");
            return;
        }

        /*
         * 多仓：只取第一个，其余只回给前端当可选列表。
         *
         * ★ #7（2026-11-24）：索引项既可能是 `{"url","name"}`，也可能是**裸字符串**
         *   （饭太硬 / 影视仓生态两种写法都有）。原来只 optJSONObject，字符串项
         *   全被跳过 → 报 "depot has no usable url"，用户看到的就是"多仓识别不了"。
         */
        JSONArray depotOut = new JSONArray();
        JSONArray urls = doc.optJSONArray("urls");
        boolean isDepot = urls != null && urls.length() > 0;
        // 当前生效的仓：索引导入 = 第一个仓；单仓导入 = 这个地址本身
        String activeRepo = url;
        if (isDepot) {
            for (int i = 0; i < urls.length(); i++) {
                String[] repo = repoOf(urls, i, url);
                if (repo == null) continue;
                depotOut.put(new JSONObject().put("url", repo[1]).put("name", repo[0]));
            }
            String[] firstRepo = repoOf(urls, 0, url);
            String first = firstRepo == null ? "" : firstRepo[1];
            if (!first.isEmpty()) {
                configBase = first;
                activeRepo = first;
            }
            if (first.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"depot has no usable url\"}");
                return;
            }
            /*
             * 子仓同样走 fetchConfigSmart：多仓里的第一个仓也可能 301/首页 HTML，
             * 以前第二层没有 /tv 兜底，直接把肥猫这类仓报成「不是 JSON」。
             */
            String[] innerSmart = fetchConfigSmart(first, proxies);
            String inner = innerSmart[0];
            if (inner == null || inner.trim().isEmpty()) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + first + "\"}");
                return;
            }
            if (!first.equals(innerSmart[1])) {
                configBase = innerSmart[1];
                activeRepo = innerSmart[1];
            }
            try {
                doc = parseJsonLoose(inner, configBase);
            } catch (Exception e) {
                String why = looksLikeHtml(inner) ? HTML_CONFIG_ERROR : e.getMessage();
                sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                        "depot entry is not a JSON config: " + why) + "}");
                return;
            }
        }

        JSONArray srcSites = doc.optJSONArray("sites");
        if (srcSites == null) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"config has no sites array\"}");
            return;
        }

        /*
         * 多包追加：在 Dex2Jvm.rewrite **之前**拍包快照。
         *
         * rewrite 会把顶层 dex 转成 class 并写回 spiderJvm / 站点 jar（JVM 本地
         * 路径）；那份产物不能进 _packs——配置要同时给 TV/iOS/导出用，本地
         * file: 路径换台机器就失效。快照保留上游原始 dex 地址，JVM 挂载时
         * Dex2Jvm.convertLocal 仍会转换并缓存。
         */
        final String packUrl = configBase;
        final String packId = packIdFor(packUrl);
        final JSONObject packSnap = snapshotPack(doc, packUrl, packId);
        final JSONArray srcSitesOriginal = new JSONArray(srcSites.toString());

        /*
         * JVM 导入期预处理：只有 classes.dex 的 jar 先转成 class jar，
         * 再写回 spiderJvm / 站点 jar；Android 端跳过。
         *
         * ★ dryRun（读取并预览）不做这一步：转换要下载 jar 再跑 dex2jar，
         *   iOS 的 Zero 解释执行一次 30s~2min，而预览只需要站点表和 diff。
         *   带着它一起跑的直接后果（2026-11-24 真机实测）：WKWebView 等不到
         *   就断开，服务端写响应抛 Broken pipe，界面报"读取失败"，而配置
         *   一个字节都没写。转换留到确认导入时做，那一趟走后台线程（见顶部
         *   background 分支），客户端只轮询进度。
         */
        final boolean deferConvert = deferred && !preview;
        if (!preview) {
            importJobPhase = deferConvert ? "写入配置" : "下载并转换源 jar（iOS 慢，可能要 1~2 分钟）";
        }
        long d2jStart = System.currentTimeMillis();
        JSONObject dex2jvm;
        if (preview) {
            dex2jvm = new JSONObject().put("skipped", "dryRun");
        } else if (deferConvert) {
            /*
             * 延迟转换：这里只写站点表，jar 转换交给后台线程（startImportJob →
             * runDeferredConversion）。iOS 上 dex2jar 要 1~2 分钟，用户没必要
             * 盯着它——先拿到 41 站，jar 站在转换完成后自动可用。
             */
            dex2jvm = new JSONObject().put("deferred", true);
            importJobConfigBase = configBase;
            writeJarPendingMarker(configBase);
            importJarPending = true;
        } else {
            dex2jvm = core.Dex2Jvm.rewrite(doc, configBase);
        }
        // 耗时写进结果：真机上"导入慢"到底是下载还是转换，下一次一眼能分开
        dex2jvm.put("ms", System.currentTimeMillis() - d2jStart);
        if (!preview) importJobPhase = "写入配置";

        java.util.Set<String> jarClasses = jarSpiderClasses();
        invalidateConfigTables();
        JSONArray kept = new JSONArray();
        JSONArray skipped = new JSONArray();
        int okCount = 0;

        Map<String, Integer> seen = new HashMap<>();
        int stampCount = 0;
        int ownJarCount = 0;
        // merge 用导入前原始站点（保留上游 jar 地址）；replace 沿用 rewrite 后的
        // 本地转换产物（JVM 既有行为，不动）。
        JSONArray sitesForKeep = isMerge ? srcSitesOriginal : srcSites;
        for (int i = 0; i < sitesForKeep.length(); i++) {
            JSONObject s = sitesForKeep.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "").trim();
            String key = s.optString("key", "").trim();
            String name = s.optString("name", key);
            int type = s.optInt("type", 3);

            String reason = null;
            if (api.isEmpty()) {
                reason = "缺少 api 字段";
            } else if (isScriptApi(api) && !api.startsWith("node:") && !api.startsWith("py:")) {
                /*
                 * 脚本源（drpy 的 .js / pyrt 的 .py）：相对路径必须按**配置文件的
                 * 地址**补全。不补全的话 `./api/drpy2.min.js` 在运行时那边无从解析，
                 * 到时候每个源都得靠猜。这里补成绝对地址落盘，一次算清。
                 *
                 * ★ #13：判据必须用 isScriptApi（会剥 ?v=3 这类查询串）。
                 *   原来 endsWith(".js") 对 `./api/drpy2.min.js?v=3` 不成立，
                 *   会被下面的 "无法识别的 api 形式" 直接丢掉。
                 *
                 * ★ .py 以前在这一步被当成「运行时不支持」整类丢掉（iOS 导入实测：
                 *   136 站只进 26 站、110 个 .py 全进 skipped）。现在三端都有跑 .py
                 *   的路径（PC/Docker/fpk 的 pyrt、TV 的 Python 模块、iOS 的端内
                 *   CPython），导入期不能替运行时做"能不能执行"的决定 —— 保留站点，
                 *   执行不了时由 callScriptRuntime 按 /health 的 caps 回一条准确原因
                 *   （见 runtimeSupportsPy）。
                 */
                // ★ park: 是"运行时里的源 key"，不是相对路径 —— 补全会把它拼到
                //   config 地址上（实测 18no 导入后变成
                //   http://host/packs/18no/park:xhamster，CMS 分支 404）。
                //   hgx: 同理（它是包 id，源包由 syncHgxSources 落到 hgx-sources）；
                //   hpp: 同理（插件 id，插件由 hpp-sources 落盘）。
                if (!api.startsWith("http") && !api.startsWith("js:") && !api.startsWith("park:")
                        && !api.startsWith("hgx:") && !api.startsWith("hpp:") && !api.startsWith("cat:")) {
                    api = resolveUrl(configBase, api);
                }
            } else if (api.startsWith("node:")) {
                // node: 是 TV 的 node 模块语法，JVM/脚本运行时都没有对应实现
                reason = "运行时不支持（node: 内联脚本没有对应运行时）";
            } else if (api.startsWith("py:")) {
                // 内联 py: 不是文件路径，pyrt 的 load_spider 会当相对路径找不到
                reason = "运行时不支持（py: 内联脚本没有对应运行时）";
            } else if (api.startsWith("csp_")) {
                String cls = api.substring(4);
                /*
                 * ★ 站点声明了外部 jar（或本次配置有顶层 spider）时，不能按**内置 jar**
                 * 判"缺类"——类在外部 jar 里，内置 jar 当然找不到。
                 *
                 * 踩过（2026-11-06 实测）：导入一份"站点级 jar 指向外部"的配置，
                 * sites 加 0 条、skipped 里写"缺少 spider 类 Jable"，整站静默消失。
                 * 真伪交给导入后的 core.Jars.reload + 首次调用（失败会进健康表），
                 * 静默丢站比慢一点更难查。
                 */
                boolean externalJar = !s.optString("jar", "").isEmpty()
                        || !doc.optString("spider", "").isEmpty()
                        || !doc.optString("spiderJvm", "").isEmpty();
                if (!externalJar && !spiderClassPresent(cls, jarClasses)) {
                    reason = "缺少 spider 类 " + cls;
                }
            } else if (!api.startsWith("http")) {
                // 既不是 csp_ 类名、也不是 http 地址：jar 和直连两条路都走不通
                reason = "无法识别的 api 形式";
            }
            if (reason != null) {
                skipped.put(new JSONObject().put("api", api).put("key", key).put("reason", reason));
                continue;
            }

            // 写回磁盘的形状与 loadMultiInstances 读的一致（csp_ 才能展开多实例），
            // 但直连站点（type=1 的苹果CMS）也要落盘，否则导入完就丢了。
            JSONObject out = new JSONObject();
            out.put("key", key.isEmpty() ? api : key);
            out.put("name", name);
            out.put("type", type);
            out.put("api", api);
            Object ext = s.opt("ext");
            /*
             * drpy 站点的 ext 通常是**规则文件路径**。它和 api 一样必须按配置
             * 地址补成绝对 URL，否则运行时无从解析——引擎自己那条取规则的路子
             * 又会把结果吞成空串（见 server/drpy/host.js）。
             *
             * ★ #13：原来只在 `endsWith(".js")` 时补。drpy2 的 ext 大量是
             *   `./json/xxx.json`（或 `./rules/xxx.txt`），条件不成立 → 相对路径
             *   原样落盘 → 运行时解析不了 → 即使 api 分派修好，这类站仍恒空。
             *   只判“相对路径”就够，不要绑扩展名。
             */
            if (ext instanceof String) {
                String e = ((String) ext).trim();
                if (e.startsWith("./") || e.startsWith("../")) {
                    ext = resolveUrl(configBase, e);
                }
            }
            if (ext != null && ext != JSONObject.NULL) out.put("ext", ext);
            for (String k : new String[]{"searchable", "filterable", "changeable", "playerType", "timeout", "jar", "style"}) {
                Object v = s.opt(k);
                if (v != null && v != JSONObject.NULL) {
                    // 站点级 jar 和 api/ext 一样可能是相对配置地址的路径；
                    // 不补成绝对，JVM 端会按数据目录解析 → 静默 ClassNotFound。
                    if ("jar".equals(k) && v instanceof String) {
                        String j = ((String) v).trim();
                        if (j.startsWith("./") || j.startsWith("../")) {
                            v = resolveUrl(configBase, j);
                        }
                    }
                    out.put(k, v);
                }
            }
            // 直连标记：前端据此显示"苹果CMS直连"，与需要 jar 的 csp_ 站点区分开
            if (type == 1 && api.contains("api.php/provide/vod")) {
                out.put("_direct", "苹果CMS直连");
            }
            if (isMerge) {
                /*
                 * 追加：把包顶层 jar 下放到“没有自带 jar”的新站点。
                 *
                 * 顶层 spider 只有一个槽位（兼容 Fongmi/TVBox），所以每个包的
                 * “默认 jar”必须落到它自己的站点上；站点自带 jar 的保留不动。
                 * _pack 是表隔离、类加载分组、检查更新、后续卸载的依据。
                 */
                /*
                 * 只给 csp_ 站下放包顶层 jar。js/py 站的 api 是脚本地址，
                 * 根本不走 jar；给它们盖一个 jar 只会让配置看起来“每个站
                 * 都带 jar”，排查时误判成类加载问题。
                 */
                if (api.startsWith("csp_") && out.optString("jar", "").isEmpty()) {
                    String packJar = packSnap.optString("spider", "");
                    if (packJar.isEmpty()) packJar = packSnap.optString("spiderJvm", "");
                    if (!packJar.isEmpty()) {
                        out.put("jar", packJar);
                        stampCount++;
                    }
                } else {
                    ownJarCount++;
                }
                out.put("_pack", packId);
            }
            kept.put(out);
            okCount++;
            if (api.startsWith("csp_")) {
                seen.merge(api.substring(4), 1, Integer::sum);
            }
        }

        // 保留原有七表：导入只应替换 sites，把 parses/rules/ads… 一起冲掉会让
        // /config.json 出口 A 从"十项齐"退化成"只有 sites"（实测：导入一次后
        // parses/rules 全变 0，TV 端的解析器和去广告就静默失效）。
        JSONObject saved = loadConfigSites();
        JSONArray existingSites = tableOrEmpty(saved, "sites");
        JSONObject plan = planSites(existingSites, kept, isMerge, conflictMode);
        JSONObject diff = plan.optJSONObject("diff");
        diff.put("healthLost", healthLostKeys(existingSites, plan.optJSONArray("sites")));
        diff.put("mode", isMerge ? "merge" : "replace");
        diff.put("onConflict", isMerge ? conflictMode : "");

        if (preview) {
            /*
             * dryRun：只算不写。用户点「导入」前先看清会新增多少、更新多少、
             * 多少站冲突、哪些站会消失、哪些停用状态会失效，再决定。
             * 原来一步到位，点错仓就只能靠一层 .bak 回滚，而且回滚本身也是覆盖。
             */
            /*
             * 一次把「四种并法各自会怎样」全算出来（merge×keep/replace/both + replace）。
             *
             * 只回当前策略一份 diff 的后果：用户想比较「追加 vs 替换」必须先切按钮，
             * 而切按钮会清空预览、只能再点一次「读取并预览」——dryRun 每次都会
             * fetchTextAccel 重新抓配置，等于比较一次多等一轮网络。于是「先看结果
             * 再决定怎么并」这个顺序在界面上根本做不到，只能把策略摆到读取之前。
             *
             * planSites 是纯内存比对：不写盘、不联网、不改入参对象（同 key 更新走
             * new JSONObject(...) 拷贝）。四次调用成本可忽略，所以直接算齐。
             * 顶层 diff 仍是当前策略那份——老客户端只要它，行为不变。
             *
             * 结构：plans.merge.{keep|replace|both} + plans.replace。注意
             * plans.merge.replace 是**冲突策略**（用导入的覆盖），与顶层 replace 模式
             * 不是一回事，取值时别把 mode 和 onConflict 弄混。
             */
            JSONObject plans = new JSONObject();
            JSONObject mergePlans = new JSONObject();
            for (String cm : new String[]{"keep", "replace", "both"}) {
                JSONObject p = planSites(existingSites, kept, true, cm);
                JSONObject d = p.optJSONObject("diff");
                d.put("healthLost", healthLostKeys(existingSites, p.optJSONArray("sites")));
                d.put("mode", "merge");
                d.put("onConflict", cm);
                mergePlans.put(cm, d);
            }
            JSONObject replacePlan = planSites(existingSites, kept, false, "");
            JSONObject replaceDiff = replacePlan.optJSONObject("diff");
            replaceDiff.put("healthLost", healthLostKeys(existingSites, replacePlan.optJSONArray("sites")));
            replaceDiff.put("mode", "replace");
            replaceDiff.put("onConflict", "");
            plans.put("merge", mergePlans);
            plans.put("replace", replaceDiff);

            // 这份配置自带的顶层运行包 vs 本地：前端据此决定「并入」是否还安全。
            // 两边都有且不同 → 并入只会保留本地 jar，依赖新 jar 的站会加载失败。
            String importedSpider = doc.optString("spider", "");
            String localSpider = saved.optString("spider", "");
            // 站点里 py / js 各多少：预览时提示运行时（pyrt / drpy）缺口，
            // 避免导完才发现一半站要额外插件。
            int pySites = 0;
            int jsSites = 0;
            /*
             * 引擎源站（park: / hgx: / hpp:）单独计数：它们不吃 py/js 运行时，
             * 但需要导入期把脚本/插件下到 data 目录。预览里报出来，
             * 用户才知道"这次导入会拉多少引擎源、依赖 Node 引擎"。
             */
            int parkSites = 0;
            int hgxSites = 0;
            int hppSites = 0;
            int catSites = 0;
            for (int i = 0; i < kept.length(); i++) {
                JSONObject s = kept.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").toLowerCase();
                if (api.startsWith("park:")) parkSites++;
                else if (api.startsWith("hgx:")) hgxSites++;
                else if (api.startsWith("hpp:")) hppSites++;
                else if (api.startsWith("cat:")) catSites++;
                else if (api.endsWith(".py")) pySites++;
                else if (api.endsWith(".js") || api.contains(".js?")) jsSites++;
            }
            JSONArray packTables = new JSONArray();
            JSONObject pt = packSnap.optJSONObject("tables");
            if (pt != null) {
                java.util.Iterator<String> it = pt.keys();
                while (it.hasNext()) packTables.put(it.next());
            }

            JSONObject pv = new JSONObject()
                    .put("ok", true)
                    .put("dryRun", true)
                    .put("url", url)
                    .put("mode", isMerge ? "merge" : "replace")
                    .put("onConflict", isMerge ? conflictMode : "")
                    .put("sites", okCount)
                    .put("configured", kept.length())
                    .put("pySites", pySites)
                    .put("jsSites", jsSites)
                    .put("parkSites", parkSites)
                    .put("hgxSites", hgxSites)
                    .put("hppSites", hppSites)
                    .put("catSites", catSites)
                    // 引擎源页：这次导入会不会顺带拉脚本/插件（预览里先让用户看见）
                    .put("parkSources", absolutizeSpec(doc.optString("parkSources", "").trim(), url))
                    .put("hgxSources", absolutizeSpec(doc.optString("hgxSources", "").trim(), url))
                    .put("hppSources", absolutizeSpec(doc.optString("hppSources", "").trim(), url))
                    .put("importedSpider", importedSpider)
                    .put("localSpider", localSpider)
                    .put("spiderSame", !importedSpider.isEmpty() && importedSpider.equals(localSpider))
                    // 多包追加：这个包自己的程序包/表会只作用于它的站点
                    .put("packId", packId)
                    .put("packUrl", packUrl)
                    .put("packTables", packTables)
                    .put("packJvmOnly", packSnap.optBoolean("jvmOnly", false))
                    .put("packLives", packSnap.optJSONArray("lives") == null
                            ? 0 : packSnap.optJSONArray("lives").length())
                    .put("stampCount", stampCount)
                    .put("ownJarCount", ownJarCount)
                    // 当前 jar 装载状态：预览阶段不下载/不转换，这里给的是上一次
                    // reload 的结果，够用户判断"是不是 jar 早就没装上"
                    .put("jars", jarsJsonSafe())
                    .put("totalSites", siteCount())
                    // 本地站点表**原始条数**（含未实现的），与 diff.total 同一口径。
                    // 用 siteCount() 会把"只有内置站能实现"的场景报成 1 个，
                    // 跟下面「写入后共 5 条」对不上（实测空壳环境）。
                    .put("existingSites", existingSites.length())
                    // 内置基线条数：这些站不在配置文件里，替换导入也删不掉。
                    // 预览里要报出来，否则用户以为「替换 = 清空」。
                    .put("builtinSites", implementedBaselineCount())
                    .put("skipped", skipped)
                    .put("depot", depotOut)
                    .put("dex2jvm", dex2jvm)
                    .put("plans", plans)
                    .put("diff", diff);
            // 存下原文，确认导入时复用（见 importPreviewSlot 的注释）
            importPreviewSlot = new String[]{url, raw, String.valueOf(System.currentTimeMillis())};
            sendJson(ex, 200, pv.toString());
            return;
        }

        saved.put("sites", plan.optJSONArray("sites"));
        /*
         * 顶层 spider（外部 jar 地址）以前只在**导出**时写、导入时丢。
         *
         * 后果很隐蔽：导入一份带自定义 jar 的配置后，站点级 jar 还在、
         * 顶层没了，于是靠顶层 spider 的那些站永远 ClassNotFound（沉默失败）。
         * 与上面七表同一策略：本地缺失才补，已有的优先（用户手改的不覆盖）。
         */
        String importedSpider = doc.optString("spider", "");
        if (!importedSpider.isEmpty()
                && (replaceSpider || saved.optString("spider", "").isEmpty())) {
            saved.put("spider", importedSpider);
        }
        /*
         * spiderJvm 是猫窝自定义字段（Fongmi 忽略）：统一配置里顶层 spider 是
         * dex jar，JVM 用 spiderJvm 指向 class jar。replaceSpider 时如果新配置
         * 没有这个字段，必须清掉本地旧值，否则旧的 class jar 会继续覆盖新 spider。
         */
        String importedSpiderJvm = doc.optString("spiderJvm", "");
        if (replaceSpider) {
            if (importedSpiderJvm.isEmpty()) saved.remove("spiderJvm");
            else saved.put("spiderJvm", importedSpiderJvm);
        } else if (!importedSpiderJvm.isEmpty()
                && saved.optString("spiderJvm", "").isEmpty()) {
            saved.put("spiderJvm", importedSpiderJvm);
        }
        /*
         * ★ 引擎源页（parkSources / hgxSources / hppSources）必须跟着配置落盘。
         *
         * 2026-12-17 补漏：这几个字段只在导入那一刻被读来同步脚本，却**从来没写进
         * config.sites.json** —— 合并第二份配置后，第一份的引擎源页就凭空消失，
         * 下次「重新加载源 / check-update / 导出配置」都找不回它们，站点全成了
         * "引擎在、脚本没了"的空壳。与顶层 spider 同一策略：先绝对化，再
         * 替换模式直接覆盖（新配置是唯一真源），追加模式按包存在 _packs 里。
         */
        for (String srcKey : ENGINE_SOURCE_KEYS) {
            String v = absolutizeSpec(doc.optString(srcKey, "").trim(), url);
            if (!isMerge) {
                if (v.isEmpty()) saved.remove(srcKey);
                else saved.put(srcKey, v);
            } else if (!v.isEmpty()) {
                packSnap.put(srcKey, v);
            }
        }
        // 记下"当前生效的配置地址"：历史列表据此标「使用中」。恢复备份会连它一起恢复。
        /*
         * 多包：替换 = 单包世界（清空 _packs）；追加 = 写入/更新该包快照。
         * 基础包始终是顶层字段，不建 _packs 条目。_baseUrl 记录基础包地址，
         * _activeUrl 保持“最近一次导入”的旧语义（兼容现有 UI/历史）。
         */
        String prevBase = saved.optString("_baseUrl", saved.optString("_activeUrl", ""));
        if (!isMerge) {
            saved.remove("_packs");
            if (!packUrl.isEmpty()) saved.put("_baseUrl", packUrl);
        } else {
            JSONObject packs = saved.optJSONObject("_packs");
            if (packs == null) {
                packs = new JSONObject();
                saved.put("_packs", packs);
            }
            JSONObject prevPack = packs.optJSONObject(packId);
            packSnap.put("order", prevPack != null ? prevPack.optInt("order", 0) : nextPackOrder(packs));
            packs.put(packId, packSnap);
            if (prevBase.isEmpty() && !packUrl.isEmpty()) saved.put("_baseUrl", packUrl);
            /*
             * 追加包的直播源并入 lives（按 url 去重）。
             * 单包时 lives 是独立的；多包若不并，B 的直播频道在合并后就丢了，
             * 不满足“独立能用 → 合并后仍一样”。
             */
            JSONArray packLives = packSnap.optJSONArray("lives");
            if (packLives != null && packLives.length() > 0) {
                JSONArray lives = saved.optJSONArray("lives");
                if (lives == null) lives = new JSONArray();
                java.util.Set<String> seenLive = new java.util.HashSet<>();
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject o = lives.optJSONObject(i);
                    if (o != null) seenLive.add(o.optString("url", ""));
                }
                for (int i = 0; i < packLives.length(); i++) {
                    JSONObject o = packLives.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("url", "");
                    if (u.isEmpty() || !seenLive.add(u)) continue;
                    lives.put(new JSONObject(o.toString()));
                }
                saved.put("lives", lives);
            }
        }
        saved.put("_activeUrl", url);
        /*
         * 可选的整表切换：用户明确勾了「同时替换解析/规则等表」才做。
         * 只替换配置里真的带了且非空的表 —— 缺表保留本地，避免把功能清空。
         */
        if (!isMerge && replaceTables) {
            for (String table : CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                JSONArray fromImport = doc.optJSONArray(table);
                if (fromImport != null && fromImport.length() > 0) {
                    saved.put(table, fromImport);
                }
            }
        }
        /*
         * ★ 本地还没有的非 sites 表，用**本次导入的那份配置**补齐。
         *
         * 上面"保留原有七表"的前提是本地已有一份完整基线。但 TV 端首次
         * 导入时本地只有 `{}`（GatewayServer.syncConfigFile 建的空壳），
         * 于是导入完磁盘上只剩 sites —— 实测 doh/hosts 全丢，而
         * LocalDns 要靠 doh 表启用 DoH，缺了就有一批源永远搜不到
         * （Gulu/Gz360/AppRJ 等，见 LocalDns 的实测数字）。
         *
         * 只在本地缺失时补，已有的优先：用户手动改过的 parses/规则
         * 不该被下一次导入覆盖掉。
         */
        for (String table : CONFIG_TABLES_TO_SEED) {
            boolean missing = saved.optJSONArray(table) == null
                    || saved.optJSONArray(table).length() == 0;
            if (!missing) continue;
            JSONArray fromImport = doc.optJSONArray(table);
            if (fromImport != null && fromImport.length() > 0) {
                saved.put(table, fromImport);
            }
        }
        /*
         * lives 不再在这里"猜"。
         *
         * 原来这里有个 replaceDeadLives：本地 lives 全是内网/回环地址时才用
         * 导入的那份替换。那段启发式**之所以存在，就是因为直播源没有自己的
         * 入口**，只能搭 sites 导入这趟车，于是要猜用户这份 lives 是不是想换掉。
         * 现在 /api/lives 能单独增删了，导入只管 sites，语义干净：
         * 本地为空时由上面的 CONFIG_TABLES_TO_SEED 补一次，其余一律不动。
         */
        // 写盘 + 重建必须串行：DataPaths.write 的临时文件是固定的
        // "config.sites.json.tmp"，两个导入并发时第二个会撞 AccessDenied /
        // NoSuchFileException（实测 10 并发导入挂 4 个）。锁住整段而不是只锁
        // SITES，否则"文件已写、表还没重建"的中间态会被另一个导入当成基线。
        synchronized (IMPORT_LOCK) {
            /*
             * 覆盖前先备份当前配置。
             *
             * <p>导入是**破坏性**的：它整表替换 sites。用户点错一个仓、
             * 或者挑到"站点数很多但一个都加载不了"的仓之后，
             * 原来的 270 站就没了，而且界面上没有任何回退入口。
             * 这里每次导入前把旧文件存成 config.sites.json.bak，
             * 前端提供「恢复上一次配置」按钮。
             *
             * <p>只留一份（不按时间戳堆）：备份的意义是"撤销刚才那一次"，
             * 留十份只会占地方且让用户不知道该选哪个。
             */
            // 追加：TV 同步只有一份 base，先把所有站点 jar 按各自包地址绝对化
            if (isMerge) absolutizeSavedJars(saved);
            backupConfigBeforeImport();
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            // key 还在但 api 换了的站：清掉旧的停用/健康记录，别压住新站
            pruneHealthForChangedApi(existingSites, plan.optJSONArray("sites"));

            /*
             * Park 源脚本：config 顶层声明了 parkSources 时，从**同一个源服务**
             * 拉全部脚本落 {appData}/park-sources —— drpy/park 引擎的
             * PARKRT_SOURCES 默认就指向这里（PC 插件 manifest 已配）。
             *
             * 为什么在导入里做：源脚本跟源链走（与 py-scripts 同语义），
             * 用户导入 18no 仓后 park 站直接可用，不需要第二套分发机制。
             * 失败只记日志 —— 站点配置已经写成功了，不能因脚本下载把导入判死。
             */
            String parkSrc = doc.optString("parkSources", "").trim();
            if (!parkSrc.isEmpty()) {
                int nPark = syncParkSources(parkSrc, proxies);
                core.LogBuffer.info("import", "park-sources 同步 " + nPark + " 个脚本 ← " + parkSrc);
            }

            /*
             * HGhubX 源包：与 parkSources 平级的 hgxSources。
             * 包由导入期落到 {appData}/hgx-sources，站点的 api 是 `hgx:<manifest.id>`；
             * 单个坏包只跳过，不阻断导入（理由同 park）。
             */
            String hgxSrc = doc.optString("hgxSources", "").trim();
            if (!hgxSrc.isEmpty()) {
                int nHgx = syncHgxSources(hgxSrc, proxies);
                core.LogBuffer.info("import", "hgx-sources 同步 " + nHgx + " 个包 ← " + hgxSrc);
            }

            /*
             * HPP 插件（HGhub Plugin Protocol）：与 hgxSources 平级的 hppSources。
             * 插件是单文件 ES 模块，由导入期落到 {appData}/hpp-sources，站点的 api 是 `hpp:<meta.id>`。
             */
            String hppSrc = doc.optString("hppSources", "").trim();
            if (!hppSrc.isEmpty()) {
                int nHpp = syncHppSources(hppSrc, proxies);
                core.LogBuffer.info("import", "hpp-sources 同步 " + nHpp + " 个插件 ← " + hppSrc);
            }

            // 重建站点表。loadMultiInstances 只在 main() 里跑一次，导入后必须再跑，
            // 否则 /api/sites 还是旧表——文件写了但运行时不认，用户会以为导入没生效。
            rebuildSites();
        }

        /*
         * 同步端上的第二套表（TV 的 LocalSites）。
         *
         * ★ 踩过（2026-11-06 实测）：设置页走 /api/config/import 导入后，
         *   网关 47 站、端上 jar 表却是空的，jar 站点全部 ClassNotFoundException，
         *   界面却显示"导入成功"。原因是端上执行另有一张 SharedPreferences 表，
         *   只有 meowTv.importLocalConfig 会写它。
         * 放在锁外：平台侧要读配置、写 prefs、清 loader，不该占着导入锁。
         */
        /*
         * 多包：同步给 TV 的必须是**合并后的 saved**，不是新包原文。
         * 传原文时 B 的站没有下放的 jar、端上表也看不到 A 的站；
         * 合并后的配置里 jar 已绝对化、_packs 已写入，端上照单执行即可。
         */
        platform.Bridge.notifyConfigImported(saved.toString(), url, !isMerge);

        JSONObject res = new JSONObject()
                .put("ok", true)
                .put("imported", true)
                .put("url", url)
                .put("mode", isMerge ? "merge" : "replace")
                .put("sites", okCount)
                // 写进站点表的条数（含不可实现的），与 sites（可用数）分开报
                .put("configured", kept.length())
                .put("totalSites", siteCount())
                .put("skipped", skipped)
                // 未生效站点（配置里有、本构建加载不了）：key/name/api/reason
                // 字段名不能叫 pending：GET /api/config/import 的同名字段是后台任务布尔
                .put("pendingSites", pendingSitesJson())
                // 每条 jar 的装载结果：ok / md5Ok / encrypted / error
                .put("jars", jarsJsonSafe())
                .put("depot", depotOut)
                // 当前生效的仓（多仓切换后前端据此打「当前」标记）
                .put("active", activeRepo)
                .put("dex2jvm", dex2jvm)
                // true = 站点表已落盘，jar 转换在后台继续（前端要显示"转换中"）
                .put("deferred", deferConvert)
                // 导入完成后也回一份 diff：用户要知道"这次到底加了什么、丢了什么"，
                // 而不是只看到一个站点总数
                .put("diff", diff)
                // 让前端能立刻显示「恢复上一次配置」：导入刚把旧配置挪进备份
                .put("backup", configBackupInfo());
        /*
         * 「导入成功但一个站都用不了」是 issue #9 的核心误报：
         * 旧响应只有 sites(可用) 与 totalSites(同样按可用算)，两个数字都是 0/1，
         * 用户以为导入失败。这里直接给一句能行动的话。
         */
        int implemented = siteCount();
        int builtin = implementedBaselineCount();
        if (okCount > 0 && implemented <= builtin) {
            String why;
            if (core.Jars.hasEncrypted()) {
                why = core.Jars.encryptedReason();
            } else if (core.Jars.hasFailure()) {
                why = "源 jar 未加载：" + firstLine(core.Jars.lastError());
            } else {
                why = "源 jar 未加载或缺少对应类";
            }
            res.put("hint", "已写入 " + kept.length() + " 站，当前只有 " + implemented
                    + " 站可用（" + why + "）");
        }
        res.put("jarsHint", core.Jars.hasFailure()
                ? "有源 jar 未装载，相关站点在本构建不可用" : "");
        // 多仓：记下索引/当前仓，重启后设置页仍能一键切换
        depotRemember(url, isDepot, activeRepo, isDepot ? depotOut : null);
        /*
         * 换成别的单仓地址后，缓存里那份多仓列表就不再代表当前配置：
         * 打上"已切走"标记，前端据此不摆出来（重新探测会清掉标记）。
         */
        depotMarkDetached(depotForeign(url));
        // 让前端立刻收起仓列表，不用再发一次 GET
        res.put("detached", depotForeign(url));
        recordImportHistory(url, okCount, siteCount(), isMerge ? "merge" : "replace");
        lastImport = res;
        System.out.println("[import:" + (isMerge ? "merge" : "replace") + "] " + url
                + " -> " + okCount + " sites, " + skipped.length() + " skipped, table now "
                + SITES.size());
        sendJson(ex, 200, res.toString());
    }

    /** 猫源入口：Fongmi / 猫影视 / 猫爪的 Node 整包源入口是 `.js.md5`（MD5 校验文件）。 */
    private static boolean isCatSourceUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        int h = u.indexOf('#');
        if (h >= 0) u = u.substring(0, h);
        return u.endsWith(".js.md5");
    }

    private static String catSha256Hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * 调 drpy 内置猫源引擎的 `/cat/import`：下载并校验引导壳 / 配置 / 真身 bundle，
     * 启动 Worker 后拿回展开的站点列表。等首启下载+校验，超时给足 120 秒。
     */
    private static JSONObject catImportRemote(String url) throws Exception {
        String base = catRuntimeAddr();
        if (base.isEmpty()) {
            throw new IOException("需要 Node 运行时（猫源引擎）；请到 设置→本机插件 安装并启动 Node 运行时");
        }
        HttpURLConnection c = (HttpURLConnection) new URL(
                base.replaceAll("/$", "") + "/cat/import").openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(4_000);
            c.setReadTimeout(120_000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] payload = ("{\"url\":" + JSONObject.quote(url) + "}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            c.getOutputStream().write(payload);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = read(in);
            if (code >= 400) {
                throw new IOException("猫源引擎 HTTP " + code
                        + (text == null || text.trim().isEmpty() ? "" : "：" + firstLine(text)));
            }
            if (text == null || text.trim().isEmpty()) {
                throw new IOException("猫源引擎返回空响应");
            }
            JSONObject obj;
            try {
                obj = new JSONObject(text);
            } catch (Exception pe) {
                throw new IOException("猫源引擎返回非 JSON：" + firstLine(text));
            }
            if (!obj.optBoolean("ok", false)) {
                String err = obj.optString("error", "猫源配置导入失败");
                throw new IOException(err);
            }
            JSONArray sites = obj.optJSONArray("sites");
            if (sites == null || sites.length() == 0) {
                throw new IOException("猫源配置里没有启用的站点");
            }
            return obj;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 把猫源引擎返回的站点列表合成标准 Meow 配置 JSON（与 Fongmi/xiugou 的
     * `catnode` ext 约定对齐）：api=`cat:node`，ext 为
     * `{bundleUrl, md5, configMd5, route, siteExt}`，key 带源哈希前缀避免多猫源冲突。
     * 之后完整的预览 / diff / 写入 / 多包快照链路直接复用。
     */
    private static JSONObject buildCatConfigDoc(String url, JSONObject res) throws Exception {
        String bundleUrl = res.optString("url", "").trim();
        if (bundleUrl.isEmpty()) bundleUrl = url;
        String md5 = res.optString("md5", "");
        String configMd5 = res.optString("configMd5", "");
        JSONArray sitesIn = res.optJSONArray("sites");
        String prefix = "cat_" + catSha256Hex(url).substring(0, 12) + "_";
        java.util.Set<String> used = new java.util.HashSet<>();
        boolean hasSettings = false;
        for (int i = 0; i < sitesIn.length(); i++) {
            JSONObject s = sitesIn.optJSONObject(i);
            if (s == null) continue;
            String route = s.optString("api", "").trim().toLowerCase();
            String name = s.optString("name", "");
            if (route.contains("baseset") || route.contains("settings") || name.contains("配置")) {
                hasSettings = true;
                break;
            }
        }
        JSONArray outSites = new JSONArray();
        if (!hasSettings) {
            JSONObject ext = new JSONObject()
                    .put("bundleUrl", bundleUrl).put("md5", md5)
                    .put("configMd5", configMd5).put("route", "@settings");
            JSONObject s = new JSONObject()
                    .put("key", prefix + "settings")
                    .put("name", "猫源配置中心")
                    .put("type", 3)
                    .put("api", "cat:node")
                    .put("ext", ext.toString())
                    .put("searchable", 0);
            outSites.put(s);
            used.add(prefix + "settings");
        }
        for (int i = 0; i < sitesIn.length(); i++) {
            JSONObject s = sitesIn.optJSONObject(i);
            if (s == null) continue;
            String route = s.optString("api", "").trim();
            if (route.isEmpty()) continue;
            String rawKey = s.optString("key", "").trim();
            if (rawKey.isEmpty()) rawKey = route;
            String key = prefix + rawKey;
            int dup = 1;
            while (used.contains(key)) key = prefix + rawKey + "_" + (dup++);
            used.add(key);
            JSONObject ext = new JSONObject()
                    .put("bundleUrl", bundleUrl).put("md5", md5)
                    .put("configMd5", configMd5).put("route", route);
            Object siteExt = s.opt("ext");
            if (siteExt != null && siteExt != JSONObject.NULL) ext.put("siteExt", siteExt);
            JSONObject o = new JSONObject()
                    .put("key", key)
                    .put("name", s.optString("name", rawKey))
                    .put("type", s.optInt("type", 3))
                    .put("api", "cat:node")
                    .put("ext", ext.toString());
            for (String k : new String[]{"searchable", "filterable", "changeable",
                    "playerType", "timeout", "style"}) {
                Object v = s.opt(k);
                if (v != null && v != JSONObject.NULL) o.put(k, v);
            }
            outSites.put(o);
        }
        JSONObject doc = new JSONObject();
        doc.put("sites", outSites);
        return doc;
    }

    /**
     * 猫源本机播放代理：`/api/cat/proxy?url=http://127.0.0.1:<catPort>/spider/...`
     * 转发到 Node 猫源引擎的同名端点，保留 Range 等请求头用于 MP4 拖动 / HLS 分片。
     * 仅允许回环 worker 的 `/spider/` 路径，避免被当成通用代理。
     */
    private static void handleCatProxy(HttpExchange ex) throws Exception {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Expose-Headers",
                "Content-Range, Content-Length, Accept-Ranges, Content-Type, ETag");
        String method = ex.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        Map<String, String> q = query(ex);
        String target = q.get("url");
        if (target == null) target = "";
        target = target.trim();
        java.net.URL tu;
        try {
            tu = new java.net.URL(target);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad url\"}");
            return;
        }
        String th = tu.getHost() == null ? "" : tu.getHost().toLowerCase();
        String tp = tu.getPath() == null ? "" : tu.getPath();
        if (!"http".equalsIgnoreCase(tu.getProtocol())
                || (!th.equals("127.0.0.1") && !th.equals("localhost"))
                || !tp.startsWith("/spider/")) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"cat proxy target not allowed\"}");
            return;
        }
        String base = catRuntimeAddr();
        if (base.isEmpty()) {
            sendJson(ex, 503, "{\"code\":-1,\"msg\":\"猫源运行时未启动\"}");
            return;
        }
        HttpURLConnection c = null;
        try {
            String proxyUrl = base.replaceAll("/$", "") + "/cat/proxy?url="
                    + URLEncoder.encode(target, "UTF-8");
            c = (HttpURLConnection) new URL(proxyUrl).openConnection();
            c.setRequestMethod(method);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(4_000);
            c.setReadTimeout(60_000);
            for (String h : new String[]{"Range", "If-Range", "Accept", "User-Agent"}) {
                String v = ex.getRequestHeaders().getFirst(h);
                if (v != null && !v.isEmpty()) c.setRequestProperty(h, v);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            Headers oh = ex.getResponseHeaders();
            for (String h : new String[]{"Content-Type", "Content-Range", "Accept-Ranges",
                    "Cache-Control", "ETag", "Last-Modified"}) {
                String v = c.getHeaderField(h);
                if (v != null && !v.isEmpty()) oh.set(h, v);
            }
            long len = c.getContentLengthLong();
            boolean isHead = "HEAD".equalsIgnoreCase(method);
            if (isHead || code == 204 || code == 304) {
                ex.sendResponseHeaders(code, -1);
            } else if (len >= 0) {
                ex.sendResponseHeaders(code, len);
            } else {
                ex.sendResponseHeaders(code, 0);
            }
            if (!isHead && in != null) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) ex.getResponseBody().write(buf, 0, n);
            }
            try { ex.getResponseBody().flush(); } catch (Exception ignored) { /* client gone */ }
        } catch (Exception e) {
            try {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                        "猫源播放代理失败：" + String.valueOf(e.getMessage())) + "}");
            } catch (Exception ignored) {
                /* 已发响应头（流式传输中失败）时无法再改状态码 */
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 宽松解析：先按 JSON 试；失败了再剥一层伪装（BOM、前后非 JSON 垃圾、base64）。
     *
     * <p>生态里"伪装文件"通常是这两种：前面挂了注释的、以及整份 base64 的。
     * 直接 JSONObject 会抛 "End of input at character 0"，与"这不是配置文件"无法区分。
     */
    private static JSONObject parseJsonLoose(String raw) throws Exception {
        return parseJsonLoose(raw, null);
    }

    /**
     * 宽松解析 + 按配置文件地址归一化相对路径（对齐 Fongmi Decoder.fix）：
     * `__JS1__`/`__JS2__` 占位、`./`、`../` 形式的 js/规则地址会被补成绝对地址；
     * baseUrl 为空时只做解析不做归一化。
     */
    private static JSONObject parseJsonLoose(String raw, String baseUrl) throws Exception {
        JSONObject doc = parseJsonLooseRaw(raw);
        if (doc != null && baseUrl != null && !baseUrl.isEmpty()) {
            fixConfigRelativeRefs(baseUrl, doc);
        }
        return doc;
    }

    private static JSONObject parseJsonLooseRaw(String raw) throws Exception {
        String s = raw.replace("\uFEFF", "").trim();
        /*
         * 图片包（#7，饭太硬 /tv 实测）：响应是「JPEG 头 + `**` + base64 JSON」。
         * 整段丢给 JSONObject 只会得到 "End of input"；base64 解码也会因为
         * 前面那段二进制失败。生态里这种伪装很常见，先把 `**` 之后的尾巴
         * 当候选体试一次。
         */
        int star = s.lastIndexOf("**");
        if (star >= 0 && star + 2 < s.length()) {
            String tail = s.substring(star + 2).trim();
            JSONObject o = jsonOrBase64(tail);
            if (o != null) return o;
        }
        JSONObject direct = jsonOrBase64(s);
        if (direct != null) return direct;
        // 保留原始 JSONException 的 message（调用方会翻译成可读原因）
        return new JSONObject(s.replace("\uFEFF", "").trim());
    }

    /** 递归把配置里的相对路径 / __JS1__ / __JS2__ 归一化，避免导入后脚本路径找不到。 */
    private static void fixConfigRelativeRefs(String baseUrl, Object node) throws Exception {
        if (node == null || node == JSONObject.NULL) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            java.util.List<String> keys = new java.util.ArrayList<>();
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) keys.add(it.next());
            for (String k : keys) {
                Object v = obj.opt(k);
                if (v instanceof String) {
                    String fixed = fixConfigRefString(baseUrl, (String) v);
                    if (!fixed.equals(v)) obj.put(k, fixed);
                } else if (v != null && v != JSONObject.NULL) {
                    fixConfigRelativeRefs(baseUrl, v);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                Object v = arr.opt(i);
                if (v instanceof String) {
                    String fixed = fixConfigRefString(baseUrl, (String) v);
                    if (!fixed.equals(v)) arr.put(i, fixed);
                } else if (v != null && v != JSONObject.NULL) {
                    fixConfigRelativeRefs(baseUrl, v);
                }
            }
        }
    }

    private static String fixConfigRefString(String baseUrl, String value) {
        if (value == null || value.isEmpty()) return value;
        String s = value.replace("__JS1__", "./").replace("__JS2__", "../");
        if (!s.contains("./") && !s.contains("../")) return s;
        // 只处理像地址/路径的串，避免误伤普通文案里的 “./”
        if (!(s.startsWith("./") || s.startsWith("../") || s.contains(".js") || s.contains(".json")
                || s.contains(".txt") || s.contains("/"))) return s;
        String dir = resolveUrl(baseUrl, "./");
        String parent = resolveUrl(baseUrl, "../");
        s = s.replace("../", parent).replace("./", dir);
        return s;
    }

    /** 文本 → JSON：先按 JSON 试，失败再按 base64（MIME/URL 两种字母表）。 */
    private static JSONObject jsonOrBase64(String text) {
        String s = text.replace("\uFEFF", "").trim();
        int brace = s.indexOf('{');
        if (brace >= 0) {
            String j = s.substring(brace);
            int last = j.lastIndexOf('}');
            if (last >= 0) j = j.substring(0, last + 1);
            try {
                return new JSONObject(j);
            } catch (Exception ignored) {
            }
        }
        String b = s.replaceAll("\\s", "");
        // 只留 base64 字母表（去掉 `**`、引号、尾随垃圾）
        b = b.replaceAll("[^A-Za-z0-9+/=_-]", "");
        if (b.length() < 8) return null;
        while (b.length() % 4 != 0) b += "=";
        for (int mode = 0; mode < 2; mode++) {
            try {
                byte[] raw = mode == 0
                        ? Base64.getMimeDecoder().decode(b)
                        : Base64.getUrlDecoder().decode(b);
                String dec = new String(raw, StandardCharsets.UTF_8);
                int brace2 = dec.indexOf('{');
                if (brace2 < 0) continue;
                String j2 = dec.substring(brace2);
                int l2 = j2.lastIndexOf('}');
                if (l2 >= 0) j2 = j2.substring(0, l2 + 1);
                return new JSONObject(j2);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /**
     * 用磁盘上的 config.sites.json 重建 SITES/EXT。
     *
     * <p>两个 Map 都是 static final，不能换成新实例（持有引用的地方很多），
     * 只能 clear + put。而搜索线程会并发遍历 SITES.keySet()，
     * 遍历途中被 clear 会抛 ConcurrentModificationException —— 所以整段
     * 重建与遍历都在 SITES 自身上同步（见 searchAll 的 targets 拷贝）。
     */
    private static void rebuildSites() {
        /*
         * 站点表重建 → 类名缓存作废。
         *
         * JVM 侧 core.Jars.reload() 也会 +1，但 Android（TV）根本不走那条路
         * （DexClassLoader 在 LocalSpiderHost 里），只靠这里兜住；多 +1 一次
         * 只是让缓存空跑一轮，没有副作用。
         */
        core.Jars.invalidateClassCache();
        Map<String, String> base = sitesBaseline;
        Map<String, String> baseExt = extBaseline;
        synchronized (SITES) {
            if (base != null) {
                SITES.clear();
                SITES.putAll(base);
            }
            if (baseExt != null) {
                EXT.clear();
                EXT.putAll(baseExt);
            }
            CACHE.clear();
            loadMultiInstances();
            /*
             * 导入换了 jar 地址要立刻重新挂载：否则用户看到的是
             * "导入成功、站还在，但跑的还是旧实现（或直接 ClassNotFound）"。
             *
             * 这里**不等**加密源转换：本方法既被导入第一步（写配置）调用，
             * 也被删包/回滚等轻量操作调用，插着 60 秒的 dex→class 会让人以为卡死。
             * 该等的地方是导入任务的第二阶段（runDeferredConversion），那里的
             * reload(true) 会把这一步起的后台转换一起收尾。
             */
            core.Jars.reload();
            core.Jars.pinProxyPort(port);
        }
        // jar 装载结果 + 实现情况都定了，才能算出"哪些站未生效、为什么"
        computeUnsupportedReasons();
    }

    /**
     * 这个站点名当前**真的有实现**吗？
     *
     * <p>公开壳删掉了 spider.jar / config.sites.json，但源码里仍保留了一份
     * 44 条的默认站点名（历史内置源的显示名）。如果直接把它们下发，空壳会
     * 显示 44 个点进去全失败的“幽灵站”。所以对外输出前统一按这里过滤：
     * <ul>
     *   <li>原生源（目前只有豆瓣）—— 不依赖 jar，编译进后端</li>
     *   <li>classpath / 导入 jar 里能加载到 {@code com.github.catvod.spider.<key>}</li>
     *   <li>配置导入的非 csp_ 站（drpy / 苹果CMS / http 直连）—— API 表里有地址</li>
     * </ul>
     *
     * <p>完整包有 spider.jar 时，44 条都会通过；公开空壳只剩豆瓣。这样
     * “空壳没有源”是接口层面的事实，而不是只靠文档约定。
     */
    private static boolean siteImplemented(String key) {
        if (key == null || key.isEmpty()) return false;
        // 内置源（红果）：实现依赖 Node 运行时，但站点本身永远存在，不靠配置/类
        if (isBuiltinCmsSite(key)) return true;
        if (sources.NativeSources.get(key) != null) return true;
        /*
         * 延迟转换窗口内（jar 还在后台转）不能把配置里声明的站点判成"没实现"。
         *
         * 否则导入成功后站点列表反而少一半（实测就是这样：类没加载 → 41 个
         * spar_x 全被过滤），用户以为导入失败。真正调用时类不存在会由
         * /api/<site>/... 的报错兜底，比"从列表里消失"好查得多。
         */
        if (importJarPending && CONFIG_SITE_KEYS.contains(key)) return true;
        if (spiderClassPresent(key)) return true;
        String api = API.get(key);
        return api != null && !api.isEmpty() && !api.startsWith("csp_");
    }

    /**
     * 对外可见吗 = 有实现 **且** 被配置承认。
     *
     * <p>★ 配置文件里已经有站点时，源码里那份 44 条静态基线（历史内置源名）
     * 里**没进配置**的条目不再下发。理由：`rebuildSites()` 每次都先把基线
     * 灌回 SITES 再叠配置，于是「替换式导入」重启后又会冒出荐片这类跑不起来
     * 的基线站 —— 用户删不掉、列表里永远有 500（2026-11-11 实测）。
     *
     * <p>原生源（豆瓣 / 预告 / 配置中心）不依赖配置，永远可见。
     */
    private static boolean siteVisible(String key) {
        // 内置红果源不依赖配置：即使用户导入了替换式配置也应始终可用
        if (isBuiltinCmsSite(key)) return true;
        // 原生源（豆瓣 / 预告 / 配置中心）不依赖 jar，先答，省一次类查找
        if (sources.NativeSources.get(key) != null) return true;
        /*
         * 基线幽灵（静态 44 名里没进配置的）一律不可见 —— 这个结论与 jar 里
         * 有没有这个类**无关**，所以先判，省掉一次（iOS 上很贵的）jar 扫描。
         * 原顺序是"先 siteImplemented 再判基线"，导入 41 站后这里会白扫 44 次。
         */
        if (!CONFIG_SITE_KEYS.isEmpty() && !CONFIG_SITE_KEYS.contains(key)) {
            Map<String, String> base = sitesBaseline;
            if (base != null && base.containsKey(key)) return false;
        }
        return siteImplemented(key);
    }

    /** 对外可见站点键的快照（过滤掉没有实现的默认名与基线幽灵）。 */
    private static List<String> implementedSiteKeys() {
        List<String> out = new ArrayList<>();
        synchronized (SITES) {
            for (String key : SITES.keySet()) {
                if (siteVisible(key)) out.add(key);
            }
        }
        return out;
    }

    /** 对外可见站点数（health / 导入统计用）。 */
    private static int implementedSiteCount() {
        return implementedSiteKeys().size();
    }

    /** 对外可见站点的 ext 数（health 用）。 */
    private static int implementedExtCount() {
        int n = 0;
        synchronized (EXT) {
            for (String key : EXT.keySet()) {
                if (siteVisible(key)) n++;
            }
        }
        return n;
    }

    /** 启动基线里真正有实现的条数（导入预览的 builtinSites 用）。 */
    private static int implementedBaselineCount() {
        Map<String, String> base = sitesBaseline;
        if (base == null) return 0;
        int n = 0;
        for (String key : base.keySet()) {
            if (siteImplemented(key)) n++;
        }
        return n;
    }

    /** 配置文件里的站点条数（含本构建加载不了的）。 */
    private static int configuredSiteCount() {
        try {
            JSONArray arr = loadConfigSites().optJSONArray("sites");
            return arr == null ? 0 : arr.length();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 站点总数的原子快照（导入会在另一线程 clear+put）。 */
    private static int siteCount() {
        return implementedSiteCount();
    }

    /** 启动后立刻存一份基线；必须在 loadMultiInstances() 之前调用。 */
    private static void snapshotBaseline() {
        sitesBaseline = new LinkedHashMap<>(SITES);
        extBaseline = new HashMap<>(EXT);
    }

    // ---------------------------------------------------------------- helpers

    private static Map<String, String> query(HttpExchange ex) throws IOException {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            q.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"),
                    URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return q;
    }

    private static String sitesJson(boolean includePending) throws Exception {
        JSONArray arr = new JSONArray();
        JSONObject packs = configTables().optJSONObject("_packs");
        // 显式稳定排序：豆瓣第一 → 内置源（红果）紧跟第二 → 其余按配置原序（稳定排序保留原相对顺序）。
        // 这样无论用户导入多少源、源顺序如何变化，/api/sites 始终是 豆瓣→红果→其他。
        java.util.List<Map.Entry<String, String>> ordered = new java.util.ArrayList<>(SITES.entrySet());
        ordered.sort((a, b) -> Integer.compare(siteOrderRank(a.getKey(), a.getValue()),
                siteOrderRank(b.getKey(), b.getValue())));
        for (Map.Entry<String, String> e : ordered) {
            // 空壳里默认表有 44 个名字，但没有 jar 的站不能当“可用源”下发；
            // 有配置时，基线里没进配置的默认站也不再下发（见 siteVisible）
            if (!siteVisible(e.getKey())) continue;
            JSONObject o = new JSONObject().put("key", e.getKey()).put("name", e.getValue())
                    .put("api", API.getOrDefault(e.getKey(),
                            isBuiltinCmsSite(e.getKey()) ? "builtin:hongguo" : "csp_" + e.getKey()));
            String pk = SITE_PACK.get(e.getKey());
            if (pk != null && !pk.isEmpty()) {
                JSONObject p = packs == null ? null : packs.optJSONObject(pk);
                o.put("pack", pk);
                o.put("packName", p == null ? pk : p.optString("name", pk));
                o.put("packOrder", p == null ? 999 : p.optInt("order", 999));
            }
            String ext = EXT.get(e.getKey());
            if (ext != null) o.put("ext", ext);
            routes.HealthRoutes.SiteHealth h = routes.HealthRoutes.peek(e.getKey());
            if (h != null && (h.ok > 0 || h.fail > 0 || h.disabled || h.unsupported)) {
                /*
                 * ★ lastCostMs / lastCount / unsupported 必须一起下发。
                 *
                 * 踩过：前端按 `lastCostMs <= 1s` 把站点切成"快批/慢批"来做
                 * 逐步显示，但这三个字段没在 /api/sites 里 —— 前端读到的全是
                 * undefined，于是 270 个源全被判成快批，分批等于没做
                 * （实测：搜索期间结果数只从 0 跳到 34，中间没有任何增量）。
                 */
                o.put("health", new JSONObject()
                        .put("ok", h.ok).put("fail", h.fail)
                        .put("degraded", h.degraded)
                        .put("disabled", h.disabled)
                        .put("unsupported", h.unsupported)
                        .put("unsupportedReason", h.unsupportedReason)
                        .put("lastCount", h.lastCount)
                        .put("lastCostMs", h.lastCostMs)
                        .put("slowEmpty", h.slowEmpty)
                        // 超时自适应（2026-11-30）：EMA 决定预算、slowStreak 决定
                        // "结构性慢"豁免、softTimeout 记录被慢通道放弃的次数。
                        // 不输出的话设置页/诊断接口看不到这几个判据的依据。
                        .put("costEmaMs", h.costEmaMs)
                        .put("slowStreak", h.slowStreak)
                        .put("softTimeout", h.softTimeout)
                        .put("slowEmptyStreak", h.slowEmptyStreak)
                        .put("timeoutStreak", h.timeoutStreak)
                        .put("lastTimeoutAt", h.lastTimeoutAt)
                        .put("lastOkAt", h.lastOkAt)
                        .put("lastFailAt", h.lastFailAt)
                        // 与后端搜索时的真实跳过判据同源，前端不再自己猜
                        .put("skippedTimeout", routes.HealthRoutes.isTimeoutSkipped(e.getKey()))
                        .put("skippedFailed", routes.HealthRoutes.isFailedSkipped(e.getKey()))
                        .put("skippedSlowEmpty", routes.HealthRoutes.isSlowEmptySkipped(e.getKey()))
                        .put("lastError", h.lastError));
            }
            arr.put(o);
        }
        if (includePending) {
            JSONArray pending = pendingSitesJson();
            for (int i = 0; i < pending.length(); i++) {
                JSONObject p = pending.optJSONObject(i);
                if (p == null) continue;
                p.put("pending", true);
                arr.put(p);
            }
        }
        return new JSONObject().put("sites", arr).toString();
    }

    /**
     * 「本构建能不能加载这个站」该拿什么当类名：csp_ 站取 api 去掉前缀
     * （多实例的 {@code #n} 也要去掉），其余站用展示 key。
     *
     * <p>★ 实测（2026-12-01 .76 肥猫源）：config.sites.json 里 csp_ 站的 key
     * 是装饰性中文名（「豆瓣」「潮流」），而 loadMultiInstances() 建运行时表时
     * key 取 {@code api.substring(4)}（Douban / AppRJ）。两套 key 不一致，
     * 用展示 key 查 {@code com.github.catvod.spider.豆瓣} 必然 ClassNotFound
     * —— 41 站里 36 站被误报「未生效」，设置页数字与 /api/sites 互相矛盾。
     */
    private static String probeKeyOf(String api, String key) {
        String a = api == null ? "" : api.trim();
        if (a.startsWith("csp_")) {
            String cls = a.substring(4).trim();
            int h = cls.indexOf('#');
            if (h > 0) cls = cls.substring(0, h);
            if (!cls.isEmpty()) return cls;
        }
        return key;
    }

    /**
     * 配置里写了、但本构建加载不了的站点（issue #9 的「未生效」分组）。
     *
     * <p>单独成端点而不是混进 /api/sites 默认输出：TV 端拿 /api/sites 往本地
     * 执行层导入，塞进去只会变成那边点开即失败的幽灵项。
     */
    private static JSONArray pendingSitesJson() {
        JSONArray arr = new JSONArray();
        try {
            JSONObject cfg = loadConfigSites();
            JSONArray sites = cfg.optJSONArray("sites");
            if (sites == null) return arr;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String key = s.optString("key", "").trim();
                if (key.isEmpty()) key = api;
                if (key.isEmpty()) continue;
                String probe = probeKeyOf(api, key);
                // 运行期失败按运行时 key 记（见 call 失败分支），展示 key 可能是中文
                String runtime = unsupportedOf(probe);
                if (runtime == null || runtime.isEmpty()) runtime = unsupportedOf(key);
                boolean visible = siteVisible(probe);
                // 可见但运行期失败过的站也要列出来：它的类能在，只是实例化/初始化失败
                if (visible && (runtime == null || runtime.isEmpty())) continue;
                arr.put(new JSONObject()
                        .put("key", key)
                        .put("name", s.optString("name", key))
                        .put("api", api)
                        .put("reason", runtime != null && !runtime.isEmpty()
                                ? runtime : unsupportedReasonFor(api)));
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("sites", "读未生效站点失败：" + t);
        }
        return arr;
    }

    /**
     * 未生效站点的原因（用户视角）。
     *
     * <p>顺序有意义：加密壳与 jar 装载失败是**整批**原因，先说它们，
     * 避免每个站都回一句"缺少类 X"让人以为是单个源的问题。
     */
    private static String unsupportedReasonFor(String api) {
        if (api != null && api.startsWith("csp_")) {
            if (core.Jars.hasEncrypted()) {
                String r = core.Jars.encryptedReason();
                return r.isEmpty() ? "加密接口，本构建不支持" : r;
            }
            if (core.Jars.hasFailure()) {
                String err = core.Jars.lastError();
                return "源 jar 未加载：" + (err.length() > 80 ? err.substring(0, 80) + "…" : err);
            }
            return "缺少对应的 spider 类（源包未安装或版本不匹配）";
        }
        if (api != null && isScriptApi(api)) return "脚本运行时未就绪";
        return "站点未生效（配置已写入，但本构建没有对应实现）";
    }

    /**
     * key → {jar 代次, 未生效原因}；rebuildSites 末尾刷新。
     *
     * <p>★ 必须带代次：导入钩子把端上 jar 表同步进来后会
     * {@code Jars.invalidateClassCache()}（代次 +1），但没人重算这张表。
     * 不带代次时旧结论会赖着不走 —— 实测首次导入肥猫源后 41 个站已被
     * 判「缺少类」，jar 就绪、站点能搜能播，「未生效」仍挂 39 条。
     */
    private static final Map<String, String[]> SITE_UNSUPPORTED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 读未生效原因；代次已变视为过期并顺手清掉。 */
    private static String unsupportedOf(String key) {
        if (key == null || key.isEmpty()) return null;
        String[] v = SITE_UNSUPPORTED.get(key);
        if (v == null) return null;
        if (!String.valueOf(core.Jars.generation()).equals(v[0])) {
            SITE_UNSUPPORTED.remove(key);
            return null;
        }
        return v[1];
    }

    /** 记未生效原因（带当前 jar 代次）。 */
    private static void markUnsupported(String key, String reason) {
        if (key == null || key.isEmpty() || reason == null || reason.isEmpty()) return;
        SITE_UNSUPPORTED.put(key, new String[]{String.valueOf(core.Jars.generation()), reason});
    }

    /** jar 装载状态（异常不外抛：预览/导入不该因为状态序列化失败而报错）。 */
    private static JSONArray jarsJsonSafe() {
        try {
            return core.Jars.statusJson();
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static void computeUnsupportedReasons() {
        SITE_UNSUPPORTED.clear();
        try {
            JSONArray sites = loadConfigSites().optJSONArray("sites");
            if (sites == null) return;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String key = s.optString("key", "").trim();
                if (key.isEmpty()) key = api;
                if (key.isEmpty()) continue;
                // 判类用 api 推导的运行时 key（见 probeKeyOf 注释），不能用中文展示 key
                String probe = probeKeyOf(api, key);
                if (isBuiltinCmsSite(key) || isBuiltinCmsSite(probe)) continue;
                if (siteVisible(probe)) continue;
                markUnsupported(probe, unsupportedReasonFor(api));
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("sites", "计算未生效站点失败：" + t);
        }
    }

    private static String configJson() throws Exception {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, String> e : SITES.entrySet()) {
            // 与 /api/sites 同源：没有实现的名字不下发（否则 TV 导入会拿到幽灵站）
            if (!siteImplemented(e.getKey())) continue;
            JSONObject o = new JSONObject().put("key", e.getKey()).put("name", e.getValue())
                    .put("type", 3).put("api", "csp_" + e.getKey());
            String ext = EXT.get(e.getKey());
            if (ext != null) o.put("ext", ext);
            routes.HealthRoutes.SiteHealth h = routes.HealthRoutes.peek(e.getKey());
            if (h != null && (h.ok > 0 || h.fail > 0 || h.disabled || h.unsupported)) {
                o.put("health", new JSONObject()
                        .put("ok", h.ok).put("fail", h.fail)
                        .put("degraded", h.degraded)
                        .put("disabled", h.disabled)
                        .put("unsupported", h.unsupported)
                        .put("lastCount", h.lastCount)
                        .put("lastCostMs", h.lastCostMs)
                        .put("slowEmptyStreak", h.slowEmptyStreak)
                        .put("timeoutStreak", h.timeoutStreak)
                        .put("lastTimeoutAt", h.lastTimeoutAt)
                        .put("lastOkAt", h.lastOkAt)
                        .put("lastFailAt", h.lastFailAt)
                        // 与后端搜索时的真实跳过判据同源，前端不再自己猜
                        .put("skippedTimeout", routes.HealthRoutes.isTimeoutSkipped(e.getKey()))
                        .put("skippedFailed", routes.HealthRoutes.isFailedSkipped(e.getKey()))
                        .put("skippedSlowEmpty", routes.HealthRoutes.isSlowEmptySkipped(e.getKey()))
                        .put("lastError", h.lastError));
            }
            arr.put(o);
        }
        root.put("sites", arr);
        /*
         * 带上 lives：CatVod 生态里直播源就是配置的 lives 表，别的客户端
         * （电视台 TV / zyfun 一类）拿这份 /config.json 导入时，原来只得到
         * 点播站、一条直播源都没有 —— 它们那边的直播页是空的，而我们从
         * 界面上看不出差别。
         */
        JSONArray lives = livesWithBuiltin();
        if (lives.length() > 0) root.put("lives", lives);
        return root.toString();
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        sendText(ex, code, body, "application/json; charset=utf-8");
    }

    /**
     * 返回端内 jvm.log 的尾部（默认末 256KB），诊断 JVM fatal 崩溃用。
     *
     * <p>路径由 {@code Meow/JvmBridge.m} 以系统属性 {@code meow.jvmLog} 传入
     * （它把 stdout/stderr 都 dup2 到这个文件，所以信号导致的死也会留在里面）。
     * 崩溃后重启，本端点读到的就是**上一次**崩溃的现场 —— 因为文件是 append。
     */
    private static void handleJvmLog(HttpExchange ex) throws Exception {
        String p = System.getProperty("meow.jvmLog", "");
        java.io.File f = p.isEmpty() ? null : new java.io.File(p);
        if (f == null || !f.isFile()) {
            sendJson(ex, 404, "{\"ok\":false,\"msg\":\"jvm.log not found\"}");
            return;
        }
        long len = f.length();
        long from = Math.max(0L, len - 262144L);
        byte[] buf = new byte[(int) (len - from)];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(from);
            raf.readFully(buf);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("size", len);
        o.put("from", from);
        o.put("text", new String(buf, StandardCharsets.UTF_8));
        sendJson(ex, 200, o.toString());
    }

    private static void sendText(HttpExchange ex, int code, String body, String type) throws IOException {
        core.Trace.noteStatus(code);
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        /*
         * ★ 所有 API 响应一律 no-store（2026-11-02 实测踩过）。
         *
         * 起因：TV 壳为了"静态资源走缓存"设了 WebView 的
         * LOAD_CACHE_ELSE_NETWORK，结果把 `/api/...` 的 JSON 也缓存住了 ——
         * 弹幕搜索永远返回第一次那 1 条（后端其实有 58 条），
         * 只有清 WebView 缓存才恢复，极难定位。
         *
         * 壳侧已改回 LOAD_DEFAULT，但这类"中间层自作主张缓存"防不住
         * （还有运营商代理、企业网关、部分盒子的定制内核）。API 响应本来
         * 就是动态数据，从源头声明不可缓存才是根治。
         *
         * 注意：**图片代理与分片流不走这里**（它们有自己的 sendBytes 与
         * Cache-Control），所以不影响缓存收益。
         */
        ex.getResponseHeaders().set("Cache-Control", "no-store, no-cache, must-revalidate");
        ex.getResponseHeaders().set("Pragma", "no-cache");
        /*
         * gzip（2026-11-30 性能批）：搜索快照单次实测 61KB、首页/诊断更大，
         * 之前一直明文发。文本类响应超过 1KB 且客户端声明 gzip 就压；
         * 图片/分片不走这里，不受影响。
         */
        boolean gzip = false;
        if (data.length > 1024) {
            String ae = ex.getRequestHeaders().getFirst("Accept-Encoding");
            gzip = ae != null && ae.toLowerCase().contains("gzip");
        }
        if (gzip) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(256, data.length / 3));
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                gz.write(data);
            }
            data = bos.toByteArray();
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
            ex.getResponseHeaders().set("Vary", "Accept-Encoding");
        }
        ex.sendResponseHeaders(code, data.length);
        ex.getResponseBody().write(data);
        ex.close();
    }
}
