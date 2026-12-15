package routes;

import core.DataPaths;
import org.json.JSONObject;
import platform.HttpExchange;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网盘扫码登录（目前支持夸克）。
 *
 * <p><b>为什么需要这套东西</b>：肥猫 jar 里的扫码登录界面是 Android 的
 * {@code AlertDialog}（配置中心的 {@code a0} 类），只有真 Android 壳能显示。
 * PC / Web / Docker 的宿主是 JVM，没有 Android UI 层，播放网盘资源时只会
 * 收到「未登录夸克, 请去配置中心设置」，二维码永远不会出现。
 *
 * <p>这里复刻的是同一套夸克开放接口（与 jar 内 {@code a0.w} / {@code a0.q}
 * 一致）：申请二维码 token → 前端渲染二维码 → 轮询 service_ticket →
 * 用 ticket 换 set-cookie。协议细节照反编译结果写，改之前先对照
 * {@code reverse/decompiled-readable/com/github/catvod/spider/merge/Q/a0.java}。
 *
 * <p><b>cookie 怎么让 jar 看到</b>：不按类名反射 jar 内部的 {@code e_1}
 * （混淆包每次版本都可能改名），而是写它读取链里的两级存储：
 * <ol>
 *   <li>{@code Init.context().getFilesDir()/.quark} 文件——jar 的
 *       {@code e_1.c("mi.quark", ".quark")} 在 SharedPreferences 没有值时读它，
 *       读到后会搬到 SP 并清空文件；</li>
 *   <li>写文件前清掉 SP 里的 {@code mi.quark}/{@code .quark}：同进程内重新扫码
 *       时旧 cookie 优先级更高，不清就永远用旧的。</li>
 * </ol>
 * JVM 端的 filesDir 与 android stub 的 {@code getFilesDir()} 是同一个目录
 * （{@code $TMP/meow-android/files}），所以这里不能自己发明路径。
 */
public final class PanRoutes {

    private static final String FILE = "pan-cookies.json";
    /** 二维码有效期：夸克侧约 5 分钟；留 1 分钟余量给网络慢的情况。 */
    private static final long QR_TTL_MS = 4L * 60_000L;

    private static final okhttp3.OkHttpClient CLIENT = new okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .build();

    /** token → 创建时间。只用于本地判断过期，不参与夸克侧状态。 */
    private static final Map<String, Long> QR_SESSIONS = new ConcurrentHashMap<>();
    /** 已经写入 jar 存储的 cookie 指纹；进程内避免每次播放都清 SP/写文件。 */
    private static volatile String INJECTED_SIG = "";
    private static final Object INJECT_LOCK = new Object();

    private PanRoutes() {
    }

    // ---------------------------------------------------------------- 路由

    /** GET /api/pan/status：登录状态。 */
    public static void handleStatus(HttpExchange ex) throws Exception {
        JSONObject root = load();
        org.json.JSONArray sites = new org.json.JSONArray();
        for (String[] s : new String[][]{{"quark", "夸克网盘"}}) {
            JSONObject item = new JSONObject();
            item.put("id", s[0]);
            item.put("name", s[1]);
            JSONObject one = root.optJSONObject(s[0]);
            item.put("loggedIn", one != null && !one.optString("cookie", "").isEmpty());
            sites.put(item);
        }
        Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("sites", sites).toString());
    }

    /** POST /api/pan/qrcode {site:"quark"}：申请二维码。 */
    public static void handleQrCreate(HttpExchange ex) throws Exception {
        JSONObject body = Api.readJson(ex);
        String site = body.optString("site", "quark");
        if (!"quark".equals(site)) {
            Api.sendError(ex, 400, "暂不支持该网盘：" + site);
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
            Api.sendError(ex, 502, "二维码申请失败，请检查网络后重试");
        }
    }

    /** GET /api/pan/qrcode/poll?site=quark&token=...：轮询扫码结果。 */
    public static void handleQrPoll(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String site = q.getOrDefault("site", "quark");
        String token = q.getOrDefault("token", "");
        if (!"quark".equals(site) || token.isEmpty()) {
            Api.sendError(ex, 400, "参数不完整");
            return;
        }
        Long at = QR_SESSIONS.get(token);
        if (at == null || System.currentTimeMillis() - at > QR_TTL_MS) {
            QR_SESSIONS.remove(token);
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "expired").toString());
            return;
        }
        try {
            JSONObject r = quarkPoll(token);
            String state = r.optString("state", "pending");
            if ("success".equals(state)) {
                String cookie = r.optString("cookie", "");
                saveCookie("quark", cookie);
                QR_SESSIONS.remove(token);
                Api.sendJson(ex, 200, new JSONObject()
                        .put("ok", true).put("state", "success").toString());
                return;
            }
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("state", state).toString());
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "扫码轮询失败：" + e.getClass().getSimpleName()
                    + " — " + String.valueOf(e.getMessage()));
            // 轮询失败按 pending 返回：偶发网络抖动不该让前端二维码立即作废
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "pending").toString());
        }
    }

    /** POST /api/pan/cookie {site,cookie}：手动粘贴；DELETE /api/pan/cookie?site=quark：清除。 */
    public static void handleCookie(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("DELETE".equalsIgnoreCase(method)) {
            String site = Api.query(ex).getOrDefault("site", "quark");
            JSONObject root = load();
            root.remove(site);
            save(root);
            clearJarCookie();
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).toString());
            return;
        }
        JSONObject body = Api.readJson(ex);
        String site = body.optString("site", "quark");
        String cookie = body.optString("cookie", "").trim();
        if (!"quark".equals(site) || cookie.isEmpty()) {
            Api.sendError(ex, 400, "参数不完整");
            return;
        }
        // 只挡明显不是 Cookie 的输入（空串已在上面拦过）。夸克要求至少带 __pus，
        // 但部分用户会粘贴精简过的 Cookie，这里不强制，交给 jar 自己校验。
        if (!cookie.contains("=")) {
            Api.sendError(ex, 400, "这不像有效的 Cookie");
            return;
        }
        saveCookie(site, cookie);
        Api.sendJson(ex, 200, new JSONObject().put("ok", true).toString());
    }

    /**
     * 播放前注入。调用点：{@code ApiServer.callRaw} 的 {@code case "play"}。
     *
     * <p>幂等：同一进程内同一份 cookie 只写一次文件/清一次 SP。jar 读到文件后
     * 会把文件清空并把值搬进 SharedPreferences，进程重启后 SP 丢失，这里会
     * 依据持久化文件再写一遍。
     */
    public static void ensureInjected() {
        try {
            JSONObject one = load().optJSONObject("quark");
            String cookie = one == null ? "" : one.optString("cookie", "");
            if (cookie.isEmpty()) return;
            String sig = Integer.toHexString(cookie.hashCode()) + ":" + cookie.length();
            if (sig.equals(INJECTED_SIG)) return;
            synchronized (INJECT_LOCK) {
                if (sig.equals(INJECTED_SIG)) return;
                writeJarCookieFile(cookie);
                clearPreferences();
                INJECTED_SIG = sig;
                core.LogBuffer.info("pan", "已注入夸克 cookie（" + cookie.length() + " 字节）");
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("pan", "cookie 注入失败：" + t.getClass().getSimpleName());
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
            // 文件坏了按未登录处理：重新扫码比整个接口 500 划算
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
            core.LogBuffer.info("pan", "已保存 " + site + " 登录 cookie");
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "保存 cookie 失败：" + e.getClass().getSimpleName());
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

    private static void writeJarCookieFile(String cookie) {
        File dir = jarFilesDir();
        if (!dir.exists() && !dir.mkdirs()) return;
        try (FileOutputStream out = new FileOutputStream(new File(dir, ".quark"))) {
            out.write(cookie.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception e) {
            core.LogBuffer.warn("pan", "写 jar cookie 文件失败：" + e.getClass().getSimpleName());
        }
    }

    /**
     * 清 SharedPreferences 里旧的 quark cookie。类名固定（Init 不在混淆范围，
     * 宿主本来就靠它 seed Context），字段按类型找 Application，不按名字。
     */
    private static void clearPreferences() {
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
            editor.getClass().getMethod("remove", String.class).invoke(editor, "mi.quark");
            editor.getClass().getMethod("remove", String.class).invoke(editor, ".quark");
            editor.getClass().getMethod("commit").invoke(editor);
        } catch (Throwable ignored) {
            // JVM 上 Init 可能尚未创建（还没请求过任何站点）；首次播放时
            // instance() 会 seed，ensureInjected 在 callRaw(play) 里已经晚于它。
        }
    }

    /** 登出：清文件、SP 与内存标记。 */
    private static void clearJarCookie() {
        try {
            File f = new File(jarFilesDir(), ".quark");
            if (f.exists() && !f.delete()) {
                // 删不掉就写空，效果相同
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(new byte[0]);
                }
            }
            clearPreferences();
            INJECTED_SIG = "";
        } catch (Throwable ignored) {
        }
    }
}
