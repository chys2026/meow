package core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import platform.IosNative;

/**
 * iOS 端内 Guard 壳解密（不借助外部进程）。
 *
 * <p><b>为什么需要它</b>：JVM 端（PC / Docker）用 unidbg 在子进程里跑壳自带的
 * Android ARM {@code .so}，拿它写出的 {@code sharedb/config.db}（明文 zip），再
 * dex2jar + 修补。iOS 的 OpenJDK 9 Zero 既不能 {@code fork/exec}（
 * {@code ProcessBuilder} 直接抛 "iOS is not a supported OS platform."），也
 * 加载不了 Android ELF，所以这条路在端上恒失败。
 *
 * <p><b>端内怎么做</b>：把同一套 unidbg 语义搬进进程 —— 用 Unicorn TCI
 * （{@code CONFIG_TCG_INTERPRETER}，代码页只读不执行，绕开 iOS 拿不到
 * {@code allow-jit} 的限制）实现 AArch64 ELF 装载、重定位、13 个 libc 垫片和
 * JNI 表 HLE，直接调壳的 {@code DexNative.getLoader(Context)}。实测产物与 PC 端
 * 逐字节一致（aiwex：1006137 B，md5 312012d3bbd0fc4ea8340b7bc19d0fa4）。
 *
 * <p>原生入口是 {@code platform.IosNative.guardDecrypt}（{@code JvmBridge.m}
 * 里 RegisterNatives 注册），C 实现在 {@code client/apps/ios/guard/guard_run.c}。
 *
 * <p><b>解密之后</b>：壳写出的 zip 里是 {@code classes.dex} + 壳自己的
 * {@code assets/*.so}。这些 .so 只服务于 Android 的 DexClassLoader，JVM 侧用不上，
 * 先剥掉再交给 {@link Dex2Jvm#convertLocal}（端内 dex2jar + {@code DexJvmFix}），
 * 得到可直接挂载的 class jar。
 */
public final class GuardLocal {

    /**
     * 解密/转换实现版本：改 {@code guard_run.c} 的产物语义、或改 dex→class 修补时
     * 必须 +1，否则会复用旧缓存。
     */
    private static final int VERSION = 1;

    /** 已经做过 InitOrigin seed 的载荷 loader；重复 seed 会重复启动壳的线程池。 */
    private static final Set<ClassLoader> SEEDED =
            Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());

    private GuardLocal() {
    }

    /** 端内 runner 是否编进了这个包。 */
    public static boolean available() {
        try {
            return IosNative.guardAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 壳 jar → 明文 class jar。
     *
     * @return 可直接挂载的 class jar；任何一步失败返回 null（调用方按"解密失败"处理）
     */
    public static File materialize(File shellJar) {
        if (shellJar == null || !shellJar.isFile()) return null;

        /*
         * 必须缓存：端内跑的是 Unicorn 解释执行（~45 MIPS），一次解密要几十秒；
         * 每次启动/重载都重解会让"导入源"长时间无响应。key 取壳 jar 的 md5。
         */
        File cacheDir = guardDir();
        String md5 = md5(shellJar);
        if (cacheDir != null && !md5.isEmpty()) {
            File hit = new File(cacheDir, "local-v" + VERSION + "-" + md5 + ".jar");
            if (hit.isFile() && hit.length() > 0) {
                LogBuffer.info("jar", "端内 Guard 命中缓存 " + hit.getName());
                return hit;
            }
        }

        File tmp = null;
        try {
            tmp = createTempDir();
            File stage = new File(tmp, "shell");
            File cache = new File(tmp, "cache");
            if (!stage.mkdirs() || !cache.mkdirs()) return null;

            extractAssets(shellJar, stage);

            File so = pickSo(stage);
            File guard = pickGuard(stage);
            if (so == null || guard == null) {
                LogBuffer.warn("jar", "端内 Guard：包里没有 aarch64 壳 so 或 .guard 数据（" + shellJar.getName() + "）");
                return null;
            }
            LogBuffer.info("jar", "端内 Guard 解密：" + shellJar.getName()
                    + "（so=" + so.getName() + " " + so.length() + "B，guard=" + guard.length() + "B）");

            File payload = new File(tmp, "payload.zip");
            long t0 = System.currentTimeMillis();
            String err = IosNative.guardDecrypt(so.getAbsolutePath(), guard.getAbsolutePath(),
                    cache.getAbsolutePath(), payload.getAbsolutePath());
            if (err != null) {
                LogBuffer.warn("jar", "端内 Guard 解密失败：" + err);
                return null;
            }
            if (!payload.isFile() || payload.length() == 0) {
                LogBuffer.warn("jar", "端内 Guard 解密产物为空");
                return null;
            }
            LogBuffer.info("jar", "壳已写出明文包 " + payload.length() + "B，用时 "
                    + (System.currentTimeMillis() - t0) + "ms");

            /*
             * 剥掉壳的 assets/*.so：它们只给 Android 的 DexClassLoader 用。
             * 留着会让 Dex2Jvm.convertLocal 判定"含 native，不要转"而原样返回 dex。
             */
            File clean = new File(tmp, "payload-clean.jar");
            stripAssets(payload, clean);
            File converted = Dex2Jvm.convertLocal(clean);
            if (converted == null || !converted.isFile() || converted.length() == 0 || converted.equals(clean)) {
                LogBuffer.warn("jar", "端内 Guard：dex→class 转换失败");
                return null;
            }
            LogBuffer.info("jar", "端内 Guard 解密完成 → " + converted.getName() + "（" + converted.length() + "B）");

            /*
             * 落到缓存目录再返回：converted 在临时目录里，finally 会删掉整个 tmp。
             */
            File dst = new File(cacheDir, "local-v" + VERSION + "-" + md5 + ".jar");
            try {
                Files.move(converted.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                return dst;
            } catch (Throwable atomicFailed) {
                try {
                    Files.copy(converted.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    return dst;
                } catch (Throwable copyFailed) {
                    // 缓存写不进去不算失败：把产物搬出 tmp 交给调用方
                    File keep = new File(System.getProperty("java.io.tmpdir", "."),
                            "meow-guard-v" + VERSION + "-" + Long.toHexString(System.nanoTime()) + ".jar");
                    Files.copy(converted.toPath(), keep.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    return keep;
                }
            }
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard 异常：" + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        } finally {
            deleteTree(tmp);
        }
    }

    // ---------------------------------------------------------------- 运行期初始化

    /**
     * 载荷初始化（等价于 JVM 的 {@code GuardServeMain.init()}，端内没有子进程版）。
     *
     * <p><b>为什么必须做</b>：JVM 端 guard 站点能用，靠的不只是"解密出 class"，
     * 还有 companion 里这一串 seed —— {@code InitOrigin.init(Context)} 建好
     * {@code Application}/{@code filesDir}、启动载荷自己的 Go 代理线程
     * （{@code ProxyOrigin.init()} / {@code merge.y0.e.v()}）、再拉远程配置
     * （{@code merge.b0.f.h()}）。缺了这串，站点类能 new 出来，但 home/search 恒空。
     *
     * <p>{@code system.load} 壳自带的 Android {@code libwexproxy.so} 在端内必然失败
     * （iOS 只能加载 Mach-O），那就是 {@code InitOrigin.init} 里唯一用 try/catch 吞掉的
     * 段落 —— 与 JVM 端行为一致。
     *
     * @return true = 确认是 Guard 载荷并已 seed；false = 不是 Guard 载荷
     */
    public static boolean initPayload(ClassLoader loader) {
        if (loader == null) return false;
        synchronized (SEEDED) {
            if (!SEEDED.add(loader)) return true;
        }
        // 只在载荷真需要时才挂（当前 aiwex / 饭太硬两版都没有 InitOrigin.i，返回 false 无害）
        GuardHostLocal.install(loader);
        try {
            Class<?> ctxCls = Class.forName("android.content.Context");
            android.app.Application app = new android.app.Application();
            Class<?> io = Class.forName("com.github.catvod.spider.InitOrigin", true, loader);
            io.getMethod("init", ctxCls).invoke(null, app);
            LogBuffer.info("jar", "端内 Guard：InitOrigin.init(Context) 完成");
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard：InitOrigin.init 失败 " + t.getClass().getSimpleName()
                    + "，退化为字段 seed");
            try {
                Class<?> io = Class.forName("com.github.catvod.spider.InitOrigin", true, loader);
                Object inst = io.getMethod("get").invoke(null);
                android.app.Application app = new android.app.Application();
                try {
                    io.getField("c").set(inst, app);
                } catch (Throwable ignored) {
                }
                try {
                    io.getField("f").set(null, app.getFilesDir().getPath());
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> cfg = Class.forName("com.github.catvod.spider.merge.b0.f", true, loader);
            cfg.getMethod("h").invoke(null);
            LogBuffer.info("jar", "端内 Guard：远程配置加载完成");
        } catch (Throwable t) {
            LogBuffer.info("jar", "端内 Guard：远程配置跳过（" + t.getClass().getSimpleName() + "）");
        }
        return true;
    }

    // ---------------------------------------------------------------- 内部

    private static File guardDir() {
        try {
            Path p = DataPaths.dir("guard");
            if (p == null) return null;
            File f = p.toFile();
            if (f.isDirectory() || f.mkdirs() || f.isDirectory()) return f;
        } catch (Throwable ignored) {
        }
        try {
            File p = DataPaths.file("guard/payload");
            File parent = p == null ? null : p.getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) return parent;
        } catch (Throwable ignored) {
        }
        return new File(System.getProperty("java.io.tmpdir", "."), "meow-guard");
    }

    private static String md5(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static File createTempDir() throws Exception {
        File base = new File(System.getProperty("java.io.tmpdir", "."));
        for (int i = 0; i < 32; i++) {
            File d = new File(base, "meow-guard-" + Long.toHexString(System.nanoTime()) + "-" + i);
            if (d.mkdirs()) return d;
        }
        throw new IllegalStateException("无法创建临时目录");
    }

    /** 只解 assets/*（壳的 dex 与清单不需要）。 */
    private static void extractAssets(File shellJar, File stage) throws Exception {
        ZipFile zip = new ZipFile(shellJar);
        try {
            Enumeration<? extends ZipEntry> it = zip.entries();
            while (it.hasMoreElements()) {
                ZipEntry e = it.nextElement();
                String name = e.getName();
                if (!name.startsWith("assets/") || e.isDirectory()) continue;
                File out = new File(stage, name);
                File parent = out.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) continue;
                InputStream in = zip.getInputStream(e);
                try {
                    OutputStream os = new FileOutputStream(out);
                    try {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
                    } finally {
                        os.close();
                    }
                } finally {
                    in.close();
                }
            }
        } finally {
            zip.close();
        }
    }

    /**
     * 只要 aarch64 的壳 so。runner 只实现 AArch64 访客（v7 是 ARM32 ELF），
     * 拿到 v7 也跑不了，宁可明确失败也不要用错架构解出垃圾。
     */
    private static File pickSo(File stage) {
        File assets = new File(stage, "assets");
        File[] list = assets.listFiles();
        if (list == null) return null;
        for (File f : list) {
            String n = f.getName();
            if (n.endsWith("_v8.so") || n.endsWith("_v9.so")) return f;
        }
        return null;
    }

    private static File pickGuard(File stage) {
        File assets = new File(stage, "assets");
        File[] list = assets.listFiles();
        if (list == null) return null;
        for (File f : list) {
            String n = f.getName();
            if (n.endsWith(".guard") || n.endsWith(".grd") || n.endsWith(".bin")) return f;
        }
        return null;
    }

    private static void stripAssets(File src, File out) throws Exception {
        ZipFile zip = new ZipFile(src);
        try {
            ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out));
            try {
                Enumeration<? extends ZipEntry> it = zip.entries();
                while (it.hasMoreElements()) {
                    ZipEntry e = it.nextElement();
                    if (e.isDirectory() || e.getName().startsWith("assets/")) continue;
                    if (e.getName().endsWith(".dex") || e.getName().startsWith("META-INF/")) {
                        zos.putNextEntry(new ZipEntry(e.getName()));
                        if (!e.isDirectory()) {
                            InputStream in = zip.getInputStream(e);
                            try {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) != -1) zos.write(buf, 0, n);
                            } finally {
                                in.close();
                            }
                        }
                        zos.closeEntry();
                    }
                }
            } finally {
                zos.close();
            }
        } finally {
            zip.close();
        }
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
