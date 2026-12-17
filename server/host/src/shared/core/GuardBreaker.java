package core;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 加密源（guard）崩溃熔断：**一个源把进程干掉，就只禁用这一个源**。
 *
 * <p>为什么要它（2026-12-14 真机复现）：iOS 端把 dex→class 交给自带的 Zero 解释器跑，
 * d2j 转出来的字节码只要还有一处类型丢失，就可能在任意一次调用里写坏堆、直接 SIGSEGV
 * 把整个 App 干掉。用户感受是"不知道什么时候就崩"，而且崩一次要重开、重解壳。
 * 载荷里的坑修不完（这轮修掉 HTML 建节点那族，仍有残余点位），所以需要一层
 * "崩了也只崩一个源"的兜底。
 *
 * <p>归因办法：Guard 源调用前/成功后写 {@code gcall}/{@code gcall-ok}（成功无条件写，
 * 不受 verbose 限制）；进程被信号收走时最后一条未配对的 {@code gcall} 就是嫌疑点。
 * 普通源只写排障用的 {@code call}/{@code call-ok}，不参与熔断（2026-12-17：
 * 默认 trace=1 不写 call-ok，曾把肥猫/豆瓣/_shell 的正常关闭误判成崩溃）。
 * 启动时读一次尾巴 → 记一笔；连续两次独立启动都留下未配对 gcall 才标 blocked，
 * 之后聚合搜索直接跳过它，单独点它的首页/详情会拿到一句人话错误。
 *
 * <p>恢复：设置 → 诊断中心 → 体检 → 熔断，或
 * {@code POST /api/debug/guard-breaker {"site":"X","clear":true}} / {"all":true}；
 * 解禁同时清零计数与试用标记，避免解禁后一次重启立刻又被封。
 */
public final class GuardBreaker {

  private static final Object LOCK = new Object();
  private static final String STORE = "guard/guard-broken.json";
  private static final String TRACE = "trace/search-trace.log";
  private static final long TAIL_BYTES = 128L * 1024L;
  /**
   * 熔断冷却期：被禁用的源超过这个时长后自动放一次试用。
   *
   * <p>退避而不是永久拉黑：源站可能是临时故障（限流/挂了又恢复），封满一天就自动再试；
   * 再崩一次 {@link #boot} 会把计数累加、重新封上。计数在试用期间保留，不清零。
   */
  private static final long RETRY_MS = 24L * 60L * 60L * 1000L;

  private static JSONObject cache;

  private GuardBreaker() {}

  /**
   * 启动时调一次：看上一轮是不是死在某个源里，是就把它标成 blocked。
   *
   * @return {@code {"blocked":"站点","action":"search","count":N}}；上一轮干净退出时返回 null
   */
  public static JSONObject boot(String version) {
    synchronized (LOCK) {
      try {
        /*
         * 换了新版本（新 IPA）就把熔断全清掉：载荷/补丁可能已经修好了，
         * 否则用户装了修好的包还在被上一版的崩溃记录挡着，永远试不出来。
         * 计数一起清，避免"第 5 次崩溃"这种无意义的累积。
         *
         * ★ 2026-12-15：只比 version 不够 —— 连续几个测试包版本号都停在 1.5.11，
         * 上一包的崩溃计数被原样带进新包，装上修好的包反而被立刻封源（真机复现）。
         * 所以指纹里再加"正在跑的 host.jar 的 size+mtime"：每个包唯一，
         * 又不能靠 md5（Zero 解释执行下算几 MB 的哈希要好几秒）。
         */
        String key = buildKey(version);
        JSONObject store0 = load();
        if (!key.isEmpty() && !key.equals(store0.optString("build", ""))) {
          store0.put("build", key);
          if (version != null && !version.isEmpty()) store0.put("version", version);
          store0.put("sites", new JSONObject());
          save(store0);
        }
        /*
         * 旧版本（1.5.12/1.5.13 早期修复前）把任何源都写进了同一个表：
         * 肥猫 AppDrama2、豆瓣、_shell 都在里面。新逻辑只认 Guard 源，
         * 启动时把非 Guard 条目清掉，避免旧 blocked 记录继续挡人。
         */
        JSONObject oldSites = store0.optJSONObject("sites");
        if (oldSites != null) {
          boolean removed = false;
          for (java.util.Iterator<String> it = oldSites.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!core.Jars.isGuardSite(k)) {
              it.remove();
              removed = true;
            }
          }
          if (removed) save(store0);
        }
        String tail = readTail();
        if (tail.isEmpty()) return null;
        String pending = pendingOp(tail);
        // 无论判断结果如何都补一条 boot 线：下次启动只解析它之后的内容，
        // 否则同一处崩溃会被反复计入（进程被杀时 call 行不会再有配对行）。
        SearchTrace.mark("boot");
        if (pending == null) return null;
        int dot = pending.lastIndexOf('.');
        String site = dot > 0 ? pending.substring(0, dot) : pending;
        String action = dot > 0 ? pending.substring(dot + 1) : "?";
        JSONObject store = load();
        JSONObject sites = store.optJSONObject("sites");
        if (sites == null) {
          sites = new JSONObject();
          store.put("sites", sites);
        }
        JSONObject e = sites.optJSONObject(site);
        if (e == null) e = new JSONObject();
        int count = e.optInt("count", 0) + 1;
        /*
         * ★ 2026-12-15 真机教训：**第一次不封**。
         *
         * 装新包、侧载器重装、iOS 在请求中途挂起进程，都会留下一条没配对的
         * call —— 与真崩溃在 trace 里长得一模一样。第一次就封会让用户装上
         * 修好的包反而"某站打不开"（实测：咕噜 解禁后 home/category/detail
         * 全部 200，说明根本没崩）。
         *
         * 连续两次（两次独立启动各留一条）才认为是真崩：偶发中断不会连着来。
         */
        boolean block = count >= 2;
        e.put("count", count);
        e.put("lastAction", action);
        e.put("at", System.currentTimeMillis());
        e.put("blocked", block);
        sites.put(site, e);
        save(store);
        LogBuffer.warn("guard", "上次进程在「" + site + " · " + action + "」中异常退出（第 "
                + count + " 次）" + (block ? "，已自动禁用该源" : "，暂不禁用（连续两次才禁用）")
                + "；恢复：设置 → 诊断中心 → 体检 → 熔断 → 解禁"
                + "（POST /api/debug/guard-breaker {\"site\":\"" + site
                + "\",\"clear\":true}）");
        System.err.println("[guard] crash-attributed " + site + " (x" + count
                + (block ? "), blocked" : "), recorded only"));
        JSONObject r = new JSONObject();
        r.put("blocked", site);
        r.put("action", action);
        r.put("count", count);
        return r;
      } catch (Throwable t) {
        return null;
      }
    }
  }

  /**
   * 该源是否已被熔断（聚合搜索跳过 / 单独调用直接拒）。
   *
   * <p>冷却期满（{@link #RETRY_MS}）自动放行一次试用：计数保留，再崩会被下次
   * {@link #boot} 重新累计封上。试用状态记在快照里，诊断页可见。
   */
  public static boolean blocked(String site) {
    if (site == null || site.isEmpty()) return false;
    synchronized (LOCK) {
      try {
        JSONObject store = load();
        JSONObject sites = store.optJSONObject("sites");
        JSONObject e = sites == null ? null : sites.optJSONObject(site);
        if (e == null || !e.optBoolean("blocked", false)) return false;
        long at = e.optLong("at", 0L);
        if (at > 0 && System.currentTimeMillis() - at >= RETRY_MS) {
          e.put("blocked", false);
          e.put("trial", true);
          e.put("recoveredAt", System.currentTimeMillis());
          save(store);
          LogBuffer.info("guard", "熔断冷却期满，自动放行试用：" + site);
          return false;
        }
        return true;
      } catch (Throwable t) {
        return false;
      }
    }
  }

  /** 该源的累计崩溃次数（0 = 没崩过）。 */
  public static int count(String site) {
    synchronized (LOCK) {
      try {
        JSONObject sites = load().optJSONObject("sites");
        JSONObject e = sites == null ? null : sites.optJSONObject(site);
        return e == null ? 0 : e.optInt("count", 0);
      } catch (Throwable t) {
        return 0;
      }
    }
  }

  /** {@code /api/debug/guard-breaker} 的 GET 结果。 */
  public static JSONObject snapshot() {
    synchronized (LOCK) {
      try {
        JSONObject store = load();
        JSONObject sites = store.optJSONObject("sites");
        JSONArray arr = new JSONArray();
        int blockedCount = 0;
        JSONObject lastCrash = null;
        long lastAt = 0L;
        long now = System.currentTimeMillis();
        if (sites != null) {
          for (java.util.Iterator<String> it = sites.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject e = sites.optJSONObject(k);
            if (e == null) continue;
            boolean b = e.optBoolean("blocked", false);
            if (b) blockedCount++;
            long at = e.optLong("at", 0L);
            long ageMs = at > 0 ? now - at : 0L;
            boolean recoverable = b && at > 0 && ageMs >= RETRY_MS;
            JSONObject o = new JSONObject();
            o.put("site", k);
            o.put("count", e.optInt("count", 0));
            o.put("lastAction", e.optString("lastAction", ""));
            o.put("at", at);
            o.put("ageMs", ageMs);
            o.put("blocked", b);
            o.put("recoverable", recoverable);
            o.put("trial", e.optBoolean("trial", false));
            arr.put(o);
            if (e.optInt("count", 0) > 0 && at > lastAt) {
              lastAt = at;
              JSONObject lc = new JSONObject();
              lc.put("site", k);
              lc.put("lastAction", e.optString("lastAction", ""));
              lc.put("count", e.optInt("count", 0));
              lc.put("at", at);
              lc.put("ageMs", ageMs);
              lc.put("blocked", b);
              lastCrash = lc;
            }
          }
        }
        JSONObject r = new JSONObject();
        r.put("sites", arr);
        r.put("blocked", blockedCount);
        r.put("retryAfterMs", RETRY_MS);
        r.put("lastCrash", lastCrash == null ? JSONObject.NULL : lastCrash);
        r.put("store", STORE);
        r.put("build", store.optString("build", ""));
        return r;
      } catch (Throwable t) {
        return new JSONObject();
      }
    }
  }

  /** 解除单个源的熔断，并把崩溃计数清零。 */
  public static boolean clear(String site) {
    if (site == null || site.isEmpty()) return false;
    synchronized (LOCK) {
      try {
        JSONObject store = load();
        JSONObject sites = store.optJSONObject("sites");
        JSONObject e = sites == null ? null : sites.optJSONObject(site);
        if (e == null) return false;
        /*
         * 计数一起清零：用户手动解禁意味着"这次让我自己试"。
         * 保留计数会让下一次安装/挂起的单次中断立刻又把它封上（count=2），
         * 等于解禁形同虚设。
         */
        e.put("blocked", false);
        e.put("count", 0);
        e.put("trial", false);
        save(store);
        LogBuffer.info("guard", "已解禁源 " + site + "（计数已清零）");
        return true;
      } catch (Throwable t) {
        return false;
      }
    }
  }

  /** 全部解禁（换了新 IPA 之后想再试一轮时用）。 */
  public static int clearAll() {
    synchronized (LOCK) {
      try {
        JSONObject store = load();
        JSONObject sites = store.optJSONObject("sites");
        int n = 0;
        if (sites != null) {
          for (java.util.Iterator<String> it = sites.keys(); it.hasNext(); ) {
            JSONObject e = sites.optJSONObject(it.next());
            if (e == null) continue;
            boolean touched = e.optBoolean("blocked", false) || e.optInt("count", 0) > 0
                    || e.optBoolean("trial", false);
            if (touched) {
              // 与单源 clear() 统一：全部解禁也把计数与 trial 清零，
              // 否则解禁后一次重启又会立刻 count=3 重新封（2026-12-17 复现）。
              e.put("blocked", false);
              e.put("count", 0);
              e.put("trial", false);
              n++;
            }
          }
        }
        save(store);
        if (n > 0) LogBuffer.info("guard", "已全部解禁（" + n + " 条记录，计数已清零）");
        return n;
      } catch (Throwable t) {
        return 0;
      }
    }
  }

  // ---------------------------------------------------------------- 内部

  /**
   * 熔断记录的归属键：{@code 版本|jar大小-jar修改时间}。
   *
   * <p>取不到 jar（开发态跑 classes 目录）时退化成只用版本号，行为与旧版一致。
   */
  private static String buildKey(String version) {
    String v = version == null ? "" : version;
    String fp = artifact();
    if (fp.isEmpty()) return v;
    return v + "|" + fp;
  }

  private static String artifact() {
    try {
      java.security.CodeSource cs = GuardBreaker.class.getProtectionDomain().getCodeSource();
      if (cs == null || cs.getLocation() == null) return "";
      File f = new File(cs.getLocation().toURI());
      if (!f.isFile()) return "";
      return f.length() + "-" + f.lastModified();
    } catch (Throwable t) {
      return "";
    }
  }

  private static JSONObject load() {
    if (cache != null) return cache;
    try {
      String txt = DataPaths.read(STORE);
      cache = txt == null || txt.trim().isEmpty() ? new JSONObject() : new JSONObject(txt);
    } catch (Throwable t) {
      cache = new JSONObject();
    }
    return cache;
  }

  private static void save(JSONObject store) {
    cache = store;
    try {
      DataPaths.write(STORE, store.toString(2));
    } catch (Throwable ignored) {
    }
  }

  /** 读 trace 尾巴；文件不存在就返回空串。 */
  private static String readTail() {
    try {
      File f = DataPaths.file(TRACE);
      if (f == null || !f.isFile()) return "";
      long len = f.length();
      long from = Math.max(0L, len - TAIL_BYTES);
      byte[] buf = new byte[(int) (len - from)];
      try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
        raf.seek(from);
        raf.readFully(buf);
      }
      return new String(buf, StandardCharsets.UTF_8);
    } catch (Throwable t) {
      return "";
    }
  }

  /**
   * 找最后一条"没有配对"的 Guard 调用 {@code gcall site.action}。
   *
   * <p>只看最后一条 {@code boot} 之后的行：boot 线是我自己写的分隔符，
   * 用来保证同一处崩溃不会被下一次启动重复计数。
   * 行格式由 {@link SearchTrace#mark} 决定：{@code <时间> <线程> <内容>}。
   *
   * <p>★ 只解析 {@code gcall}（Guard 源专属）：普通源的 {@code call/call-ok/call-throw}
   * 只是排障面包屑，不参与熔断；而且默认 trace=1 不写 call-ok，若把普通 call 当
   * 崩溃证据，正常关闭 App 后重启两次就会误禁肥猫等普通源（2026-12-17 复现）。
   */
  private static String pendingOp(String tail) {
    String[] lines = tail.split("\n");
    int lastBoot = -1;
    for (int i = 0; i < lines.length; i++) {
      if (lines[i].contains(" boot")) lastBoot = i;
    }
    String pending = null;
    for (int i = lastBoot + 1; i < lines.length; i++) {
      String l = lines[i];
      if (l.isEmpty()) continue;
      int sp = l.indexOf(' ', l.indexOf(' ') + 1);
      String what = sp < 0 ? l : l.substring(sp + 1);
      if (what.startsWith("gcall ")) {
        pending = what.substring(6).trim();
      } else if (what.startsWith("gcall-ok ") || what.startsWith("gcall-throw ")) {
        String op = what.startsWith("gcall-ok ") ? what.substring(9) : what.substring(12);
        op = op.trim();
        // gcall-throw 行尾还带异常 toString（含空格）：只取站点.动作 这一段
        int gap = op.indexOf(' ');
        if (gap > 0) op = op.substring(0, gap);
        if (pending != null && pending.equals(op)) pending = null;
      }
    }
    return pending;
  }
}