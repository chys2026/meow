package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * JVM 导入时的 dex → class jar 预处理器（实验）。
 *
 * <p>CatVod 生态里很多 jar 只有 {@code classes.dex}，JVM 的 URLClassLoader
 * 读不了。这里在**导入配置时**把 dex 转成 class jar，写回本地配置的
 * {@code spiderJvm} / 站点 {@code jar}，之后 Jars 正常加载。
 *
 * <p>只在 JVM 生效：Android 端继续用 DexClassLoader，不转换。
 *
 * <p>转换器优先级：{@code -Dmeow.dex2jar.inprocess=true} 且端内有
 * {@code core.Dex2JvmInProcess} 时直接调 dex2jar 库（iOS 无 fork/exec）；否则走
 * {@code MEOW_DEX2JAR}（dex2jar 的 d2j-dex2jar.sh）。
 * 转换失败、含 native .so、或转换后没有 spider 类时，保留原配置并返回原因；
 * 不阻断其它非 jar 站点的导入。d2j 非 0 退出但产物含可用 spider 类时按
 * partial 接受（剔除 ClassFormatError 的坏类），不再整包丢弃。
 */
public final class Dex2Jvm {

    private static final long CONVERT_TIMEOUT_SEC = 90;
    private static final String SPIDER_CLASS_PREFIX = "com/github/catvod/spider/";
    private static final String CLEAN_MARKER = ".clean1";

    private Dex2Jvm() {
    }

    /**
     * 改写配置里的 dex jar 为本地 class jar。
     *
     * @return 统计信息，供 /api/config/import 响应展示
     */
    public static JSONObject rewrite(JSONObject doc, String configBase) throws Exception {
        JSONObject out = new JSONObject();
        // iOS 没有 fork/exec：属性打开且端内转换器在 classpath 时，直接调库转换。
        // 属性优先，端上即使误设 MEOW_DEX2JAR 也不会再去 exec。
        boolean inproc = inProcessAvailable();
        File tool = inproc ? null : resolveTool();
        out.put("enabled", Jars.isJvm() && (tool != null || inproc));
        if (!Jars.isJvm()) {
            out.put("skipped", "android-runtime");
            return out;
        }
        if (tool == null && !inproc) {
            out.put("skipped", "dex2jar not found (tools/dex2jar or MEOW_DEX2JAR)");
            return out;
        }

        Map<String, Converted> seen = new LinkedHashMap<>();
        String toolTag = tool != null ? toolTag(tool) : "inproc";
        int converted = 0, alreadyJvm = 0, nativeJar = 0, failed = 0, noDex = 0;
        int partial = 0, removedClasses = 0;
        JSONArray warnings = new JSONArray();
        String lastError = "";

        // 顶层 spider：只有没有 spiderJvm 时才尝试转换
        if (doc.optString("spiderJvm", "").trim().isEmpty()) {
            String spider = doc.optString("spider", "").trim();
            if (!spider.isEmpty()) {
                Converted c = convertCached(spider, configBase, tool, toolTag, seen);
                switch (c.kind) {
                    case CONVERTED:
                        doc.put("spiderJvm", c.fileUri);
                        converted++;
                        if (c.partial) {
                            partial++;
                            removedClasses += c.removedClasses;
                            addWarning(warnings, c.reason);
                        }
                        break;
                    case ALREADY_JVM:
                        alreadyJvm++;
                        break;
                    case NATIVE:
                        nativeJar++;
                        break;
                    case NO_DEX:
                        noDex++;
                        break;
                    default:
                        failed++;
                        if (!c.reason.isEmpty()) lastError = c.reason;
                        break;
                }
            }
        }

        JSONArray sites = doc.optJSONArray("sites");
        if (sites != null) {
            for (int i = 0; i < sites.length(); i++) {
                JSONObject site = sites.optJSONObject(i);
                if (site == null) continue;
                String jar = site.optString("jar", "").trim();
                if (jar.isEmpty()) continue;
                Converted c = convertCached(jar, configBase, tool, toolTag, seen);
                switch (c.kind) {
                    case CONVERTED:
                        site.put("jar", c.fileUri);
                        converted++;
                        if (c.partial) {
                            partial++;
                            removedClasses += c.removedClasses;
                            addWarning(warnings, c.reason);
                        }
                        break;
                    case ALREADY_JVM:
                        alreadyJvm++;
                        break;
                    case NATIVE:
                        nativeJar++;
                        break;
                    case NO_DEX:
                        noDex++;
                        break;
                    default:
                        failed++;
                        if (!c.reason.isEmpty()) lastError = c.reason;
                        break;
                }
                if (c.kind == Kind.FAILED && !c.reason.isEmpty()) {
                    site.put("_dex2jvm", c.reason);
                }
            }
        }

        out.put("converted", converted);
        out.put("alreadyJvm", alreadyJvm);
        out.put("native", nativeJar);
        out.put("noDex", noDex);
        out.put("failed", failed);
        /*
         * partial：d2j 退出码非 0 / 有类验证失败，但产物仍含可用 spider 类。
         * 导入结果要能区分「完整转换」和「部分可用」，否则用户只看到
         * converted=1、实际某些站仍会 NoClassDefFoundError。
         */
        out.put("partial", partial);
        if (removedClasses > 0) out.put("removedClasses", removedClasses);
        if (warnings.length() > 0) out.put("warnings", warnings);
        if (!lastError.isEmpty()) out.put("lastError", lastError);
        if (seen.size() > 0) {
            out.put("jars", seen.size());
        }
        LogBuffer.info("dex2jvm", out.toString());
        return out;
    }

    private static void addWarning(JSONArray warnings, String text) {
        if (text == null || text.isEmpty() || warnings.length() >= 5) return;
        String s = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > 300) s = s.substring(0, 300) + "…";
        warnings.put(s);
    }

    private static Converted convertCached(String spec, String configBase, File tool,
                                           String toolTag, Map<String, Converted> seen) {
        String resolved = resolve(spec, configBase);
        Converted hit = seen.get(resolved);
        if (hit != null) return hit;
        Converted c = convert(resolved, tool, toolTag);
        seen.put(resolved, c);
        return c;
    }

    private static Converted convert(String spec, File tool, String toolTag) {
        try {
            File src = Jars.prepareForImport(spec);
            if (src == null || !src.isFile()) {
                return Converted.failed("jar download failed");
            }
            JarInfo info = inspect(src);
            // 只看 spider 包里的 class：有些 dex jar 会顺带塞几个无关 .class，
            // 按"有任意 class"判成 JVM 会直接跳过转换。
            if (info.hasSpiderClass) return Converted.alreadyJvm();
            if (info.hasNative) return Converted.nativeJar();
            if (!info.hasDex) return Converted.noDex();

            String sha = sha256(src);
            File dir = DataPaths.dir("jars/converted").toFile();
            if (!dir.exists() && !dir.mkdirs()) {
                return Converted.failed("cannot create converted dir");
            }
            // 缓存键带上转换器版本：升级 dex2jar 后不会误用旧转换结果。
            File out = new File(dir, sha + "-" + toolTag + "-jvm.jar");
            File cached = validCache(out);
            if (cached == null) cached = findAltCache(dir, out.getName());
            if (cached != null) {
                int removed = cacheRemoved(cached);
                if (removed > 0) {
                    return Converted.partial(cached.toURI().toString(),
                            "cached after sanitize: removed " + removed + " classes", removed);
                }
                return Converted.converted(cached.toURI().toString());
            }

            // 缓存损坏：能删就原地重建；删不掉（Windows 上旧 jar 还被
            // URLClassLoader 打开）就写一份带代数后缀的新文件，下次直接命中，
            // 避免"缓存一坏这个源就永久失败"。
            File target = out;
            if (out.exists() && !out.delete()) {
                target = new File(dir, out.getName() + "." + System.nanoTime() + ".jar");
            }
            File tmp = Files.createTempFile(dir.toPath(), out.getName() + ".", ".part").toFile();
            try {
                ProcessResult pr = run(tool, src, tmp);
                /*
                 * d2j 遇到翻不了的混淆方法时会退出非 0，但**产物仍然写出来了**：
                 * 2026-12-14 的 20623 源就是 448 个 class（230 个 spider 类），
                 * 只有 1 个 bili bean 翻不了。原逻辑看到非 0 就把整个 jar 丢掉，
                 * 于是一个坏类让 63 个 csp 站全部消失。这里改成“只要产物能过
                 * spider 类校验就保留”，由 partial 标记告诉调用方不是完整转换。
                 */
                if (!tmp.isFile() || tmp.length() == 0) {
                    return Converted.failed("dex2jar: " + pr.message());
                }
                String err = validate(tmp);
                if (err != null) {
                    return Converted.failed((pr.ok ? "" : "dex2jar: " + pr.message() + "; ") + err);
                }
                SanitizeResult clean = sanitizeJar(tmp);
                if (clean.removed > 0) {
                    err = validate(tmp);
                    if (err != null) {
                        return Converted.failed("sanitize left unusable jar: " + err);
                    }
                }
                applyJvmFix(tmp);
                if (validate(tmp) != null) {
                    return Converted.failed("converted jar became invalid after fix");
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception e) {
                    return Converted.failed("move converted jar: " + e.getMessage());
                }
                writeCleanMarker(target, clean);
                if (!pr.ok || clean.removed > 0) {
                    String why = pr.ok
                            ? "removed invalid classes: " + clean.names
                            : pr.message();
                    return Converted.partial(target.toURI().toString(), why, clean.removed);
                }
                return Converted.converted(target.toURI().toString());
            } finally {
                tmp.delete();
            }
        } catch (Throwable t) {
            return Converted.failed(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * 给 {@link Jars} 用：本地**站点级** dex jar 在 JVM 上挂载前先转成 class jar。
     *
     * <p>导入流程会调 {@link #rewrite}（把 spider / 站点 jar 都转掉），但有两种情况
     * 不走导入、也拿不到转换结果：直接改 {@code config.sites.json}，或站点 jar 从
     * 源服务拉下来就是 dex（实测 Jable 的 {@code spider-ext-dex.jar}）。不转的话
     * URLClassLoader 读 dex 直接失败，表现为「该源在当前构建不可用」。
     *
     * <p>返回：不是 dex / 非 JVM / 工具缺失 / 完全转换失败 → 原文件；
     * 转换成功或部分成功（含可用 spider 类）→ class jar。缓存键与
     * {@link #convert} 相同（sha256 + 转换器指纹）。
     */
    public static File convertLocal(File src) {
        if (!Jars.isJvm() || src == null || !src.isFile()) return src;
        try {
            JarInfo info = inspect(src);
            /*
             * 已经是 class 形态的 spider jar：也要过一遍 DexJvmFix。
             *
             * 2026-12-01 OECT 实测：配置里的 spiderJvm 是**外部工具转好的 class jar**
             * （不是我们 d2j 转的），里面同样带着 `new Object` 译错——AppDrama 系
             * （干饭/一碗/再来/行动 的 JVM 版）detail 抛
             * `ArrayStoreException: java.lang.Object` / `AbstractMethodError`。
             * 原逻辑 `hasSpiderClass → return src` 把这类包直接放过去了，
             * 只有 dex→class 转换产物才享用到修补。
             *
             * 不改原文件（md5 还要对得上配置），复制到 converted/<sha>-classfix1-jvm.jar
             * 后修补；没有可修补点位就继续用原文件。
             */
            if (!info.hasDex) {
                if (info.hasSpiderClass && !info.hasNative) return fixClassJar(src);
                return src;
            }
            if (info.hasSpiderClass || info.hasNative) return src;
            /*
             * ★ inproc 放行（"tool==null 就走端内 dex2jar"）曾经加过，真机上直接
             * 卡死在开屏页：这条路径在启动/挂载阶段被每个 dex jar 调用一次，而
             * Zero 是 -Xint 解释执行，d2j 翻 1000+ 个类是分钟级，且是一次性同步
             * 阻塞。所以这里**保持原样**：端上没有 d2j 可执行文件就跳过转换。
             * guard 载荷要走端内转换，得单独做（不能挂在启动路径上）。
             */
            File tool = resolveTool();
            if (tool == null) return src;
            String sha = sha256(src);
            String toolTag = toolTag(tool);
            File dir = DataPaths.dir("jars/converted").toFile();
            if (!dir.exists() && !dir.mkdirs()) return src;
            File out = new File(dir, sha + "-" + toolTag + "-jvm.jar");
            File cached = validCache(out);
            if (cached == null) cached = findAltCache(dir, out.getName());
            if (cached != null) return cached;
            File tmp = Files.createTempFile(dir.toPath(), out.getName() + ".", ".part").toFile();
            try {
                ProcessResult pr = run(tool, src, tmp);
                if (!tmp.isFile() || tmp.length() == 0) return src;
                if (validate(tmp) != null) return src;
                SanitizeResult clean = sanitizeJar(tmp);
                if (clean.removed > 0 && validate(tmp) != null) return src;
                applyJvmFix(tmp);
                if (validate(tmp) != null) return src;
                Files.move(tmp.toPath(), out.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                writeCleanMarker(out, clean);
                if (!pr.ok || clean.removed > 0) {
                    LogBuffer.warn("dex2jvm", "站点 jar 部分转换（保留可用类）"
                            + (clean.removed > 0 ? "，剔除 " + clean.removed + " 个坏类" : "")
                            + "：" + (pr.ok ? clean.names : pr.message()));
                }
                return out;
            } finally {
                tmp.delete();
            }
        } catch (Throwable t) {
            return src;
        }
    }

    /**
     * 给**已是 class 形态**的 spider jar 修补 d2j 的 {@code new Object} 缺陷。
     *
     * <p>缓存文件用 sha256 键（原文件不变，配置里的 md5 校验不受影响）。
     * 没有可修补点位、修补失败或校验不过时返回原文件——绝不把本来能用的包弄挂。
     *
     * <p>修补版本号写在文件名里（classfix1）：换算法时改这个名字即可让旧缓存失效。
     */
    private static File fixClassJar(File src) {
        try {
            String sha = sha256(src);
            File dir = DataPaths.dir("jars/converted").toFile();
            if (!dir.exists() && !dir.mkdirs()) return src;
            File out = new File(dir, sha + "-classfix1-jvm.jar");
            File cached = validCache(out);
            if (cached != null) return cached;
            File tmp = Files.createTempFile(dir.toPath(), out.getName() + ".", ".part").toFile();
            try {
                Files.copy(src.toPath(), tmp.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                DexJvmFix.Result r = DexJvmFix.patchJar(tmp);
                SanitizeResult clean = sanitizeJar(tmp);
                if ((r == null || r.sites == 0) && clean.removed == 0) return src;
                if (validate(tmp) != null) return src;
                Files.move(tmp.toPath(), out.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                writeCleanMarker(out, clean);
                LogBuffer.info("dex2jvm", "修补 class jar 的 d2j 缺陷 " + r
                        + (clean.removed > 0 ? "，剔除 " + clean.removed + " 个坏类" : "")
                        + " ← " + src.getName());
                return out;
            } finally {
                tmp.delete();
            }
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "class jar 修补异常（保留原文件）: "
                    + t.getClass().getSimpleName());
            return src;
        }
    }

    private static File validCache(File f) {
        if (!f.isFile() || f.length() == 0) return null;
        if (validate(f) != null) return null;
        /*
         * 旧缓存也要过一遍类级清理（clean1 标记只做一次）：
         * 2026-12-14 之前转换出的 jar 可能含 d2j 写坏 UTF-8 的类，
         * 只看「有 spider 类」会把它当好的继续用。
         */
        File marker = new File(f.getParentFile(), f.getName() + CLEAN_MARKER);
        /*
         * ★ 2026-12-15：作废"只删不补"的旧缓存。
         *
         * 旧版本 sanitize 只把坏类删掉、不补占位实现。这种 jar 会被判为"有 spider
         * 类、可校验"从而一直命中缓存，于是「初忆」源那 40 个 PySite 站点永远全空，
         * 换多少版客户端都没用（缓存不在安装包里）。标记里没有 stub= 就说明是旧口径，
         * 直接当无效，让它重新转换一遍（顺带走新的补占位逻辑）。
         */
        if (marker.isFile() && isLegacyCleanMarker(marker)) {
            f.delete();
            marker.delete();
            LogBuffer.info("dex2jvm", "旧缓存只删坏类未补占位，作废重转: " + f.getName());
            return null;
        }
        if (!marker.isFile()) {
            SanitizeResult clean = sanitizeJar(f);
            if (clean.removed > 0 && validate(f) != null) return null;
            if (clean.ok) {
                writeCleanMarker(f, clean);
            }
        }
        return f;
    }

    /** 写 `.clean1` 标记：既避免重复扫类，也让 cache 命中能报 partial。 */
    private static void writeCleanMarker(File jar, SanitizeResult clean) {
        if (jar == null || clean == null || !clean.ok) return;
        File marker = new File(jar.getParentFile(), jar.getName() + CLEAN_MARKER);
        String note = clean.removed > 0
                ? "removed=" + clean.removed + ":stub=" + clean.stub + ":" + clean.names
                : "ok:stub=" + clean.stub;
        try {
            Files.write(marker.toPath(), note.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // 缓存目录不可写：下次再扫一遍，不影响正确性
        }
    }

    /** 旧口径的 clean 标记：剔除过坏类，但没有记 stub=（只删不补）。 */
    private static boolean isLegacyCleanMarker(File marker) {
        try {
            String s = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
            return s.startsWith("removed=") && !s.contains("stub=");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 读缓存旁的 .clean1 标记：有剔除记录时，cache 命中也要报 partial。 */
    private static int cacheRemoved(File jar) {
        try {
            File marker = new File(jar.getParentFile(), jar.getName() + CLEAN_MARKER);
            if (!marker.isFile()) return 0;
/*
             * 不用 Files.readString：它是 Java 11 API，但 TV 的 Android 编译
             * classpath（compileSdk 34 的 core libs）里 java.nio.file.Files 没有
             * 这个方法 → TV 编译直接报「找不到符号 readString」，整个 :app 编不过
             * （2026-12-15 实测）。readAllBytes 是 API 26 就有的，语义等价。
             * iOS 的 host.jar 用 javac --release 9 编，这边同样不能用 readString。
             */
            String s = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
            if (!s.startsWith("removed=")) return 0;
            int colon = s.indexOf(':');
            String n = colon > 8 ? s.substring(8, colon) : s.substring(8);
            return Math.max(0, Integer.parseInt(n.trim()));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * 剔除无法被 JVM 校验的 class（典型是 d2j 对混淆 Unicode 名写出的非法
     * UTF-8 常量池，加载时抛 {@link ClassFormatError}）。
     *
     * <p>只剔除 ClassFormatError / VerifyError 这一类**字节码本身坏掉**的类；
     * 缺可选依赖（NoClassDefFoundError，如 quickjs）不剔除——那些站点可能在
     * 运行到具体方法时才失败，不能提前把整类删掉。
     */
    private static SanitizeResult sanitizeJar(File jar) {
        List<String> bad = new ArrayList<>();
        try (ZipFile z = new ZipFile(jar);
             URLClassLoader cl = new URLClassLoader(
                     new URL[]{jar.toURI().toURL()}, Dex2Jvm.class.getClassLoader())) {
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.endsWith(".class")) continue;
                String cn = n.substring(0, n.length() - 6).replace('/', '.');
                if (cn.equals("module-info")) continue;
                try {
                    // initialize=false：只做链接/字节码校验，不跑静态初始化（可能联网）
                    Class.forName(cn, false, cl);
                } catch (Throwable t) {
                    if (isFormatError(t)) bad.add(n);
                }
            }
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "类级校验失败（保留原 jar）: "
                    + t.getClass().getSimpleName());
            return new SanitizeResult(0, "", false);
        }
        if (bad.isEmpty()) return new SanitizeResult(0, "");

        Set<String> drop = new HashSet<>(bad);
        File tmp = null;
        try {
            tmp = Files.createTempFile(jar.toPath().getParent(), jar.getName() + ".", ".clean").toFile();
            try (ZipFile z = new ZipFile(jar);
                 ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp.toPath()))) {
                java.util.Enumeration<? extends ZipEntry> en = z.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (drop.contains(e.getName())) continue;
                    ZipEntry copy = new ZipEntry(e.getName());
                    if (e.getTime() >= 0) copy.setTime(e.getTime());
                    out.putNextEntry(copy);
                    if (!e.isDirectory()) {
                        try (InputStream in = z.getInputStream(e)) {
                            in.transferTo(out);
                        }
                    }
                    out.closeEntry();
                }
            }
            Files.move(tmp.toPath(), jar.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "剔除坏类失败（保留原 jar）: "
                    + t.getClass().getSimpleName());
            return new SanitizeResult(0, "", false);
        } finally {
            if (tmp != null) tmp.delete();
        }
        int shown = Math.min(5, bad.size());
        String names = String.join(", ", bad.subList(0, shown));
        /*
         * ★ 2026-12-15：剔除之后必须补占位（见 DexStub）。
         *
         * 只删不补的后果实测过一次：「初忆」源（66 站）在 JVM 端站点全空 ——
         * 被删的 bean/bili/<混淆名> 是字符串解码器，PySite 的静态块调它解 UA，
         * 类没了就 ExceptionInInitializerError，40 个 PySite 子类跟着
         * NoClassDefFoundError。补一个签名一致的壳之后，PySite 能起来，
         * 只有真正用到解码结果的方法降级。
         */
        DexStub.Result stub = DexStub.fill(jar, bad);
        LogBuffer.warn("dex2jvm", "剔除 " + bad.size()
                + " 个无法校验的类（ClassFormatError）: " + names
                + (stub.classes > 0 ? "；已补 " + stub : ""));
        String detail = stub.classes > 0 ? names + "（占位 " + stub.classes + " 类）" : names;
        return new SanitizeResult(bad.size(), detail, true, stub.classes);
    }

    private static boolean isFormatError(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ClassFormatError || c instanceof VerifyError) return true;
        }
        return false;
    }

    /**
     * d2j 产物的已知翻译缺陷修补（详见 {@link DexJvmFix}）。
     *
     * <p>dex 里的 {@code new-instance C} + {@code invoke-direct Object.&lt;init&gt;}
     * 会被翻成 {@code new java/lang/Object}，实例运行时类型错成 Object ——
     * 表现为 JVM 端「能搜不能播」（{@code ArrayStoreException: java.lang.Object}）。
     * 肥猫那版 spider.jar 的 {@code AppDrama}（干饭/一碗/再来/行动）就是踩这个。
     *
     * <p>修补是**尽力而为**：任何异常都保留原产物，绝不能因为补丁把
     * 本来能用的 dex 源弄挂。
     */
    private static void applyJvmFix(File jar) {
        try {
            DexJvmFix.Result r = DexJvmFix.patchJar(jar);
            if (r == null) {
                LogBuffer.warn("dex2jvm", "字节码修补跳过（jar 不可写或被占用）: " + jar.getName());
            } else if (r.sites > 0) {
                LogBuffer.info("dex2jvm", "修补 d2j 翻译缺陷 " + r + " ← " + jar.getName());
            }
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "字节码修补异常（保留原产物）: " + t.getClass().getSimpleName());
        }
    }

    /** 找同一源在缓存文件被占用时写下的代数副本（base + "." + nano + ".jar"）。 */
    private static File findAltCache(File dir, String base) {
        File[] fs = dir.listFiles((d, n) ->
                n.startsWith(base + ".") && n.endsWith(".jar"));
        if (fs == null) return null;
        for (File f : fs) {
            if (validCache(f) != null) return f;
            f.delete();
        }
        return null;
    }

    private static String validate(File jar) {
        try (ZipFile z = new ZipFile(jar)) {
            boolean found = false;
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (n.startsWith(SPIDER_CLASS_PREFIX) && n.endsWith(".class")) {
                    found = true;
                    break;
                }
            }
            if (!found) return "converted jar has no com.github.catvod.spider classes";
        } catch (Throwable t) {
            return "converted jar unreadable: " + t.getMessage();
        }
        try (URLClassLoader cl = new URLClassLoader(
                new URL[]{jar.toURI().toURL()}, Dex2Jvm.class.getClassLoader())) {
            // 只做类加载验证，不执行 init/home（可能联网/有副作用）
            cl.loadClass("com.github.catvod.spider.Proxy");
            return null;
        } catch (Throwable t) {
            // Proxy 不是每个 jar 都有；有其它 spider 类也算通过
            try (ZipFile z = new ZipFile(jar)) {
                java.util.Enumeration<? extends ZipEntry> en = z.entries();
                while (en.hasMoreElements()) {
                    String n = en.nextElement().getName();
                    if (n.startsWith(SPIDER_CLASS_PREFIX) && n.endsWith(".class")) {
                        return null;
                    }
                }
            } catch (Throwable ignored) {
            }
            return "classload failed: " + t.getClass().getSimpleName();
        }
    }

    private static JarInfo inspect(File file) throws IOException {
        JarInfo info = new JarInfo();
        try (ZipFile z = new ZipFile(file)) {
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (n.startsWith(SPIDER_CLASS_PREFIX) && n.endsWith(".class")) {
                    info.hasSpiderClass = true;
                }
                if (n.startsWith("classes") && n.endsWith(".dex")) info.hasDex = true;
                if (n.endsWith(".so")) info.hasNative = true;
            }
        }
        return info;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = Files.newInputStream(f.toPath())) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static ProcessResult run(File tool, File src, File out) {
        if (tool == null) return runInProcess(src, out);
        List<String> cmd = new ArrayList<>();
        if (tool.isDirectory()) {
            // 插件/fpk/Docker 里带的是 dex2jar 的 lib 目录，不依赖宿主装 java：
            // 用当前 JVM 的 java 直接跑 Dex2jarCmd。
            cmd.add(javaExe());
            cmd.add("-Xmx512m");
            cmd.add("-cp");
            cmd.add(new File(new File(tool, "lib"), "*").getAbsolutePath());
            cmd.add("com.googlecode.dex2jar.tools.Dex2jarCmd");
        } else if (tool.getName().toLowerCase().endsWith(".jar")) {
            cmd.add(javaExe());
            cmd.add("-Xmx512m");
            cmd.add("-cp");
            cmd.add(tool.getAbsolutePath());
            cmd.add("com.googlecode.dex2jar.tools.Dex2jarCmd");
        } else {
            if (tool.getName().toLowerCase().endsWith(".bat")) {
                cmd.add("cmd");
                cmd.add("/c");
            }
            cmd.add(tool.getAbsolutePath());
        }
        cmd.add("-f");
        cmd.add("-o");
        cmd.add(out.getAbsolutePath());
        cmd.add(src.getAbsolutePath());
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = null;
        try {
            p = pb.start();
            StringBuilder log = new StringBuilder();
            // 必须边读边等：先读满 stdout 再 waitFor 会被卡住的子进程永久阻塞，
            // 超时永远不生效。读线程是 daemon，超时强杀后也不会挂住 JVM。
            Process proc = p;
            Thread reader = new Thread(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                        proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (log) {
                            if (log.length() < 2000) log.append(line).append('\n');
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "dex2jar-log");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(CONVERT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
                reader.join(1000);
                return new ProcessResult(false, -1, "timeout");
            }
            reader.join(2000);
            String text;
            synchronized (log) { text = log.toString(); }
            if (p.exitValue() != 0) {
                return new ProcessResult(false, p.exitValue(), "exit=" + p.exitValue() + " " + text);
            }
            return new ProcessResult(true, 0, text);
        } catch (Throwable t) {
            if (p != null) p.destroyForcibly();
            return new ProcessResult(false, -1,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * 端内转换（iOS）：反射调 {@code core.Dex2JvmInProcess}，避免 PC 端编译时依赖 dex2jar 库。
     * 该类只在 iOS host-stub 里编译，缺失时属性判定为不可用。
     */
    private static ProcessResult runInProcess(File src, File out) {
        try {
            Class<?> c = Class.forName("core.Dex2JvmInProcess");
            Object err = c.getMethod("convert", File.class, File.class)
                    .invoke(null, src, out);
            if (err != null) return new ProcessResult(false, -1, "in-process: " + err);
            return new ProcessResult(true, 0, "in-process");
        } catch (Throwable t) {
            return new ProcessResult(false, -1, "in-process: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        }
    }

    private static boolean inProcessAvailable() {
        if (!"true".equalsIgnoreCase(System.getProperty("meow.dex2jar.inprocess", ""))) {
            return false;
        }
        try {
            Class.forName("core.Dex2JvmInProcess", false, Dex2Jvm.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String javaExe() {        try {
            String home = System.getProperty("java.home", "");
            File f = new File(home, "bin/java" + (System.getProperty("os.name", "")
                    .toLowerCase().contains("win") ? ".exe" : ""));
            if (f.isFile()) return f.getAbsolutePath();
        } catch (Throwable ignored) {
        }
        return "java";
    }

    private static String resolve(String spec, String base) {
        String s = spec == null ? "" : spec.trim();
        if (s.isEmpty()) return s;
        // 保留 ;md5; 校验段，只解析前半段
        String url = s;
        int md5 = url.toLowerCase().indexOf(";md5;");
        String suffix = "";
        if (md5 > 0) {
            suffix = url.substring(md5);
            url = url.substring(0, md5);
        }
        try {
            URI u = URI.create(url);
            if (u.isAbsolute()) return url + suffix;
            if (base != null && !base.trim().isEmpty()) {
                return URI.create(base).resolve(url).toString() + suffix;
            }
        } catch (Throwable ignored) {
        }
        return s;
    }

    /**
     * 找转换器：环境变量优先，其次插件/fpk 的工作目录、Docker 的 /app/tools。
     * 目录形态要求内含 lib/*.jar（dex2jar 发行包）。
     */
    private static File resolveTool() {
        String env = System.getenv("MEOW_DEX2JAR");
        if (env != null && !env.trim().isEmpty()) {
            File f = new File(env.trim());
            if (usableTool(f)) return f;
        }
        String[] candidates = {
                "tools/dex2jar",
                "../tools/dex2jar",
                "/app/tools/dex2jar",
                "/opt/dex2jar",
                "dex2jar"
        };
        for (String c : candidates) {
            File f = new File(c);
            if (usableTool(f)) return f;
        }
        return null;
    }

    /** 缓存键里的转换器标识（目录形态取 lib/dex-tools-*.jar 的文件名）。 */
    private static String toolTag(File tool) {
        // -fix1：产出经过 {@link DexJvmFix} 修补，与"裸 d2j 产物"不是同一种东西，
        // 缓存键必须区分——否则升级后还会命中旧的坏 jar（用户看不到修复）。
        String suffix = "-fix1";
        try {
            if (tool.isDirectory()) {
                File lib = new File(tool, "lib");
                File[] jars = lib.listFiles((d, n) ->
                        n.startsWith("dex-tools") && n.endsWith(".jar"));
                if (jars != null && jars.length > 0) {
                    return sanitize(jars[0].getName().replaceFirst("\\.jar$", "")) + suffix;
                }
            } else {
                return sanitize(tool.getName().replaceFirst("\\.(sh|bat|jar)$", "")) + suffix;
            }
        } catch (Throwable ignored) {
        }
        return "dex2jar" + suffix;
    }

    private static String sanitize(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean usableTool(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File lib = new File(f, "lib");
            return lib.isDirectory() && lib.listFiles((d, n) -> n.endsWith(".jar")) != null;
        }
        String n = f.getName().toLowerCase();
        return n.endsWith(".sh") || n.endsWith(".bat") || n.endsWith(".jar");
    }

    private enum Kind {CONVERTED, ALREADY_JVM, NATIVE, NO_DEX, FAILED}

    private static final class Converted {
        final Kind kind;
        final String fileUri;
        final String reason;
        final boolean partial;
        final int removedClasses;

        private Converted(Kind kind, String fileUri, String reason) {
            this(kind, fileUri, reason, false, 0);
        }

        private Converted(Kind kind, String fileUri, String reason,
                          boolean partial, int removedClasses) {
            this.kind = kind;
            this.fileUri = fileUri == null ? "" : fileUri;
            this.reason = reason == null ? "" : reason;
            this.partial = partial;
            this.removedClasses = removedClasses;
        }

        static Converted converted(String uri) { return new Converted(Kind.CONVERTED, uri, ""); }
        static Converted partial(String uri, String why, int removedClasses) {
            return new Converted(Kind.CONVERTED, uri, why, true, removedClasses);
        }
        static Converted alreadyJvm() { return new Converted(Kind.ALREADY_JVM, "", ""); }
        static Converted nativeJar() { return new Converted(Kind.NATIVE, "", "contains native .so"); }
        static Converted noDex() { return new Converted(Kind.NO_DEX, "", "no classes.dex"); }
        static Converted failed(String why) { return new Converted(Kind.FAILED, "", why); }
    }

    private static final class SanitizeResult {
        final int removed;
        final String names;
        final boolean ok;
        /** 补上的占位类个数（0 = 只删没补或没有坏类）。 */
        final int stub;

        SanitizeResult(int removed, String names) {
            this(removed, names, true, 0);
        }

        SanitizeResult(int removed, String names, boolean ok) {
            this(removed, names, ok, 0);
        }

        SanitizeResult(int removed, String names, boolean ok, int stub) {
            this.removed = removed;
            this.names = names == null ? "" : names;
            this.ok = ok;
            this.stub = stub;
        }
    }

    private static final class JarInfo {
        boolean hasSpiderClass;
        boolean hasDex;
        boolean hasNative;
    }

    private static final class ProcessResult {
        final boolean ok;
        final int exit;
        final String message;

        ProcessResult(boolean ok, int exit, String message) {
            this.ok = ok;
            this.exit = exit;
            this.message = message;
        }

        String message() {
            return message;
        }
    }
}
