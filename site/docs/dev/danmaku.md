# 弹幕

弹幕是**多源竞争**的：同一集把可用来源同时发出去，先到先用，剩下的在后台补全。
这一页写清来源、顺序、降级、缓存、手选源与播放器侧调度。

## 一、来源与优先级

### 1.1 播放源自带的弹幕地址（直取优先）

播放接口返回 `play.danmaku`（spider 自带的精确弹幕地址，例如 BiliGuard 的 B 站 `?oid=`）时，
前端 `PlayView.vue` 的 `buildPlayDanmakuUrl()` 会优先用它走 `proxyDanmakuByUrl(..., via: 'spider')`，
而不是按片名重新搜索；同时带上 `fallback`（片名 / 集数 / 年份）供失败时回退。

后端 `handleDanmakuDirect()`：

- 直取 URL 单独按 **4 秒**超时（`DANMAKU_DIRECT_TIMEOUT_MS`）；不是 `http(s)` 的自家 id 走 `loadDanmakuById()`。
- 直取超过 **1.5 秒**没回且带了片名时，后台并行启动标题搜索 hedge（`DANMAKU_DIRECT_HEDGE_DELAY_MS`）；
  直取一旦有数据或返回合法空仍以直取为准，只有直取失败/为空才消费 hedge 结果（再等最多 9 秒）。
- 直取成功时响应 `X-Danmaku-Source` 标 `spider` / `direct`；回退标题链后 `X-Danmaku-Params` 带 `fallback=1` 与查询参数。
- 合法空 XML 与抓取失败的区分见 §三。

**红果短剧按集直取（1.6.2）**：红果播放地址是内置门面的 `/hongguo/stream?...` 时，前端
`hongguoDanmaku.ts` 直接把它改写成同参的 `/hongguo/danmaku?...`，并把这份派生的源自带弹幕
排在通用 `play.danmaku` 之前，保证切集后不会拿上一集或按剧名错配。后端 `/hongguo/danmaku`
只接受 `sid` + `vid`（可选 `duration`），返回 B 站式 XML 并带 `X-Danmaku-Total`；上游按时间窗
采样，`X-Danmaku-Total` 为已返回条数而非上游全集累计计数。成功但不带弹幕的合法空 XML 与
请求失败分开处理，失败再回退原有自动 / 手动弹幕链。

### 1.2 自动标题搜索链（四个来源）

`DANMAKU_PRIORITY`（`server/host/src/shared/ApiServer.java`）里有四个值：

```
iqiyi / tencent / danmu_api / aggregator
```

但它**只决定手动搜索候选的排序**（`sourcePriority()`），不决定自动抓取顺序。
自动链由 `danmakuOrder()` 决定，合法值只有三个：`iqiyi`、`tencent`、`aggregator`。

| key | 是什么 | 备注 |
|---|---|---|
| `iqiyi` | 爱奇艺直连 | 最快（搜不到秒回；直连通常 1–3 s），覆盖中等 |
| `tencent` | 腾讯直连（经 360 定位 vid） | 设置页可关：policy `danmakuTencent`，默认开 |
| `aggregator` | 聚合档 | `danmakuHosts()` 按「环境变量 → `policy.danmakuApi` → 本机 Node 内置弹幕服务 → 配置 `danmaku` 字段 → 内置镜像」收集 host；检测到非内置 host 时只并发这些自建/配置 host，一个都没有才用内置镜像。回传来源标记统一为 `danmu_api`（`sourceTagOf()`） |
| `danmu_api` | 自建聚合服务 | **不是独立的自动档**，属于 `aggregator` 档；地址在 policy `danmakuApi` 或环境变量 `MEOW_DANMAKU_API` |

所以“四源”是优先级表的口径，实际自动标题链只有三档：`iqiyi`、`tencent`、`aggregator`。

## 二、前端可覆盖顺序

`policy.json` 的 `danmakuOrder` 可以改自动链（数组或逗号串都支持）：

```
["aggregator","iqiyi","tencent"]   // 设置页「弹幕 API 优先」
["iqiyi","tencent","aggregator"]   // 默认：内置直连优先
```

- 未知项直接丢弃；解析后为空则回退默认 `iqiyi,tencent,aggregator`（`danmakuOrder()`）。
- 设置页只暴露两档：「内置直连优先」写默认数组，「弹幕 API 优先」写 aggregator 开头。
- 配了 `danmakuApi` 但没写 `danmakuOrder` 时，设置页显示「API 优先」，**后端仍是默认顺序**——
  要保存一次才真正生效。
- 首屏预算：两种顺序都统一为 10 s（`danmakuFirstScreenMs()`，2026-11-19 从 6 s 提高）。只写一个源时同步执行，不适用预算。
- 不是串行：所有源同时提交，**第一个非空结果立即返回**（通常是 iqiyi/tencent，1–3 s）。
- 手动选过平台后，跨集请求可带 `prefer=tencent|iqiyi`，后端只重排不删源。

剩余源继续在后台跑；结果**明显更全**（≥1.2 倍条数）才覆盖缓存，下一次 seek / 切回 / 重进
才用上。响应发出后无法替换内容，所以策略是「这次快，下次全」，不是边播边换。

## 三、降级与空结果

- 全部失败返回**空 XML**（`<?xml version="1.0"?><i></i>`），不返回空 body；响应头：
  - `X-Danmaku-Source` / `X-Danmaku-Count`（`<d ` 数量）/ `X-Danmaku-Total`（触顶截断时的真实总数）
  - `X-Danmaku-Params`：触发本次抓取的参数（URL 编码），诊断面板直接展示
  - `X-Danmaku-Empty: 1` + `X-Danmaku-Empty-Kind` + `X-Danmaku-Reason`
- `X-Danmaku-Empty-Kind` 区分两种空：
  - `failed`：抓取失败/自动标题链全部空匹配（`X-Danmaku-Reason: all-sources-empty` / `fallback-no-match` / `direct-failed` 等）。
    前端 `dmEmptyKind === 'failed'`，30 秒后自动重试**一次**（`VideoPlayer.vue` 的 `dmRetried`）；仍失败提示可手动搜索，避免无限请求。
  - `no-data`：源站返回合法空 XML（`X-Danmaku-Reason: source-empty`），前端显示「本集暂无弹幕」，**不进入** 30 秒重试。
- 空/失败结果只做 **30 秒负缓存**，不写磁盘（`storeDanmaku`）；预取失败不写负缓存（`DM_NO_NEGATIVE_CACHE`）。
- 同一集并发请求会去重：后到的等先到的完成（最多 20 秒，`DANMAKU_INFLIGHT` 等待 40 × 500 ms），
  超时才自己抓，防止打上游限流。
- 常见空结果：本集确实没有；`danmakuOrder` 只留 aggregator 而自建没起、内置镜像全在冷却；
  片名与平台命名差异；源站风控。

## 四、缓存与补全

| 层 | 位置 | 生命周期 |
|---|---|---|
| 后端内存 | 进程内 TtlCache | 成功 30 分钟；失败 30 秒（`storeDanmaku`） |
| 后端磁盘 | `data/cache/danmaku/<md5>.xml` | 30 天（`VideoCache.DANMAKU_TTL_MS`）；写入即查配额，按 lastModified LRU 淘汰，**正在播的那一集受保护**（`VideoCache` 的弹幕保护键） |
| 前端 IndexedDB | `meow-danmaku` | 30 天；单集 ≤2 MB、≤300 集，按 `at` 淘汰最旧（`danmakuStore.ts`） |

- 前端**本地优先**：命中就先用，省一次往返；空结果不写本地（避免把上游抖动固化）。
- 首屏成功后按 **8/12/16/22/30 秒**共 5 个检查点（每集排一次）以 `serverOnly` 只读后端缓存
  （不带 `fresh=1`）。检查点与替换决策在 `dmUpgrade.ts`（`DM_UPGRADE_CHECKPOINTS` / `decideDanmakuUpgrade()`）；
  新结果 ≥1.2 倍且处于安全点（暂停中 / 开头 60 秒内 / 10 秒内刚 seek，`isSafeDanmakuSwap()`）
  才整份替换并提示；播放中途不静默换源，避免弹幕突然变密；不安全时挂起 `dmPendingUpgrade`，等 seek / 暂停后应用。
- 后端磁盘命中会刷新“最近使用”并标记“正在播”（`danmakuDiskGet`），正在播的集
  因此不会被配额清掉；预取写入用额外保护键，不抢占“正在播”标记（`danmakuDiskPut` 的预取路径）。
  前端淘汰只看 `at`，**没有**“正在播不清理”的保证。

### 4.1 手选源跨集沿用（2026-12-18）

- 当前集手选 override 仍存 `sessionStorage`（`meow.dm.override:*`），兼容旧缓存；
  本剧长期偏好写 localStorage `meow.dm.sourcePref:<site>|<vod>`（含 `epKey/url/source/label/via/at`），
  重启 App、切集后仍沿用；点「恢复自动」会清偏好、候选缓存与当前 override（`clearDmSeriesPref()`）。
- 候选缓存 localStorage `meow.dm.sourceCands:<site>|<vod>`：缓存按片名搜索到的全部候选，
  由 `dmUpgrade.ts` 的 `encodeSeriesCandidateCache()` / `decodeSeriesCandidateCache()` 编解码，
  **7 天过期、最多 200 条**；坏 JSON / 缺 url 自动过滤。
- 切集时挂载与 `danmakuUrl` watcher 先查内存 `dmResults` 或本地候选缓存，命中同源同集直接应用，
  不再先放自动源再切换（`pickSameSourceCandidate()` + `applySameSourceCandidate()`）。
- 没有候选缓存时 `maybeLookupSeriesCandidate()` 先按片名搜索同源同集：
  内置直连平台（`iqiyi` / `tencent`）直接优先；非内置源最多等 `DM_SERIES_LOOKUP_WAIT_MS = 3500ms`，
  命中直接加载，超时 / 无结果 / 失败才回退自动链并提示；超时后晚到的结果被序号与集校验丢弃。
- 前端预取调试桥 `window.__meowPrefetch.state` 由 `PlayView.vue` 的 `watch(prefetchState, ..., { flush: 'sync' })` 同步，
  切集清空与界面同一拍生效。

## 五、播放器侧的调度

三条硬规则：

1. **暂停/缓冲跟随视频**：`waiting` → `dm.pause()`；`play` / `canplay` / `timeupdate` 前进 →
   恢复并 `sync()`。全程**不清屏**。`stalled` 不能接进来：它是网络层事件，画面没停也会把
   引擎冻死（实测踩过）。
2. **容差必须大于插值超前量**：`danmaku.ts sync()` 的跳转判据是后退 >0.75 s、前进 >1.5 s；
   rAF 插值最多超前 0.4 s。**0.75 > 0.4**，缓冲恢复（time 最多回退 0.4）不会被误判成 seek。
   旧阈值 -0.3 会让每次缓冲恢复都清屏重打。
3. **倍速只改时间轴**：播放器把 `playbackRate` 传给 `setRate()`，插值按倍速推进。宽度超过
   屏幕 20% 的弹幕按宽度比例缩短时长（下限 0.3×，另有速度上限）——这是防堵轨，
   不是"密度随屏幕宽度收敛"。

### 5.1 过滤与刷屏合并（单一规则 `dmRules.ts`）

过滤在**加载时**做一次，不在渲染帧里；纯规则抽到 `dmRules.ts`，Android / iOS 用同一份规则与 golden 夹具对齐：

- `splitDmBlockTokens()`：屏蔽词按 `,` / `，` / 换行分隔；`/正则/` 内的逗号、空格不拆。
- `parseDmBlockRules()`：支持 `/pattern/flags` 正则（只保留 `i/m/s/u`，去掉 `g/y`；非法正则降级为普通词）；
  普通词不区分大小写包含匹配。
- `isBlockedDmText()`：纯符号 / 纯空白（去掉标点后没有字母数字）与命中规则的弹幕直接丢弃。
- 同文本 **1.5 秒内连续重复**不是丢弃，而是**合并成一条并标 `×N`**（`filterDanmaku()`）。

### 5.2 高密度洪峰采样

`danmaku.ts sync()` 同一帧到期弹幕超过预算 `min(64, max(12, laneCount × 2))` 时走 `emitBurstSample()`：

- 等距抽样保留整段洪峰的分布；最多 1/4 名额给高权重弹幕（权重 ≥ 1.15× 才替换），
  同一时刻（≤50 ms）权重高者先入场；其余计入 `sampled`（仍计入 `dropped`）。
- 正常到期条数 ≤ 预算时完全走旧路径；`debugState()` 与 `window.__playerDebug` 暴露 `sampled` / `bursts`（播放信息面板只保留上一版的弹幕指标，不再陈列这些新增调试字段）。

### 5.3 预取

预取：`min(片尾标记, 时长) - danmakuPrefetchLead 秒`（默认 180，`PlayView.vue` 的 `prefetchLead`）
请求下一集；后端立刻返回，抓取在后台，和主请求走同一套链路、幂等；
`policy.danmakuPrefetch` 可关（默认开）。

### 5.4 来源展示与手动搜索来源（2026-12-19）

- 手选来源展示统一走 `dmUpgrade.ts` 的 `dmPickSourceLabel(label, via)`：
  `via=direct` → `手动直连 · 平台名`，`via=aggregator` → `聚合站 · 平台名`（`label` 为聚合/聚合站等泛词时只显示通道；平台名沿用 v1.5.14 展示名：爱爱→爱奇艺、腾疼→腾讯、哔哔→B站、茫茫→芒果、悠悠→优酷、采集站→360）。
  控制栏左上角、弹幕面板「来源」、调试快照 `source`、沿用/偏好提示共用同一文案；手选后，后端直取的 `X-Danmaku-Source: direct` 不再把来源盖成「直取」（非手选的自动直取仍显示「直取」）。
- 手选的 `label` + `via` 随 sessionStorage 当前集覆盖项与本剧长期偏好一起持久化；恢复/切集沿用同源候选时原样还原。
- 自动源标签映射：`danmu_api` / `aggregator` →「聚合站」，`direct` →「直取」（非手选直取保持上一版文案），`spider` →「源自带」，`disk`/`local` →「本地缓存」。
- 手动搜索列表行徽标与筛选胶囊标题同步改为「手动直连 / 聚合站」。
- 顶部居中悬浮条（加载/空态轻提示）已移除；空态/失败操作只在控制栏顶栏与弹幕面板提供。

## 六、原生诊断与跨端 golden

- Android 纯 Java `DanmakuRules.parse(xml, offsetMs, blockCsv)` 统一解析 / 过滤 / 合并；
  `NativePlayerActivity`、`DanmakuOverlay` 与 iOS `VlcDanmakuOverlay.swift` 按同一份夹具对齐：
  `client/shared/danmaku-golden/` 的 `parity.xml` / `parity.block.txt` / `parity.expected.tsv`
  （`17 raw → 11 filtered → 9 kept`，`rules=5`）。Web `danmaku-golden.test.ts` 实跑 Web 实现并做原生源码契约；
  Android `DanmakuRulesGoldenCheck` 直接跑生产 `DanmakuRules.parse`。
- `NativePlayerActivity` 把原生解析结果与 overlay 指标落盘到 `meow_native_danmaku.xml` 的 `last`
  （`source/at/ok/host/raw/filtered/kept/rules/offsetMs/block/autoFit/opacity/scale/duration/area/overlay{...}`）；
  `TvBridge.nativeDanmakuStats()` 返回该 JSON；Web `nativeBridge.ts` 的 `syncNativeDanmakuStats()` 同步并缓存，
  `PlayView.vue` 在 `syncProgressFromNative()` 写客户端 `danmaku` 日志；`VideoPlayer.vue` 的 `window.__playerDebug`
  快照保留 `nativeDanmaku` 供自动化/AI 诊断读取。播放信息面板保留上一版的弹幕指标（条数/在场/来源/滚顶底/覆盖/warn/校准），
  并只补充排障必需项：状态、失败/空态原因、重试倒计时、本地命中、请求次数/最近耗时/HTTP、洪峰采样（条件显示）。

## 七、渲染参数

| 项 | 字段 | 可选值 |
|---|---|---|
| 开关 | `danmaku` | 开 / 关 |
| 密度 | `danmakuDensity` | 稀疏 18s+55% / 标准 12s+70% / 密集 9s+85% / 自定义（`prefs.ts` 的 `DENSITY_PRESETS`） |
| 字号 | `danmakuScale` | 80% / 100% / 120% / 140% |
| 透明度 | `danmakuOpacity` | 50% / 75% / 90% / 100% |
| 速度 | `danmakuDuration` | 8 / 10 / 12 / 15 / 20 秒 |
| 区域 | `danmakuArea` | 40% / 55% / 70% / 85% / 全屏 |
| 屏蔽词 | `danmakuBlock` | 逗号、中文逗号、换行分隔；支持 `/正则/flags` |

全部存在 `meow.prefs`（localStorage），由设置页读写；**不在 `policy.json`**。

## 八、改这块之前

| 要改什么 | 先看 |
|---|---|
| 加自动来源 | `danmakuOrder()` 的合法值白名单 + `runDanmakuSource()` + `sourceTagOf()` + 前端 `dmSourceLabel` |
| 改直取 / 空态 | `handleDanmakuDirect()`、`sendDanmakuXml()`、`X-Danmaku-Empty-Kind` 与 `VideoPlayer.vue` 的 `dmEmptyKind` / `dmRetried` |
| 调顺序/预算 | `policy.danmakuOrder`、`danmakuFirstScreenMs()`、设置页 `orderFirst` |
| 改屏蔽/过滤/合并 | `dmRules.ts` + `client/shared/danmaku-golden/` + Android `DanmakuRules.java` / iOS `VlcDanmakuOverlay.swift` |
| 改补全替换/候选缓存 | `dmUpgrade.ts` 的 `DM_UPGRADE_CHECKPOINTS` / `decideDanmakuUpgrade` / `isSafeDanmakuSwap` / `encodeSeriesCandidateCache` |
| 改手选源沿用 | `VideoPlayer.vue` 的 `readDmSeriesPref` / `writeDmSeriesPref` / `clearDmSeriesPref` / `maybeLookupSeriesCandidate` |
| 调同步容差 | `danmaku.ts` 的 `sync()`；容差必须 > 0.4 s 插值超前 |
| 改缓存 | `danmakuStore.ts` 的 2 MB / 300 集 / 30 天 + 后端 `VideoCache.DANMAKU_TTL_MS` 与配额保护 |
| 接自建服务 | `policy.danmakuApi`；[插件系统](./plugin-system.md) 的 inject |

## 相关

- 片库与离线缓存：[片库与离线缓存](./library-cache.md)
- 播放与转码：[播放与转码](./playback.md)
- 用户侧操作：[播放与弹幕](/guide/playback)