package core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Enumeration;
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
            File out = Dex2Jvm.convertLocal(clean);
            if (out == null || !out.isFile() || out.length() == 0 || out.equals(clean)) {
                LogBuffer.warn("jar", "端内 Guard：dex→class 转换失败");
                return null;
            }
            LogBuffer.info("jar", "端内 Guard 解密完成 → " + out.getName() + "（" + out.length() + "B）");
            return out;
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard 异常：" + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        } finally {
            deleteTree(tmp);
        }
    }

    // ---------------------------------------------------------------- 内部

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
