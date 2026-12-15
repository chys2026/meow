package core;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.Authenticator;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 统一出站代理。
 *
 * <p>配置来自 {@code policy.json} 的 {@code proxy} 字段：
 * <pre>{"url":"socks5://127.0.0.1:7890","connectTimeoutMs":8000}</pre>
 * URL 支持 {@code http://} 与 {@code socks5://}（{@code socks://} 等价），可带
 * {@code user:pass@}。
 *
 * <p><b>为什么配置属于后端</b>：代理要管的是后端出站（源站/刮削/下载）。
 * TV local 的后端就是设备内网关（data 目录 {@code filesDir/gateway}），
 * TV remote 的后端在远端——所以"切换后端 = 切换代理"，不存在前端代理。
 *
 * <p><b>为什么局域网永远直连</b>：代理配错一次就会把 LanScan、投屏、
 * 本机网关探活全部吞掉，表现是"配完代理连后端都连不上"。
 *
 * <p><b>为什么 SOCKS 用 createUnresolved</b>：Java 默认先在本地解析域名再连代理，
 * 代理的解析优势就没了（DNS 污染照旧）。unresolved 才是 socks5h 语义。
 *
 * <p><b>为什么按 policy.json 的 mtime+size 做版本号</b>：设置页改完必须下一次
 * 请求就生效，不能要求重启；但每个请求都重新 parse 一遍 JSON 又没必要。
 */
public final class Outbound {

    private Outbound() {
    }

    /** 解析后的代理配置。 */
    public static final class Config {
        public static final Config DISABLED =
                new Config(false, "", false, "", 0, null, null, 8000);

        public final boolean enabled;
        /** 原始 URL，仅用于诊断与脱敏，不要直接进日志。 */
        public final String raw;
        public final boolean socks;
        public final String host;
        public final int port;
        public final String user;
        public final String pass;
        public final int connectTimeoutMs;

        private Config(boolean enabled, String raw, boolean socks, String host, int port,
                       String user, String pass, int connectTimeoutMs) {
            this.enabled = enabled;
            this.raw = raw;
            this.socks = socks;
            this.host = host;
            this.port = port;
            this.user = user;
            this.pass = pass;
            this.connectTimeoutMs = connectTimeoutMs;
        }
    }

    private static volatile Config cache;
    private static volatile long cacheVer = Long.MIN_VALUE;
    private static volatile Runnable listener;

    /**
     * 读当前代理配置。policy.json 变了会自动重读。
     */
    public static Config config() {
        long v = version();
        Config c = cache;
        if (c != null && v == cacheVer) return c;
        synchronized (Outbound.class) {
            if (cache != null && v == cacheVer) return cache;
            cache = load();
            cacheVer = v;
            return cache;
        }
    }

    public static boolean enabled() {
        return config().enabled;
    }

    /**
     * 目标 URL 该走哪个代理；返回 {@code null} 表示直连。
     *
     * <p>局域网、本机、代理自身地址永远直连——最后一条防的是"代理地址
     * 本身又被代理"的死循环。
     */
    public static Proxy proxyFor(String url) {
        Config c = config();
        if (!c.enabled) return null;
        String host = hostOf(url);
        if (host == null || host.isEmpty()) return null;
        String h = host.toLowerCase(Locale.ROOT);
        if (isLocal(h)) return null;
        if (h.equals(c.host.toLowerCase(Locale.ROOT))) return null;
        InetSocketAddress addr = InetSocketAddress.createUnresolved(c.host, c.port);
        return new Proxy(c.socks ? Proxy.Type.SOCKS : Proxy.Type.HTTP, addr);
    }

    /**
     * 这个 URL 实际会走哪条出口：{@code direct} / {@code http-proxy} / {@code socks5}。
     *
     * <p>只描述传输层，不包含 DoH（DoH 由调用方显式记为 {@code doh}）。
     */
    public static String via(String url) {
        Config c = config();
        String host = hostOf(url);
        if (!c.enabled || host == null || isLocal(host)
                || host.equalsIgnoreCase(c.host)) return "direct";
        return c.socks ? "socks5" : "http-proxy";
    }

    /**
     * 打开连接：按目标决定直连还是走代理。调用方按原类型强转即可。
     */
    public static URLConnection open(URL url) throws IOException {
        Proxy p = proxyFor(url.toString());
        trace(url.toString(), p == null ? "direct" : (p.type() == Proxy.Type.SOCKS ? "socks5" : "http-proxy"));
        return p == null ? url.openConnection() : url.openConnection(p);
    }

    /**
     * 记录一条出站 trace span（仅当当前请求带 traceId）。
     *
     * <p>只记"选了哪条出口"（direct / doh / http-proxy / socks5），
     * 不记 URL 原文；host 走已有的 meta 白名单。分片这类高频请求没有
     * traceId，不会被记录。
     */
    public static void trace(String url, String via) {
        if (Trace.currentTraceId().isEmpty()) return;
        try {
            org.json.JSONObject meta = new org.json.JSONObject().put("via", via);
            String host = hostOf(url);
            if (host != null && !host.isEmpty()) meta.put("host", host);
            Trace.span("net.outbound", null, true, null, 0, 0, meta.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 给 OkHttp 用的 ProxySelector。每次 select 都读最新配置，天然热生效。
     */
    public static ProxySelector selector() {
        return SELECTOR;
    }

    /**
     * 给 OkHttp 用的 407 认证器。SOCKS 的用户名密码不走这里（在 Socket 层，
     * 由 {@link #install()} 装的全局 Authenticator 处理）。
     */
    public static okhttp3.Authenticator okAuthenticator() {
        return (route, response) -> {
            Config c = config();
            if (!c.enabled || c.user == null) return null;
            if (response.request().header("Proxy-Authorization") != null) return null;
            String cred = okhttp3.Credentials.basic(c.user, c.pass == null ? "" : c.pass);
            return response.request().newBuilder()
                    .header("Proxy-Authorization", cred)
                    .build();
        };
    }

    /**
     * 装全局代理认证器。只对 {@code RequestorType.PROXY} 返回凭据，
     * 目标站点的 401 不受影响。
     *
     * <p>只在 JVM 后端调（{@code ApiServer.main}）；TV local 有它自己的
     * {@code OkProxySelector} 认证链，不要覆盖。
     */
    public static void install() {
        try {
            Authenticator.setDefault(new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    if (getRequestorType() != RequestorType.PROXY) return null;
                    Config c = config();
                    if (!c.enabled || c.user == null) return null;
                    return new PasswordAuthentication(c.user,
                            c.pass == null ? new char[0] : c.pass.toCharArray());
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 给子进程（ffmpeg / curl / 外部运行时）注入代理环境变量。
     *
     * <p>Java 自身不读这些变量（走 {@link #open} / OkHttp selector），但
     * ffmpeg 的 http 协议、Node/Python 运行时都按环境变量走系统代理。
     * 不注入的话「设置页配了代理，转码/JS 源仍然直连」。
     *
     * <p>SOCKS 统一写 {@code socks5h://}（域名交给代理解析）；HTTP(S)_PROXY
     * 只在 HTTP 代理时设置——不少库看到 socks 方案会直接报错。
     */
    public static void applyEnv(ProcessBuilder pb) {
        if (pb == null) return;
        Config c = config();
        if (!c.enabled) return;
        try {
            java.util.Map<String, String> env = pb.environment();
            String all = c.socks
                    ? "socks5h://" + c.host + ":" + c.port
                    : c.raw;
            env.put("ALL_PROXY", all);
            env.put("all_proxy", all);
            if (!c.socks) {
                env.put("HTTP_PROXY", c.raw);
                env.put("HTTPS_PROXY", c.raw);
                env.put("http_proxy", c.raw);
                env.put("https_proxy", c.raw);
            }
            String no = "localhost,127.0.0.1,::1,10.0.0.0/8,192.168.0.0/16,172.16.0.0/12,.local,.lan";
            env.put("NO_PROXY", no);
            env.put("no_proxy", no);
        } catch (Throwable ignored) {
            // 子进程环境拿不到时不能拖垮主流程
        }
    }

    /**
     * 代理 URL 的展示用脱敏：密码替换为 {@code ***}。
     *
     * <p>只用于 GET /api/policy 回给前端；真正连接永远用原始 URL。
     */
    public static String maskUrl(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            URI u = new URI(raw);
            String info = u.getUserInfo();
            if (info == null || info.isEmpty()) return raw;
            int i = info.indexOf(':');
            if (i < 0) return raw;
            return raw.replace(info + "@", info.substring(0, i) + ":***@");
        } catch (Throwable t) {
            return raw;
        }
    }

    /** 代理 URL 是否带密码（供前端提示"修改时需重填"）。 */
    public static boolean hasPassword(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        try {
            String info = new URI(raw).getUserInfo();
            return info != null && info.indexOf(':') >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 容器/子进程是否已通过环境变量配置了代理。
     *
     * <p>Java 自身用 policy.proxy；drpy/pyrt 等独立容器读不到 policy，
     * 只能靠 compose/.env 注入。`/api/health` 用它给设置页提示。
     */
    public static boolean envConfigured() {
        for (String k : new String[]{"HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
                "http_proxy", "https_proxy", "all_proxy"}) {
            try {
                String v = System.getenv(k);
                if (v != null && !v.trim().isEmpty()) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * 代理密码脱敏。日志、trace、诊断包都必须过它。
     */
    public static String scrub(String text) {
        if (text == null) return null;
        Config c = config();
        if (!c.enabled || c.pass == null || c.pass.isEmpty()) return text;
        return text.replace(c.pass, "***");
    }

    /**
     * policy 变更钩子：清缓存并通知平台侧（TV local 用它重注入 OkProxySelector）。
     * JVM 端没人注册，等于零开销。
     */
    public static void setListener(Runnable r) {
        listener = r;
    }

    public static void notifyChanged() {
        cacheVer = Long.MIN_VALUE;
        Runnable r = listener;
        if (r != null) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ 内部

    private static final ProxySelector SELECTOR = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            Proxy p = proxyFor(uri == null ? "" : uri.toString());
            return p == null ? Collections.singletonList(Proxy.NO_PROXY)
                    : Collections.singletonList(p);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            // 失败由调用方归因；这里不重试、不降级。
        }
    };

    private static long version() {
        try {
            File f = DataPaths.file("policy.json");
            if (!f.exists()) return 0L;
            return f.lastModified() * 31L + f.length();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static Config load() {
        try {
            String raw = DataPaths.read("policy.json");
            if (raw == null || raw.trim().isEmpty()) return Config.DISABLED;
            JSONObject p = new JSONObject(raw);
            JSONObject o = p.optJSONObject("proxy");
            if (o == null) return Config.DISABLED;
            String url = o.optString("url", "").trim();
            if (url.isEmpty()) return Config.DISABLED;
            return parse(url, o.optInt("connectTimeoutMs", 8000));
        } catch (Throwable t) {
            return Config.DISABLED;
        }
    }

    private static Config parse(String raw, int timeoutMs) {
        try {
            URI u = new URI(raw);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            boolean socks = scheme.startsWith("socks");
            if (!socks && !"http".equals(scheme)) return Config.DISABLED;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return Config.DISABLED;
            int port = u.getPort() > 0 ? u.getPort() : (socks ? 1080 : 8080);
            String user = null;
            String pass = null;
            String info = u.getUserInfo();
            if (info != null && !info.isEmpty()) {
                int i = info.indexOf(':');
                if (i >= 0) {
                    user = info.substring(0, i);
                    pass = info.substring(i + 1);
                } else {
                    user = info;
                }
            }
            return new Config(true, raw, socks, host, port, user, pass,
                    Math.max(1000, timeoutMs));
        } catch (Throwable t) {
            return Config.DISABLED;
        }
    }

    private static String hostOf(String url) {
        try {
            return new URI(url).getHost();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 局域网/本机判定。硬白名单，任何配置都不能改。
     *
     * <p>本机网关没有动态读路由表：能配代理的用户，网关绝大多数落在
     * 192.168/10/172.16-31 三个私网段里；漏掉的公网网关本来也不该直连。
     */
    public static boolean isLocal(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost") || h.equals("::1") || h.equals("0.0.0.0")) return true;
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")
                || h.startsWith("169.254.")) return true;
        if (h.startsWith("172.")) {
            int dot = h.indexOf('.', 4);
            if (dot > 4) {
                try {
                    int second = Integer.parseInt(h.substring(4, dot));
                    if (second >= 16 && second <= 31) return true;
                } catch (Throwable ignored) {
                }
            }
        }
        return h.endsWith(".local") || h.endsWith(".lan");
    }

    /**
     * 当前出站策略的画像（诊断中心 `/api/net` 用）。
     *
     * <p><b>为什么不直接把 policy.proxy 回给前端</b>：前端看到的是"用户填了什么"，
     * 而排障要看"实际生效成什么"——URL 写错 scheme、端口回落、密码丢了，
     * 这些只有解析后的 Config 知道。诊断页曾经因为把"填了代理"当成"代理生效"，
     * 在 SOCKS 端口填错的情况下给出"一切正常"的结论。
     *
     * <p>不含任何凭据：只回 host/port/有没有认证。
     */
    public static org.json.JSONObject describe() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            Config c = config();
            o.put("enabled", c.enabled);
            o.put("lanDirect", true);
            o.put("envProxy", envConfigured());
            if (c.enabled) {
                o.put("scheme", c.socks ? "socks5" : "http");
                o.put("host", c.host);
                o.put("port", c.port);
                o.put("auth", c.user != null && !c.user.isEmpty());
                o.put("connectTimeoutMs", c.connectTimeoutMs);
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    /**
     * 真出一次网，回答"现在这条出口到底通不通"。
     *
     * <p>为什么必须真连：代理配置语法正确、端口也能连上，但代理本身没有出网
     * 权限（订阅过期/认证失效）时，静态检查全绿而业务全红。诊断页给用户的
     * 结论如果基于静态配置，就会把他引向错误的方向。
     *
     * <p>默认目标用 gstatic 的 204，因为它几乎不被墙、响应体为空、且任何
     * 代理都能过；也可以用 {@code ?url=} 换成用户自己的站点。
     *
     * @return {url, via, ok, status, ms, error}
     */
    public static org.json.JSONObject egressTest(String url) {
        String target = url == null || url.trim().isEmpty()
                ? "https://www.gstatic.com/generate_204" : url.trim();
        org.json.JSONObject o = new org.json.JSONObject();
        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            o.put("url", target);
            o.put("via", via(target));
            URLConnection raw = open(new URL(target));
            if (!(raw instanceof HttpURLConnection)) throw new IOException("not http");
            c = (HttpURLConnection) raw;
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "meow-player/0.1");
            int code = c.getResponseCode();
            o.put("status", code);
            o.put("ok", code > 0 && code < 400);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            try {
                o.put("ok", false);
                o.put("error", e.getClass().getSimpleName() + (msg.isEmpty() ? "" : ": " + scrub(msg)));
            } catch (Throwable ignored) {
            }
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
            try {
                o.put("ms", System.currentTimeMillis() - t0);
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    /**
     * 给连接设置代理连接超时。{@link HttpURLConnection} 的 connectTimeout
     * 就是"到代理"的超时；直连时是到目标的超时。
     */
    public static void applyTimeout(HttpURLConnection c) {
        Config cfg = config();
        if (cfg.enabled) c.setConnectTimeout(cfg.connectTimeoutMs);
    }
}
