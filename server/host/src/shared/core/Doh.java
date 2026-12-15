package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DoH（DNS over HTTPS）解析，供**所有需要出网的模块**共用。
 *
 * <p><b>为什么必须抽出来</b>：这台机器踩过一次真实故障——NAS 的网络配置里
 * DNS 被写死成一个已经失效的地址（`/etc/resolv.conf` 只有那一条 nameserver），
 * 于是容器内**任何域名都解析不了**。表现是两处同时坏：
 * <ul>
 *   <li>{@code /api/proxy/image} 对豆瓣图床返回 403 {@code url not allowed}
 *       —— 那是 {@link UrlSafety} 解析不出 IP 时的拒绝，不是图床拒绝；</li>
 *   <li>刮削全部失败，且看起来像"豆瓣限流"。</li>
 * </ul>
 * 而同一时刻 {@code /api/dns/resolve?host=img3.doubanio.com} 用 DoH 能正常
 * 拿到 IP。也就是说：**能出网，只是系统 DNS 坏了**。
 *
 * <p>所以 DoH 不能只给视频代理那一条路用。{@link UrlSafety} 的安全判定、
 * {@link Scrape} 的抓取、以及 {@code /api/proxy/*} 都走这里，
 * 由 {@code policy.safeDns} 统一开关。
 *
 * <p>provider 支持内置名（ali/dnspub/360/google/cloudflare）或直接给完整 URL。
 */
public final class Doh {

    private Doh() {
    }

    private static final Map<String, String> PROVIDERS = new java.util.LinkedHashMap<>();

    static {
        PROVIDERS.put("ali", "https://223.5.5.5/resolve");
        PROVIDERS.put("dnspub", "https://doh.pub/dns-query");
        PROVIDERS.put("360", "https://doh.360.cn/resolve");
        PROVIDERS.put("google", "https://dns.google/resolve");
        PROVIDERS.put("cloudflare", "https://cloudflare-dns.com/dns-query");
    }

    /** 内置 provider 表（供 /api/dns/resolve 与诊断展示）。 */
    public static Map<String, String> providers() {
        return PROVIDERS;
    }

    /** 缓存：`provider|host` → {ip, 记录时间}。TTL 5 分钟。 */
    private static final Map<String, Object[]> CACHE = new ConcurrentHashMap<>();
    private static final long TTL_MS = 300_000L;

    /** 解析失败后短时间内不要反复打 DoH（DNS 坏时每次都要 6 秒超时）。 */
    private static final Map<String, Long> FAIL_UNTIL = new ConcurrentHashMap<>();
    private static final long FAIL_BACKOFF_MS = 15_000L;

    /** provider 级熔断：某个 provider 整体不可达时，{@link #DOWN_UNTIL} 之前跳过它。 */
    private static final Map<String, Long> DOWN_UNTIL = new ConcurrentHashMap<>();
    private static final long DOWN_BACKOFF_MS = 120_000L;

    /** "检测到 fake-ip" 的告警去重：同一 host 只打一次，别把日志刷满。 */
    private static final java.util.Set<String> FAKE_PASSTHROUGH_WARNED =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * 降级顺序。
     *
     * <p><b>为什么必须有多 provider 降级</b>：实测这台 NAS 上 `doh.pub`
     * 整个不可达（`wget` 直接失败），而同一时刻 `223.5.5.5` / `doh.360.cn` /
     * `dns.google` 都正常。用户 policy 里配的正是 `dnspub`，于是"有 DoH"这件事
     * 只在纸面上成立——系统 DNS 坏了 + 配的那个 DoH 也不通 = 全线失败。
     * 所以配的那个只当**首选**，不通就按这个顺序换。
     */
    private static final String[] FALLBACK_ORDER = {"ali", "360", "dnspub", "google", "cloudflare"};

    /**
     * 解析 A 记录（带 provider 降级）。
     *
     * @return IP；所有 provider 都失败返回 null（调用方按"不可达"处理）
     */
    public static String resolve(String host, String provider) {
        if (host == null || host.isEmpty()) return null;
        String prov = provider == null || provider.isEmpty() ? "ali" : provider;
        String key = prov + "|" + host;
        long now = System.currentTimeMillis();
        Object[] hit = CACHE.get(key);
        if (hit != null && now - (Long) hit[1] < TTL_MS) return (String) hit[0];
        Long failAt = FAIL_UNTIL.get(key);
        if (failAt != null && now < failAt) return null;

        // 总预算与 resolveAll 一致：DoH 是兜底，不能让一次解析吃掉 30 秒
        long deadline = now + (mobile() ? 2500L : 5000L);
        for (String p : chain(prov)) {
            Long down = DOWN_UNTIL.get(p);
            if (down != null && now < down) continue;
            long left = deadline - System.currentTimeMillis();
            if (left < 300L) break;
            try {
                String ip = query(host, p, (int) Math.min(timeoutMs(), left));
                if (ip != null && !ip.isEmpty()) {
                    CACHE.put(key, new Object[]{ip, now});
                    FAIL_UNTIL.remove(key);
                    return ip;
                }
                // 拿到空结果：可能是"真没有这条记录"，也可能是 provider 静默失败。
                // 打一下熔断，换下一个 provider 再试一次。
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            } catch (Exception e) {
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            }
        }
        FAIL_UNTIL.put(key, now + FAIL_BACKOFF_MS);
        return null;
    }

    /** 首选 provider 打头，其余按 FALLBACK_ORDER 补齐（去重）。 */
    private static java.util.List<String> chain(String preferred) {
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add(preferred);
        /*
         * 移动端不铺满整条降级链（一次解析只有 2.5s 预算，5 家 × 超时会拖到
         * 十几秒，起播前用户盯着转圈），但**必须**留一个"纯 IP"兜底：
         * doh.pub / dns.google 这些要先解析 DoH 域名，系统 DNS 一挂就全废；
         * 而 ali 是 https://223.5.5.5/resolve，不依赖任何域名解析。
         * 2026-12-15 真机取证：系统 DNS 抽风 25s+ 时，正是这条兜底能通。
         */
        if (mobile()) {
            if (!"ali".equals(preferred)) out.add("ali");
            return out;
        }
        for (String p : FALLBACK_ORDER) {
            if (!out.contains(p)) out.add(p);
        }
        return out;
    }

    /** 是不是移动端（iOS 的 OpenJDK 移植把 os.name 设成 "iOS"）。 */
    public static boolean mobile() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        return os.contains("ios") || os.contains("android");
    }

    /** DoH 单次往返的超时：移动端 2s，桌面/NAS 6s。 */
    public static int timeoutMs() {
        return mobile() ? 2000 : 6000;
    }

    /**
     * 当前 DoH 策略的画像（诊断中心「网络」页签 + `/api/net`）。
     *
     * <p>把"移动端只试一家 / 桌面链式降级"这个差异显式暴露出去，否则
     * 用户在手机上看到"只测了一家"会以为是实现漏了。
     */
    public static JSONObject describe(String preferred) {
        JSONObject o = new JSONObject();
        String prov = preferred == null || preferred.isEmpty() ? "dnspub" : preferred;
        try {
            o.put("provider", prov);
            o.put("mobile", mobile());
            o.put("timeoutMs", timeoutMs());
            o.put("chain", new JSONArray(chain(prov)));
            java.util.List<String> langs = new java.util.ArrayList<>(PROVIDERS.keySet());
            java.util.Collections.sort(langs);
            o.put("providers", new JSONArray(langs));
            // DoH 自己也要出网：配了代理时它跟着代理走（见 fetch），这里给前端一句准话
            o.put("via", Outbound.via(PROVIDERS.getOrDefault(prov, PROVIDERS.get("ali"))));
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 解析出**全部** A 记录，按顺序返回（去重）。
     *
     * <p><b>为什么调用方需要「全部」而不是「第一个」</b>：实测踩过——
     * {@code img3.doubanio.com}（阿里 CDN）一次返回 16 个 IP，而某台 NAS 到
     * 其中一部分 IP 的连接会超时（实测 10–26 秒才失败），到另一部分 0.2 秒就通。
     * 只取第一个 IP 时，只要那一个不通，整面海报墙就是裂的——而同一时刻
     * 从别的机器直连这些 URL 全都正常，看起来像"豆瓣挂了"，极难定位。
     *
     * <p>调用方应逐个尝试，第一个连不通就换下一个。
     */
    public static java.util.List<String> candidates(String host, String provider) {
        return new java.util.ArrayList<>(resolveAll(host, provider));
    }

    /**
     * 解析多个 A 记录（安全判定要看**每一个**地址，不能只抽第一个：
     * 一个域名同时返回公网与内网 IP 时，只看第一个会漏掉内网那个）。
     */
    public static java.util.List<String> resolveAll(String host, String provider) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (host == null || host.isEmpty()) return out;
        String prov = provider == null || provider.isEmpty() ? "ali" : provider;
        String key = "all|" + prov + "|" + host;
        long now = System.currentTimeMillis();
        Object[] hit = CACHE.get(key);
        if (hit != null && now - (Long) hit[1] < TTL_MS) {
            @SuppressWarnings("unchecked")
            java.util.List<String> cached = (java.util.List<String>) hit[0];
            return cached;
        }
        Long failAt = FAIL_UNTIL.get(key);
        if (failAt != null && now < failAt) return out;

        /*
         * ★ 2026-12-15：给整条链一个总预算，而不是"每家各给 6 秒"。
         *
         * 原来桌面端 5 家依次超时 = 最坏 30 秒挂在一次解析上。DoH 只是
         * "系统 DNS 失败后的兜底"，让播放/搜索等 30 秒是不可接受的：
         * 用户看到的是点了没反应，而不是"DNS 有问题"。
         *
         * 预算内按 chain 顺序试，超了就退出、由调用方退回系统解析。
         * 单次尝试的 timeout 取 min(单家超时, 剩余预算)，避免最后一家
         * 吃掉全部余额后超时。
         */
        long deadline = now + (mobile() ? 2500L : 5000L);
        for (String p : chain(prov)) {
            Long down = DOWN_UNTIL.get(p);
            if (down != null && now < down) continue;
            long left = deadline - System.currentTimeMillis();
            if (left < 300L) break;
            try {
                JSONObject o = fetch(host, p, (int) Math.min(timeoutMs(), left));
                JSONArray ans = o == null ? null : o.optJSONArray("Answer");
                java.util.List<String> got = new java.util.ArrayList<>();
                if (ans != null) {
                    for (int i = 0; i < ans.length(); i++) {
                        JSONObject a = ans.optJSONObject(i);
                        if (a == null) continue;
                        if (a.optInt("type") == 1) {
                            String ip = a.optString("data", "");
                            if (!ip.isEmpty()) got.add(ip);
                        }
                    }
                }
                if (!got.isEmpty()) {
                    CACHE.put(key, new Object[]{got, now});
                    FAIL_UNTIL.remove(key);
                    return got;
                }
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            } catch (Exception e) {
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            }
        }
        FAIL_UNTIL.put(key, now + FAIL_BACKOFF_MS);
        return out;
    }

    private static String query(String host, String provider) throws Exception {
        return query(host, provider, timeoutMs());
    }

    private static String query(String host, String provider, int timeout) throws Exception {
        JSONObject o = fetch(host, provider, timeout);
        JSONArray ans = o == null ? null : o.optJSONArray("Answer");
        if (ans == null) return null;
        for (int i = 0; i < ans.length(); i++) {
            JSONObject a = ans.optJSONObject(i);
            if (a == null) continue;
            if (a.optInt("type") == 1) {
                String ip = a.optString("data", "");
                if (!ip.isEmpty()) return ip;
            }
        }
        return null;
    }

    private static JSONObject fetch(String host, String provider) throws Exception {
        return fetch(host, provider, timeoutMs());
    }

    /** 带本次尝试超时的查询：总预算（见 resolveAll）不够时由调用方压低。 */
    private static JSONObject fetch(String host, String provider, int timeout) throws Exception {
        String base = provider.startsWith("http") ? provider : PROVIDERS.getOrDefault(provider, PROVIDERS.get("ali"));
        String url = base + (base.contains("?") ? "&" : "?") + "name="
                + URLEncoder.encode(host, "UTF-8") + "&type=A";
        /*
         * ★ 2026-12-15：DoH 自己也要跟随应用内代理。
         *
         * 原来这里是裸 `new URL(url).openConnection()` —— 直连。后果是：
         * 用户配了 SOCKS5/HTTP 代理（尤其代理是唯一出网手段时），业务请求走
         * 代理能通，DoH 却永远超时，于是"系统 DNS 挂了 → DoH 兜底"这条路
         * 在代理环境下等于不存在，诊断页也会误报"全都不通"。
         *
         * 走 Outbound.open 后与搜索/刮削/下载同一条出口，行为可解释；
         * 局域网/本机目标 Outbound 内部会直连，不受影响。
         */
        HttpURLConnection c = (HttpURLConnection) Outbound.open(new URL(url));
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestProperty("Accept", "application/dns-json");
        c.setRequestProperty("User-Agent", "meow-player/0.1");
        if (c.getResponseCode() >= 400) {
            c.disconnect();
            return null;
        }
        InputStream in = c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        in.close();
        c.disconnect();
        return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    /**
     * 查系统 DNS 的专用线程池。
     *
     * <p>每来一个域名就 new 一个 Executor 太重（spider 一次首页要几十个连接），
     * 这里放两个守护线程轮着跑：查询本身在 {@code getAllByName} 里阻塞，
     * 超时后我们把 future 丢掉、线程继续阻塞到系统自己返回为止，容量小了会堵。
     */
    private static final java.util.concurrent.ExecutorService DNS_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4, new java.util.concurrent.ThreadFactory() {
                private int n;

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "dns-system-" + (++n));
                    t.setDaemon(true);
                    return t;
                }
            });

    /** 系统 DNS 熔断窗口的到期时间戳（0 = 没触发过）。 */
    private static volatile long sysDnsDownUntil;
    private static final long SYS_DNS_COOLDOWN_MS = 30_000L;

    /**
     * 系统 DNS 查询，但**套了超时预算**。
     *
     * <p>实测（2026-12-15 iOS 端）：{@code InetAddress.getAllByName} 一旦碰到半死的
     * 网络，能挂 25~30 秒才抛 {@code UnknownHostException}。这条调用在
     * {@link #resolveWithFallback} 的首位，等于把整条兜底链路一起拖死 —— 上层看到的
     * 是"导入超时 / 站点全空 / 二维码一直加载"，而不是"DNS 慢"。所以放到独立线程里、
     * 按预算收口。
     */
    private static InetAddress[] systemLookup(String host) throws Exception {
        final String h = host;
        /*
         * 熔断：系统 DNS 刚超时过就先别试它。
         *
         * <p>为什么要有：`getAllByName` 的阻塞是**不可中断**的（cancel(true) 只
         * 打断等待，线程还在里面耗着），池子只有 4 个线程。网络半死时 spider 一次
         * 首页要几十个域名，前 4 个各占 2.5s~25s，后面的全排队 → 每个域名都等到
         * 预算上限才失败，用户看到的是"所有源同时解析失败"。熔断后这段时间直接
         * 走 DoH（纯 IP 那家不依赖系统 DNS），等 30s 后再给系统 DNS 一次机会。
         */
        if (sysDnsDown()) {
            throw new java.net.UnknownHostException(h + "（系统 DNS 刚超时，改走 DoH）");
        }
        long budget = mobile() ? 2500L : 5000L;
        java.util.concurrent.Future<InetAddress[]> f =
                DNS_POOL.submit(new java.util.concurrent.Callable<InetAddress[]>() {
                    @Override
                    public InetAddress[] call() throws Exception {
                        return InetAddress.getAllByName(h);
                    }
                });
        try {
            return f.get(budget, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            f.cancel(true);
            sysDnsDownUntil = System.currentTimeMillis() + SYS_DNS_COOLDOWN_MS;
            LogBuffer.warn("dns", "系统 DNS 超过 " + budget + "ms，接下来 "
                    + (SYS_DNS_COOLDOWN_MS / 1000) + "s 直接走 DoH：" + h);
            throw new java.net.UnknownHostException(h + "（系统 DNS 超过 " + budget + "ms）");
        }
    }

    /** 系统 DNS 熔断窗口：命中时跳过系统解析，直接 DoH。 */
    private static boolean sysDnsDown() {
        long until = sysDnsDownUntil;
        return until > 0 && System.currentTimeMillis() < until;
    }

    /**
     * 系统 DNS 解析失败时，退到 DoH 再试一次。
     *
     * <p>顺序刻意是「系统 DNS 优先」：正常机器上系统 DNS 更快、且走了本地缓存，
     * 只有它挂了（解析不出 / 抛异常）才值得多花一次 DoH 往返。
     * 反过来优先 DoH 会让每台好机器都多付一次 HTTPS 开销。
     *
     * @return 地址数组；两次都失败时返回空数组（**不抛**，由调用方决定怎么拒绝）
     */
    public static InetAddress[] resolveWithFallback(String host, String provider) {
        try {
            InetAddress[] got = systemLookup(host);
            if (got != null && got.length > 0) {
                /*
                 * ★ 2026-12-15：解析到 fake-ip（198.18/15）就**直接信任，不问 DoH**。
                 *
                 * 原来这里会拿 fake-ip 当"不可信"，强制用 DoH 复核，复核不到就
                 * 当成解析失败 —— 在 iOS + Clash/Surge TUN 的环境里，DoH 一个
                 * provider 都连不上，于是"能播的地址"被判不可达，网页播放页 403、
                 * 原生播放器却能播（原生走系统网络栈，映射原样保留）。
                 *
                 * fake-ip 只有一种含义：这台机器在隧道里，域名是隧道自己分配的。
                 * 它在隧道内有完整语义（连接 = 把包交给 TUN），问 DoH 既拿不到真值，
                 * 也不该用它去覆盖系统答案。代价还很高：每家 2s，链式最多十几秒。
                 */
                if (isFakeIp(got)) {
                    if (FAKE_PASSTHROUGH_WARNED.add(host)) {
                        LogBuffer.warn("dns", "检测到 TUN fake-ip，直接使用系统解析：" + host);
                    }
                    return got;
                }
                return got;
            }
        } catch (Exception ignored) {
            /* 系统 DNS 挂了，落到 DoH */
        }
        java.util.List<String> ips = resolveAll(host, provider);
        /*
         * 系统解析空、DoH 也空：返回空数组（调用方按"不可达"处理）。
         *
         * 注意这里**不再**有"退回系统 fake-ip"的分支：fake-ip 在上面就返回了。
         * 走到这里说明系统是真的一句话都没给（DNS 坏了），退无可退。
         */
        if (ips.isEmpty()) return new InetAddress[0];
        java.util.List<InetAddress> out = new java.util.ArrayList<>();
        for (String ip : ips) {
            try {
                // 用 getByAddress 而不是 getByName：后者会再走一次系统 DNS
                byte[] raw = ipToBytes(ip);
                if (raw != null) out.add(InetAddress.getByAddress(host, raw));
            } catch (Exception ignored) {
            }
        }
        return out.toArray(new InetAddress[0]);
    }

    /**
     * 网络自检用的单域名探针（诊断中心「网络」页签）。
     *
     * <p>与 {@link #resolveWithFallback} 的区别：那个是**生产路径**，命中 fake-ip
     * 就直接返回、不问 DoH；这里是为了让用户看清"这台机器到底走哪条路"，所以
     * 系统解析与 DoH 各测一次（DoH 只在系统没结果时才真的去打，避免自检本身
     * 就要等十几秒）。返回：
     * <pre>
     * {host, provider, system:[ip...], systemMs, fakeIp, doh, dohMs, trusted}
     * </pre>
     * {@code trusted} ∈ system / system-fake-ip / doh / none。
     */
    public static JSONObject probe(String host, String provider) throws org.json.JSONException {
        JSONObject o = new JSONObject();
        o.put("host", host);
        o.put("provider", provider == null || provider.isEmpty() ? "ali" : provider);
        java.util.List<String> system = new java.util.ArrayList<>();
        long t0 = System.currentTimeMillis();
        try {
            InetAddress[] got = systemLookup(host);
            long t1 = System.currentTimeMillis();
            for (InetAddress a : got) {
                if (a != null && a.getHostAddress() != null) system.add(a.getHostAddress());
            }
            o.put("systemMs", t1 - t0);
        } catch (Exception e) {
            o.put("systemMs", System.currentTimeMillis() - t0);
            o.put("systemError", e.getClass().getSimpleName());
        }
        boolean fake = false;
        for (String ip : system) {
            try {
                if (isFakeIp(new InetAddress[]{InetAddress.getByName(ip)})) {
                    fake = true;
                    break;
                }
            } catch (Exception ignored) {
            }
        }
        /*
         * ★ 必须显式装进 JSONArray（2026-12-15 实测）。
         *   直接 put(List) 在本仓库这份 org.json 里会被序列化成字符串
         *   `"[198.18.0.104]"`，前端按数组调 .join() 直接抛异常、诊断页整页空白。
         */
        JSONArray sysArr = new JSONArray();
        for (String ip : system) sysArr.put(ip);
        o.put("system", sysArr);
        o.put("fakeIp", fake);
        if (fake) {
            o.put("doh", "");
            o.put("dohMs", 0);
            o.put("trusted", "system-fake-ip");
            return o;
        }
        if (!system.isEmpty()) {
            o.put("doh", "");
            o.put("dohMs", 0);
            o.put("trusted", "system");
            return o;
        }
        long t2 = System.currentTimeMillis();
        String ip = null;
        String err = "";
        try {
            ip = resolve(host, provider);
        } catch (Exception e) {
            err = e.getClass().getSimpleName();
        }
        o.put("dohMs", System.currentTimeMillis() - t2);
        o.put("doh", ip == null ? "" : ip);
        if (!err.isEmpty()) o.put("dohError", err);
        o.put("trusted", ip != null && !ip.isEmpty() ? "doh" : "none");
        return o;
    }

    /** TUN 代理的 fake-ip 段（198.18.0.0/15）。 */
    private static boolean isFakeIp(InetAddress[] addrs) {
        for (InetAddress a : addrs) {
            byte[] b = a.getAddress();
            if (b.length == 4 && (b[0] & 0xff) == 198 && ((b[1] & 0xff) == 18 || (b[1] & 0xff) == 19)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] ipToBytes(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return null; // 只处理 IPv4；IPv6 交给系统 DNS
        byte[] b = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                b[i] = (byte) v;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return b;
    }
}
