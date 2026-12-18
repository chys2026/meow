# 播放与转码

播放链路的复杂度集中在两个判断上：**这次失败该换线还是转码**，以及**倍速下要不要降档**。
两者都抽成了纯函数（`playError.ts` / `playbackPolicy.ts`），可以用单测钉死边界。

> 代码引用按**符号名**找（函数名 + 文件）；行号会随改动漂移，引用前先 grep，不要按行号找。

## 一、错误分八类

`client/apps/web/src/components/player/playError.ts`：

```ts
export type PlayErrorKind =
  | 'media'    // 解码/容器不支持（MEDIA_ERROR、video.error 3/4）
  | 'network'  // 清单/分片网络错误（重试耗尽、连接断开）
  | 'timeout'  // 起播看门狗超时（连清单/首帧都没拿到）
  | 'stall'    // 清单能开、分片全部失败（假死）
  | 'http'     // 源站返回 4xx（404/410/403 等）
  | 'fake'     // 源站把分片换成了图片（伪流）
  | 'src'      // 地址本身不是媒体（解析器给错）
  | 'unknown'
```

`VideoPlayer` 的分类：`video.error` 2→`network`、3→`media`、4→`src`
（`VideoPlayer.vue` 的 `MediaError` 映射）；hls.js 只给 detail 字符串，`classifyHlsDetail()`
按关键字猜：4xx→`http`、5xx→`network`，`bufferAppend/decode/remux`→`media`，`bufferStalled`→`stall`，
其余→`network`（`VideoPlayer.vue`）。**宁可归 network 去换线，也不要把抖动错归成 media 白等转码**。

## 二、转码只在三类失败时走

只有 `shouldTranscode()` 为真的 `media` / `src` / `fake` 值得转码——**同一集在不同源上的
编码基本一样**，换源大概率还是同一个编码：

| 错误 | 换线有用吗 | 转码有用吗 | 为什么 |
|---|---|---|---|
| `media` | ❌ | ✅ | 编码/容器问题，换源大概率还是同一个编码 |
| `src` | ❌ | ✅ | 地址给错了，转码不解决根因但能兜住 |
| `fake` | ❌ | ✅ | 分片是图片，只能靠转码后的代理路径绕 |
| `network` / `timeout` / `stall` / `http` | ✅ | ❌ | 源站或网络问题，换线立刻见效 |

- 可转码的三类**先转码、只试一次**（`transcodeTried`）；其余先换线，没有未试过的线路才停
  错误页。转码前 `transcodeAvailable()` 探 ffmpeg——TV 网关常没有，文案要给可执行建议。
- **首次响应只代表任务排上**（`state=running`、`playlist` 为空），必须每 2s 轮询 status
  等 `playlist` 出现。两路共用同一套等待：基线 120s，转出有进展每次续 60s，上限 600s
  （`api/library.ts` 的 `TRANSCODE_BASE_MS` / `TRANSCODE_EXTEND_MS` / `TRANSCODE_CAP_MS`）。
- **返回里带 `duration`**（源真实总时长）：转码未完成时 `video.duration` 只是已转出时长，
  进度条必须用 `duration`（`api/library.ts` 的 `TranscodeResult.duration`、`VideoPlayer.vue`
  按真实时长优先取值）。
- 产物是增量 HLS，前几个分片就绪即可起播，可边转边看；**源文件不动**。
- 片库没有"线路"概念：失败时传 `lib + path` 让后端自己读文件转码。不能把 `127.0.0.1`
  的流（被 SSRF 防线拒）或 SMB 地址交给 ffmpeg。

### 转码入口的两个硬约束（2026-11-23 咕噜4K 实报）

后端拉流的是**另一个进程**，前端能播不等于 ffmpeg 能拉。两件事必须随请求带上：

1. **源站请求头**：`/api/transcode?src=…&header=…`（`Transcode.ensure(src, false, headerJson)`）。
   点播线路常校验 UA/Referer；ffmpeg 侧转成 `-user_agent` / `-headers`。
   前端在 `PlayView.vue` 的 `tryTranscode()` 里从 `play.value.header` 透传。
2. **伪装扩展名的 HLS**：部分源把 TS 分片写成 `.png`（响应 `image/png`）。ffmpeg 7 起
   `extension_picky` 默认 true 会直接拒；按 major 给 `-extension_picky 0`（≥7）或
   `-allowed_extensions ALL`（≤6）。**参数名互不兼容**，传错会让 ffmpeg 以
   `Option not found` 不启动，所以要版本门控（`addHttpInputOptions`）。

实测（OECT RK3566）：4K HEVC 10-bit → 1080p H.264/AAC，`rkmpp` 硬解硬编 **1.6–1.8 倍速**，
首片约 15 秒，ffmpeg 单进程约 27% CPU / 66MB RSS。

### 播放中卡缓冲：先判"洞"，不要转码（2026-11-23 用户实报）

现象是「同一集某一段很顺、某一段直接不动」，面板里 `lastError=bufferStalledError`。
**不是网络抖动**：抖动是瞬时的，而这是播放点落进了缓冲区空洞或后续分片不再增长。

| 成因 | 判据 | 处理 |
|---|---|---|
| 分片时间戳不连续留下空洞 | `bufferStalledError` + 前后分片都正常 | hls.js 只处理 `maxBufferHole=0.5` 内的空隙；更大要自己跳 |
| 源站 token 中途过期 | 后续分片 403、`frags` 停在某一片 | 4xx 走换线（已有） |
| 转码任务被抢占/空闲取消 | 后端 job `cancelled`、清单停止增长 | 换线或重试；轮询状态能暴露 |
| 解码/性能跟不上 | `currentTime` 不走但 `bufferedAhead` 很大 | 降档/换线路，转码救不了 |

现在播放器有三层自愈：非致命 `bufferStalledError` 主动跳洞（≤10 秒，每源最多 3 次）→
播放进度看门狗（2 秒一次，5 秒不动就先跳洞、再重拉取流两次）→ 报 `stall` 交给换线。
**`bufferStalledError` 绝不能归成 `media`**：那会把已经能播的流送去做一次无意义的转码。

三处补充（2026-11-23）：

- **token 中途过期**：已播过分片后遇 403/401 → 播放器发 `stale-src`，父组件重新调
  `/api/{site}/play` 拿新地址，`seekAt` 回到原位置续播（每源一次，失败落回换线）。
- **事件上报**：`buffer_hole` / `buffer_stall` / `token_stale` 节流上报到
  `POST /api/state/player-events`（JSONL 落盘、2MB 轮转、只存 host 不存 URL）；
  `GET` 同一路径返回 `total / byKind / bySite / recent 20`，用来找"哪个源容易出洞"。
- **跳片尾**：不再把 `currentTime` 拉到 `duration-1`（用户看到的是"先跳最后一秒"），
  直接发 `ended`，最终进度用 `pos=duration` 上报 → 父组件清掉续播点。

### 两台设备抢 4K：拒绝而不是杀掉正在看的

`stopOtherJobs` 的硬件抢占加了保护：30 秒内有分片访问（播放器 5 秒一轮询）的任务
视为"真的在看"，新硬件任务不杀它，直接返回 `hw_busy`。软件任务仍按原规则（不打断
正在观看的旧任务）。

前端不把 `hw_busy` 丢成错误页（那等于逼用户换片），而是在播放页底部弹选择条：

- **排队重试**：每 15 秒重试一次、最多 20 次（5 分钟）；等对方退出/暂停后自动起播。
- **换线路**：自动挑一个名称不含 `4K/2160/UHD/原盘` 的线路，保持当前集。
- 两条都走真实逻辑：`startBusyQueue()` / `switchLine()`，没有假按钮；
  `busyRetrying` 必须是 `ref`（普通变量改值不会触发 Vue 重渲染，实测文案会停在
  「另一台设备正在转 4K」不动）。

### 能力优先：不按「10-bit」一刀切（2026-11-24）

旧逻辑只要 pixfmt 是 10-bit 就转码，把 HEVC Main10（4K HDR 的标准编码）也判死：
PC 的 WebView2 实测能解 `hvc1.2.4.L153.B0`（`MediaSource.isTypeSupported` = true），
却仍被砍成 1080p 8-bit —— 用户看到的就是"都被降画质了"。

现在 `utils/playRoute.ts` 按**设备实测能力**决策，`highBit` 只对 **H.264 Hi10P**
（WebView 与电视硬解的共同盲区）成立：

- 端侧探测：`utils/codecCaps.ts` 用 `MediaSource.isTypeSupported` 按
  codec/profile/位深实测（Chromium / Android WebView；Safari 走原生 HLS，不探测）。
- HEVC Main10 / AV1 10-bit：能解 → 直连；电视有原生桥 → 原生（原画）；
  都没有才转码。探测不到时按"能解"处理，失败由运行时兜底。
- 探测结果只影响**片库**（点播没有 probe，仍走直连 + 运行时兜底）。

### 原画转封装（remux）：视频 copy，只转音频

片库里 4K HEVC + AC3/DTS 的文件，旧逻辑整条重编码（4K→1080p）。现在 PC/网页侧
只要"视频能解、只有音频解不了"，就走 **remux**：后端 `-c:v copy` + 音频 AAC，
画面零损失。前端在 `PlayView` 的 `allowRemux`（仅片库）打开时才走这条路，
并带 `copy=1`；后端 `applyCopyPreference()` 只对 h264/hevc/av1 放宽 copy。

**硬门槛**：请求了 copy 就必须 `copyVideo=true` 且输出高度不低于源画面，
否则取消任务、保持原样播放 —— 宁可不自愈，也不静默降画质。

### 高丢帧自愈：原分辨率显卡重编（repair，2026-11-24 定案）

实测某 4K 源：整段 GOP 全是 B 帧（一集 125 帧里 124 个 B、`has_b_frames=5`），
Chromium/WebView2 **解得出但渲染器稳定丢 28% 帧**（25fps 只出 17fps）；同一画面
用 NVENC 重编一遍（仍是 4K HEVC）丢帧 0。对照实验：换容器（TS→MP4）、去音轨、
`avoid_negative_ts`、`copy` 全部无效；换 H.264 4K 或干净的 HEVC 4K 都不丢。

所以自愈**不能再走原画转封装（copy）**——copy 保留码流结构，重封装后照样丢。
现在 `VideoPlayer` 每 3 秒采样 `getVideoPlaybackQuality()`，起播 15 秒内不判、缓冲垫 <4s 不判，
连续两窗丢帧率 >15% 才发 `high-drop`，父组件请求 **repair**：

- 后端 `hlsCommand` 的 repair 分支：**保持源分辨率**（不加任何 `-vf scale`），
  用显卡编码（NVENC → QSV → AMF，HEVC 优先），按源高度给码率
  （4K 16M / 1440p 10M / 1080p 6M）；NVENC 还要 `-forced-idr 1`，
  否则关键帧 10 秒一个、分片全是 10 秒，起播多等 10 秒。
- 没有硬件编码器时**直接失败**（`no_repair_encoder`），前端恢复原样播放并说明原因——
  绝不偷偷缩到 1080p（那是用户明确拒绝的降级），也不做软件 4K 重编（追不上实时）。
- **模式参与幂等键**：`idFor(src, copy, repair)`，copy / repair 的产物不能与普通转码
  互相复用；status / DELETE / start 必须带同一模式，否则会查到别的任务、停错进程。
- 前端硬门槛：repair 输出高度低于源画面就取消并保持原样播放。
- 用**播放器当前选中的那一档变体地址**（`hls.levels[i].url`）而不是母清单：
  母清单会让 ffmpeg 选到第一个变体（常见 1080p）。代理后的 level url
  （`/api/proxy/stream?url=…`）要先还原成源站地址，否则 SSRF 防线会拒。
- 后端 `action=caps` 增加 `encoders` / `hwEnc`，前端据此判断能不能原分辨率修丢帧。

片库同样走这条路（`ensureLocal` 的 repair 分支是同一套命令）。

### 中途修复：`-ss` 快进 + 黑场填充（2026-11-24 二轮）

用户往往看到第 10 分钟才丢帧。如果 repair 从 0 起转，要等转码追上播放点
（4K 实测约 4 倍速，10 分钟内容要 2-3 分钟），期间播放器 seek 到当前位置会卡住。
现在 repair 支持 `start=N`：

- 后端在 `-i` **之前**加 `-ss N`（输入快进，实测远程 4K HLS `-ss 390` 再编 6 秒只要 5 秒）。
- 用 2 秒生成 `0..N` 的 **640×360 黑场填充**（lavfi，700 秒约 2 秒/4MB），
  `#EXT-X-DISCONTINUITY` 之后接真实内容；`index.m3u8` 由 `composeMerged()` 动态合并。
- 这样清单总时长、进度条、弹幕、字幕全是**绝对时间**，前端不需要任何偏移换算；
  代价是往回拖到修复点之前是黑屏。
- 前端切换后 seek 到 `start+2`（转码刚起步，seek 回当前点会落在未转出的分片）；
  起点取**播放器实时位置**而不是 `lastTickPos`（进度回调 5 秒一次，刚拖动过会取到旧值）。
- 幂等键仍是 `(src, repair)`，不包含 start：同一集只修一次，后续复用产物。

失败分两类：`probe_failed`（上游超时/限流，可以重试）与 `no_repair_encoder`
（没有硬件编码器，重试无意义）。前端对前者最多重试 3 次、间隔 15 秒；
`no_repair_encoder` 不重试，恢复原样播放并说明原因。

复用磁盘上已完成的产物时（应用重启后）也必须补齐 `probeSnap` / `copyVideo` /
`outHeight` / `startOffset`，否则 copy/repair 的前端硬门槛会拿到空值。

### 低端设备收敛（2026-11-24 二轮）

三个上限，避免"在弱设备上修一次反而更糟"：

1. **码率跟随源**：`min(按高度 cap, max(floor, 源码率×1.5))`；探不到源码率（HLS 常见）
   用 cap 的 75%。4K cap 16M、H.264 4K 封 12M；峰值为目标的 1.25 倍（NVENC 的 VBV 在 2 秒分片里会贴近 maxrate）。
   原来固定 4K=16M，会把 3~4M 的在线源放大 4~5 倍（一集 5GB、弱 Wi-Fi 直接缓冲）。
2. **同编码优先 + 客户端能力门禁**：H.264 源先出 H.264；HEVC/AV1 源在客户端能解 HEVC
   时出 HEVC，否则出 H.264。前端按 `codecCaps` 传 `hev=0/1`（旧客户端不传，按 1
   保持原行为）。这样低端 TV 不会收到自己解不了的 HEVC 修复流。
3. **丢帧判定收紧**：起播 15 秒内不判；3 秒一窗，**连续两窗**都 >15% 才报；
   缓冲垫 <4 秒归为网络/缓冲问题不报（避免弱设备起播抖动/网络抖动白转一次 4K）。

低端 NAS（RK3566 等）没有 NVENC/QSV/AMF → `no_repair_encoder`，根本不启动 repair，
只多几次 ffprobe；TV 原生播放器不走这套检测。


### TV 原生能力：HEVC Main10 不转码（#12 / TV-1，2026-11-24）

Android WebView 的 `MediaSource.isTypeSupported` 经常不报 HEVC Main10，
但同一台机器的 ExoPlayer 走 MediaCodec 能硬解。只按 WebView 判就是
"4K HDR 一律转码 → 1080p 8-bit"，用户看到的就是"片库都被降画质了"。

现在 TV 壳提供 `nativeCaps()`（`TvBridge.java`，MediaCodecList 实测）：

- 返回 `video / highBitVideo / audio` 三个数组；`highBitVideo` 只在
  decoder 的 profileLevels 里出现 `HEVCProfileMain10*` / `AV1ProfileMain10*`
  时才标记 —— 设备有 HEVC 不等于能解 10-bit。
- Web 侧 `nativeCodecCaps()` 解析并缓存；老壳没有这个方法 → `probed=false`。
- `resolvePlaybackRoute()` 新增 `nativeCaps` 输入：**WebView 解不了、原生能解
  → 自动 `native`**（整页原生播放，原画）；原生也解不了 → 转码；
  WebView 能解但只有音轨超纲 → 保持旧语义（提示一次 / 开了"无声自动原生"才自动）。
- 老壳（无能力表）行为完全不变，避免升级过程中把能播的片判死。

### 线路预检 + 健康排序 + 看门狗分档（#16）

死线路的实际成本原来是 12–45 秒（起播 20s / 假死 12s / 总窗口 45s）。
现在三件事一起收敛：

1. **起播前预检**：`GET /api/line/probe?url=…&header=…`，后端
   `Range: bytes=0-1` + 2 秒超时。2xx/3xx → ok；4xx/5xx/连接失败 → dead，
   前端立刻换下一条，不再进播放器看门狗。`parse>0` 的线路不预检
   （解析器给的地址不是最终流）；`unknown`（超时/老后端/私网）继续正常播放。
2. **健康记忆**（`stores/lineHealth.ts`，`meow.line.health.v1`，按站 × 线路名）：
   progress 真的推进 >3s 记成功；起播失败/预检 dead/取地址失败记失败。
   成功一次把失败折半；30 天 TTL。
3. **排序 + 分档**：`sortLinesByHealth()` 把稳定成功的排前、全失败的排后
   （未验证居中，同分保持源站顺序）；`lineBudget()` 给"连续失败 ≥2 且从未成功"
   的线路 8s/10s 短预算，"成功过但失败占多数"给 12s/10s，其余用播放器默认 20s/12s
   （未验证线路不缩短 —— 4K 冷启动实测 10–14s，短阈值会误杀慢源）。

### 离开播放页撤销转码（#15，2026-11-24）

`pendingTranscode` 只覆盖"等首片"；拿到 playlist 后它被清掉，ffmpeg 仍在把整部片
转完 —— 用户退出/关 TV 后 CPU 继续 100%。现在：

- `activeTranscode` 记住"已经在边转边看"的坐标（src 或 lib+path，含 copy/repair 模式）。
- `load()` 开头（换集/换线/重试）先 `dropActiveTranscode()`；`pagehide` /
  组件卸载用 `cancelTranscodeOnLeave()`（`fetch keepalive`）发 DELETE。
- TV 壳在 `MainActivity.onStop`（`isFinishing()` 时）与 `onDestroy` 前调页面
  `window.__meowCancelTranscode()`；只是切后台不撤（用户可能马上回来）。
- 暂停不会误杀：`Transcode.status()` 的轮询本身刷新 `lastAccess`（播完时播放器
  每 5 秒还在拉分片/清单）；退出后轮询停止，120 秒空闲看门狗仍是最后兜底。

### 分片代理：24 槽 + 失败留痕

`STREAM_SLOTS` 现为 24（8→12→24）；503 带 `Retry-After: 1` 并每 10 秒记一条日志；
代理 IOException 记 `stream` 日志（URL 先 scrub）。12 槽时实测并发 14 个**不同**分片
10 成功 + 4 个 503（是闸门而不是源站问题）；对**同一个**分片反复并发才会被源站
掐 TLS —— 正常播放不会那样请求。

另外：`-extension_picky` 只对 HLS 输入加。ffmpeg 9 里它是 HLS demuxer 的选项，
对 MKV/MP4 这类普通 http 输入会报 `Option not found`（ffprobe 反而接受），
片库 SMB 流会全部打不开。


## 三、两级错误展示

失败页的**主文案**是播放器/源站原因（没有才用兜底文案），**括号**里是兜底这一跳失败的原因
（转码没起来、代理 502……）。转码失败**不能覆盖主文案**，否则用户看到"找不到 ffmpeg"而
不是真实原因（`PlayView.vue` 的转码兜底）；只有主文案说明还没走到兜底。

## 四、倍速与 ABR

`client/apps/web/src/components/player/playbackPolicy.ts` 里的四个数值：

```ts
export const ABR_HEADROOM = 0.8              // 码率×倍速 超过带宽 80% 就降档
export const UNDERRUN_BUFFER_SEC = 1.5       // 缓冲垫低于 1.5 s 算见底
export const RATE_RESTORE_OBSERVE_MS = 8_000 // 降速后至少观察 8 s 才恢复
export const RATE_RESTORE_BUFFER_SEC = 20    // 缓冲到 20 s 才恢复倍速
```

`capLevelForRate()` 按 `码率 × 当前倍速 ≤ 带宽 × 0.8` 选最高可用档。1x 或没有带宽数据时
返回 `-1`（不限制）；一档都不满足时**落到最低档 0**，而不是保持 `-1`——否则会在高码率档上
反复欠载。hls.js 的 ABR 不知道 `playbackRate`，所以必须手动设 `autoLevelCapping`。
留 20% 余量是因为代理跳一次、CDN 抖一下都会吃掉带宽；按 100% 估算会在临界点反复横跳。

欠载降速：`waiting` 在 20s 窗口内累计 2 次且缓冲垫 ≤1.5s → **临时降到 1x**，HUD 明示
"网络跟不上，已临时恢复 1x"；观察满 8s 且缓冲 ≥20s 后自动回到用户选的倍速，不静默改掉。

## 五、起播与假死看门狗

两只计时器判据完全不同（`armWatchdogs()`，`VideoPlayer.vue`）：

| 计时器 | 预算 | 判据 | 失败类型 |
|---|---|---|---|
| 起播 | 20s；`MANIFEST_PARSED` 后放宽到 35s | `readyState ≥ 2` 或 `currentTime > 0` 视为已起播，不判死 | 有 `lastHlsError` 按它分类，否则 `timeout` |
| 假死 | 12s；每来一个分片续 12s，总时长不超过 `loadStartedAt + 45s` | HLS 看 `fragLoadedCount > 0`；原生看 `readyState ≥ 1` | `stall`（或按 `lastHlsError` 分类） |

- **4xx 快速判死写在 `if (!data.fatal) return` 之前**，且要求 `fragLoadedCount === 0`：
  hls.js 的 404 会退避重试 20 多秒才 fatal；播过片段后的个别 404 可能只是空洞，交给它跳过。
  **403 例外**（Referer/token 过期，换一轮有机会带上新头）。
- `manifestParsingError` 允许**回退一次**原生 `v.src`（可能把单文件猜成了清单），不能反复重建 MediaSource。
- 看门狗只负责"第一帧之前"；播放中的卡顿交给 `waiting` → 降速，接进看门狗会误杀正常缓冲。
- `failPlay()` 必须先撤看门狗再报错，否则 3 秒报错换线后 20 秒定时器到点会再报一次，
  父组件重复换线/转码。

## 六、续播

- 进度存在**历史记录**里（localStorage），按 `site + vod_id` 一条，带 `ep_url`/`ep`；换线路时
  url 变、集名相同仍认作同一集，进度保留（`stores/history.ts`）。
- 本地门禁：`pos > 5`，且已知时长时不在结尾 10 秒内（`PlayView.vue` 的 `applyResume`）。源站 `position`
  也参与，和本地进度取**较大者**（提示"继续播放"/"开始播放"）；提示条 8 秒，可清进度重看。
- 跨端：`capabilities` 含 `state` 时才推 `/api/state/progress`，且必须带 `ep_at`（缺省会被
  后端按当前时间打戳，压掉别处更新的进度；`api/index.ts` 的 `pushStateProgress`）；WebDAV 另走
  `{dir}/history.json`（`stores/sync.ts`）。
- **刷新/重试续播**（1.2.16 起）：顶部 ⟳ 刷新与错误页「重试」都走 `reloadSrc()`，它记住刷新前
  位置（`resumeAfterReload`），第二次 loaded 时自行 seek 回位（父组件的 `applyResume` 有一次性
  守卫，只覆盖首次 loaded）；只有「重播」才从头。
- 下集地址在本集播放 30 秒后预取，取走即删、TTL 10 分钟（源站直链带时效签名）。

## 七、代理与请求头

- 外部 `http(s)` 地址在 `playableSrc` 里统一包 `/api/proxy/stream`（`PlayView.vue` 的 `playableSrc`）。
- `proxyStream()` 把 `Referer`/`User-Agent` 拆成独立参数，其余头（Cookie、Origin、token）
  序列化进 `headers`，后端按白名单过滤。**只透传 Referer/UA 会让"原生能播、Web 永久 403"**。
- 自家的 `/api/...`（缓存清单、转码产物）和片库直链**不能再包一层代理**：相对分片会按
  代理地址解析，必然 404。前端没有"按 host 决定是否代理"的逻辑，是否真代理由后端决定。
- 跨源 `<track>` 不能直接吃代理地址（会要求 `<video crossorigin>`），字幕须转成 VTT 后用
  `blob:` URL 喂给播放器。
- Guard / spider 的 `proxy://do=...` / `proxy:?` 伪地址（如 BiliGuard）：后端 `expandPlayUrl()` 展开成
  `http://127.0.0.1:<port>/proxy?...`（`isPlayableUrl()` 不丢该类地址）；前端 `PlayView.selfProxySrc()` 换成当前后端可达地址后直连，
  **不再包 `/api/proxy/stream`**（回环会被 SSRF 拦）。`play.format` 含 `dash` 或地址带 `type=mpd` 时
  `VideoPlayer` 走 `dash.js`；后端把 B 站 DASH MPD 的 `BaseURL` 改写到 `/api/proxy/stream?url=…` 注入请求头，
  避免分片直连被 403。

## 八、改这块之前

- 加错误类型：`playError.ts` union + `VideoPlayer` 的错误映射 + `PlayView` 兜底顺序；
  边界钉在 `player-error-kind.test.ts`。
- 调 ABR/降速：`playbackPolicy.ts` 常量，边界钉在 `playback-policy.test.ts`。
- 改看门狗：`armWatchdogs()` / `extend*()`；别把播放中的缓冲算进去
  （`player-stall-watchdog.test.ts`、`player-watchdog-and-line-hint.test.ts`）。
- 改代理头：`proxyStream()`、后端白名单、`hopError` 文案要一起看。
  以上改完跑 `npx vitest run`。

## 九、播放错误与日志/诊断契约（2026-12-18）

- 统一对象：`playError.ts` 的 `PlayFailure`（`code/stage/source/httpStatus/retryable/userMessage/detail/line/traceId/actions`）。
  主文案只读 `userMessage`；原始 `detail` 只进"技术详情"和复制诊断。
- 错误码命名空间：`PLAY_RESOLVE_*`、`PLAY_PARSE_*`、`PLAY_PROBE_*`、`PLAY_HTTP_*`、`PLAY_HLS_*`、
  `PLAY_MEDIA_*`、`PLAY_TRANSCODE_*`、`PLAY_NATIVE_*`、`PLAY_PROXY_FAKE`。
- 502 只有带后端 `X-Meow-Fake-Stream: 1` 或 `fakeStream:true` 标记才判假流；普通 502 走上游/代理错误。
- 错误页首屏展示错误码、trace 短 ID、平台/版本、线路、阶段与 HTTP 状态；`复制诊断` 生成
  `meow.playFailure.v1` JSON（不含完整 URL/token）。`needsParser` 不再是覆盖真实错误的独立分支。
- 线路尝试按 `site|vod|ep` 存 sessionStorage，自动换线只追加；手动重试/手动换线才重置。
- 日志贯通：最终失败写 `logEvent('error','play',...)`（日志页可见）与
  `reportClientLog('warn',...,'play')`（后端 `LogBuffer` 可见）；`play_fail` 事件带
  `errorCode/stage/source/retryable/line/traceId/httpCode`，后端 `StateRoutes` 白名单落盘。
  诊断包包含 `diag/player-events.jsonl` 末尾片段；日志页/诊断客户端快照合并持久化的 `netFail`。
- TV 壳运行时 `media` 类网页解码失败（3e51101d / bb69762f）：**不自动跳原生、不进入整页错误遮罩**；
  `PlayView` 打 `player.tv_media_hint` span，调 `VideoPlayer.softenError()` 保留播放现场，并在进度条上方
  提示条给「刷新」（续播）/「重新播放」（错误态从头重建）/「用原生播放」（用户显式选择）；页面恢复起播后提示自动撤掉。
  启动前按 `nativeCaps` 选路（§二）与这条运行期兜底是两条独立路径。
- 新增错误码/映射先改 `playError.ts`，再跑 `play-error-contract.test.ts` 与全量 `npx vitest run`。

## 相关

- 弹幕同步：[弹幕](./danmaku.md)
- 片库直连与转 HLS：[片库与离线缓存](./library-cache.md)
- 用户侧排障：[播放与弹幕](/guide/playback)
