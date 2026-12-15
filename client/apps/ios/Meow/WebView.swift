import AVFoundation
import SwiftUI
import UIKit
import WebKit

/// 当前 WKWebView 的弱引用。
///
/// <p>用途：`scenePhase == .active` 时给页面补发一次 `meow:ios-active` 事件。
/// `visibilitychange` 在 iOS 上偶尔早于/晚于 scene 真正 active，播放器靠这个
/// 事件做续播与横屏恢复（2026-11-25 用户报「切后台回来偶尔不自动播」）。
enum WebViewRegistry {
    static weak var view: WKWebView?
}

struct WebView: UIViewRepresentable {
    let url: URL
    let script: String
    var onReady: () -> Void = {}
    var onError: (String) -> Void = { _ in }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.preferences.javaScriptCanOpenWindowsAutomatically = true
        config.websiteDataStore = .default()

        let controller = WKUserContentController()
        if !script.isEmpty {
            controller.addUserScript(WKUserScript(source: script,
                                                  injectionTime: .atDocumentStart,
                                                  forMainFrameOnly: false))
        }
        // 前端诊断通道：页面里的网络级失败（请求没到后端 / 预检失败）连不上
        // 后端日志，只有这里能落到 launch.log。见 api/index.ts 的 webLog()。
        controller.add(context.coordinator, name: "meowLog")
        // 页面 → 原生的控制通道（目前只有转屏：播放页全屏要横屏）。
        controller.add(context.coordinator, name: "meowIos")
        config.userContentController = controller

        let view = WKWebView(frame: .zero, configuration: config)
        WebViewRegistry.view = view
        view.navigationDelegate = context.coordinator
        view.uiDelegate = context.coordinator
        context.coordinator.attachVolumeObserver(view)
        view.isOpaque = false
        view.backgroundColor = .black
        view.scrollView.backgroundColor = .black
        view.scrollView.contentInsetAdjustmentBehavior = .never
        /*
         * 关掉纵向回弹（2026-12-06 用户实报「拖拽时上下出现黑块、顶栏被拽走」）。
         *
         * 回弹是 UIScrollView 的 overscroll：拖出文档边界的区域露的是
         * scrollView.backgroundColor（上面刚设的 .black），所以上下是纯黑；
         * sticky 顶栏在 overscroll 时也顶不住、整页平移。下拉刷新由网页
         * HomeView 自己那套（touchmove 撑高指示条）负责，壳不需要回弹。
         */
        view.scrollView.bounces = false
        view.scrollView.alwaysBounceVertical = false
        /*
         * 原生边缘返回手势（2026-11-25 用户反馈）：之前一直是 false，所以 IPA 里
         * 从左边缘右滑不会回上一页。开着；播放页/直播页会通过 navGesture 桥
         * 临时关掉，避免和横滑调进度、全屏手势打架。
         */
        view.allowsBackForwardNavigationGestures = true
        view.load(URLRequest(url: url))
        return view
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        // webURL 变化会重建视图；这里不重复 load，避免打断播放页。
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
        private let parent: WebView
        /// 系统音量 KVO：侧键/控制中心改音量时推给页面，让播放器图标/滑块跟随。
        /// 只更新 UI，页面不回写系统，避免和硬件键互相打架。
        private var volumeObservation: NSKeyValueObservation?
        private weak var observedWebView: WKWebView?
        /*
         * KVO 在真机上偶发不回调（2026-11 实报"侧键按了底栏不动"），
         * 加 1s 轮询兜底。不按"是否在播"做门槛：真机上会话是否激活不可靠，
         * 门槛一旦判错就完全收不到侧键；0 值另行过滤（见 pollVolume）。
         */
        private var volumePollTimer: Timer?
        private var lastPushedVolume = -1
        /*
         * MPVolumeView 内部 slider 的 KVO：侧键会驱动它，比 outputVolume 可靠
         * （outputVolume 在会话不活跃时恒 0，真机上 KVO 也偶发不回调）。
         * 只在播放页要求接管音量 UI（volumeHud=true）期间挂着。
         */
        private var sliderObservation: NSKeyValueObservation?
        private var sliderRetry = 0

        init(_ parent: WebView) {
            self.parent = parent
        }

        func attachVolumeObserver(_ view: WKWebView) {
            observedWebView = view
            volumeObservation = AVAudioSession.sharedInstance().observe(
                \.outputVolume, options: [.new]
            ) { [weak self] _, change in
                guard let self, let v = change.newValue else { return }
                // KVO 回调线程不保证是主线程：去重/计时都放主线程，避免和轮询打架
                DispatchQueue.main.async {
                    // 自己写 slider 引起的回声不推（拖动中间值晚到会拽回底栏）
                    guard !SystemVolume.recentlyWrote else { return }
                    self.pushVolume(Int((v * 100).rounded()))
                }
            }
            volumePollTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) {
                [weak self] _ in
                self?.pollVolume()
            }
        }

        /// 挂 MPVolumeView 的 slider KVO（窗口/控件没就绪时有限次重试）。
        private func attachSliderObserver() {
            guard sliderObservation == nil else { return }
            SystemVolume.attach()
            if let ob = SystemVolume.observeSlider({ [weak self] pct in
                // slider 的 KVO 线程不保证：统一回主线程去重/推送
                DispatchQueue.main.async { self?.pushVolume(pct) }
            }) {
                sliderObservation = ob
                LaunchLog.write("[web] volume slider observer attached")
                return
            }
            guard sliderRetry < 8 else { return }
            sliderRetry += 1
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                self?.attachSliderObserver()
            }
        }

        /// 轮询兜底：KVO 没触发时也能把侧键改的音量推上去（1s 内到位）。
        private func pollVolume() {
            guard observedWebView != nil else { return }
            // 刚写过 slider：读到的可能是写入前的旧值，跳过这一拍
            guard !SystemVolume.recentlyWrote else { return }
            let pct = Int((AVAudioSession.sharedInstance().outputVolume * 100).rounded())
            /*
             * 0 不推：会话不活跃时 outputVolume 恒为 0，推上去会把播放器的音量
             * UI 误刷成静音（真实静音由 App 自己的滑块/静音按钮维护）。
             * >0 的值只可能是真实系统音量。
             */
            guard pct > 0 else { return }
            pushVolume(pct)
        }

        /// 去重后推给页面：同一音量不重复 eval（轮询 1Hz，不去重会每秒打一次 JS）。
        private func pushVolume(_ pct: Int) {
            guard pct != lastPushedVolume else { return }
            lastPushedVolume = pct
            LaunchLog.write("[web] volume -> \(pct)%")
            DispatchQueue.main.async { [weak self] in
                /*
                 * 同时刷新 `meowIos.volume` 快照：网页的 `systemVolume()`
                 * （静音基线/手势起点）读的就是它，只推回调不刷新会拿到旧值。
                 */
                self?.observedWebView?.evaluateJavaScript(
                    "if(window.meowIos)window.meowIos.volume=\(pct);"
                    + "window.__meowVolumeChanged&&window.__meowVolumeChanged(\(pct),\(pct == 0 ? "true" : "false"))",
                    completionHandler: nil)
            }
        }

        deinit {
            volumeObservation?.invalidate()
            volumePollTimer?.invalidate()
            sliderObservation?.invalidate()
        }

        /// 页面通过 `window.webkit.messageHandlers.*.postMessage(...)` 调原生。
        func userContentController(_ userContentController: WKUserContentController,
                                   didReceive message: WKScriptMessage) {
            switch message.name {
            case "meowLog":
                LaunchLog.write("[web] \(message.body)")
            case "meowIos":
                /*
                 * ★ 以发消息的 WebView 为准（2026-12-08 真机定案）：
                 * `makeUIView` 里存下的实例可能已被 SwiftUI 换掉（回退/重建），
                 * 音量推送全打到旧实例上 —— 网页那边"回推 0 次"，底栏永远不动。
                 * 页面每次 postMessage 都刷新一次，保证推的是真正在跑页面的那个。
                 */
                if let wv = message.webView { observedWebView = wv }
                if let dict = message.body as? [String: Any],
                   let op = dict["op"] as? String {
                    switch op {
                    case "orientation":
                        ShellOrientation.apply(dict["value"] as? String ?? "")
                    case "keepAwake":
                        // 远程调试必须让屏幕别自动锁：息屏 = App 挂起 = 网关端口消失
                        ScreenAwake.apply(dict["value"] as? Bool ?? false)
                    case "volume":
                        // 网页改不了 iOS 系统音量，交给 MPVolumeView（SystemVolume）
                        SystemVolume.set((dict["value"] as? NSNumber)?.intValue ?? 0)
                    case "playing":
                        // 播放状态上报：进后台时只有"在播"才激活音频会话
                        AudioSession.setPlaying(dict["value"] as? Bool ?? false)
                    case "volumeHud":
                        // true = 播放页接管音量 UI（挂 MPVolumeView，抑制系统 HUD）
                        if dict["value"] as? Bool ?? false {
                            SystemVolume.attach()
                            // slider 跟随侧键，是最可靠的音量变化源
                            attachSliderObserver()
                            // 挂上后立刻把真实音量回填快照：启动快照可能读到 0
                            let v = SystemVolume.current()
                            message.webView?.evaluateJavaScript(
                                "if(window.meowIos)window.meowIos.volume=\(v)",
                                completionHandler: nil)
                            // 同时对齐播放器图标/滑块（进播放页时系统可能已被侧键改过）
                            pushVolume(v)
                        } else {
                            sliderObservation?.invalidate()
                            sliderObservation = nil
                            SystemVolume.detach()
                        }
                    case "brightness":
                        // 负数 = 还原进入播放页前的亮度
                        SystemBrightness.set((dict["value"] as? NSNumber)?.intValue ?? -1)
                    case "navGesture":
                        // 播放/直播页关掉边缘返回手势，避免和横滑 seek 冲突
                        message.webView?.allowsBackForwardNavigationGestures =
                            dict["value"] as? Bool ?? true
                    case "powerTimer":
                        // 倒计时（原生计时：JS 切后台会被挂起）
                        PowerTimer.start(seconds: (dict["value"] as? NSNumber)?.intValue ?? 0)
                    case "apiBackend":
                        /*
                         * 后端地址（2026-11-27 真机修正）：落 UserDefaults 之后
                         * **必须由壳重建注入脚本再 reload**。页面自己 reload 只会
                         * 重跑启动时注册的旧脚本，注入的 apiBase 还是旧值 ——
                         * 表现就是「地址刚填上又刷回 127.0.0.1:9978」。
                         * 非法协议（非 http(s)）不重载，保持当前后端不动。
                         *
                         * 空值 = 切回端内：端内 node 的监听可能已被系统回收，
                         * 先把运行时拉齐（对齐 policy.jsRuntime）再重载，否则
                         * 设置页会一直显示「Node 不可用 / CPython 未启用」。
                         */
                        let target = dict["value"] as? String ?? ""
                        if BackendOverride.set(target) {
                            if target.isEmpty {
                                // 端内对齐要探活（最多 6 秒），不能阻塞消息线程
                                Task { @MainActor in Bootstrap.restoreEmbeddedRuntimeThenReload() }
                            } else {
                                Task { @MainActor in Bootstrap.reloadWebWithCurrentBackend() }
                            }
                        }
                    case "notify":
                        Notifier.shared.notify(
                            title: dict["title"] as? String ?? "喵播放器",
                            body: dict["body"] as? String ?? "")
                    /*
                     * 剪贴板与文件导出（2026-12-15）。
                     *
                     * 起因：日志页的「复制」「导出」在 iPhone 上点了毫无反应。
                     * 两个都是 WebKit 的能力边界，不是页面写错：
                     *   · navigator.clipboard 在 WKWebView 里经常抛 NotAllowedError
                     *     （要求 first responder + 用户手势，页面还是 http 源）；
                     *   · `<a download>` 完全不生效——WKWebView 需要自己实现
                     *     WKDownloadDelegate，没实现时点击连报错都没有。
                     * 所以统一由原生落地：粘贴板直接写，文件写 Documents/exports
                     * 再弹系统分享面板（能存到「文件」，也能发给自己）。
                     */
                    case "copyText":
                        UIPasteboard.general.string = dict["text"] as? String ?? ""
                    case "saveText":
                        MeowExporter.saveText(
                            dict["name"] as? String ?? "meow.txt",
                            text: dict["text"] as? String ?? "",
                            from: message.webView)
                    case "saveUrl":
                        MeowExporter.download(
                            dict["url"] as? String ?? "",
                            name: dict["name"] as? String ?? "meow.bin",
                            headers: dict["headers"] as? [String: String] ?? [:],
                            from: message.webView)
                    case "nativeVlc":
                        /*
                         * 原生兜底播放（MKV/AVI/FLV/DTS 等 web 播不了的格式）。
                         * 与 TV 的 openNative 同构：web 侧只在 hasIosNativePlayer()
                         * 为 true 时走这里，失败由原生回传 __meowVlcClosed 让 web 恢复。
                         */
                        NativeVlcPlayer.present(from: message.webView, dict: dict)
                    default:
                        break
                    }
                }
            default:
                break
            }
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            LaunchLog.write("web didFinish")
            parent.onReady()
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            LaunchLog.write("web didFail: \(error.localizedDescription)")
            parent.onError(error.localizedDescription)
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            LaunchLog.write("web didFailProvisional: \(error.localizedDescription)")
            parent.onError(error.localizedDescription)
        }

        /// 渲染/网络进程被系统回收（内存压力下 iOS 会直接杀）。
        ///
        /// 症状是「页面还在但所有图片碎了、按钮点了没反应」或者白屏。WKWebView 不会
        /// 自己恢复，只能 reload —— reload 会重建进程。（2026-11-24 真机反馈）
        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            LaunchLog.write("web content process terminated; reload")
            webView.reload()
        }

        func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                     for navigationAction: WKNavigationAction,
                     windowFeatures: WKWindowFeatures) -> WKWebView? {
            if navigationAction.targetFrame == nil {
                webView.load(navigationAction.request)
            }
            return nil
        }
    }
}

/**
 * 网页导出的原生落地：剪贴板之外的唯一可靠出口。
 *
 * <p>文件统一写 `Documents/exports/`（用户能在「文件」App 的 Meow 目录下看到），
 * 写完立刻弹系统分享面板——「存到文件」「发给自己」两条路都通，不需要再造 UI。
 */
enum MeowExporter {

    /// 安全的文件名：去掉路径分隔符，避免写到 exports 之外
    private static func safeName(_ name: String) -> String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = trimmed.isEmpty ? "meow.txt" : trimmed
        return base.replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "..", with: "_")
    }

    private static func exportsDir() -> URL? {
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        else { return nil }
        let dir = docs.appendingPathComponent("exports", isDirectory: true)
        if !FileManager.default.fileExists(atPath: dir.path) {
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return dir
    }

    static func saveText(_ name: String, text: String, from view: UIView?) {
        guard let dir = exportsDir() else { return }
        let url = dir.appendingPathComponent(safeName(name))
        do {
            try text.write(to: url, atomically: true, encoding: .utf8)
            LaunchLog.write("export text \(url.lastPathComponent) \(text.utf8.count)B")
            presentShare(url, from: view)
        } catch {
            LaunchLog.write("export text fail: \(error.localizedDescription)")
        }
    }

    /// 由原生下载（诊断包 zip 这类二进制）。必须带 headers：自部署设了
    /// authToken 时诊断包端点也要令牌，而原生请求不共享页面的 localStorage。
    static func download(_ raw: String, name: String, headers: [String: String], from view: UIView?) {
        guard let u = URL(string: raw), let dir = exportsDir() else {
            LaunchLog.write("export url invalid: \(raw)")
            return
        }
        var req = URLRequest(url: u)
        req.timeoutInterval = 30
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        URLSession.shared.downloadTask(with: req) { tmp, resp, err in
            guard let tmp = tmp else {
                LaunchLog.write("export url fail: \(err?.localizedDescription ?? "no data")")
                return
            }
            let dst = dir.appendingPathComponent(safeName(name))
            try? FileManager.default.removeItem(at: dst)
            do {
                try FileManager.default.moveItem(at: tmp, to: dst)
                LaunchLog.write("export url ok \(dst.lastPathComponent) "
                                + "\((resp as? HTTPURLResponse)?.statusCode ?? 0)")
                DispatchQueue.main.async { presentShare(dst, from: view) }
            } catch {
                LaunchLog.write("export url move fail: \(error.localizedDescription)")
            }
        }.resume()
    }

    private static func presentShare(_ url: URL, from view: UIView?) {
        DispatchQueue.main.async {
            let sheet = UIActivityViewController(activityItems: [url], applicationActivities: nil)
            guard let host = view?.window?.rootViewController ?? topRoot() else { return }
            var top = host
            while let presented = top.presentedViewController { top = presented }
            // iPad 上必须给锚点，否则 present 会崩
            if let pop = sheet.popoverPresentationController {
                pop.sourceView = view ?? top.view
                pop.sourceRect = CGRect(x: (view?.bounds.midX ?? 0),
                                        y: (view?.bounds.midY ?? 0),
                                        width: 1, height: 1)
                pop.permittedArrowDirections = []
            }
            top.present(sheet, animated: true)
        }
    }

    private static func topRoot() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let window = scenes.flatMap { $0.windows }.first { $0.isKeyWindow }
        return window?.rootViewController
    }
}
