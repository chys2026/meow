package core;

import com.googlecode.d2j.dex.Dex2jar;
import com.googlecode.d2j.reader.BaseDexFileReader;
import com.googlecode.d2j.reader.MultiDexFileReader;
import com.googlecode.dex2jar.tools.BaksmaliBaseDexExceptionHandler;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * iOS 端内 dex → class 转换：直接调 dex2jar 库，不 fork 子进程。
 *
 * <p>iOS 没有 exec，宿主进程内的 {@code ProcessBuilder} 必失败；PC/Docker 仍走
 * {@code Dex2Jvm.run()} 的外部命令（独立进程更抗 OOM，且可换版本）。
 * 由 {@code -Dmeow.dex2jar.inprocess=true} 触发，转换器 jar 在应用的 jvm/libs 下。
 *
 * <p>主路径用 {@code Dex2jar.to(Path)} + jdk.zipfs，与 PC 产物一致；嵌入式 JDK 镜像
 * 缺 jdk.zipfs 时才退化成"目录 + 手工 zip"。目录模式要求**大小写敏感**的文件系统：
 * 源包里存在仅大小写不同的类（{@code merge.H.a} 与 {@code merge.h.a}，实测 344 组），
 * 在 NTFS/默认 APFS 上会互相覆盖；iOS 的 APFS 是大小写敏感的。
 * 只做字节码翻译，不加载也不会执行被转换的类。
 */
public final class Dex2JvmInProcess {

    private Dex2JvmInProcess() {
    }

    /**
     * 把 dex jar 转成 class jar。
     *
     * @return null 表示成功；否则是给 {@code _dex2jvm} 提示用的错误描述
     */
    public static String convert(File src, File out) {
        try {
            byte[] bytes = Files.readAllBytes(src.toPath());
            try {
                translate(bytes, out.toPath());
                return patch(out, bytes);
            } catch (IOException e) {
                if (e.getMessage() != null && e.getMessage().contains("zipfs")) {
                    translateToDir(bytes, out.toPath());
                    return patch(out, bytes);
                }
                throw e;
            }
        } catch (Throwable t) {
            String msg = t.getMessage();
            return t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
        }
    }

    /**
     * 补 d2j 的 {@code new Object} 缺陷（见 {@link DexJvmFix}）。
     *
     * <p>这一步以前只在 PC 路径跑，端内产物是原样的 —— 于是 {@code merge/l/h.d}
     * 里"new Object + putfield 写 19 个字段"的越界写一直存在，Zero 下踩坏堆、
     * 搜索时 {@code resolve_invokevirtual} 崩。修补失败不影响转换结果。
     *
     * <p>端内能拿到 dex 字节，所以顺手把每个方法 {@code new-instance} 的真实类型
     * 读出来当"真值"（{@link DexNewTypes}）：推断只能知道"被当成谁用"，
     * 遇到 {@code new x3/i} 却按抽象父类 {@code x3/o} 调用的情况就推不出来。
     */
    private static String patch(File out, byte[] srcDex) {
        String line;
        try {
            DexJvmFix.Result r = DexJvmFix.patchJar(out, DexNewTypes.of(srcDex));
            line = "[dex2jvm] 修补 new Object：" + (r == null ? "jar 不可读写，保持原样" : r.toString());
        } catch (Throwable t) {
            line = "[dex2jvm] 修补 new Object 异常：" + t;
        }
        // 真机上 stdout 基本看不到，走 LogBuffer 才会进 /api/logs 和日志文件
        System.out.println(line);
        try {
            LogBuffer.info("jar", line);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void translate(byte[] dex, Path out) throws IOException {
        BaseDexFileReader reader = MultiDexFileReader.open(dex);
        Dex2jar.from(reader)
                .withExceptionHandler(new BaksmaliBaseDexExceptionHandler())
                .reUseReg(true)
                .topoLogicalSort()
                .skipDebug(false)
                .optimizeSynchronized(true)
                .to(out);
    }

    private static void translateToDir(byte[] dex, Path out) throws Exception {
        Path dir = out.resolveSibling(out.getFileName() + ".classes");
        try {
            deleteTree(dir);
            Files.createDirectories(dir);
            translate(dex, dir);
            zipTree(dir, out);
        } finally {
            try {
                deleteTree(dir);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void zipTree(Path dir, Path out) throws Exception {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir)) {
            s.filter(Files::isRegularFile).forEach(files::add);
        }
        // 固定顺序，产物可复现（缓存键按源 sha 命名，内容不应随机变化）
        files.sort(Comparator.comparing((Path p) -> dir.relativize(p).toString()));
        Files.deleteIfExists(out);
        try (OutputStream fos = new BufferedOutputStream(Files.newOutputStream(out));
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            /*
             * 不压缩（STORED）。
             *
             * iOS 上是 Zero 解释执行，deflate 的 CPU 全落在解释器里 —— 4MB 的
             * class 字节压一遍要十几秒，而 jar 只落一次盘、之后全是读。产物变大
             * （~2MB → ~4MB）换来的时间更值；读的时候也省掉 inflate。
             */
            zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
            for (Path f : files) {
                String name = dir.relativize(f).toString().replace(File.separatorChar, '/');
                zos.putNextEntry(new ZipEntry(name));
                try (InputStream in = Files.newInputStream(f)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            List<Path> all = new ArrayList<>();
            s.forEach(all::add);
            all.sort(Comparator.reverseOrder());
            for (Path p : all) Files.deleteIfExists(p);
        }
    }
}
