// 模拟器包（MeowSim）没有 Node/CPython 运行时，整个监管器随之下线。
#if !targetEnvironment(simulator)
import Foundation
import Darwin

/// 端内运行时的健康状态。三态与宿主 `ApiServer.probeState` 同义：
/// `up` = 收到了 HTTP 响应；`busy` = 连得上但没回包（线程池/源脚本忙）；
/// `down` = 连不上（监听没了）。`busy` **绝不当死**——按死处理会重绑并掐掉
/// 在途请求（宿主 2026-11-24 真机踩过）。
enum RuntimeState: String {
    case up
    case busy
    case down
    case unknown
}

/// 端内三个运行时的统一观测 + 指针修正。
///
/// <p>**为什么要有它**（2026-11-30）：JVM / CPython / Node 各自都能自愈了，
/// 但"谁真的活着"原来散在三个文件里各探各的（`JvmBridge.kickWatchdog`、
/// `PythonRuntime.ensureRunning`、`NodeBridge.ensureServing`），而两个指针
/// （`policy.json` 的 `jsRuntime`、`gateway/danmaku-host.txt`）有四个写者，
/// 回前台时互相覆盖。这里收成一处：
///   · 各运行时**自己**负责重生（JVM 重建监听 / pyrt 内部 supervisor /
///     node 入口脚本 supervisor），本类只观测，不重入任何运行时；
///   · 只有本类写那两个指针，且只按真实探活结果写；
///   · 回前台 / 前台每 15s 刷一次，日志一行 `[rt] jvm=… py=… drpy=… danmu=…`。
///
/// <p>探法是裸 TCP（与 `ApiServer.probeState` 同一套超时与判据）：
/// connect 1.2s，读首字节 `H` 2.5s。不用 URLSession 是因为它分不清
/// "连不上"和"连上但慢"。
final class RuntimeSupervisor {
    static let shared = RuntimeSupervisor()

    /// 端内 JVM 网关端口（Bootstrap 起的 ApiServer）
    static let jvmPort: UInt16 = 9978

    private let probeQueue = DispatchQueue(label: "com.meow.ios.runtime-probe",
                                           qos: .utility, attributes: .concurrent)
    private let lock = NSLock()
    /// 同一个时刻只跑一轮探活，避免回前台 + 定时器 + 设置页同时打
    private var refreshing = false
    private var timer: Timer?
    private var lastLine = ""

    private(set) var jvm: RuntimeState = .unknown
    private(set) var pyrt: RuntimeState = .unknown
    private(set) var drpy: RuntimeState = .unknown
    private(set) var danmu: RuntimeState = .unknown

    private init() {}

    /// 前台定时探活。挂起期间 Timer 不跑，回前台由 Bootstrap 主动刷一次。
    func start() {
        lock.lock()
        defer { lock.unlock() }
        if timer != nil { return }
        let t = Timer.scheduledTimer(withTimeInterval: 15, repeats: true) { [weak self] _ in
            self?.refresh(reason: "tick")
        }
        // 允许系统合并定时器，省电且不影响判据
        t.tolerance = 4
        timer = t
    }

    /// 立刻刷一轮（回前台 / 切后端 / 定时）。
    ///
    /// - Parameter reason: 只影响日志：`tick` 且状态没变时不打日志。
    func refresh(reason: String) {
        lock.lock()
        if refreshing {
            lock.unlock()
            return
        }
        refreshing = true
        lock.unlock()

        let box = StateBox()
        let group = DispatchGroup()

        func spawn(_ key: String, port: UInt16, path: String, enabled: Bool = true) {
            guard enabled else {
                box.set(key, .unknown)
                return
            }
            group.enter()
            probeQueue.async {
                box.set(key, Self.probe(port: port, path: path))
                group.leave()
            }
        }

        spawn("jvm", port: Self.jvmPort, path: "/api/_hb",
              enabled: JvmBridge.isAvailable() && JvmBridge.isRunning())
        spawn("py", port: UInt16(PythonRuntime.port), path: "/health",
              enabled: PythonRuntime.isStarted())
        spawn("drpy", port: UInt16(NodeBridge.drpyPort), path: "/health",
              enabled: NodeBridge.isStarted())
        spawn("danmu", port: UInt16(NodeBridge.danmuPort), path: "/health",
              enabled: NodeBridge.isStarted())

        group.notify(queue: probeQueue) { [weak self] in
            guard let self else { return }
            let snapshot = (box.get("jvm"), box.get("py"), box.get("drpy"), box.get("danmu"))
            self.apply(snapshot.0, snapshot.1, snapshot.2, snapshot.3)
            self.lock.lock()
            self.refreshing = false
            self.lock.unlock()
        }
    }

    // MARK: - 指针修正（唯一写者）

    private func apply(_ jvm: RuntimeState, _ py: RuntimeState,
                       _ drpy: RuntimeState, _ danmu: RuntimeState) {
        let pyWasUp = self.pyrt == .up
        self.jvm = jvm
        self.pyrt = py
        self.drpy = drpy
        self.danmu = danmu

        /*
         * pyrt 刚恢复：把 policy.pyRuntime.state 拉回 running。
         * 自愈在解释器内部完成，不会自己改 policy；启动期若记成 failed，
         * 不修这一下设置页会一直显示红字（实际已经能用）。
         */
        if py == .up && !pyWasUp {
            PythonRuntime.markHealthy()
        }

        /*
         * 弹幕指针：`up`/`busy` 都算"服务在"。
         * busy 说明端口还在、只是这次没及时回包——摘掉指针会让用户从端内聚合
         * 掉回内置源，属于误伤。
         */
        NodeBridge.setDanmakuAvailable(danmu == .up || danmu == .busy)

        /*
         * jsRuntime 指针：pyrt 优先（它同时转发 .js），否则 drpy。
         * 只在能回包/连着的情况下写；都不活就保持原值（下次冷启动会重写），
         * 免得把用户手配的地址或正在恢复的运行时来回翻。
         * writeJsRuntime 内部会保留非 loopback 的自定义地址。
         */
        if py == .up || py == .busy {
            NodeBridge.writeJsRuntime(url: "http://127.0.0.1:\(PythonRuntime.port)")
        } else if drpy == .up || drpy == .busy {
            NodeBridge.writeJsRuntime(url: "http://127.0.0.1:\(NodeBridge.drpyPort)")
        }
        /*
         * park:/hgx: 引擎指针：只跟 drpy 走（pyrt 转发 .js，但没有 Node 引擎）。
         * 与上面两个分支并列而不是二选一 —— jsRuntime 可能指向 pyrt，而
         * parkRuntimeAddr 必须指向 drpy，两个键同时存在才是对的。
         */
        if drpy == .up || drpy == .busy {
            NodeBridge.writeEngineRuntimes(url: "http://127.0.0.1:\(NodeBridge.drpyPort)")
        }

        let line = "[rt] jvm=\(jvm.rawValue) py=\(py.rawValue) drpy=\(drpy.rawValue) danmu=\(danmu.rawValue)"
        if line != lastLine {
            lastLine = line
            LaunchLog.write(line)
        }
    }

    // MARK: - 三态探针（与 ApiServer.probeState 同判据）

    private static func probe(port: UInt16, path: String) -> RuntimeState {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return .down }
        defer { close(fd) }

        /*
         * connect 必须有 1.2s 上限：对端"在 listen 但 backlog 满"时，阻塞式
         * connect 会按系统默认（近 75 秒）挂着，把整轮探活拖死。
         * 非阻塞 connect + poll(1.2s) + SO_ERROR 才是宿主 Java 侧
         * `s.connect(addr, 1200)` 的等价物。
         */
        let flags = fcntl(fd, F_GETFL, 0)
        _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let rc = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                connect(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if rc != 0 {
            guard errno == EINPROGRESS else { return .down }
            var pfd = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
            if poll(&pfd, 1, 1200) <= 0 { return .down }
            var soError: Int32 = 0
            var len = socklen_t(MemoryLayout<Int32>.size)
            getsockopt(fd, SOL_SOCKET, SO_ERROR, &soError, &len)
            if soError != 0 { return .down }
        }
        // 回到阻塞模式（后面的 read 用 SO_RCVTIMEO 限时）
        _ = fcntl(fd, F_SETFL, flags)

        var tv = timeval(tv_sec: 2, tv_usec: 500_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        let req = "GET \(path) HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
        _ = req.withCString { write(fd, $0, strlen($0)) }

        var byte: UInt8 = 0
        let n = read(fd, &byte, 1)
        if n == 1 {
            // 首字节必须是 'H'（HTTP/1.x 状态行）；别的字节说明端口上是别的东西
            return byte == UInt8(ascii: "H") ? .up : .busy
        }
        // 连上了但读超时/被对端关闭 = 忙（与宿主 probeState 的 0 同义）
        return .busy
    }
}

/// DispatchGroup 各分支写结果用的小锁盒（Swift 里没有内建原子字典）。
private final class StateBox {
    private let lock = NSLock()
    private var values: [String: RuntimeState] = [:]

    func set(_ key: String, _ state: RuntimeState) {
        lock.lock()
        values[key] = state
        lock.unlock()
    }

    func get(_ key: String) -> RuntimeState {
        lock.lock()
        defer { lock.unlock() }
        return values[key] ?? .unknown
    }
}

#else

import Foundation

/// 模拟器包占位：没有端内 Node/CPython，监管器不做任何事。
final class RuntimeSupervisor {
    static let shared = RuntimeSupervisor()

    func start() {}
    func refresh(reason: String) {}
}

#endif
