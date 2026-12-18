package routes;

import platform.HttpExchange;

import org.json.JSONArray;
import org.json.JSONObject;

import core.LogBuffer;
import core.MetricStore;
import core.Trace;
import core.TraceStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 链路 / 指标 / 诊断包路由。
 *
 * <p><b>为什么单独一个模块</b>：这三个端点都围绕"事后取证"，与业务域零耦合；
 * 放进主类会让 8000 行之外再多 300 行，且没法独立测。
 *
 * <p><b>路径必须先于站点分派</b>：`/api/trace` 之类若不写进显式段，会被
 * `/api/{site}/{action}` 当成站点名去加载类（AGENTS §4.3）。调用方负责把
 * 本类的 handle 放在分派之前。
 */
public final class TraceRoutes {

    /** 诊断包里的健康/站点快照由主类注入，避免 routes 反向依赖 ApiServer。 */
    public interface ContextProvider {
        JSONObject collect();
    }

    private static volatile ContextProvider contextProvider;

    /**
     * 客户端在下载诊断包前 POST 上来的现场（客户端日志/netFail/原生崩溃）。
     * 只保留最近一份；随包写入 client.json，超过 10 分钟不采用。
     */
    private static volatile String CLIENT_BUNDLE_JSON = "";
    private static volatile long CLIENT_BUNDLE_AT = 0L;
    private static final int CLIENT_BUNDLE_MAX = 512 * 1024;

    /** 单 IP 上报限流：60 次/分钟；链路是"失败才常报"，这个额度够用。 */
    private static final Map<String, long[]> UPLOAD_WINDOW = new HashMap<>();
    private static final int UPLOAD_MAX = 60;
    private static final long UPLOAD_WINDOW_MS = 60_000L;

    private TraceRoutes() {
    }

    public static void setContextProvider(ContextProvider p) {
        contextProvider = p;
    }

    public static void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            Api.cors(ex);
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        try {
            if (path.equals("/api/trace/ingest")) {
                handleIngest(ex);
                return;
            }
            if (path.equals("/api/metrics")) {
                handleMetrics(ex);
                return;
            }
            if (path.equals("/api/diagnostics/bundle")) {
                handleBundle(ex);
                return;
            }
            if (path.equals("/api/diagnostics/client")) {
                handleClientBundle(ex);
                return;
            }
            handleTrace(ex);
        } catch (Throwable t) {
            // 取证端点自己绝不能 500 空 body —— 那会让"看链路"变成第二个问题
            try {
                Api.sendError(ex, 500, "读取链路失败：" + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- /api/trace

    private static void handleTrace(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            Api.sendError(ex, 405, "只支持 GET");
            return;
        }
        Map<String, String> q = Api.query(ex);
        String id = Api.trimToEmpty(q.get("id"));
        long since = parseLong(q.get("since"), 0);
        String stage = Api.trimToEmpty(q.get("stage"));
        String scene = Api.trimToEmpty(q.get("scene"));
        Boolean ok = null;
        if ("1".equals(Api.trimToEmpty(q.get("ok")))) ok = Boolean.TRUE;
        else if ("0".equals(Api.trimToEmpty(q.get("ok")))) ok = Boolean.FALSE;
        int limit = (int) parseLong(q.get("limit"), 50);

        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("stats", TraceStore.stats());
            if (!id.isEmpty()) {
                JSONObject one = TraceStore.get(id);
                if (one == null) {
                    out.put("trace", JSONObject.NULL);
                    out.put("items", new JSONArray());
                } else {
                    String detail = Api.trimToEmpty(q.get("detail"));
                    out.put("trace", "full".equals(detail) ? one : TraceStore.summarize(one));
                    out.put("items", new JSONArray());
                }
            } else {
                out.put("items", TraceStore.query("", since, stage, ok, scene, limit));
                if ("1".equals(Api.trimToEmpty(q.get("file")))) {
                    int lines = (int) parseLong(q.get("lines"), 100);
                    out.put("fileItems", TraceStore.fileTail(lines));
                }
            }
            out.put("metrics", MetricStore.snapshot());
            Api.sendJson(ex, 200, out.toString());
        } catch (Exception e) {
            Api.sendError(ex, 500, "序列化链路失败：" + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- ingest

    private static void handleIngest(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            Api.sendError(ex, 405, "只支持 POST");
            return;
        }
        String ip = clientIp(ex);
        if (rateLimited(ip)) {
            Api.sendError(ex, 429, "链路上报过于频繁");
            return;
        }
        int declared = 0;
        try {
            declared = Integer.parseInt(
                    String.valueOf(ex.getRequestHeaders().getFirst("Content-Length")));
        } catch (Exception ignored) {
        }
        if (declared > 64 * 1024) {
            Api.sendError(ex, 413, "链路过大（上限 64KB）");
            return;
        }
        JSONObject in;
        try {
            String body = Api.read(ex.getRequestBody());
            if (body == null || body.trim().isEmpty()) {
                Api.sendError(ex, 400, "空 body");
                return;
            }
            in = new JSONObject(body);
        } catch (Exception e) {
            Api.sendError(ex, 400, "不是合法 JSON");
            return;
        }
        JSONObject saved = TraceStore.ingest(in);
        if (saved == null) {
            Api.sendError(ex, 400, "缺少 traceId/spans 或格式不合法");
            return;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("traceId", saved.optString("traceId"));
            Api.sendJson(ex, 200, out.toString());
        } catch (Exception e) {
            Api.sendError(ex, 500, "写入链路失败");
        }
    }

    // ---------------------------------------------------------------- /api/metrics

    private static void handleMetrics(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            Api.sendError(ex, 405, "只支持 GET");
            return;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("stages", MetricStore.snapshot());
            out.put("traces", TraceStore.stats());
            Api.sendJson(ex, 200, out.toString());
        } catch (Exception e) {
            Api.sendError(ex, 500, "读取指标失败");
        }
    }

    // ---------------------------------------------------------------- 诊断包

    // ---------------------------------------------------------------- 诊断包（客户端现场）

    /**
     * 接收前端在下载诊断包前 POST 的客户端现场。
     *
     * <p>客户端日志（含持久化事件、netFail、原生 crash）只存在于浏览器/WebView，
     * 后端无法直接读取；先收下再随 zip 打包，用户下载的包才是完整现场。
     * 只保留最近一份，10 分钟后过期；请求体上限 512KB。
     */
    private static void handleClientBundle(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            Api.sendError(ex, 405, "只支持 POST");
            return;
        }
        String body = Api.read(ex.getRequestBody());
        if (body == null || body.trim().isEmpty()) {
            Api.sendError(ex, 400, "空请求体");
            return;
        }
        if (body.length() > CLIENT_BUNDLE_MAX) {
            Api.sendError(ex, 413, "客户端现场过大（上限 512KB）");
            return;
        }
        try {
            new JSONObject(body); // 只接受合法 JSON
        } catch (Exception e) {
            Api.sendError(ex, 400, "不是合法 JSON");
            return;
        }
        CLIENT_BUNDLE_JSON = body;
        CLIENT_BUNDLE_AT = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true).put("bytes", body.length());
        } catch (Exception ignored) {
        }
        Api.sendJson(ex, 200, out.toString());
    }

    private static void handleBundle(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            Api.sendError(ex, 405, "只支持 GET");
            return;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
        ZipOutputStream zip = new ZipOutputStream(bos);
        try {
            JSONObject meta = new JSONObject();
            meta.put("generatedAt", System.currentTimeMillis());
            meta.put("note", "诊断包不含完整 URL / token / 片名原文；链路 meta 已按白名单裁剪");
            put(zip, "meta.json", meta.toString());

            JSONObject logs = new JSONObject();
            logs.put("stats", LogBuffer.stats());
            logs.put("items", LogBuffer.query("", "", 0, 2000));
            put(zip, "logs.json", logs.toString());

            /*
             * 播放器事件是独立 JSONL（diag/player-events.jsonl），不属于
             * LogBuffer；诊断包如果不带它，“这一集为什么失败/卡死”在包里
             * 就只剩一条泛化日志。只取末尾 500 行，避免 2MB 文件把包撑大。
             */
            try {
                java.nio.file.Path pf = core.DataPaths.file(
                        routes.StateRoutes.PLAYER_EVENTS_FILE).toPath();
                if (java.nio.file.Files.isRegularFile(pf)) {
                    String raw = new String(java.nio.file.Files.readAllBytes(pf),
                            StandardCharsets.UTF_8);
                    String[] lines = raw.split("\r?\n");
                    int from = Math.max(0, lines.length - 500);
                    StringBuilder tail = new StringBuilder();
                    for (int i = from; i < lines.length; i++) {
                        if (lines[i].isEmpty()) continue;
                        tail.append(lines[i]).append('\n');
                    }
                    put(zip, "player-events.jsonl", tail.toString());
                }
            } catch (Throwable ignored) {
                // 诊断包缺一个可选文件不能影响其它现场
            }

            JSONObject traces = new JSONObject();
            traces.put("stats", TraceStore.stats());
            traces.put("items", TraceStore.query("", 0, "", null, "", 100));
            put(zip, "traces.json", traces.toString());

            put(zip, "metrics.json", MetricStore.snapshot().toString());

            ContextProvider p = contextProvider;
            if (p != null) {
                JSONObject ctx = p.collect();
                if (ctx != null) put(zip, "context.json", ctx.toString());
            }
            /*
             * 客户端现场：只接受 10 分钟内的上报，避免把很久以前的错误
             * 当成"这次问题"打包；没有上报就不写该文件。
             */
            String client = CLIENT_BUNDLE_JSON;
            if (client != null && !client.isEmpty()
                    && System.currentTimeMillis() - CLIENT_BUNDLE_AT < 10 * 60_000L) {
                put(zip, "client.json", client);
            }
            zip.finish();
        } catch (Exception e) {
            Api.sendError(ex, 500, "生成诊断包失败：" + e.getMessage());
            return;
        }
        byte[] data = bos.toByteArray();
        ex.getResponseHeaders().set("Content-Type", "application/zip");
        ex.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"meow-diagnostics.zip\"");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, data.length);
        ex.getResponseBody().write(data);
        ex.close();
    }

    private static void put(ZipOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    // ---------------------------------------------------------------- 工具

    private static long parseLong(String s, long dflt) {
        try {
            return Long.parseLong(Api.trimToEmpty(s));
        } catch (Exception e) {
            return dflt;
        }
    }

    private static String clientIp(HttpExchange ex) {
        try {
            if (ex.getRemoteAddress() != null && ex.getRemoteAddress().getAddress() != null) {
                return ex.getRemoteAddress().getAddress().getHostAddress();
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }

    private static boolean rateLimited(String key) {
        long now = System.currentTimeMillis();
        synchronized (UPLOAD_WINDOW) {
            long[] w = UPLOAD_WINDOW.get(key);
            if (w == null || now - w[0] > UPLOAD_WINDOW_MS) {
                UPLOAD_WINDOW.put(key, new long[]{now, 1});
                return false;
            }
            if (w[1] >= UPLOAD_MAX) return true;
            w[1]++;
            // 粗清理：窗口表可能因多 IP 增长，超 256 条时清掉过期项
            if (UPLOAD_WINDOW.size() > 256) {
                UPLOAD_WINDOW.entrySet().removeIf(e -> now - e.getValue()[0] > UPLOAD_WINDOW_MS);
            }
            return false;
        }
    }
}
