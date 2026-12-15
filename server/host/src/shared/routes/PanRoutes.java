package routes;

import core.DataPaths;
import org.json.JSONObject;
import platform.HttpExchange;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网盘登录（PC / Web / iOS；TV 走 jar 自己的原生弹窗）。
 *
 * <p><b>为什么需要这套东西</b>：肥猫 jar 的登录界面是 Android 的
 * {@code AlertDialog}（配置中心的 {@code a0} 类），只有真 Android 壳能显示。
 * PC / Web / Docker / iOS 的宿主是 JVM，没有 Android UI 层，播放网盘资源时只会
 * 收到「还未登录XX账号,请前往【配置中心】登录」，二维码/输入框永远不会出现。
 *
 * <p><b>jar 是怎么判断"登录没登录"的</b>（反编译 {@code merge.a.C0430a
 * .filterCloudDiskLinks} 得到，这是唯一权威口径）：按分享链接的域名找
 * <em>一个文件</em>，文件不存在或内容为空 → 把这个链接改写成盘名（"quark"）
 * → 上层报"未登录"。所以本类的工作就一件事：<b>把凭据写成那些文件</b>。
 *
 * <pre>
 *   夸克   /quark_cookie.txt   Cookie 串（含 __pus）      + 兼容 .quark
 *   UC     /uc_cookie.txt      Cookie 串（含 __puus）     + 兼容 .uc
 *   百度   /baidu.txt          Cookie 串（含 BDUSS）
 *   阿里   /aliyun.txt         JSON {user,oauth,drive,signature}
 *   123    /cloud123.txt       JSON（登录接口返回的 data + AccessToken 等）
 *   天翼   /cloud189.txt       JSON（本端不实现登录，见 PANS 里的 unsupported）
 *   迅雷   /xunlei.txt         JSON/Token
 *   光鸭   /guangya.txt        JSON/Token
 *   哔哩   /bili_cookie.txt    Cookie（不是网盘，播放 B 站源用）
 * </pre>
 *
 * <p>文件真实路径：jar 走 {@code merge.m.C0511k.b(name)} =
 * {@code Environment.getExternalStorageDirectory()/TVBox/} + (name 不以 "." 开头时补一个 ".")。
 * JVM 的 android stub 把 external storage 映射成相对 "."（进程工作目录），所以这里
 * <b>两个位置都写</b>：stub 报的目录 + {@link DataPaths#root()}/TVBox。哪个被 jar
 * 读到都能用，多写一个几十字节的文件不影响什么。
 *
 * <p>夸克二维码协议按反编译的 {@code a0.w}/{@code a0.q} 复刻（唯一实测可用的
 * 扫码链路）；其余网盘在 jar 里本来就是「设置 Cookie / 设置 Token / 账号密码」，
 * 本类提供同等的输入入口。
 */
public final class PanRoutes {

    private static final String FILE = "pan-cookies.json";
    /** 二维码有效期：夸克侧约 5 分钟；留 1 分钟余量给网络慢的情况。 */
    private static final long QR_TTL_MS = 4L * 60_000L;

    /*
     * 网盘接口（二维码 / 轮询 / 登录 / cookie 校验）也必须走 core.Outbound 的代理：
     * 2026-12-15 真机实测，配了代理/分流的环境里 uop.quark.cn 直连会
     * UnknownHostException，而同一个域名在代理里是通的 —— 于是"一直拉二维码超时"。
     * 顺带把超时调紧一点：二维码是交互操作，8s 拿不到就该明确报错，别让用户干等。
     */
    private static final okhttp3.OkHttpClient CLIENT = new okhttp3.OkHttpClient.Builder()
            .proxySelector(core.Outbound.selector())
            .proxyAuthenticator(core.Outbound.okAuthenticator())
            /*
             * DNS 必须换成 SafeDns：OkHttp 的 connectTimeout 不管域名解析，
             * 系统 DNS 一抖（真机实测 25~30s 才抛）弹层就是一直"加载中"，
             * 用户看到的是"拉取二维码超时"。SafeDns = 系统解析封顶 2.5s + DoH 兜底。
             */
            .dns(core.SafeDns.INSTANCE)
            .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .build();

    /** token → 创建时间。只用于本地判断过期，不参与夸克侧状态。 */
    private static final Map<String, Long> QR_SESSIONS = new ConcurrentHashMap<>();
    /** 已经写入 jar 存储的凭据指纹；进程内避免每次播放都清 SP/写文件。 */
    private static volatile String INJECTED_SIG = "";
    private static final Object INJECT_LOCK = new Object();

    private PanRoutes() {
    }

    /**
     * 一个网盘：jar 认哪个文件、以及本端提供哪种登录方式。
     *
     * <p>{@code kind}：
     * <ul>
     *   <li>{@code qr} —— 有实测可用的扫码链路（目前只有夸克）；</li>
     *   <li>{@code cookie} —— 粘贴 Cookie 串；</li>
     *   <li>{@code token} —— 粘贴 Token / JSON（原样落盘，jar 自己解析）；</li>
     *   <li>{@code password} —— 本端直连登录接口换 Token（123）；</li>
     *   <li>{@code unsupported} —— 本端不提供（协议要验证码/专有签名）；</li>
     * </ul>
     */
    static final class Pan {
        final String id;
        final String name;
        /** jar 读的文件名，带前导点（与 C0511k.b 的行为对齐）。 */
        final String file;
        final String kind;
        /** 前端提示语：告诉用户去哪儿拿这个凭据。 */
        final String hint;

        Pan(String id, String name, String file, String kind, String hint) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.kind = kind;
            this.hint = hint;
        }
    }

    /*
     * 顺序 = 前端展示顺序：用得最多的排前面。
     *
     * 天翼（cloud189）为什么 unsupported：jar 的入口是"设置天翼账号密码"，
     * cloud.189.cn 的登录要 RSA 加密 + 图形验证码，没有可靠的无头实现；
     * 硬做一个半成品登录只会让用户以为"点了没反应"。留出文件路径说明，
     * 用户仍可在 Android/TV 端登录后把 .cloud189.txt 拷过来。
     */
    private static final Pan[] PANS = new Pan[]{
            new Pan("quark", "夸克网盘", ".quark_cookie.txt", "qr",
                    "点「扫码登录」，用手机夸克 APP 扫；也可粘贴含 __pus 的 Cookie"),
            new Pan("uc", "UC 网盘", ".uc_cookie.txt", "cookie",
                    "浏览器登录 drive.uc.cn 后，从开发者工具复制 Cookie（含 __puus）"),
            new Pan("baidu", "百度网盘", ".baidu.txt", "cookie",
                    "浏览器登录 pan.baidu.com 后复制 Cookie（含 BDUSS、STOKEN）"),
            new Pan("ali", "阿里云盘", ".aliyun.txt", "token",
                    "粘贴完整的阿里 token JSON（含 oauth.access_token 与 drive.drive_id，"
                            + "可从 Android/TV 端的数据目录导出）"),
            new Pan("cloud123", "123 云盘", ".cloud123.txt", "password",
                    "填 123 云盘手机号 + 密码由服务端登录；也可粘贴 Android 端导出的 token JSON"),
            new Pan("xunlei", "迅雷网盘", ".xunlei.txt", "token",
                    "粘贴迅雷登录返回的 token JSON；只给 access_token 也能用（自动补 deviceid）"),
            new Pan("guangya", "光鸭网盘", ".guangya.txt", "token",
                    "粘贴光鸭登录返回的 token JSON；只给 access_token 也能用（自动补 deviceid）"),
            new Pan("cloud189", "天翼云盘", ".cloud189.txt", "unsupported",
                    "天翼登录要图形验证码，本端做不了；在 Android/TV 端登录后把 .cloud189.txt 拷过来"),
    };

    private static Pan pan(String id) {
        for (Pan p : PANS) {
            if (p.id.equals(id)) return p;
        }
        return null;
    }

    // ---------------------------------------------------------------- 路由

    /** GET /api/pan/status：每个网盘的登录状态 + 本端支持的登录方式。 */
    public static void handleStatus(HttpExchange ex) throws Exception {
        JSONObject root = load();
        org.json.JSONArray sites = new org.json.JSONArray();
        for (Pan p : PANS) {
            JSONObject one = root.optJSONObject(p.id);
            boolean stored = one != null && !one.optString("cookie", "").isEmpty();
            JSONObject item = new JSONObject();
            item.put("id", p.id);
            item.put("name", p.name);
            item.put("kind", p.kind);
            item.put("hint", p.hint);
            /* 以文件为准：用户可能直接在 Android 端登录过（同一 data 目录），
               这种"没经过本端接口"的登录状态也必须显示成已登录。 */
            item.put("loggedIn", stored || !readJarFile(p).isEmpty());
            sites.put(item);
        }
        Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("sites", sites).toString());
    }

    /** POST /api/pan/qrcode {site:"quark"}：申请二维码（只有夸克有扫码链路）。 */
    public static void handleQrCreate(HttpExchange ex) throws Exception {
        JSONObject body = Api.readJson(ex);
        String site = body.optString("site", "quark");
        Pan p = pan(site);
        if (p == null) {
            Api.sendError(ex, 400, "未知网盘：" + site);
            return;
        }
        if (!"qr".equals(p.kind)) {
            Api.sendError(ex, 400, p.name + " 没有扫码登录，请用「粘贴" + p.kind + "」方式");
            return;
        }
        try {
            JSONObject qr = quarkCreate();
            String token = qr.optString("token", "");
            QR_SESSIONS.put(token, System.currentTimeMillis());
            Api.sendJson(ex, 200, new JSONObject()
                    .put("ok", true)
                    .put("site", site)
                    .put("token", token)
                    .put("qr", qr.optString("url", ""))
                    .put("tip", "请使用夸克 APP 扫码登录")
                    .toString());
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "二维码申请失败：" + e.getClass().getSimpleName()
                    + " — " + String.valueOf(e.getMessage()));
            /*
             * 错误要能区分"网络不通"和"夸克那边抽风"：真机上最常见的其实是
             * UnknownHostException（代理/分流下直连域名解析不到），笼统报
             * "请检查网络"用户根本不知道该去改设置里的代理。
             */
            String why = "请检查网络后重试";
            for (Throwable c = e; c != null; c = c.getCause()) {
                if (c instanceof java.net.UnknownHostException) {
                    why = "域名解析失败（uop.quark.cn 不可达），若开了代理/分流请确认该域名走代理";
                    break;
                }
                if (c instanceof java.net.SocketTimeoutException) {
                    why = "连接超时（夸克登录接口没响应），稍后重试或检查代理";
                    break;
                }
            }
            Api.sendError(ex, 502, why);
        }
    }

    /** GET /api/pan/qrcode/poll?site=quark&token=...：轮询扫码结果。 */
    public static void handleQrPoll(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String site = q.getOrDefault("site", "quark");
        String token = q.getOrDefault("token", "");
        Pan p = pan(site);
        if (p == null || !"qr".equals(p.kind) || token.isEmpty()) {
            Api.sendError(ex, 400, "参数不完整");
            return;
        }
        Long at = QR_SESSIONS.get(token);
        if (at != null && System.currentTimeMillis() - at > QR_TTL_MS) {
            QR_SESSIONS.remove(token);
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "expired").toString());
            return;
        }
        try {
            JSONObject r = quarkPoll(token);
            if ("success".equals(r.optString("state"))) {
                String cookie = r.optString("cookie", "");
                saveCookie(site, cookie);
                QR_SESSIONS.remove(token);
            }
            Api.sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("state", r.optString("state", "pending")).toString());
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "扫码轮询失败：" + e.getClass().getSimpleName()
                    + " — " + String.valueOf(e.getMessage()));
            // 轮询失败按 pending 返回：偶发网络抖动不该让前端二维码立即作废
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "pending").toString());
        }
    }

    /**
     * POST /api/pan/cookie {site,cookie}：粘贴 Cookie / Token / JSON。
     * DELETE /api/pan/cookie?site=xxx：清除（登出）。
     */
    public static void handleCookie(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("DELETE".equalsIgnoreCase(method)) {
            String site = Api.query(ex).getOrDefault("site", "quark");
            Pan p = pan(site);
            if (p == null) {
                Api.sendError(ex, 400, "未知网盘：" + site);
                return;
            }
            JSONObject root = load();
            root.remove(site);
            save(root);
            clearJar(site);
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).toString());
            return;
        }
        JSONObject body = Api.readJson(ex);
        String site = body.optString("site", "quark");
        String cookie = body.optString("cookie", "").trim();
        Pan p = pan(site);
        if (p == null) {
            Api.sendError(ex, 400, "未知网盘：" + site);
            return;
        }
        if ("password".equals(p.kind)) {
            // 整段 JSON 是从 Android/TV 端导出的 .cloud123.txt，允许直接落盘复用
            if (!cookie.trim().startsWith("{")) {
                Api.sendError(ex, 400, p.name + " 请用手机号 + 密码登录；"
                        + "若要从别的端搬登录态，粘贴完整的 token JSON");
                return;
            }
        }
        if ("unsupported".equals(p.kind)) {
            Api.sendError(ex, 400, p.hint);
            return;
        }
        if (cookie.length() < 8) {
            Api.sendError(ex, 400, "内容太短，不像有效的凭据");
            return;
        }
        /*
         * 只挡明显填错的内容：
         *   · Cookie 类：必须含 "="（BDUSS=…、__pus=…）；
         *   · token/JSON 类：要么是 JSON，要么是长串 token，不做强校验 ——
         *     各家 token 形态不一样，误挡比放过更糟。
         */
        if ("cookie".equals(p.kind) && !cookie.contains("=")) {
            Api.sendError(ex, 400, "这不像有效的 Cookie（应形如 BDUSS=xxx; STOKEN=yyy）");
            return;
        }
        String normalized;
        try {
            normalized = normalizeCredential(p, cookie);
        } catch (IllegalArgumentException e) {
            Api.sendError(ex, 400, e.getMessage());
            return;
        }
        saveCookie(site, normalized);
        Api.sendJson(ex, 200, new JSONObject().put("ok", true).toString());
    }

    /**
     * 把用户粘贴的东西整理成 jar 真正读得懂的格式。
     *
     * <p>为什么要这一步：jar 的登录文件不是「一个 token」这么简单 ——
     * <ul>
     *   <li>迅雷 / 光鸭 读 {@code {"token_resp":{"access_token":...},"deviceid":...}}，
     *       裸 token 写进去 jar 解析成空串，界面上还是「未登录」；</li>
     *   <li>阿里读 {@code {"user":..,"oauth":{"access_token":..},"drive":{"drive_id":..}}}，
     *       裸 refresh_token 同理无效；</li>
     *   <li>123 读 {@code {"token":..,"userName":..,...}}，只有账号密码登录才由本端生成，
     *       但用户从 Android 端把整个文件拷过来也该能直接用。</li>
     * </ul>
     * 所以：能认出来的裸 token 就补成 jar 的形状；认不出来的整段 JSON 原样落盘
     * （用户从 Android/TV 端导出的文件就是对的形状）。
     */
    private static String normalizeCredential(Pan p, String raw) {
        try {
            return normalizeInner(p, raw);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            // org.json 的 put 会抛受检的 JSONException，统一折成"凭据格式不对"
            throw new IllegalArgumentException("凭据格式不对：" + e.getMessage());
        }
    }

    private static String normalizeInner(Pan p, String raw) throws Exception {
        String v = raw.trim();
        boolean json = v.startsWith("{");
        if ("xunlei".equals(p.id) || "guangya".equals(p.id)) {
            if (json) {
                JSONObject o = new JSONObject(v);
                if (o.has("token_resp")) return v;
                if (o.optString("access_token", "").isEmpty()) {
                    throw new IllegalArgumentException(
                            p.name + " 的 JSON 里没有 access_token，看着不像登录凭据");
                }
                // 用户直接给了 token 响应体：补 deviceid 一层皮
                return new JSONObject()
                        .put("token_resp", o)
                        .put("deviceid", randomDeviceId())
                        .toString();
            }
            // 裸 token：当成 access_token 包一层（jar 就是这么读的）
            return new JSONObject()
                    .put("token_resp", new JSONObject().put("access_token", v))
                    .put("deviceid", randomDeviceId())
                    .toString();
        }
        if ("ali".equals(p.id)) {
            if (!json) {
                throw new IllegalArgumentException(
                        "阿里要粘贴完整 token JSON（含 oauth.access_token 与 drive.drive_id），"
                                + "裸 refresh_token 本端不换取，免得写进 jar 认不出的格式");
            }
            JSONObject o = new JSONObject(v);
            JSONObject oauth = o.optJSONObject("oauth");
            JSONObject drive = o.optJSONObject("drive");
            if (oauth == null || oauth.optString("access_token", "").isEmpty()) {
                throw new IllegalArgumentException("阿里 token JSON 里缺 oauth.access_token");
            }
            if (drive == null || drive.optString("drive_id", "").isEmpty()) {
                throw new IllegalArgumentException("阿里 token JSON 里缺 drive.drive_id");
            }
            return v;
        }
        if ("cloud123".equals(p.id)) {
            // 账号密码走 /api/pan/login；这里只接受整段 JSON（Android 端导出的那份）
            if (!json) {
                throw new IllegalArgumentException("123 请用手机号 + 密码登录，或粘贴完整的 token JSON");
            }
            return v;
        }
        // 夸克/UC/百度：Cookie 串，原样写
        return v;
    }

    /** 迅雷/光鸭的 deviceid：jar 自己也是随便生成一个 32 位小写串。 */
    private static String randomDeviceId() {
        StringBuilder sb = new StringBuilder(32);
        java.util.Random r = new java.util.Random();
        for (int i = 0; i < 32; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        return sb.toString();
    }

    /**
     * POST /api/pan/login {site,passport,password}：账号密码登录（目前只有 123）。
     *
     * <p>协议照 jar 的 {@code merge.b.m.j()} 抄：先
     * {@code login.123pan.com/api/user/sign_in} 换 token，再
     * {@code open-api.123pan.com/api/v1/user/info} 补全用户信息，最后把两段
     * 合成一个 JSON 写进 {@code .cloud123.txt}（jar 读的就是这个结构）。
     */
    public static void handleLogin(HttpExchange ex) throws Exception {
        JSONObject body = Api.readJson(ex);
        String site = body.optString("site", "cloud123");
        String passport = body.optString("passport", "").trim();
        String password = body.optString("password", "");
        Pan p = pan(site);
        if (p == null || !"password".equals(p.kind)) {
            Api.sendError(ex, 400, "该网盘不支持账号密码登录");
            return;
        }
        if (passport.isEmpty() || password.isEmpty()) {
            Api.sendError(ex, 400, "手机号和密码都要填");
            return;
        }
        try {
            JSONObject data = pan123Login(passport, password);
            if (data == null) {
                Api.sendError(ex, 401, "123 云盘登录失败：账号或密码不对");
                return;
            }
            saveCookie(site, data.toString());
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).toString());
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "123 登录失败：" + e.getClass().getSimpleName()
                    + " — " + String.valueOf(e.getMessage()));
            String why = "登录请求失败，请检查网络";
            for (Throwable c = e; c != null; c = c.getCause()) {
                if (c instanceof java.net.UnknownHostException) {
                    why = "域名解析失败（login.123pan.com 不可达），若开了代理请确认该域名走代理";
                    break;
                }
            }
            Api.sendError(ex, 502, why);
        }
    }

    /**
     * 播放前注入。调用点：{@code ApiServer.callRaw} 的 {@code case "play"}。
     *
     * <p>幂等：同一进程内同一份凭据只写一次文件/清一次 SP。jar 读到文件后
     * 可能把文件清空并把值搬进 SharedPreferences，进程重启后 SP 丢失，这里会
     * 依据持久化文件再写一遍。
     */
    public static void ensureInjected() {
        try {
            JSONObject root = load();
            StringBuilder sig = new StringBuilder();
            for (Pan p : PANS) {
                JSONObject one = root.optJSONObject(p.id);
                String v = one == null ? "" : one.optString("cookie", "");
                if (v.isEmpty()) continue;
                sig.append(p.id).append(':').append(v.hashCode()).append(':').append(v.length()).append(';');
            }
            String s = sig.toString();
            if (s.isEmpty() || s.equals(INJECTED_SIG)) return;
            synchronized (INJECT_LOCK) {
                if (s.equals(INJECTED_SIG)) return;
                for (Pan p : PANS) {
                    JSONObject one = root.optJSONObject(p.id);
                    String v = one == null ? "" : one.optString("cookie", "");
                    if (v.isEmpty()) continue;
                    writeJar(p, v);
                    clearPreferences(p);
                    core.LogBuffer.info("pan", "已注入 " + p.name + " 凭据（" + v.length() + " 字节）");
                }
                INJECTED_SIG = s;
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("pan", "凭据注入失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- 夸克协议

    private static JSONObject quarkCreate() throws Exception {
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url("https://uop.quark.cn/cas/ajax/getTokenForQrcodeLogin?client_id=532&v=1.2")
                .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                        + "AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/3.0.1 "
                        + "Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 Safari/537.36 "
                        + "Channel/pckk_other_ch")
                .build();
        String body = exec(req);
        JSONObject j = new JSONObject(body);
        String token = j.optJSONObject("data") == null ? ""
                : j.optJSONObject("data").optJSONObject("members") == null ? ""
                : j.optJSONObject("data").optJSONObject("members").optString("token", "");
        if (token.isEmpty()) throw new IllegalStateException("token empty");
        String url = "https://su.quark.cn/4_eMHBJ?token=" + token
                + "&client_id=532&ssb=weblogin&uc_param_str=&uc_biz_str="
                + "S%3Acustom%7COPT%3ASAREA%400%7COPT%3AIMMERSIVE%401%7COPT%3ABACK_BTN_STYLE%400";
        return new JSONObject().put("token", token).put("url", url);
    }

    private static JSONObject quarkPoll(String token) throws Exception {
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url("https://uop.quark.cn/cas/ajax/getServiceTicketByQrcodeToken?client_id=532&v=1.2&token="
                        + token)
                .build();
        String body = exec(req);
        JSONObject j = new JSONObject(body);
        if (!"ok".equals(j.optString("message", ""))) {
            return new JSONObject().put("state", "pending");
        }
        JSONObject members = j.optJSONObject("data") == null ? null
                : j.optJSONObject("data").optJSONObject("members");
        String ticket = members == null ? "" : members.optString("service_ticket", "");
        if (ticket.isEmpty()) return new JSONObject().put("state", "pending");

        okhttp3.Request info = new okhttp3.Request.Builder()
                .url("https://pan.quark.cn/account/info?st=" + ticket + "&lw=scan")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/38.0.2125.122 Safari/537.36 SE 2.X MetaSr 1.0")
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "https://pan.quark.cn/")
                .build();
        okhttp3.Response resp = CLIENT.newCall(info).execute();
        try {
            String cookie = "";
            for (String c : resp.headers("set-cookie")) {
                if (!c.contains("__pus=")) continue;
                cookie = c.split(";")[0].trim();
                break;
            }
            if (cookie.isEmpty()) return new JSONObject().put("state", "pending");
            return new JSONObject().put("state", "success").put("cookie", cookie);
        } finally {
            resp.close();
        }
    }

    // ---------------------------------------------------------------- 123 云盘协议

    /** 123 云盘手机号 + 密码换 Token；返回写进 {@code .cloud123.txt} 的那份 JSON。 */
    private static JSONObject pan123Login(String passport, String password) throws Exception {
        JSONObject req = new JSONObject()
                .put("passport", passport)
                .put("password", password)
                .put("remember", true);
        String body = exec(post("https://login.123pan.com/api/user/sign_in", req));
        JSONObject j = new JSONObject(body);
        if (!"success".equals(j.optString("message", ""))) return null;
        JSONObject d = j.optJSONObject("data");
        if (d == null) return null;
        String token = d.optString("token", "");
        if (token.isEmpty()) return null;

        JSONObject out = new JSONObject();
        try {
            okhttp3.Request info = new okhttp3.Request.Builder()
                    .url("https://open-api.123pan.com/api/v1/user/info")
                    .header("Authorization", "Bearer " + token)
                    .header("platform", "android")
                    .header("app-version", "3")
                    .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) openlist-client")
                    .build();
            JSONObject u = new JSONObject(exec(info));
            if ("ok".equals(u.optString("message", "")) && u.optJSONObject("data") != null) {
                out = u.optJSONObject("data");
            }
        } catch (Exception ignored) {
            // 用户信息拿不到不影响播放：token 是关键，后面几项 jar 只是展示用
        }
        out.put("AccessToken", token);
        out.put("userName", passport);
        out.put("passWord", password);
        out.put("expire", d.optString("expire", ""));
        out.put("refresh_token_expire_time", d.optLong("refresh_token_expire_time", 0L));
        return out;
    }

    private static okhttp3.Request post(String url, JSONObject json) {
        return new okhttp3.Request.Builder()
                .url(url)
                .post(okhttp3.RequestBody.create(
                        okhttp3.MediaType.parse("application/json; charset=utf-8"), json.toString()))
                .build();
    }

    private static String exec(okhttp3.Request req) throws Exception {
        okhttp3.Response resp = CLIENT.newCall(req).execute();
        try {
            return resp.body() == null ? "" : resp.body().string();
        } finally {
            resp.close();
        }
    }

    // ---------------------------------------------------------------- 存储与注入

    private static JSONObject load() {
        String raw = DataPaths.read(FILE);
        if (raw == null || raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            // 文件坏了按未登录处理：重新登录比整个接口 500 划算
            return new JSONObject();
        }
    }

    private static void save(JSONObject root) {
        DataPaths.write(FILE, root.toString());
    }

    private static void saveCookie(String site, String cookie) {
        try {
            JSONObject root = load();
            root.put(site, new JSONObject()
                    .put("cookie", cookie)
                    .put("at", System.currentTimeMillis()));
            save(root);
            INJECTED_SIG = "";
            ensureInjected();
            Pan p = pan(site);
            core.LogBuffer.info("pan", "已保存 " + (p == null ? site : p.name) + " 凭据");
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "保存凭据失败：" + e.getClass().getSimpleName());
        }
    }

    /** jar 的 filesDir：Android 用真实 Context，JVM 与 android stub 保持同一路径。 */
    private static File jarFilesDir() {
        Object ctx = null;
        try {
            ctx = platform.Bridge.context();
        } catch (Throwable ignored) {
        }
        if (ctx != null) {
            try {
                Object f = ctx.getClass().getMethod("getFilesDir").invoke(ctx);
                if (f instanceof File) return (File) f;
            } catch (Throwable ignored) {
            }
        }
        return new File(System.getProperty("java.io.tmpdir"), "meow-android/files");
    }

    /**
     * jar 眼里的 TVBox 目录列表（去重、按优先级）。
     *
     * <p>两个来源都要写：
     * <ol>
     *   <li>{@code android.os.Environment.getExternalStorageDirectory()/TVBox} ——
     *       jar 里 {@code C0511k.b(name)} 就是这么拼的；JVM 的 stub 返回相对 "."，
     *       也就是进程工作目录；</li>
     *   <li>{@code DataPaths.root()/TVBox} —— 本端数据目录，进程工作目录被换掉时
     *       （桌面端从别处启动、iOS 沙盒）这个是稳定的。</li>
     * </ol>
     */
    private static List<File> tvboxDirs() {
        List<File> out = new ArrayList<>(2);
        try {
            File ext = android.os.Environment.getExternalStorageDirectory();
            if (ext != null) out.add(new File(ext, "TVBox"));
        } catch (Throwable ignored) {
        }
        File data = new File(DataPaths.root().toFile(), "TVBox");
        if (!out.contains(data)) out.add(data);
        return out;
    }

    /** 文件名候选：带点的是 jar 的主路径，不带点的是 jar 某些读取点的写法。 */
    private static String[] fileNames(Pan p) {
        String dotted = p.file;
        String bare = dotted.startsWith(".") ? dotted.substring(1) : dotted;
        if (bare.endsWith("_cookie.txt")) {
            // 夸克/UC 还有一处读 ".quark"/".uc"（z.o 的 key），一并写掉
            String legacy = "." + p.id;
            return new String[]{dotted, bare, legacy};
        }
        return new String[]{dotted, bare};
    }

    private static void writeJar(Pan p, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        for (File dir : tvboxDirs()) {
            if (!dir.exists() && !dir.mkdirs()) continue;
            for (String name : fileNames(p)) {
                try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                    out.write(bytes);
                    out.flush();
                } catch (Exception e) {
                    core.LogBuffer.warn("pan", "写 " + name + " 失败：" + e.getClass().getSimpleName());
                }
            }
        }
        /*
         * 夸克/UC 的旧读取链还有 filesDir 下一份（jar 的 e_1.c("mi.quark",".quark")
         * 在没有 SP 值时读它）。保持兼容，别让老部署升级后掉登录。
         */
        if ("quark".equals(p.id) || "uc".equals(p.id)) {
            File dir = jarFilesDir();
            if (dir.exists() || dir.mkdirs()) {
                try (FileOutputStream out = new FileOutputStream(new File(dir, "." + p.id))) {
                    out.write(bytes);
                    out.flush();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 读 jar 那边已经存在的凭据（用户可能直接在 Android 端登录过）。 */
    private static String readJarFile(Pan p) {
        for (File dir : tvboxDirs()) {
            for (String name : fileNames(p)) {
                File f = new File(dir, name);
                if (!f.exists() || f.length() == 0) continue;
                try {
                    String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                            StandardCharsets.UTF_8).trim();
                    if (!s.isEmpty()) return s;
                } catch (Exception ignored) {
                }
            }
        }
        return "";
    }

    /**
     * 清 SharedPreferences 里该网盘的旧凭据。类名固定（Init 不在混淆范围，
     * 宿主本来就靠它 seed Context），字段按类型找 Application，不按名字。
     */
    private static void clearPreferences(Pan p) {
        try {
            Class<?> ic = core.Jars.loadForSite("WangPan", "com.github.catvod.spider.Init");
            if (ic == null) return;
            Object inst = ic.getMethod("get").invoke(null);
            if (inst == null) return;
            Object app = null;
            for (Field f : ic.getDeclaredFields()) {
                if (!"android.app.Application".equals(f.getType().getName())) continue;
                f.setAccessible(true);
                app = f.get(inst);
                break;
            }
            if (app == null) return;
            Object sp = app.getClass().getMethod("getSharedPreferences", String.class, int.class)
                    .invoke(app, app.getClass().getMethod("getPackageName").invoke(app) + "_preferences", 0);
            Object editor = sp.getClass().getMethod("edit").invoke(sp);
            String[] keys = new String[]{"mi." + p.id, "." + p.id, p.id,
                    "mi.quark", ".quark", "quark"};   // 老版本夸克键名保持兼容
            for (String k : keys) {
                editor.getClass().getMethod("remove", String.class).invoke(editor, k);
            }
            editor.getClass().getMethod("commit").invoke(editor);
        } catch (Throwable ignored) {
            // JVM 上 Init 可能尚未创建（还没请求过任何站点）；首次播放时
            // instance() 会 seed，ensureInjected 在 callRaw(play) 里已经晚于它。
        }
    }

    /** 登出：清文件、SP 与内存标记。 */
    private static void clearJar(String site) {
        Pan p = pan(site);
        if (p == null) return;
        try {
            for (File dir : tvboxDirs()) {
                for (String name : fileNames(p)) {
                    File f = new File(dir, name);
                    if (!f.exists()) continue;
                    if (!f.delete()) {
                        // 删不掉就写空，效果相同
                        try (FileOutputStream out = new FileOutputStream(f)) {
                            out.write(new byte[0]);
                        }
                    }
                }
            }
            File legacy = new File(jarFilesDir(), "." + p.id);
            if (legacy.exists()) legacy.delete();
            clearPreferences(p);
            INJECTED_SIG = "";
        } catch (Throwable ignored) {
        }
    }
}