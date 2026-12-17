package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 / NAS 片库：把 WebDAV 目录映射成与 spider 同构的「源」。
 *
 * <p><b>为什么是独立实现而不是给 /api/proxy/stream 放行回环</b>：
 * 那个端点的目标是调用方任意给的 URL，放开回环就等于开一台能打本机的正向代理；
 * 而片库只访问**用户显式配置过的那个根**，路径由代码拼接、只接受相对路径，
 * 天然不会变成 SSRF 通道。两条通道分开，安全边界才说得清。
 *
 * <p><b>为什么只支持 WebDAV</b>：实测用户的 NAS 开了 WebDAV
 * （PROPFIND 207 + Range 206），且本机 JVM 没有 SMB 客户端；
 * SMB 要走系统映射盘符（PC）或额外依赖（TV），不在服务端做。
 *
 * <p><b>为什么不用第三方 XML 库</b>：PROPFIND 的 {@code <D:response>} 结构固定，
 * 而宿主运行时是完整 Temurin JRE（有 java.xml），但为了与仓库现有「字符串扫描」
 * 风格一致、并避免命名空间前缀在不同 NAS 上不一致（D: / d: / 无前缀），
 * 这里按 response 块切片 + 字段名匹配，不引 DOM。
 */
public final class Library {

    private Library() {
    }

    /** 一个片库条目。 */
    public static final class Item {
        public String name = "";
        public String href = "";
        public boolean dir;
        public long size;
        public String mtime = "";
        public String contentType = "";
    }

    private static final String CONFIG_FILE = "library.json";

    // ------------------------------------------------------------ 配置读写

    /**
     * 读片库配置。缺文件返回 {@code {libs:[]}}。
     *
     * <p>凭据存在数据目录（不进 git），与 policy.json 同级；
     * 端点返回给前端时**必须抹掉密码**，否则设置页的「查看」会把密码回显到页面。
     */
    public static JSONObject loadConfig() throws Exception {
        String raw = DataPaths.read(CONFIG_FILE);
        if (raw == null || raw.trim().isEmpty()) {
            return new JSONObject().put("libs", new JSONArray());
        }
        try {
            JSONObject o = new JSONObject(raw);
            if (o.optJSONArray("libs") == null) o.put("libs", new JSONArray());
            return o;
        } catch (Exception e) {
            System.out.println("[library] 配置解析失败，按空处理: " + e);
            return new JSONObject().put("libs", new JSONArray());
        }
    }

    public static boolean saveConfig(String body) throws Exception {
        return saveConfigEx(body).optBoolean("ok", false);
    }

    /**
     * 保存配置并返回**结构化结果**（前端要能说出"为什么没保存"）。
     *
     * <p>去重规则（2026-11-20）：
     * <ul>
     *   <li>同一 type + 同一归一化根（本地目录走 {@code toRealPath}，Windows 转小写）
     *       → 拒绝，返回 {@code code=DUP_ROOT} 并指名冲突库；</li>
     *   <li>一方的根是另一方的祖先/子孙 → 允许，但回 {@code warn}（会重复扫描）；</li>
     * </ul>
     *
     * <p>为什么必须做：同一个目录加两次等于两个库扫同一批文件，首页出现重复条目、
     * 刮削任务翻倍，而用户看不出问题出在自己加了两遍。
     */
    public static JSONObject saveConfigEx(String body) throws Exception {
        JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        if (in.optJSONArray("libs") == null) in.put("libs", new JSONArray());
        // 旧配置里每个 id 的密码。整表提交时前端拿不到明文（publicConfig 只给
        // hasPass），所以「没带 pass 字段」= 保持原值，而不是清空。
        // 踩过：删掉 A 库时把 B、C 一起提交，没带 pass 导致其余库全部失去密码，
        // 表现为「删了一个库，别的库开始 401」。
        java.util.Map<String, String> oldPass = new java.util.HashMap<>();
        java.util.Map<String, String> oldToken = new java.util.HashMap<>();
        java.util.Map<String, String> oldDirPass = new java.util.HashMap<>();
        JSONArray prev = loadConfig().optJSONArray("libs");
        for (int i = 0; prev != null && i < prev.length(); i++) {
            JSONObject x = prev.optJSONObject(i);
            if (x == null) continue;
            oldPass.put(x.optString("id", ""), x.optString("pass", ""));
            oldToken.put(x.optString("id", ""), x.optString("token", ""));
            oldDirPass.put(x.optString("id", ""), x.optString("dirPass", ""));
        }
        // 只保留认识的字段，避免前端把无关东西写进磁盘
        JSONArray clean = new JSONArray();
        JSONArray arr = in.optJSONArray("libs");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject x = arr.optJSONObject(i);
            if (x == null) continue;
            String id = safeId(x.optString("id", ""));
            String base = x.optString("base", "").trim();
            if (id.isEmpty() || base.isEmpty()) continue;
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", x.optString("name", id));
            o.put("type", x.optString("type", "webdav"));
            o.put("base", base.endsWith("/") ? base : base + "/");
            o.put("user", x.optString("user", ""));
            // 空密码表示「不改」：前端编辑既有条目时不会回传密码。
            // 带上但为空的 pass 也当成"不改"——前端清空输入框不该等于删密码。
            String pass = x.optString("pass", "");
            if (pass.isEmpty()) pass = oldPass.getOrDefault(id, "");
            if (!pass.isEmpty()) o.put("pass", pass);
            // Alist/OpenList 令牌同密码语义：留空 = 不改，避免编辑其它字段时被清掉
            String tok = x.optString("token", "");
            if (tok.isEmpty()) tok = oldToken.getOrDefault(id, "");
            if (!tok.isEmpty()) o.put("token", tok);
            // Alist/OpenList 加密目录的密码：同样留空 = 不改
            String dirPass = x.optString("dirPass", "");
            if (dirPass.isEmpty()) dirPass = oldDirPass.getOrDefault(id, "");
            if (!dirPass.isEmpty()) o.put("dirPass", dirPass);
            o.put("root", normalizeRoot(x.optString("root", "")));
            if (x.has("domain")) o.put("domain", x.optString("domain", ""));
            else o.put("domain", "");
            clean.put(o);
        }
        // ---- 根去重（2026-11-20）：精确重复拒绝，父子重叠只警告 ----
        String warn = "";
        for (int i = 0; i < clean.length(); i++) {
            JSONObject a = clean.getJSONObject(i);
            String ka = dupKey(a);
            for (int j = 0; j < i; j++) {
                JSONObject b = clean.getJSONObject(j);
                String kb = dupKey(b);
                if (!ka.isEmpty() && ka.equals(kb)) {
                    return new JSONObject().put("ok", false).put("code", "DUP_ROOT")
                            .put("msg", "已在库「" + b.optString("name", b.optString("id")) + "」中");
                }
                if (warn.isEmpty() && overlaps(a, b)) {
                    warn = "与「" + b.optString("name", b.optString("id")) + "」重叠，会重复扫描";
                }
            }
        }

        boolean wrote = DataPaths.write(CONFIG_FILE, new JSONObject().put("libs", clean).toString());
        JSONObject out = new JSONObject().put("ok", wrote);
        if (!warn.isEmpty()) out.put("warn", warn);
        return out;
    }

    /**
     * 去重比较键：{@code type|归一化 base|root}。
     *
     * <p>本地路径必须走真实路径归一化（`/media/a` 与 `/media/a/` 与
     * `/media/../media/a` 是同一个目录）；Windows 还要转小写，否则同一目录
     * 只因大小写不同就能加两次。
     */
    private static String dupKey(JSONObject lib) {
        String type = lib.optString("type", "").toLowerCase();
        String base = canonical(lib.optString("base", ""));
        if (base.isEmpty()) return "";
        return type + "|" + base + "|" + lib.optString("root", "");
    }

    /** 归一化：本地路径取 realpath（不存在则父目录 realpath + 文件名），URL 转小写去尾斜杠。 */
    private static String canonical(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        boolean local = s.startsWith("/") || s.matches("^[A-Za-z]:[\\\\/].*");
        if (!local) {
            return s.toLowerCase().replaceAll("/+$", "");
        }
        try {
            java.nio.file.Path p = java.nio.file.Paths.get(s);
            String real;
            try {
                real = p.toRealPath().toString();
            } catch (Exception notFound) {
                // 目录还不存在（用户先建库后建目录）：父目录一定存在，拿它兜底
                java.nio.file.Path parent = p.getParent();
                String pz = parent == null ? s : parent.toRealPath().toString();
                java.nio.file.Path name = p.getFileName();
                real = name == null ? pz : java.nio.file.Paths.get(pz).resolve(name).toString();
            }
            if (java.io.File.separatorChar == '\\') real = real.toLowerCase();
            return real.replaceAll("[/\\\\]+$", "");
        } catch (Throwable t) {
            return s.replaceAll("[/\\\\]+$", "");
        }
    }

    /** 本地路径的祖先/子孙关系；URL 不做重叠判断（共享名不同就是不同库）。 */
    private static boolean overlaps(JSONObject a, JSONObject b) {
        String ba = canonical(a.optString("base", ""));
        String bb = canonical(b.optString("base", ""));
        boolean local = ba.startsWith("/") || ba.matches("^[a-z]:[\\\\/].*");
        if (!local || bb.isEmpty()) return false;
        if (!a.optString("type", "").equalsIgnoreCase(b.optString("type", ""))) return false;
        String sep = String.valueOf(java.io.File.separatorChar);
        return ba.startsWith(bb + sep) || bb.startsWith(ba + sep);
    }

    /** 对外输出时抹掉密码。 */
    public static JSONArray publicConfig() throws Exception {
        JSONArray out = new JSONArray();
        JSONArray arr = loadConfig().optJSONArray("libs");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject x = arr.optJSONObject(i);
            if (x == null) continue;
            JSONObject o = new JSONObject();
            o.put("id", x.optString("id", ""));
            o.put("name", x.optString("name", ""));
            o.put("type", x.optString("type", "webdav"));
            o.put("base", x.optString("base", ""));
            o.put("user", x.optString("user", ""));
            o.put("hasPass", !x.optString("pass", "").isEmpty());
            o.put("hasToken", !x.optString("token", "").isEmpty());
            o.put("hasDirPass", !x.optString("dirPass", "").isEmpty());
            o.put("root", x.optString("root", ""));
            o.put("domain", x.optString("domain", ""));
            out.put(o);
        }
        return out;
    }

    /**
     * 给「未落盘的候选片库」补齐已保存的密码/令牌（编辑时前端不回显密钥）。
     *
     * <p>只当 id 命中已保存条目、且对应字段为空才补；未知 id 原样返回。
     * 用于编辑页的「测试连接 / 浏览目录」：表单里密码或令牌是空的（= 不改），
     * 直接拿去测会假装 401，补上后端存的密钥才和保存后的行为一致。
     */
    public static JSONObject fillSecrets(JSONObject lib) {
        if (lib == null) return null;
        String id = lib.optString("id", "");
        if (id.isEmpty()) return lib;
        try {
            JSONObject saved = findLib(id);
            if (saved == null) return lib;
            JSONObject out = new JSONObject(lib.toString());
            if (out.optString("pass", "").isEmpty() && !saved.optString("pass", "").isEmpty()) {
                out.put("pass", saved.optString("pass", ""));
            }
            if (out.optString("token", "").isEmpty() && !saved.optString("token", "").isEmpty()) {
                out.put("token", saved.optString("token", ""));
            }
            return out;
        } catch (Exception e) {
            return lib;
        }
    }

    private static String safeId(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 48; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 根路径统一成「以 / 开头、不以 / 结尾」，空串表示库根。 */
    private static String normalizeRoot(String r) {
        String s = r == null ? "" : r.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("/")) s = "/" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static JSONObject findLib(String id) throws Exception {
        JSONArray arr = loadConfig().optJSONArray("libs");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject x = arr.optJSONObject(i);
            if (x != null && id.equals(x.optString("id", ""))) return x;
        }
        return null;
    }

    // ------------------------------------------------------------ 列举

    /**
     * 列出某个目录。
     *
     * @param rel 相对库根的路径，空串表示根；**不接受绝对路径**（防穿越）
     */
    public static JSONObject list(String libId, String rel) throws Exception {
        JSONObject lib = findLib(libId);
        if (lib == null) throw new IllegalArgumentException("未知片库：" + libId);
        return browse(lib, rel);
    }

    /**
     * 列目录（**未保存的候选片库**也能列）。#5：添加弹框要在保存前浏览
     * SMB/WebDAV 的目录，不能先落盘再让用户改。
     *
     * <p>本地目录不走这里：它只允许在配置好的根内浏览（`LibraryRoots` 的
     * 白名单），不能拿一个任意绝对路径当根。
     */
    public static JSONObject browse(JSONObject lib, String rel) throws Exception {
        if (lib == null) throw new IllegalArgumentException("lib required");
        lib = fillSecrets(lib);
        String type = lib.optString("type", "webdav");
        if ("local".equals(type)) return listLocal(lib, rel);
        if ("smb".equals(type)) {
            /*
             * 只填到主机（smb://host）时先列共享：用户不一定知道共享名，
             * 选中共享由前端把它补进 base，再进入正常的目录浏览。
             * 这是 SMB 特有的两级入口，WebDAV 没有共享这一层。
             */
            return smbHasShare(lib) ? listSmb(lib, rel) : listSmbShares(lib);
        }
        if ("alist".equals(type)) return listAlist(lib, rel);
        return listWebdav(lib, rel);
    }

    /**
     * 把底层异常翻译成用户能照着修的一句话（#5）。
     *
     * <p>jcifs / OkHttp / WebDAV 的原文是英文栈信息（`STATUS_LOGON_FAILURE`、
     * `Connection refused`），直接甩给用户等于没说。这里只按最可能的成因分类，
     * 认不出来才退回原文（截断到 120 字，不把整段栈塞进弹框）。
     */
    public static String explain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null && sb.length() < 600; c = c.getCause()) {
            String m = c.getClass().getSimpleName() + ": " + c.getMessage() + " ";
            sb.append(m);
        }
        String s = sb.toString();
        String low = s.toLowerCase();
        if (low.contains("unknownhost") || low.contains("name or service not known")
                || low.contains("nodename nor servname") || low.contains("no such host")) {
            return "找不到这台主机，检查 IP / 主机名";
        }
        if (low.contains("connection refused") || low.contains("connectexception")) {
            return "端口不通：SMB 默认 445，WebDAV 看实际端口";
        }
        if (low.contains("timed out") || low.contains("timeout") || low.contains("sockettimeout")) {
            return "连接超时：网络不通或被防火墙拦住";
        }
        if (low.contains("alist")) {
            if (low.contains("share")) {
                if (low.contains("password") || low.contains("401")) return "分享密码不对，或这个分享需要密码";
                if (low.contains("expired")) return "分享链接已过期";
                if (low.contains("disabled") || low.contains("consumed")) return "分享已失效";
                if (low.contains("preview") || low.contains("download")) return "该分享不允许预览或下载";
            }
            if (low.contains("guest user is disabled")) {
                return "Alist/OpenList 没开游客访问：请填账号密码或后台令牌";
            }
            if (low.contains("password") || low.contains("login") || low.contains("401")
                    || low.contains("token")) {
                return "Alist/OpenList 账号、密码或令牌不对";
            }
            if (low.contains("no permission") || low.contains("403") || low.contains("forbidden")) {
                return "Alist/OpenList 没有该目录的权限";
            }
            if (low.contains("404") || low.contains("not found") || low.contains("不存在")) {
                return "Alist/OpenList 目录不存在：检查根路径";
            }
            if (low.contains("connection refused") || low.contains("connectexception")) {
                return "端口不通：Alist/OpenList 默认端口 5244";
            }
        }
        if (low.contains("logon_failure") || low.contains("logon failure")
                || low.contains("smbauth") || low.contains("401") || low.contains("unauthorized")) {
            return "账号或密码不对（域账号要把域名填「域」）";
        }
        if (low.contains("access_denied") || low.contains("access denied")
                || low.contains("0xc0000022") || low.contains("403") || low.contains("forbidden")) {
            return "没有访问权限（共享权限 / 目录权限）";
        }
        if (low.contains("object_path_not_found") || low.contains("0xc000003a")) {
            return "目录不存在：检查根路径与共享名是否正确";
        }
        if (low.contains("bad_network_name") || low.contains("object_name_not_found")
                || low.contains("not_found") || low.contains("404")) {
            return "共享名或目录不存在：SMB 要写到共享名（smb://主机/共享名）";
        }
        String one = String.valueOf(t.getMessage());
        return one.length() > 120 ? one.substring(0, 120) + "…" : one;
    }

    private static JSONObject listWebdav(JSONObject lib, String rel) throws Exception {
        String target = joinUrl(lib.optString("base", ""), lib.optString("root", "") + "/" + rel);
        String xml = propfind(lib, target, "1");

        List<Item> items = parseMultiStatus(xml);
        JSONArray dirs = new JSONArray();
        JSONArray files = new JSONArray();
        String selfHref = null;
        for (Item it : items) {
            // PROPFIND 的 Depth:1 会把目录自己也算一条，按 href 与请求路径比对剔除
            if (selfHref == null && samePath(it.href, target)) {
                selfHref = it.href;
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("name", it.name);
            o.put("path", relOf(it.href, lib));
            o.put("dir", it.dir);
            if (!it.dir) {
                o.put("size", it.size);
                o.put("type", it.contentType);
            }
            o.put("mtime", it.mtime);
            if (it.dir) dirs.put(o);
            else files.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("dirs", dirs);
        out.put("files", files);
        return out;
    }

    // ------------------------------------------------------------ 本地目录

    /**
     * 本地目录：`base` 是绝对路径，`root` 是它下面的子目录。
     *
     * <p><b>为什么必须做白名单校验</b>：WebDAV 那条路靠"只接受相对路径"防穿越，
     * 而本地目录天生是绝对路径，`../..` 能把整个磁盘读出来。这里要求
     * **归一化后的真实路径仍以配置的根为前缀**，否则直接拒绝。
     *
     * <p>符号链接也要解：`toRealPath()` 会把它展开，避免 `/media/../..` 或
     * 指向外部的软链接绕过前缀判断。
     */
    private static JSONObject listLocal(JSONObject lib, String rel) throws Exception {
        java.nio.file.Path root = localRoot(lib);
        java.nio.file.Path target = resolveLocal(root, rel);
        JSONArray dirs = new JSONArray();
        JSONArray files = new JSONArray();
        try (java.util.stream.Stream<java.nio.file.Path> st = java.nio.file.Files.list(target)) {
            for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) st::iterator) {
                boolean dir = java.nio.file.Files.isDirectory(p);
                JSONObject o = new JSONObject();
                o.put("name", p.getFileName().toString());
                o.put("path", relLocal(root, p));
                o.put("dir", dir);
                if (!dir) {
                    try {
                        o.put("size", java.nio.file.Files.size(p));
                    } catch (Exception e) {
                        o.put("size", 0L);
                    }
                    o.put("type", guessContentType(p.getFileName().toString()));
                }
                try {
                    o.put("mtime", java.time.Instant.ofEpochMilli(
                            java.nio.file.Files.getLastModifiedTime(p).toMillis()).toString());
                } catch (Exception e) {
                    o.put("mtime", "");
                }
                if (dir) dirs.put(o);
                else files.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("dirs", dirs);
        out.put("files", files);
        return out;
    }

    /** 本地库的根：base + root，归一化后必须是已存在的目录。 */
    private static java.nio.file.Path localRoot(JSONObject lib) throws Exception {
        String base = lib.optString("base", "");
        if (base.isEmpty()) throw new IllegalArgumentException("本地库缺少路径");
        String root = lib.optString("root", "");
        java.nio.file.Path p = java.nio.file.Paths.get(base);
        if (!root.isEmpty()) {
            p = p.resolve(root.startsWith("/") ? root.substring(1) : root);
        }
        java.nio.file.Path real = p.toRealPath();
        if (!java.nio.file.Files.isDirectory(real)) {
            throw new IllegalArgumentException("不是目录：" + real);
        }
        return real;
    }

    /**
     * 把相对路径解析成真实路径，并确认没跑出根目录。
     *
     * <p>先 `normalize()` 再 `toRealPath()`：前者消掉 `..`（包括不存在的路径），
     * 后者解符号链接。对不存在的文件 `toRealPath` 会抛，所以回退到父目录校验 +
     * 拼回文件名——播放流时文件必然存在，这条分支主要给"列目录时点错"用。
     */
    private static java.nio.file.Path resolveLocal(java.nio.file.Path root, String rel) throws Exception {
        String r = rel == null ? "" : rel.trim();
        if (r.startsWith("/")) r = r.substring(1);
        java.nio.file.Path p = r.isEmpty() ? root : root.resolve(r).normalize();
        java.nio.file.Path real;
        try {
            real = p.toRealPath();
        } catch (Exception e) {
            java.nio.file.Path parent = p.getParent();
            if (parent == null) throw new IllegalArgumentException("非法路径");
            real = parent.toRealPath().resolve(p.getFileName());
        }
        if (!real.startsWith(root)) {
            throw new IllegalArgumentException("路径越界：" + rel);
        }
        return real;
    }

    /** 相对根的路径，用 / 分隔（与 WebDAV 那条保持一致，前端不需要区分协议）。 */
    private static String relLocal(java.nio.file.Path root, java.nio.file.Path p) {
        try {
            return root.relativize(p).toString().replace('\\', '/');
        } catch (Exception e) {
            return p.getFileName().toString();
        }
    }

    /** 供 ApiServer 的流式端点复用：解析并校验本地路径（越界会抛）。 */
    public static java.nio.file.Path resolveLocalForStream(JSONObject lib, String rel)
            throws Exception {
        return resolveLocal(localRoot(lib), rel);
    }

    /**
     * 读一个库内小文本文件（`.strm` 直链、`.m3u` 清单）。#6
     *
     * <p>只读前 {@code maxBytes}：`.strm` 规定一行一个地址，超过 64KB 的
     * 要么不是配置文件，要么源站被换成了别的东西 —— 不把整部片读进内存。
     */
    public static String readText(JSONObject lib, String rel, int maxBytes) throws Exception {
        String type = lib.optString("type", "webdav");
        byte[] data;
        if ("local".equals(type)) {
            java.nio.file.Path p = resolveLocalForStream(lib, rel);
            long size = java.nio.file.Files.size(p);
            if (size > maxBytes) throw new IllegalArgumentException("文件过大（不是直链文件）");
            data = java.nio.file.Files.readAllBytes(p);
        } else if ("smb".equals(type)) {
            com.hierynomus.smbj.SMBClient client = new com.hierynomus.smbj.SMBClient();
            com.hierynomus.smbj.connection.Connection conn = null;
            try {
                conn = client.connect(smbHost(lib));
                com.hierynomus.smbj.session.Session session = authenticate(conn, lib);
                com.hierynomus.smbj.share.DiskShare disk = (com.hierynomus.smbj.share.DiskShare)
                        session.connectShare(smbShare(lib));
                com.hierynomus.smbj.share.File f = disk.openFile(smbSubPath(lib, rel),
                        java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_READ),
                        null,
                        java.util.EnumSet.of(com.hierynomus.mssmb2.SMB2ShareAccess.FILE_SHARE_READ),
                        com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN,
                        null);
                try {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    long pos = 0;
                    int n;
                    while ((n = f.read(buf, pos, 0, buf.length)) > 0) {
                        bos.write(buf, 0, n);
                        pos += n;
                        if (bos.size() > maxBytes) throw new IllegalArgumentException("文件过大（不是直链文件）");
                    }
                    data = bos.toByteArray();
                } finally {
                    try {
                        f.close();
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                if (conn != null) {
                    try {
                        conn.close();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    client.close();
                } catch (Exception ignored) {
                }
            }
        } else if ("alist".equals(type)) {
            data = alistReadBytes(lib, rel, maxBytes);
        } else {
            String url = joinUrl(lib.optString("base", ""),
                    lib.optString("root", "") + "/" + rel);
            okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url).get();
            String user = lib.optString("user", "");
            String pass = lib.optString("pass", "");
            if (!user.isEmpty() || !pass.isEmpty()) {
                String token = Base64.getEncoder()
                        .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
                rb.header("Authorization", "Basic " + token);
            }
            try (okhttp3.Response resp = CLIENT.newBuilder()
                    .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS).build()
                    .newCall(rb.build()).execute()) {
                if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code());
                okhttp3.ResponseBody b = resp.body();
                if (b != null && b.contentLength() > maxBytes) {
                    throw new IllegalArgumentException("文件过大（不是直链文件）");
                }
                data = b == null ? new byte[0] : b.bytes();
            }
        }
        if (data.length > maxBytes) throw new IllegalArgumentException("文件过大（不是直链文件）");
        return new String(data, StandardCharsets.UTF_8);
    }

    /**
     * 解析 `.strm`：一行一个直链，`#` 开头是注释。返回第一个 http(s) 地址。
     *
     * <p>生态约定（Emby / Jellyfin / Kodi 同款）：`.strm` 只存一个 URL；
     * 302 短链也照收 —— 播放时由 `/api/proxy/stream` 跟跳转。
     */
    public static String resolveStrm(JSONObject lib, String rel) throws Exception {
        String text = readText(lib, rel, 64 * 1024);
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (!t.startsWith("http://") && !t.startsWith("https://")) {
                throw new IllegalArgumentException("直链文件里不是 http(s) 地址");
            }
            return t;
        }
        throw new IllegalArgumentException("直链文件是空的（.strm 需要一行 http(s) 地址）");
    }

    /** 供 ApiServer 的流式端点复用。 */
    public static String contentTypeOf(String name) {
        return guessContentType(name);
    }

    /** 供 ApiServer 的流式端点复用。 */
    public static String smbHostOf(JSONObject lib) {
        return smbHost(lib);
    }

    /** 供 ApiServer 的流式端点复用。 */
    public static String smbShareOf(JSONObject lib) {
        return smbShare(lib);
    }

    /** 供 ApiServer 的流式端点复用。 */
    public static String smbSubPathOf(JSONObject lib, String rel) {
        return smbSubPath(lib, rel);
    }

    /** 供 ApiServer 的流式端点复用。 */
    public static com.hierynomus.smbj.session.Session authenticateSmb(
            com.hierynomus.smbj.connection.Connection conn, JSONObject lib) {
        return authenticate(conn, lib);
    }

    private static String guessContentType(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".ts")) return "video/mp2t";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".flv")) return "video/x-flv";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".srt")) return "application/x-subrip";
        if (n.endsWith(".ass") || n.endsWith(".ssa")) return "text/x-ssa";
        if (n.endsWith(".nfo")) return "text/plain";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------ SMB

    /**
     * SMB 2/3 列目录。
     *
     * <p><b>为什么引 smbj 而不是系统挂载</b>：容器里没有 `mount.cifs` 的权限，
     * 而 PC/TV 又各有各的挂载方式；smbj 是纯 Java 实现，容器、PC、TV 用同一份代码。
     * 许可 Apache-2.0，依赖只有 asn-one 与 slf4j，合计约 700KB。
     *
     * <p>配置形状：`base` = `smb://host/share`，`root` = 共享内的子目录，
     * `user`/`pass` 是域账号。`domain` 可选（默认空，smbj 会用 WORKGROUP 兜底）。
     */
    private static JSONObject listSmb(JSONObject lib, String rel) throws Exception {
        com.hierynomus.smbj.SMBClient client = new com.hierynomus.smbj.SMBClient();
        try (com.hierynomus.smbj.connection.Connection conn = client.connect(smbHost(lib))) {
            com.hierynomus.smbj.session.Session session = authenticate(conn, lib);
            String share = smbShare(lib);
            String sub = smbSubPath(lib, rel);
            try (com.hierynomus.smbj.share.DiskShare disk = (com.hierynomus.smbj.share.DiskShare)
                    session.connectShare(share)) {
                JSONArray dirs = new JSONArray();
                JSONArray files = new JSONArray();
                String dir = sub.isEmpty() ? "" : sub;
                /*
                 * ★ path 必须相对**库根**，不能带 root。前端把这个 path 原样
                 * 传回 list() 时，后端会再拼一次 root —— 带 root 就变成
                 * `电影/电影/...`（实测 115 挂载 root=电影，点进「电影」直接
                 * STATUS_OBJECT_PATH_NOT_FOUND 0xc000003a）。
                 * WebDAV 的 relOf / 本地的 relLocal 也都是相对库根，这里对齐。
                 */
                String relPath = smbRelPath(rel);
                for (com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation fi
                        : disk.list(dir)) {
                    String name = fi.getFileName();
                    // . 与 .. 会被列出来，必须跳过，否则前端会看到两个无效条目
                    if (".".equals(name) || "..".equals(name)) continue;
                    boolean isDir = (fi.getFileAttributes() & com.hierynomus.msfscc.FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                    JSONObject o = new JSONObject();
                    o.put("name", name);
                    o.put("path", relPath.isEmpty() ? name : relPath + "/" + name);
                    o.put("dir", isDir);
                    if (!isDir) {
                        o.put("size", fi.getEndOfFile());
                        o.put("type", guessContentType(name));
                    }
                    o.put("mtime", fi.getLastWriteTime() == null ? ""
                            : fi.getLastWriteTime().toInstant().toString());
                    if (isDir) dirs.put(o);
                    else files.put(o);
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("level", "dirs");
                out.put("dirs", dirs);
                out.put("files", files);
                return out;
            }
        }
    }

    /** base 里有没有共享名（smb://host 只有主机；smb://host/share 或 /share/ 都有）。 */
    private static boolean smbHasShare(JSONObject lib) {
        String base = lib.optString("base", "");
        String s = base.startsWith("smb://") ? base.substring(6) : base;
        int slash = s.indexOf('/');
        return slash >= 0 && slash + 1 < s.length();
    }

    /**
     * 枚举共享（SMB 两级浏览的第一级）。
     *
     * <p><b>为什么走反射</b>：jcifs-ng 只在 JVM 端打包；TV 的 sourceSets 不编
     * {@code jvm/}，不应该为了这个入口把 bcprov 塞进 APK。反射找不到实现时
     * 给一句人话，前端会提示直接手填共享名。
     */
    private static JSONObject listSmbShares(JSONObject lib) throws Exception {
        String host = smbHost(lib);
        List<String> names;
        try {
            Class<?> c = Class.forName("jvm.SmbShareLister");
            java.lang.reflect.Method m =
                    c.getMethod("list", String.class, String.class, String.class, String.class);
            @SuppressWarnings("unchecked")
            List<String> r = (List<String>) m.invoke(
                    null,
                    host,
                    lib.optString("user", ""),
                    lib.optString("pass", ""),
                    lib.optString("domain", ""));
            names = r;
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            throw new UnsupportedOperationException("当前端不支持列共享，请直接填共享名");
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
        JSONArray shares = new JSONArray();
        if (names != null) {
            for (String n : names) {
                if (n == null || n.trim().isEmpty()) continue;
                shares.put(new JSONObject().put("name", n));
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("level", "shares");
        out.put("shares", shares);
        out.put("dirs", new JSONArray());
        out.put("files", new JSONArray());
        return out;
    }

    private static String smbHost(JSONObject lib) {
        String base = lib.optString("base", "");
        // 允许 smb://host/share 与 smb://host:445/share 两种
        String s = base.startsWith("smb://") ? base.substring(6) : base;
        int slash = s.indexOf('/');
        return slash < 0 ? s : s.substring(0, slash);
    }

    private static String smbShare(JSONObject lib) {
        String base = lib.optString("base", "");
        String s = base.startsWith("smb://") ? base.substring(6) : base;
        int slash = s.indexOf('/');
        if (slash < 0) throw new IllegalArgumentException("SMB 地址要写成 smb://主机/共享名");
        String rest = s.substring(slash + 1);
        int slash2 = rest.indexOf('/');
        return slash2 < 0 ? rest : rest.substring(0, slash2);
    }

    private static String smbSubPath(JSONObject lib, String rel) {
        String root = lib.optString("root", "").replace('\\', '/');
        while (root.startsWith("/")) root = root.substring(1);
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        String r = smbRelPath(rel);
        if (root.isEmpty()) return r;
        return r.isEmpty() ? root : root + "/" + r;
    }

    /** 相对库根的路径：统一斜杠并去掉首尾 `/`（entry.path 与再次列目录都用它）。 */
    private static String smbRelPath(String rel) {
        String r = rel == null ? "" : rel.replace('\\', '/');
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    private static com.hierynomus.smbj.session.Session authenticate(
            com.hierynomus.smbj.connection.Connection conn, JSONObject lib) {
        String user = lib.optString("user", "");
        String pass = lib.optString("pass", "");
        String domain = lib.optString("domain", "");
        if (user.isEmpty()) {
            /*
             * smbj 不接受 null 密码：匿名/来宾登录会直接 NPE
             * （"Cannot read the array length because password is null"），
             * 用户看到的就是一句莫名其妙的英文。给空字符数组，让服务器
             * 按匿名/来宾流程走（失败会有正常的鉴权错误，explain 能翻译）。
             */
            return conn.authenticate(new com.hierynomus.smbj.auth.AuthenticationContext(
                    "", new char[0], ""));
        }
        return conn.authenticate(new com.hierynomus.smbj.auth.AuthenticationContext(
                user, pass.toCharArray(), domain.isEmpty() ? null : domain));
    }

    // ------------------------------------------------------------ WebDAV

    /**
     * 把绝对 href 还原成「相对库根」的路径，前端拿它当 category id 再传回来。
     *
     * <p>href 是 URL 编码的（实测中文目录是 {@code /%E7%94%B5%E5%BD%B1/}），
     * 不在这里解码，前端展示会是乱码路径。
     */
    private static String relOf(String href, JSONObject lib) {
        String root = lib.optString("root", "");
        String prefix = basePath(lib.optString("base", "")) + root;
        String s = decodePath(href);
        if (s.startsWith(prefix)) s = s.substring(prefix.length());
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String basePath(String base) {
        try {
            URI u = URI.create(base);
            String p = u.getPath();
            if (p == null) return "";
            while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            return p;
        } catch (Exception e) {
            return "";
        }
    }

    private static String decodePath(String s) {
        try {
            // 不能整体 URLDecoder.decode：它会把 "+" 变成空格，路径里的加号会被破坏
            StringBuilder sb = new StringBuilder();
            for (String seg : s.split("/", -1)) {
                if (seg.isEmpty()) {
                    sb.append('/');
                } else {
                    sb.append(URLEncoder.encode("", "UTF-8")); // no-op，保持结构对称
                    sb.append(java.net.URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8"));
                    sb.append('/');
                }
            }
            String out = sb.toString();
            return out.length() > 1 && out.endsWith("/") ? out.substring(0, out.length() - 1) : out;
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean samePath(String href, String target) {
        return decodePath(href).replaceAll("/+$", "").equalsIgnoreCase(decodePath(pathOf(target)).replaceAll("/+$", ""));
    }

    private static String pathOf(String url) {
        try {
            String p = URI.create(url).getRawPath();
            return p == null ? url : p;
        } catch (Exception e) {
            return url;
        }
    }

    // ------------------------------------------------------------ PROPFIND

    public static String propfind(JSONObject lib, String url, String depth) throws Exception {
        // 用 OkHttp 而不是 HttpURLConnection / java.net.http：
        //   · HttpURLConnection 的 setRequestMethod 有方法白名单，传 PROPFIND 直接抛
        //     ProtocolException；改内部 delegate 字段的反射法在 JDK17 上已无该字段（实测踩过）。
        //   · java.net.http 在 android.jar 里**完全不存在**（实测 0 条），而这一段要跟着
        //     ApiServer 一起在 TV 端编译运行。
        // OkHttp 两端都有（后端 libs/okhttp-3.14.9.jar，TV 依赖 4.12.0），API 兼容，
        // 且 Request.Builder.method(String, RequestBody) 支持任意方法名。
        String user = lib.optString("user", "");
        String pass = lib.optString("pass", "");
        // 只要这五个字段：名字、是否目录、大小、时间、类型。目录条目通常没有
        // getcontentlength（实测群晖只有文件给），解析侧要能容忍缺失。
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<D:propfind xmlns:D=\"DAV:\"><D:prop>"
                + "<D:displayname/><D:resourcetype/><D:getcontentlength/>"
                + "<D:getlastmodified/><D:getcontenttype/>"
                + "</D:prop></D:propfind>";

        okhttp3.Request.Builder rb = new okhttp3.Request.Builder()
                .url(url)
                .method("PROPFIND", okhttp3.RequestBody.create(
                        okhttp3.MediaType.parse("application/xml; charset=utf-8"), body));
        rb.header("Depth", depth == null || depth.isEmpty() ? "1" : depth);
        rb.header("Content-Type", "application/xml; charset=utf-8");
        if (!user.isEmpty() || !pass.isEmpty()) {
            String token = Base64.getEncoder()
                    .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            rb.header("Authorization", "Basic " + token);
        }

        int code;
        String text;
        try (okhttp3.Response resp = CLIENT.newBuilder()
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .build().newCall(rb.build()).execute()) {
            code = resp.code();
            okhttp3.ResponseBody rb2 = resp.body();
            text = rb2 == null ? "" : rb2.string();
        }
        if (code < 200 || code >= 300) {
            throw new IOException("PROPFIND HTTP " + code);
        }
        if (text.length() > 8 * 1024 * 1024) throw new IOException("目录列表过大");
        return text;
    }

    /**
     * PROPFIND 专用客户端。
     *
     * <p>不复用别处的客户端：这里必须允许任意方法名，且要禁掉自动重定向
     * （WebDAV 的 301 会丢掉 Depth 头，重定向后语义变了）。
     */
    private static final okhttp3.OkHttpClient CLIENT = new okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    // ------------------------------------------------------------ XML 解析

    /**
     * 从 multistatus 里切出每个 {@code <response>} 并取字段。
     *
     * <p>不引 DOM 的原因：不同 NAS 用不同命名空间前缀（{@code D:}、{@code d:}、
     * 甚至无前缀），DOM 要配 namespace-aware 解析器才知道怎么读；而这里只需要
     * 「同名前缀的五个字段」，逐个 response 块做字符串扫描更稳、也更好排错。
     */
    static List<Item> parseMultiStatus(String xml) {
        List<Item> out = new ArrayList<>();
        if (xml == null) return out;
        int pos = 0;
        while (true) {
            int a = indexOfTag(xml, "response", pos);
            if (a < 0) break;
            int end = indexOfCloseTag(xml, "response", a);
            if (end < 0) break;
            String block = xml.substring(a, end);
            Item it = new Item();
            it.href = tagText(block, "href");
            it.name = tagText(block, "displayname");
            it.mtime = tagText(block, "getlastmodified");
            it.contentType = tagText(block, "getcontenttype");
            String len = tagText(block, "getcontentlength");
            if (!len.isEmpty()) {
                try {
                    it.size = Long.parseLong(len.trim());
                } catch (NumberFormatException ignored) {
                    it.size = 0;
                }
            }
            // resourcetype 是空元素或含 <D:collection/>：含 collection 即目录
            it.dir = block.toLowerCase().contains(":collection")
                    || block.contains("collection/");
            if (it.name.isEmpty()) it.name = lastName(it.href);
            if (!it.href.isEmpty()) out.add(it);
            pos = end;
        }
        return out;
    }

    private static int indexOfTag(String s, String tag, int from) {
        // 匹配 <前缀:response 或 <response，要求后面跟空白或 >
        String lower = s.toLowerCase();
        String t = tag.toLowerCase();
        int i = from;
        while (true) {
            int a = lower.indexOf(t, i);
            if (a < 0) return -1;
            int lt = lower.lastIndexOf('<', a);
            if (lt < 0) return -1;
            String between = lower.substring(lt + 1, a);
            // 允许的前缀只有 "" 或 "xxx:"
            if (between.isEmpty() || between.endsWith(":")) {
                char after = a + t.length() < s.length() ? s.charAt(a + t.length()) : '>';
                if (after == '>' || Character.isWhitespace(after)) return lt;
            }
            i = a + t.length();
        }
    }

    private static int indexOfCloseTag(String s, String tag, int from) {
        String needle = "</";
        String lower = s.toLowerCase();
        String t = tag.toLowerCase();
        int i = from;
        while (true) {
            int a = lower.indexOf(needle, i);
            if (a < 0) return -1;
            int start = a + needle.length();
            int b = lower.indexOf('>', start);
            if (b < 0) return -1;
            String inner = lower.substring(start, b).trim();
            if (inner.endsWith(":" + t) || inner.equals(t)) return b + 1;
            i = b + 1;
        }
    }

    private static String tagText(String block, String tag) {
        int a = indexOfTag(block, tag, 0);
        if (a < 0) return "";
        int open = block.indexOf('>', a);
        if (open < 0) return "";
        // 自闭合标签没有内容
        if (open > 0 && block.charAt(open - 1) == '/') return "";
        int close = indexOfCloseTag(block, tag, open);
        if (close < 0) return "";
        int closeStart = block.lastIndexOf('<', close - 1);
        if (closeStart < open) return "";
        return unescapeXml(block.substring(open + 1, closeStart)).trim();
    }

    private static String lastName(String href) {
        String s = decodePath(href);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        int i = s.lastIndexOf('/');
        return i < 0 ? s : s.substring(i + 1);
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    // ------------------------------------------------------------ Alist / OpenList

    /**
     * Alist / OpenList 片库（两者 API 同源，v3 接口兼容）。
     *
     * <p><b>为什么另做一层而不是只让用户填 WebDAV</b>：① 不少实例没开 WebDAV，
     * 或只对特定目录开；② 走 JSON 接口可以直接用后台「令牌」（原样放 Authorization
     * 头，不带 Bearer）或用户名/密码登录，目录里能看到 Alist 已挂载的网盘存储
     * （/存储名/...），与官方 App 的浏览体验一致。
     *
     * <p>接口（AList v3 / OpenList 实测）：
     * <ul>
     *   <li>POST /api/auth/login {username,password} → data.token</li>
     *   <li>POST /api/fs/list {path,password,page,per_page} → data.content[]（has_more/total 分页）</li>
     *   <li>POST /api/fs/get {path,password} → data.sign</li>
     *   <li>GET /d/&lt;path&gt;?sign=... → 302 到网盘或自己吐流（Range 由 HTTP 层处理）</li>
     * </ul>
     * 公开目录可以完全不带 token（游客）；游客被关时才需要账号或令牌。
     */
    private static final long ALIST_TOKEN_TTL_MS = 12 * 60 * 60 * 1000L;
    /**
     * base|user|pass → {token, expireAt}。登录一次复用：AList 对登录失败有按 IP 限流，
     * 每次列目录都去登录既慢又容易把自己锁在 429 上。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> ALIST_TOKENS =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 分享密码换来的访问 token：origin|shareId|pass → {token, expireAt}。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> ALIST_SHARE_TOKENS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 解析「分享链接」形态的 base：`https://host/s/<shareId>`（可带 /子路径）。
     *
     * <p>普通地址返回 null。分享模式下没有后台账号概念，密码是**分享密码**
     * （填在 pass 字段），列表/文件都走 `/api/public/share/*`。
     */
    private static JSONObject alistShare(JSONObject lib) {
        String b = lib.optString("base", "").trim();
        if (!b.matches("(?i)^https?://.*")) b = "http://" + b;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)^(https?://[^/]+)/s/([A-Za-z0-9_-]{1,64})(/.*)?$")
                .matcher(b);
        if (!m.matches()) return null;
        String tail = m.group(3) == null ? "" : m.group(3);
        int q = tail.indexOf('?');
        if (q >= 0) tail = tail.substring(0, q);
        try {
            tail = java.net.URLDecoder.decode(tail, "UTF-8");
        } catch (Exception ignored) {
        }
        JSONObject out = new JSONObject();
        try {
            out.put("origin", m.group(1));
            out.put("shareId", m.group(2));
            out.put("path", normalizeRoot(tail));
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    private static String alistBase(JSONObject lib) {
        JSONObject sh = alistShare(lib);
        String b = sh != null ? sh.optString("origin", "") : lib.optString("base", "").trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.isEmpty() && !b.matches("(?i)^https?://.*")) b = "http://" + b;
        return b;
    }

    /** 片库根：普通模式就是 root；分享链接里 /s/<id>/子路径 也算根的一部分。 */
    private static String alistRoot(JSONObject lib) {
        String root = normalizeRoot(lib.optString("root", ""));
        JSONObject sh = alistShare(lib);
        if (sh == null) return root;
        String suffix = normalizeRoot(sh.optString("path", ""));
        if (suffix.isEmpty()) return root;
        if (root.isEmpty()) return suffix;
        return normalizeRoot(suffix + "/" + root);
    }

    private static String alistTokenKey(JSONObject lib) {
        return alistBase(lib) + "|" + lib.optString("user", "") + "|" + lib.optString("pass", "");
    }

    /** 取可用 token：显式令牌 > 缓存的登录 token > 账号密码现登录；游客返回空串。 */
    private static String alistToken(JSONObject lib, boolean force) throws Exception {
        String explicit = lib.optString("token", "").trim();
        if (!explicit.isEmpty()) return explicit;
        String user = lib.optString("user", "");
        if (user.isEmpty()) return "";
        String key = alistTokenKey(lib);
        long now = System.currentTimeMillis();
        String[] cached = ALIST_TOKENS.get(key);
        if (!force && cached != null && cached.length >= 2 && cached[0] != null
                && !cached[0].isEmpty() && Long.parseLong(cached[1]) > now) {
            return cached[0];
        }
        JSONObject body = new JSONObject()
                .put("username", user)
                .put("password", lib.optString("pass", ""));
        // 登录失败不重试（allowRetry=false）：错误密码重试只会更快撞限流
        JSONObject resp = alistRequest(lib, "/api/auth/login", body, "", false);
        JSONObject data = resp.optJSONObject("data");
        String token = data == null ? "" : data.optString("token", "");
        if (token.isEmpty()) throw new IOException("AList 登录失败：响应里没有 token");
        ALIST_TOKENS.put(key, new String[]{token, String.valueOf(now + ALIST_TOKEN_TTL_MS)});
        return token;
    }

    /**
     * POST 一个 Alist JSON 接口，返回完整响应对象（code/message/data）。
     *
     * <p>AList 的业务错误常带 HTTP 200 + JSON code≠200，所以两边都要看。
     * 账号密码登录模式下遇到 401（token 过期/密码改了）会强制重登并重试一次；
     * 显式令牌不重试——重试也是同一个错，直接在错误里说清楚。
     */
    private static JSONObject alistRequest(JSONObject lib, String api, JSONObject body,
                                           String token, boolean allowRetry) throws Exception {
        String url = alistBase(lib) + api;
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder()
                .url(url)
                .post(okhttp3.RequestBody.create(
                        okhttp3.MediaType.parse("application/json; charset=utf-8"),
                        body == null ? "{}" : body.toString()));
        if (token != null && !token.isEmpty()) rb.header("Authorization", token);
        int http;
        String text;
        try (okhttp3.Response resp = CLIENT.newBuilder()
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .build().newCall(rb.build()).execute()) {
            http = resp.code();
            okhttp3.ResponseBody b = resp.body();
            text = b == null ? "" : b.string();
        }
        JSONObject json;
        try {
            json = new JSONObject(text);
        } catch (Exception ignored) {
            json = null;
        }
        int code = json == null ? -1 : json.optInt("code", -1);
        if (http >= 200 && http < 300 && json != null && code == 200) return json;
        String msg = json == null ? text : json.optString("message", text);
        String lowMsg = String.valueOf(msg).toLowerCase();
        boolean authFail = http == 401 || code == 401
                || lowMsg.contains("login please") || lowMsg.contains("token is expired")
                || lowMsg.contains("invalid token");
        if (authFail && allowRetry && lib.optString("token", "").trim().isEmpty()
                && !lib.optString("user", "").isEmpty()) {
            String fresh = alistToken(lib, true);
            return alistRequest(lib, api, body, fresh, false);
        }
        throw new IOException("AList " + api + " 失败(" + http + "/" + code + "): " + msg);
    }

    /** 带鉴权调一个 Alist 接口（首次取 token；401 由 alistRequest 重登一次）。 */
    private static JSONObject alistCall(JSONObject lib, String api, JSONObject body) throws Exception {
        return alistRequest(lib, api, body, alistToken(lib, false), true);
    }

    /** 库内相对路径 → Alist 里的绝对路径（root + rel），拒绝 `..` 段（防越出库根）。 */
    private static String alistFullPath(JSONObject lib, String rel) {
        String r = rel == null ? "" : rel.replace('\\', '/').trim();
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        for (String seg : r.split("/")) {
            if ("..".equals(seg)) throw new IllegalArgumentException("路径不能包含 ..");
        }
        String root = alistRoot(lib);
        if (r.isEmpty()) return root.isEmpty() ? "/" : root;
        return root + "/" + r;
    }

    // ------------------------------------------------------------ 分享（Alist / OpenList）

    private static String alistShareToken(JSONObject lib, boolean force) throws Exception {
        JSONObject sh = alistShare(lib);
        if (sh == null) return "";
        String shareId = sh.optString("shareId", "");
        String pass = lib.optString("pass", "");
        String key = sh.optString("origin", "") + "|" + shareId + "|" + pass;
        long now = System.currentTimeMillis();
        String[] cached = ALIST_SHARE_TOKENS.get(key);
        if (!force && cached != null && cached.length >= 2 && cached[1] != null
                && Long.parseLong(cached[1]) > now) {
            return cached[0] == null ? "" : cached[0];
        }
        JSONObject resp = alistRequest(lib, "/api/public/share/auth",
                new JSONObject().put("share_id", shareId).put("password", pass), "", false);
        JSONObject data = resp.optJSONObject("data");
        String token = data == null ? "" : data.optString("token", "");
        ALIST_SHARE_TOKENS.put(key, new String[]{token, String.valueOf(now + ALIST_TOKEN_TTL_MS)});
        return token;
    }

    private static JSONObject alistShareCall(JSONObject lib, String api, JSONObject body) throws Exception {
        String token = alistShareToken(lib, false);
        body.put("token", token);
        try {
            return alistRequest(lib, api, body, "", false);
        } catch (IOException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("/401")) {
                String fresh = alistShareToken(lib, true);
                body.put("token", fresh);
                return alistRequest(lib, api, body, "", false);
            }
            throw e;
        }
    }

    /** 分享接口返回的 path 是相对分享根的；换成相对「片库根」。 */
    private static String alistShareRelOf(String itemPath, String root, String rel, String name) {
        String p = itemPath == null ? "" : itemPath.replace('\\', '/');
        if (p.isEmpty()) return rel.isEmpty() ? name : rel + "/" + name;
        String r = normalizeRoot(root);
        if (!r.isEmpty()) {
            if (p.equals(r)) p = "";
            else if (p.startsWith(r + "/")) p = p.substring(r.length() + 1);
            else if (p.startsWith("/")) p = p.substring(1);
        } else if (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }

    private static JSONObject listAlistShare(JSONObject lib, String rel) throws Exception {
        String full = alistFullPath(lib, rel);
        String root = alistRoot(lib);
        String r = rel == null ? "" : rel.replace('\\', '/');
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        JSONArray dirs = new JSONArray();
        JSONArray files = new JSONArray();
        List<JSONObject> all = new ArrayList<>();
        int page = 1;
        final int pageSize = 500;
        for (int guard = 0; guard < 40; guard++) {
            JSONObject resp = alistShareCall(lib, "/api/public/share/list", new JSONObject()
                    .put("share_id", alistShare(lib).optString("shareId", ""))
                    .put("path", full)
                    .put("page", page)
                    .put("per_page", pageSize));
            JSONObject data = resp.optJSONObject("data");
            JSONArray content = data == null ? null : data.optJSONArray("content");
            int got = content == null ? 0 : content.length();
            for (int i = 0; i < got; i++) {
                JSONObject e = content.optJSONObject(i);
                if (e != null) all.add(e);
            }
            long total = data == null ? 0 : data.optLong("total", 0);
            boolean hasMore = data != null && data.has("has_more")
                    ? data.optBoolean("has_more", false)
                    : (total > 0 && all.size() < total);
            if (got == 0) break;
            if (total > 0 && all.size() >= total) break;
            if (!hasMore) break;
            page++;
        }
        for (JSONObject e : all) {
            String name = e.optString("name", "");
            if (name.isEmpty()) continue;
            boolean isDir = e.optBoolean("is_dir", false);
            String path = alistShareRelOf(e.optString("path", ""), root, r, name);
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("path", path);
            o.put("dir", isDir);
            if (!isDir) {
                o.put("size", e.optLong("size", 0));
                o.put("type", guessContentType(name));
            }
            o.put("mtime", e.optString("modified", ""));
            if (isDir) dirs.put(o);
            else files.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("dirs", dirs);
        out.put("files", files);
        return out;
    }

    private static JSONObject listAlist(JSONObject lib, String rel) throws Exception {
        if (alistShare(lib) != null) return listAlistShare(lib, rel);
        String full = alistFullPath(lib, rel);
        String r = rel == null ? "" : rel.replace('\\', '/');
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        JSONArray dirs = new JSONArray();
        JSONArray files = new JSONArray();

        // 服务器单页上限 500（AList MaxPerPage）；has_more/total 决定是否翻页
        List<JSONObject> all = new ArrayList<>();
        int page = 1;
        final int pageSize = 500;
        for (int guard = 0; guard < 40; guard++) {
            JSONObject resp = alistCall(lib, "/api/fs/list", new JSONObject()
                    .put("path", full)
                    .put("password", lib.optString("dirPass", ""))
                    .put("page", page)
                    .put("per_page", pageSize)
                    .put("refresh", false));
            JSONObject data = resp.optJSONObject("data");
            JSONArray content = data == null ? null : data.optJSONArray("content");
            int got = content == null ? 0 : content.length();
            for (int i = 0; i < got; i++) {
                JSONObject e = content.optJSONObject(i);
                if (e != null) all.add(e);
            }
            long total = data == null ? 0 : data.optLong("total", 0);
            boolean hasMore = data != null && data.has("has_more")
                    ? data.optBoolean("has_more", false)
                    : (total > 0 && all.size() < total);
            if (got == 0) break;
            if (total > 0 && all.size() >= total) break;
            if (!hasMore) break;
            page++;
        }

        for (JSONObject e : all) {
            String name = e.optString("name", "");
            if (name.isEmpty()) continue;
            boolean isDir = e.optBoolean("is_dir", false);
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("path", r.isEmpty() ? name : r + "/" + name);
            o.put("dir", isDir);
            if (!isDir) {
                o.put("size", e.optLong("size", 0));
                o.put("type", guessContentType(name));
            }
            o.put("mtime", e.optString("modified", ""));
            if (isDir) dirs.put(o);
            else files.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("dirs", dirs);
        out.put("files", files);
        return out;
    }

    /**
     * 片库文件在 Alist 上的原始下载地址（/d/&lt;path&gt;?sign=...）。
     *
     * <p>sign 每次现取（/api/fs/get 返回）：配置了 sign_all 或目录有密码时缺 sign
     * 会 401，且 sign 带时效，不能长期缓存。路由层拿这个地址做 HTTP 流代理，
     * 浏览器不需要知道 token/sign（Range 也由路由层原样转发）。
     */
    public static String alistFileUrl(JSONObject lib, String rel) throws Exception {
        String full = alistFullPath(lib, rel);
        JSONObject sh = alistShare(lib);
        if (sh != null) {
            JSONObject resp = alistShareCall(lib, "/api/public/share/get", new JSONObject()
                    .put("share_id", sh.optString("shareId", ""))
                    .put("path", full));
            JSONObject data = resp.optJSONObject("data");
            JSONObject item = data == null ? null : data.optJSONObject("item");
            if (item == null) throw new IOException("分享文件不存在：" + full);
            if (item.optBoolean("is_dir", false)) throw new IllegalArgumentException("不是文件：" + rel);
            String url = item.optString("preview_url", "");
            if (url.isEmpty()) url = item.optString("download_url", "");
            if (url.isEmpty()) throw new IOException("该分享不允许预览或下载");
            if (!url.matches("(?i)^https?://.*")) {
                String origin = sh.optString("origin", "");
                url = origin + (url.startsWith("/") ? "" : "/") + url;
            }
            return url;
        }
        JSONObject resp = alistCall(lib, "/api/fs/get", new JSONObject()
                .put("path", full)
                .put("password", lib.optString("dirPass", "")));
        JSONObject data = resp.optJSONObject("data");
        if (data == null) throw new IOException("AList 文件不存在：" + full);
        if (data.optBoolean("is_dir", false)) throw new IllegalArgumentException("不是文件：" + rel);
        String sign = data.optString("sign", "");
        String url = joinUrl(alistBase(lib) + "/d/", full);
        if (!sign.isEmpty()) {
            try {
                url += (url.contains("?") ? "&" : "?") + "sign="
                        + URLEncoder.encode(sign, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        return url;
    }

    /**
     * 片库内搜索。
     *
     * <p>优先用 AList/OpenList 的 `/api/fs/search`（服务端索引，一次请求）；
     * 搜索索引没建 / 分享链接 / 其它存储类型 → 退化成逐层扫描（有 6 秒与 300 节点预算）。
     * 结果 path 一律相对片库根，和浏览接口同一契约。
     */
    public static JSONObject search(String libId, String rel, String keyword, int limit) throws Exception {
        JSONObject lib = findLib(libId);
        if (lib == null) throw new IllegalArgumentException("未知片库：" + libId);
        String kw = keyword == null ? "" : keyword.trim();
        int cap = Math.max(1, Math.min(limit, 200));
        if (kw.isEmpty()) {
            return new JSONObject().put("ok", true).put("list", new JSONArray())
                    .put("truncated", false).put("total", 0);
        }
        if ("alist".equals(lib.optString("type", "")) && alistShare(lib) == null) {
            try {
                JSONObject resp = alistCall(lib, "/api/fs/search", new JSONObject()
                        .put("parent", alistFullPath(lib, rel))
                        .put("keywords", kw)
                        .put("scope", 0)
                        .put("page", 1)
                        .put("per_page", cap)
                        .put("password", lib.optString("dirPass", "")));
                JSONObject data = resp.optJSONObject("data");
                JSONArray content = data == null ? null : data.optJSONArray("content");
                if (content != null) return alistSearchResult(lib, rel, content, cap);
            } catch (Exception ignored) {
                /* 搜索索引未初始化 / 接口不存在 / 分享模式 → 扫描兜底 */
            }
        }
        return scanSearch(lib, rel, kw, cap);
    }

    private static JSONObject alistSearchResult(JSONObject lib, String rel, JSONArray content, int cap)
            throws Exception {
        String root = alistRoot(lib);
        JSONArray arr = new JSONArray();
        for (int i = 0; i < content.length() && arr.length() < cap; i++) {
            JSONObject node = content.optJSONObject(i);
            if (node == null) continue;
            String name = node.optString("name", "");
            if (name.isEmpty()) continue;
            String parent = node.optString("parent", "");
            String p = parent == null ? "" : parent.replace('\\', '/');
            String r = normalizeRoot(root);
            if (!r.isEmpty()) {
                if (p.equals(r)) p = "";
                else if (p.startsWith(r + "/")) p = p.substring(r.length() + 1);
                else continue; // 索引里别的目录，越出本库根
            } else if (p.startsWith("/")) {
                p = p.substring(1);
            }
            boolean isDir = node.optBoolean("is_dir", false);
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("path", p.isEmpty() ? name : p + "/" + name);
            o.put("dir", isDir);
            if (!isDir) {
                o.put("size", node.optLong("size", 0));
                o.put("type", guessContentType(name));
            }
            o.put("mtime", "");
            arr.put(o);
        }
        return new JSONObject().put("ok", true).put("list", arr)
                .put("truncated", arr.length() >= cap).put("total", arr.length());
    }

    private static JSONObject scanSearch(JSONObject lib, String rel, String kw, int cap) throws Exception {
        String lower = kw.toLowerCase();
        JSONArray arr = new JSONArray();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        queue.add(rel == null ? "" : rel);
        long deadline = System.currentTimeMillis() + 6000;
        int visited = 0;
        boolean truncated = false;
        while (!queue.isEmpty()) {
            if (System.currentTimeMillis() > deadline || visited >= 300 || arr.length() >= cap) {
                truncated = !queue.isEmpty();
                break;
            }
            String cur = queue.poll();
            visited++;
            JSONObject page;
            try {
                page = browse(lib, cur);
            } catch (Exception e) {
                continue;
            }
            JSONArray dirs = page.optJSONArray("dirs");
            for (int i = 0; dirs != null && i < dirs.length(); i++) {
                JSONObject d = dirs.optJSONObject(i);
                if (d == null) continue;
                if (d.optString("name", "").toLowerCase().contains(lower) && arr.length() < cap) {
                    arr.put(new JSONObject(d.toString()));
                }
                String p = d.optString("path", "");
                if (p.split("/").length <= 6) queue.add(p);
            }
            JSONArray files = page.optJSONArray("files");
            for (int i = 0; files != null && i < files.length() && arr.length() < cap; i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                if (f.optString("name", "").toLowerCase().contains(lower)) {
                    arr.put(new JSONObject(f.toString()));
                }
            }
        }
        return new JSONObject().put("ok", true).put("list", arr)
                .put("truncated", truncated).put("total", arr.length());
    }

    /** 读 Alist 上的小文本（.strm / .m3u）：走上游 /d/ 流，最多 maxBytes。 */
    private static byte[] alistReadBytes(JSONObject lib, String rel, int maxBytes) throws Exception {
        String url = alistFileUrl(lib, rel);
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url).get();
        String token = alistToken(lib, false);
        if (!token.isEmpty()) rb.header("Authorization", token);
        try (okhttp3.Response resp = CLIENT.newBuilder()
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build().newCall(rb.build()).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("AList /d 失败(HTTP " + resp.code() + ")");
            }
            okhttp3.ResponseBody b = resp.body();
            if (b == null) return new byte[0];
            if (b.contentLength() > maxBytes) throw new IllegalArgumentException("文件过大（不是直链文件）");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            InputStream in = b.byteStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > maxBytes) throw new IllegalArgumentException("文件过大（不是直链文件）");
            }
            return bos.toByteArray();
        }
    }

    // ------------------------------------------------------------ URL 工具

    public static String joinUrl(String base, String rel) {
        String b = base.endsWith("/") ? base : base + "/";
        String r = rel.startsWith("/") ? rel.substring(1) : rel;
        // 逐段编码，保留分隔符；中文目录必须编码，否则请求行会被服务端拒绝
        StringBuilder sb = new StringBuilder(b);
        String[] segs = r.split("/", -1);
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) sb.append('/');
            String seg = segs[i];
            if (seg.isEmpty()) continue;
            try {
                sb.append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(seg);
            }
        }
        return sb.toString();
    }

    /**
     * 供外部做「测试连接」：确认认证与地址都对，顺便报出条目数。
     *
     * <p>#5：SMB/本地成功时一并返回**顶层目录**（`dirs`），弹框可直接进入浏览。
     *
     * <p>WebDAV 仍用 Depth:0（只验证认证与地址）：Depth:1 在超大目录上会把
     * 测试连接拖慢甚至超时，浏览目录由独立的 `action=browse` 负责。
     */
    public static JSONObject test(JSONObject lib) throws Exception {
        if (lib == null) throw new IllegalArgumentException("lib required");
        lib = fillSecrets(lib);
        String type = lib.optString("type", "webdav");
        JSONObject out = new JSONObject();
        if ("webdav".equals(type) || "http".equals(type) || type.isEmpty()) {
            String target = joinUrl(lib.optString("base", ""), lib.optString("root", "") + "/");
            String xml = propfind(lib, target, "0");
            List<Item> items = parseMultiStatus(xml);
            out.put("ok", true);
            out.put("entries", items.size());
            out.put("dirs", new JSONArray());
            return out;
        }
        JSONObject listed = browse(lib, "");
        JSONArray dirs = listed.optJSONArray("dirs");
        JSONArray files = listed.optJSONArray("files");
        out.put("ok", true);
        out.put("entries", (dirs == null ? 0 : dirs.length()) + (files == null ? 0 : files.length()));
        out.put("dirs", dirBrief(dirs));
        return out;
    }

    /** dirs → 弹框只需要 name/path（别的字段别带，省一次序列化）。 */
    private static JSONArray dirBrief(JSONArray dirs) throws Exception {
        JSONArray out = new JSONArray();
        if (dirs == null) return out;
        for (int i = 0; i < dirs.length(); i++) {
            JSONObject d = dirs.optJSONObject(i);
            if (d == null) continue;
            out.put(new JSONObject()
                    .put("name", d.optString("name", ""))
                    .put("path", d.optString("path", "")));
        }
        return out;
    }

    /** 目录 id → 展示用分类（首页用）。 */
    public static Map<String, String> topDirs(String libId) throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        JSONObject r = list(libId, "");
        JSONArray dirs = r.optJSONArray("dirs");
        for (int i = 0; i < dirs.length(); i++) {
            JSONObject d = dirs.optJSONObject(i);
            if (d != null) m.put(d.optString("path", ""), d.optString("name", ""));
        }
        return m;
    }
}
