package core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 搜索面包屑：把「当前跑到哪一步」立刻写到盘上。
 *
 * <p>为什么需要它（2026-12-14 真机「一搜索就闪退」）：iOS 上进程被系统直接收走
 * （SIGKILL / 原生栈溢出）时，{@code Documents/jvm.log} 只会**原地截断** ——
 * 没有 FATAL signal、没有 hs_err、没有 Java 栈，最后一行还是上一个线程打的。
 * 那种死法里唯一能活下来的证据，是**已经 fsync 到磁盘**的几行字。
 *
 * <p>代价控制：默认只记「站点级」的关键节点（进入站点 / 返回 / 抛错），
 * 97 个源一轮搜索约 200 行、每行一次 fsync。设置 {@code -Dmeow.trace=0} 可整
 * 体关掉，{@code -Dmeow.trace=2} 打开更细的节点（默认 1）。
 */
public final class SearchTrace {

  private static final Object LOCK = new Object();
  /** 关闭时的快速出口（写失败一次就永久关，避免每条都抛异常拖慢搜索）。 */
  private static volatile boolean enabled = true;
  private static FileOutputStream out;
  private static File file;
  private static long written;

  private SearchTrace() {}

  /** 记录一条面包屑；任何异常都吞掉，绝不影响搜索主流程。 */
  public static void mark(String what) {
    if (!enabled || what == null || what.isEmpty()) return;
    synchronized (LOCK) {
      try {
        if (out == null) {
          File f = target();
          if (f == null) {
            enabled = false;
            return;
          }
          file = f;
          out = new FileOutputStream(f, true);
        }
        String line = (System.currentTimeMillis() % 100000000L) + " "
                + Thread.currentThread().getName() + " " + what + "\n";
        byte[] data = line.getBytes(StandardCharsets.UTF_8);
        out.write(data);
        out.flush();
        out.getFD().sync();
        written += data.length;
        if (written > 4L * 1024L * 1024L) rotate();
      } catch (Throwable t) {
        enabled = false;
        closeQuietly();
      }
    }
  }

  /** 读末尾 {@code maxBytes} 字节（{@code /api/debug/trace} 用）。 */
  public static String tail(int maxBytes) {
    synchronized (LOCK) {
      try {
        File f = file;
        if (f == null || !f.isFile()) {
          File t = target();
          if (t == null || !t.isFile()) return "";
          f = t;
        }
        long len = f.length();
        long from = Math.max(0L, len - Math.max(1024, maxBytes));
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
  }

  /** 采样级别：0 关、1 站点级（默认）、2 更细。 */
  public static boolean verbose() {
    try {
      return Integer.parseInt(System.getProperty("meow.trace", "1")) >= 2;
    } catch (Throwable t) {
      return false;
    }
  }

  // ---------------------------------------------------------------- 内部

  private static File target() {
    if ("0".equals(System.getProperty("meow.trace", "1"))) return null;
    try {
      File f = DataPaths.file("trace/search-trace.log");
      if (f == null) return null;
      File parent = f.getParentFile();
      if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
        return null;
      }
      return f;
    } catch (Throwable t) {
      return null;
    }
  }

  /** 超过 4MB 只留最后 256KB，重启后读到的仍然是崩溃前那一段。 */
  private static void rotate() {
    try {
      closeQuietly();
      File f = file;
      if (f == null || !f.isFile()) return;
      long len = f.length();
      long from = Math.max(0L, len - 262144L);
      byte[] buf = new byte[(int) (len - from)];
      try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
        raf.seek(from);
        raf.readFully(buf);
      }
      try (FileOutputStream replace = new FileOutputStream(f, false)) {
        replace.write(buf);
      }
      written = buf.length;
    } catch (Throwable ignored) {
    }
  }

  private static void closeQuietly() {
    try {
      if (out != null) out.close();
    } catch (Throwable ignored) {
    }
    out = null;
  }
}