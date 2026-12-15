package core;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

/**
 * 给 OkHttp 用的 DNS：系统解析优先，但带超时预算 + DoH 兜底（见 {@link Doh}）。
 *
 * <p><b>为什么需要</b>：OkHttp 的 {@code connectTimeout} <b>不覆盖 DNS 查询</b>，
 * 域名解析卡住时调用线程就干等着。2026-12-15 真机实测两处都栽在这上面：
 * <ul>
 *   <li>网盘扫码登录：{@code uop.quark.cn} 解析不到，前端弹层一直"加载中"，用户
 *       看到的是"拉二维码超时"（此时根本还没建连，报错都来不及）；</li>
 *   <li>站点抓取：同一个 DNS 抖动窗口里，一次首页请求就能挂 25~30 秒。</li>
 * </ul>
 * 系统 DNS 正常时这里等于直通（{@link Doh#resolveWithFallback} 先问系统、命中就返回），
 * 只有它真挂了才多花一次 DoH 往返（移动端封顶 2.5s），换来"解析失败"能被快速判定。
 *
 * <p>不挂在 {@code Outbound} 上：那是代理选择器的职责，DNS 是另一件事。
 */
public final class SafeDns implements okhttp3.Dns {

    public static final SafeDns INSTANCE = new SafeDns();

    private SafeDns() {
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        if (hostname == null || hostname.isEmpty()) {
            throw new UnknownHostException("empty host");
        }
        InetAddress[] got = Doh.resolveWithFallback(hostname, null);
        if (got == null || got.length == 0) {
            throw new UnknownHostException(hostname + "（系统 DNS 与 DoH 均未解析出地址）");
        }
        return Arrays.asList(got);
    }
}