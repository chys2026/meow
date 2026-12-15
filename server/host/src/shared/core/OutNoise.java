package core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;

/**
 * 把第三方（壳载荷、guard 蜘蛛）打进来的固定噪声行从 stdout/stderr 里滤掉。
 *
 * <p><b>为什么在 Java 层做而不是改日志面板</b>：端上 stdout 被 freopen 到
 * {@code Documents/jvm.log}，一行都跑不掉。壳载荷（Wex 系列）自带一个迷你 HTTP
 * 服务，每个请求打五行：
 * <pre>
 * [server] Using direct connection IP: 127.0.0.1
 * [system] [server] request url: "http://127.0.0.1/health"
 * [system] [server] request path: /health
 * [system] [server] client ip: 127.0.0.1
 * [system] [server] Invalid token in path: /health
 * </pre>
 * 心跳 1s 一次，一天能把 jvm.log 写到几十 MB（2026-12-15 实测单次会话 34MB），
 * 真正有用的栈被埋在中间。在 System.out 这层丢最省事，也不用改 native。
 *
 * <p>只丢**已知且无信息量**的前缀，其它一律原样透传——宁可漏掉噪声，
 * 也不要把一次真实异常吞掉。
 */
public final class OutNoise {

    private OutNoise() {
    }

    /** 需要丢弃的行首（trim 前比较，允许前导空白）。 */
    private static final String[] DROP_PREFIX = {
            "[server] Using direct connection IP",
            "[system] [server] request url:",
            "[system] [server] request path:",
            "[system] [server] client ip:",
            "[system] [server] Invalid token in path:",
            "[system] [server] request body:",
    };

    private static boolean installed;

    /** 幂等；在 {@code ApiServer.main} 最前面调一次。 */
    public static synchronized void install() {
        if (installed) return;
        installed = true;
        try {
            System.setOut(wrap(System.out));
            System.setErr(wrap(System.err));
        } catch (Throwable ignored) {
            /* 装不上就维持原状：这只是降噪，不能影响启动 */
        }
    }

    private static PrintStream wrap(PrintStream sink) throws UnsupportedEncodingException {
        return new PrintStream(new LineFilter(sink), true, "UTF-8");
    }

    /** 命中即丢。 */
    static boolean drop(String line) {
        String t = line.trim();
        if (t.isEmpty()) return false;
        for (String p : DROP_PREFIX) {
            if (t.startsWith(p)) return true;
        }
        return false;
    }

    /**
     * 按行过滤的 OutputStream。
     *
     * <p>行宽上限 {@link #MAX_LINE}：超过就当"这一行永远不会结束"直接放掉，
     * 避免有人在没有换行的循环里 print 把内存吃光。
     */
    private static final class LineFilter extends OutputStream {

        private static final int MAX_LINE = 8192;

        private final PrintStream sink;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(256);

        LineFilter(PrintStream sink) {
            this.sink = sink;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException {
            for (int i = 0; i < len; i++) {
                byte c = b[off + i];
                if (c == '\n') {
                    emit();
                } else {
                    line.write(c);
                    if (line.size() >= MAX_LINE) emit();
                }
            }
        }

        private void emit() throws IOException {
            if (line.size() == 0) {
                sink.write('\n');
                sink.flush();
                return;
            }
            String text = new String(line.toByteArray(), "UTF-8");
            line.reset();
            if (drop(text)) return;
            sink.print(text);
            sink.write('\n');
            sink.flush();
        }

        @Override
        public synchronized void flush() throws IOException {
            /* 半行不急着吐：等换行再判，否则会被切成两段漏判 */
            sink.flush();
        }
    }
}