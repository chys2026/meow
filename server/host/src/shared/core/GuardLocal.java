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
import java.util.HashSet;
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
     * 缓存版本：改 {@code guard_run.c} 的产物语义、或改 dex→class 修补、或改缓存布局时
     * 必须 +1，否则会复用旧缓存。v2：明文 payload 单独缓存 + dex→class 走后台线程。
     */
    private static final int VERSION = 2;

    /** 正在后台转换的壳（按 md5），保证同一个壳只跑一份。 */
    private static final Set<String> RUNNING = Collections.synchronizedSet(new HashSet<String>());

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
     * <p><b>为什么要分两段</b>：这条路径挂在 {@code Jars.mount()} 上，是**启动/重载的
     * 同步路径**。其中"跑 Unicorn 解壳"只要 4 秒左右（实测 aiwex 3.8~4.2s），可以同步；
     * 但"dex→class"是端内 dex2jar，Zero 是 {@code -Xint} 解释执行，翻 1000+ 个类是
     * **分钟级** —— 放在这里同步跑就直接卡死在开屏页（2026-12-14 真机复现过一次）。
     *
     * <p>所以：解密同步做并落 payload 缓存，转换丢到后台线程，本次调用先返回 null
     * （该源本次不可用），转换完成后写 {@code local-v*-<md5>.jar}，下次读取/重启即生效。
     *
     * @return 可直接挂载的 class jar；本次拿不到就返回 null（调用方按"解密失败"处理）
     */
    public static File materialize(File shellJar) {
        if (shellJar == null || !shellJar.isFile()) return null;
        File dir = guardDir();
        String md5 = md5(shellJar);
        if (dir == null || md5.isEmpty()) return null;

        File hit = new File(dir, "local-v" + VERSION + "-" + md5 + ".jar");
        if (hit.isFile() && hit.length() > 0) {
            LogBuffer.info("jar", "端内 Guard 命中缓存 " + hit.getName());
            return hit;
        }

        File payload = new File(dir, "payload-v" + VERSION + "-" + md5 + ".zip");
        if (!payload.isFile() || payload.length() == 0) {
            if (!decrypt(shellJar, payload)) return null;
        } else {
            LogBuffer.info("jar", "端内 Guard 复用已解出的明文包 " + payload.getName());
        }

        /*
         * 后台转换：同一个壳只跑一份，跑完写缓存。失败也清 cache 标记，下次读取可重试。
         */
        synchronized (RUNNING) {
            if (RUNNING.contains(md5)) {
                LogBuffer.info("jar", "端内 Guard：dex→class 正在后台转换（" + md5.substring(0, 8) + "），稍后重新读取即可");
                return null;
            }
            RUNNING.add(md5);
        }
        LogBuffer.info("jar", "端内 Guard：明文包已就绪，dex→class 转后台（Zero 解释执行下需数十秒到数分钟）");
        Thread worker = new Thread(() -> {
            try {
                build(payload, hit);
            } catch (Throwable t) {
                LogBuffer.warn("jar", "端内 Guard 后台转换异常：" + t.getClass().getSimpleName());
            } finally {
                synchronized (RUNNING) {
                    RUNNING.remove(md5);
                }
            }
        }, "guard-build-" + md5.substring(0, 6));
        worker.setDaemon(true);
        worker.start();
        return null;
    }

    /** 这个壳是否有后台转换在跑（调用方据此区分"转换中"与"真失败"）。 */
    public static boolean pending(File shellJar) {
        if (shellJar == null) return false;
        String md5 = md5(shellJar);
        if (md5.isEmpty()) return false;
        synchronized (RUNNING) {
            return RUNNING.contains(md5);
        }
    }

    /**
     * 解壳并写出明文 payload zip（同步，约 4 秒）。
     *
     * @return true = payload 已就绪
     */
    private static boolean decrypt(File shellJar, File payloadOut) {
        File tmp = null;
        try {
            tmp = createTempDir();
            File stage = new File(tmp, "shell");
            File cache = new File(tmp, "cache");
            if (!stage.mkdirs() || !cache.mkdirs()) return false;

            extractAssets(shellJar, stage);
            File so = pickSo(stage);
            File guard = pickGuard(stage);
            if (so == null || guard == null) {
                LogBuffer.warn("jar", "端内 Guard：包里没有 aarch64 壳 so 或 .guard 数据（" + shellJar.getName() + "）");
                return false;
            }
            LogBuffer.info("jar", "端内 Guard 解密：" + shellJar.getName()
                    + "（so=" + so.getName() + " " + so.length() + "B，guard=" + guard.length() + "B）");

            File payload = new File(tmp, "payload.zip");
            long t0 = System.currentTimeMillis();
            String err = IosNative.guardDecrypt(so.getAbsolutePath(), guard.getAbsolutePath(),
                    cache.getAbsolutePath(), payload.getAbsolutePath());
            if (err != null) {
                LogBuffer.warn("jar", "端内 Guard 解密失败：" + err);
                return false;
            }
            if (!payload.isFile() || payload.length() == 0) {
                LogBuffer.warn("jar", "端内 Guard 解密产物为空");
                return false;
            }
            LogBuffer.info("jar", "壳已写出明文包 " + payload.length() + "B，用时 "
                    + (System.currentTimeMillis() - t0) + "ms");

            try {
                Files.copy(payload.toPath(), payloadOut.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable copyFailed) {
                LogBuffer.warn("jar", "端内 Guard：明文包落缓存失败 " + copyFailed.getClass().getSimpleName());
                return false;
            }
            return true;
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard 异常：" + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        } finally {
            deleteTree(tmp);
        }
    }

    /** 后台：剥 assets → 端内 dex2jar → 落缓存。 */
    private static void build(File payload, File dst) {
        File tmp = null;
        File clean = null;
        try {
            tmp = createTempDir();
            clean = new File(tmp, "payload-clean.jar");
            stripAssets(payload, clean);
            File out = new File(tmp, "payload-class.jar");
            long t0 = System.currentTimeMillis();
            String err = convertInProcess(clean, out);
            if (err != null || !out.isFile() || out.length() == 0) {
                LogBuffer.warn("jar", "端内 Guard：dex→class 转换失败 " + (err == null ? "产物为空" : err));
                return;
            }
            Files.copy(out.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            LogBuffer.info("jar", "端内 Guard 转换完成 → " + dst.getName() + "（" + dst.length() + "B，用时 "
                    + (System.currentTimeMillis() - t0) + "ms）。重新读取源包即可挂载。");
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard 转换异常：" + t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            deleteTree(tmp);
            if (clean != null) deleteTree(clean);
        }
    }

    /**
     * 端内 dex→class。iOS 没有 exec，必须走 {@code core.Dex2JvmInProcess}（host-stub 编译，
     * 依赖 jvm/libs 里的 dex2jar）；反射调用是为了让 PC 端编译不依赖 dex2jar 库。
     */
    private static String convertInProcess(File src, File out) {
        try {
            Class<?> c = Class.forName("core.Dex2JvmInProcess");
            Object err = c.getMethod("convert", File.class, File.class).invoke(null, src, out);
            return err == null ? null : String.valueOf(err);
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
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
