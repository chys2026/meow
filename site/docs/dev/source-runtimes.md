# 源运行时矩阵与 HGhubX v1 接入设计

> 结论先行：
>
> **HGhubX v1 源包不单开运行时，单开引擎**
>
>  —— 作为 
>
> `drpy`
>
>  进程内的第三个引擎
> （
>
> `hgx-engine.js`
>
>  \+ 
>
> `hgx-host.js`
>
> ），用 
>
> `hgx:`
>
>  前缀分派，和 Park 同构；不新增容器、端口或插件。
> 状态：设计稿（2026-12-11，基线 1.5.8）。上游规范见 HGhubX 仓库
> `docs/source-plugins/host.md`
>
> 、
>
> `sdk/source-plugin/v1/index.d.ts`
>
> ，示例包见
> `examples/sources/demo-offline`
>
> 。

## 一、判定

### 1.1 三个候选



| 方案                   | 形态                                     | 一次性成本        | 每端成本          | 发布链            | 结论 |
| -------------------- | -------------------------------------- | ------------ | ------------- | -------------- | -- |
| A 独立运行时              | 新 sidecar（`hgxrt`）+ 新端口 + 新插件          | 10–15 人日     | 5 端各加一个载荷与清单  | 多一条发版链、多一个健康检查 | ❌  |
| B drpy 内新引擎          | 同一个 Node 进程里 `require('./hgx-engine')` | 6.5–9 人日     | 4 处打包清单各加两个文件 | 跟 drpy 一起发     | ✅  |
| C 翻译成 drpy 规则 / 逐源改写 | 把命令式 JS 翻成 `var rule` 或逐站重写            | 0.5–2 人日 / 源 | 无             | 上游一改就漂         | ❌  |

选 **B**。理由不是 "省事"，是三条硬约束：



1. **同类先例已经验证过**：Park 最早就是独立容器（`parkrt`），后来被推翻并进 drpy，

   只剩 `park:` 前缀和一个可选地址键（`ApiServer.callScriptRuntime` 的 `isPark` 分支）。

   再开一个 `hgxrt` 等于把踩过的坑重走一遍。

2. **宿主原语可复用**：HGhubX 要的 `sync fetch` / DOM 查询 / 哈希与对称加密，Park 侧

   已经各有一套（`park-host.js` 的 `makeFetch`、`linkedom`、Node `crypto`）。

   独立运行时意味着这些要再实现一遍，且移动端还要再打一份。

3. **发布面可控**：PC 插件、Docker、fpk、TV node 载荷、iOS payload 五处，新增运行时

   就要五处都加 "下载 / 校验 / 启停 / 端口探测"；加引擎只改各打包清单的文件白名单。

### 1.2 "不单开运行时" 不等于 "塞进 drpy 规则"

`drpy` 现在是一个**运行时**（Node 进程 + worker 池 + 端口）承载多套**引擎**（协议适配层）：



```
drpy 运行时
├── 规则引擎（worker.js + host.js）   .js/.mjs/js:/node:
├── Park 引擎（park-engine.js）       park:<key>
└── HGhubX 引擎（本次新增）            hgx:<manifest.id>
```

HGhubX 的源是**命令式 JS**（有分支、循环、二次请求、DOM、KV 存储），

和 `var rule` 的声明式规则不等价，不能做格式转换 —— 这一点和当年 Park 的结论相同。

### 1.3 前缀：`hgx:`（HGhubX v1）与 `hpp:`（HPP）

（1.6.2 起新增猫源形态：不占用顶层配置字段，也没有 `cat:` 前缀写在配置里；导入 `.js.md5`
入口后由后端展开成 `api: cat:node` 的标准站点，详见 §十二。）

`hgx:` = HGhubX v1 源包（`{schemaVersion,manifest,code}`，单包一源），引擎文件
`hgx-engine.js` / `hgx-host.js`，源目录 `hgx-sources`，配置字段 `hgxSources`，
移动端地址键 `hgxRuntimeAddr`。

`hpp:` = HGhub Plugin Protocol（Minireel/HGhub 的 HPP 1.0，单文件 ES 模块：
`export const meta` + `export default function (hg)`，能力是异步的）。2026-12-17 接入：
引擎文件 `hpp-engine.js` / `hpp-host.js`，源目录 `hpp-sources`，配置字段 `hppSources`；
与 `hgx:` 共用同一份运行时与回落顺序（`hgxRuntimeAddr` → `drpyRuntimeAddr` → `jsRuntime`）。

## 二、现状盘点（1.5.8）

### 2.1 分派链

`ApiServer.call()` 的顺序即正确性，新增源类型只能插在合适位置：



| 顺序 | 判据                    | 执行体                                                                     |
| -- | --------------------- | ----------------------------------------------------------------------- |
| 1  | 站点名命中 `NativeSources` | 宿主内置源（豆瓣等）                                                              |
| 2  | Guard 加密源             | `Jars.forwardGuard` → companion 进程                                      |
| 3  | `api` 是 http 且不是脚本    | `CmsSource`（苹果 CMS 直连）                                                  |
| 4  | `isScriptApi(api)`    | `callScriptRuntime` → `jsRuntime` / `pyRuntimeAddr` / `parkRuntimeAddr` / `hgxRuntimeAddr` / `cat:`（Node 猫源引擎） |
| 5  | 其余（`csp_XXX`）         | spider jar 反射 `crawler.Spider`                                          |

`isScriptApi()` 已认 `.js/.mjs/js:/node:/py:/park:/hgx:/hpp:/cat:`（`hgx:` / `hpp:` 2026-12-11 补齐，
`cat:` 2026-12-19 随 1.6.2 补齐）；`hgx:`、`hpp:`、`cat:` 必须留在同一处，否则会掉到第 5 步被当成
站点名反射，报 `ClassNotFoundException`。

### 2.2 端 × 源类型



| 源类型           | PC / Docker / fpk          | TV                             | iOS                     |
| ------------- | -------------------------- | ------------------------------ | ----------------------- |
| 苹果 CMS 直连     | ✅                          | ✅                              | ✅                       |
| jar /dex（普通）  | ✅ Dex2Jvm → URLClassLoader | ✅ DexClassLoader               | ✅ 端内 JVM                |
| Guard 加密源     | ✅ unidbg companion         | ✅ ART 直接吃 dex                  | ✅ Unicorn TCI 端内解密（仅 AArch64；ARM32 壳包、guard 站点转发除外） |
| drpy 规则 `.js` | ✅ Node worker              | ✅ QuickJS / node 载荷 drpy（装 Node 后默认 Node） | ✅ Node payload          |
| Park 源        | ✅ drpy 内置引擎                | ✅ node 载荷 `park-server`（19332） | ✅ 同载荷                   |
| `.py` 源       | ✅ pyrt                     | ✅ tv-python 模块（19351+）         | ✅ 内嵌 CPython            |
| 猫源 `.js.md5` | ✅ drpy 猫源引擎（Node Worker） | ✅ Node 载荷（x86_64 同包）+ 端内网关 | ✅ drpy 载荷（Node） |
| HGhubX 源包     | ✅ drpy 第三引擎（`hgx-engine.js`） | ✅ node 载荷 19332（与 Park 同端口） | ✅ drpy 载荷               |

> **TV 的 `.js` 有两条通道**（2026-12-11 起）：
> `policy.jsRuntime` → 端内 QuickJS（19381+）；`policy.drpyRuntimeAddr` →
> node 载荷里的 drpy（19342，端口由 `NodeService` 协商）。
> `policy.jsRuntimePrefer` 决定优先顺序，默认 `node`；低内存设备首次启动由网关写
> `quickjs`。只影响优先级，不是硬开关：
> - Node 优先：连不上 Node → 回落 QuickJS
> - QuickJS 优先：QuickJS 返回 `needsNode:true`（模块系统）→ 改发 Node
> - 超时 / 脚本报错不换引擎重试（避免双倍等待和抢 CPU，保护同进程弹幕）
>
> 未装 Node 运行时：`drpyRuntimeAddr` 为空，`.js` 全走 QuickJS；x86 设备没有
> QuickJS 的 `.so`，装 Node 后 `.js` 反而可用。

### 2.3 宿主全局覆盖（JS 源）

以 `docs/Fongmi兼容-差距与待办-2026-12-11.md` 的清单为准，不重复维护：



| 全局                                          | Node（PC/Docker/TV Node） | TV QuickJS        |
| ------------------------------------------- | ---- | ----------------- |
| `req` / `joinUrl` / `getProxy` / `CryptoJS` | ✅    | ✅                 |
| `pdfh` / `pdfa` / `pd`                      | ✅    | ✅（2026-12-11 补，`Parser.java`） |
| `md5`                                       | ✅    | ✅（`Crypto.md5`）  |
| `md5X` / `aesX` / `rsaX` / `desX`           | ✅    | ✅（`Crypto.java`，`desX` 只做 3DES，与 Fongmi 一致） |
| `req` 取二进制（`buffer`）                        | ✅    | ✅（`buffer=1` Uint8Array / `3` ArrayBuffer） |

### 2.4 缺口清单

> 下表按 1.5.8 基线列，**G2/G3/G6 已补齐**；
> **G1/G4/G5 暂缓**（高天流云源已过时、当前 5 仓 0 命中），遇到真实源再说。



| 编号  | 缺口                                 | 证据                                      | 影响                                  | 建议                                |
| --- | ---------------------------------- | --------------------------------------- | ----------------------------------- | --------------------------------- |
| G1  | CatVod 多文件 ESM（`import './lib/…'`） | 单文件 ESM / 裸 npm 已支持（Node）；相对路径多文件仍只认 `assets://`/白名单裸名；TV QuickJS 无模块系统 | 高天流云 `js.json` 298 站里 227 个是这种形态；当前 5 仓 0 命中 | **暂缓**（高天流云源已过时；遇到真实源再补相对路径加载） |
| G2  | TV 缺 `pdfh/pdfa/pd`                | Fongmi 交接文档                             | TV 上 Fongmi 类 `.js` 源大面积空           | ✅ 已补（`Parser.java`，真机验证） |
| G3  | `md5X/aesX/rsaX/desX` 两端都缺         | 同上                                      | 加密接口源不可用                            | ✅ 已补（Node `crypto` + `Crypto.java`，向量对拍） |
| G4  | XPath / XPathMac / XYQHiker 家族     | jar 缺类                                  | 社区包可能有；当前源包 0 命中                     | **暂缓**（遇到真实配置再补类/原生实现） |
| G5  | XBPQ 未启用 / 未实测                     | jar 有 `csp_XBPQ`，配置 0 启用                | 规则源生态少一块                            | **暂缓**（遇到启用 XBPQ 的配置再实测） |
| G6  | HGhubX v1 源包                       | 本文                                      | 新协议，生态私源为主                          | ✅ 已实现，见 §十（2026-12-11）            |
| G7  | GM userscript（WebView + jQuery）    | 无驱动层                                    | 少数源不可用                              | P4：暂不做                            |
| G8  | iOS Guard                          | 已实现（1.5.12，Unicorn TCI 解释执行）       | 仅 AArch64 访客；纯 ARM32 壳包、guard 站点转发 companion 仍不可用 | 剩余边界随真实壳包补 |
| G9  | TV x86\_64 无 QuickJS wrapper       | 只编了 arm64/armv7                         | 未装 Node 时 x86 模拟器 `.js` 不可用；装 Node 后走 drpy（同一份载荷，含 x86_64） | 已由 Node 通道兜住；QuickJS wrapper 不补 |
| G10 | 按源媒体处理（封面 AES-CBC、HLS PNG chunk）   | 只有通用图片代理                                | 个别源封面 / 播放列表解不开                     | 随源补                               |
| G11 | 账号 / 评论 / 榜单 / 图文类方法               | 前端无对应入口                                 | 即使宿主支持也用不上                          | 不做                                |

优先级（收益 ÷ 成本）：**G1 > G2 ≈ G3 > G4 > G5 > G6 > G9 > G7**。

## 三、HGhubX v1 的硬约束

只列会影响宿主的条目；字段全量以上游 `host.md` 为准。

### 3.1 包与清单



| 项                     | 约束                                                                    |
| --------------------- | --------------------------------------------------------------------- |
| 形态                    | `{schemaVersion:1, manifest:{…}, code:"…"}`，**一个包 = 一个源**             |
| `manifest.id`         | 反向域名式，稳定；站点 `api` 就是 `hgx:<id>`                                       |
| `manifest.apiVersion` | 字符串 `"1"`，与 `schemaVersion` 分开校验                                      |
| `manifest.version`    | semver，用于同 id 覆盖判断                                                    |
| `runtime`             | 目前只有 `{kind:"quickjs", entry:"inline"}`                               |
| `code`                | 内联源码，≤2 MiB                                                           |
| `network`             | `origins` / `mediaOrigins` / `publishOrigins`；`mode:"browser"` 为浏览器取页 |
| `capabilities`        | 声明式能力位，宿主可据此提前判 "不支持"                                                 |
| 签名                    | 可选 Ed25519 自签；v1 不验签，只记 `keyId`                                       |

### 3.2 宿主接口



| 接口                      | 语义                                                          | 猫窝实现                                         |
| ----------------------- | ----------------------------------------------------------- | -------------------------------------------- |
| `host.info`             | 包元信息、版本、运行模式                                                | 直接由 manifest 生成                              |
| `host.fetch(url, opts)` | **同步** HTTP；可带 cookie、重定向、base64                            | `sync-fetch`（移动端 `sync-http` worker 通道）+ 白名单 |
| `host.browserFetch`     | 隔离 WebView 取页，过挑战                                           | v1 **不实现**，导入期静态扫描标记不支持                      |
| `host.htmlQuery`        | CSS 选择器查询，返回受限节点                                            | `linkedom` 的 `parseHTML` + 上限裁剪              |
| `host.crypto`           | `sha256` / `randomBytes` / `base64` / AES-GCM / HMAC / ECDH | Node `crypto`                                |
| `host.storage`          | 每源 KV，64 键 / 单值 32 KiB                                      | `{appData}/hgx-state/<id>.json` + 配额         |
| `host.auth`             | 登录态存取                                                       | v1 不实现（无账号 UI）                               |

### 3.3 限额



| 项    | 值                 | 宿主怎么做                                  |
| ---- | ----------------- | -------------------------------------- |
| 单次调用 | 12 s（`init` 6 s）  | worker 看门狗，超时 terminate + 重建           |
| 内存   | 32 MiB            | `worker_threads` 的 `resourceLimits` 近似 |
| 响应   | 2 MiB             | 序列化后截断并报错，不静默                          |
| 请求体  | 256 KiB           | 入口校验                                   |
| 存储   | 64 键 / 32 KiB / 值 | 写入前校验，原子 rename                        |

### 3.4 与 CatVod 的三处语义差



1. **分类是静态的**：HGhubX 的分类来自 `manifest.capabilities.catalog.channels`，

   猫窝的分类来自 `home` 响应里的 `class[]`。引擎要把 channels 生成 `class[]`；

   没有 channels 时退化成一个 "最新"。

2. **详情不含播放地址**：`detail()` 只给 `episodes:[{ep_num,title,…}]`，

   地址要 `playback({id, ep})` 现取；猫窝要求 `detail` 一次给全 `vod_play_url`。

3. **ID 是数字、分页是对象**：`pagination:{page,pages,size,total}`，

   猫窝是 `{page,pagecount,limit,total,list}`，字符串 ID。

## 四、设计

### 4.1 拓扑



```
源镜像 packs/<repo>/hgx-sources/index.json + <id>.json
        │  导入时 syncHgxSources()（与 syncParkSources 同构）
        ▼
{appData}/hgx-sources/<id>.json
        │  站点 api = "hgx:<id>"
        ▼
ApiServer.call() → isScriptApi → callScriptRuntime（jsRuntime 或 hgxRuntimeAddr）
        ▼
drpy server.js / park-server.js  ── hgx: ──▶ hgx-engine.handle(id, action, body)
                                                  │
                                          hgx-host（fetch/htmlQuery/crypto/storage）
                                                  │
                                             上游站点
```

### 4.2 包注册与导入



* **配置字段**：源仓顶层加 `hgxSources`（与 `parkSources` 平级），值是 `{base}/hgx-sources`。

* **同步**：`syncHgxSources(base)` 读 `index.json`（文件名数组），逐个下载到

  `{appData}/hgx-sources/`，校验 `schemaVersion/apiVersion/id/code` 后落盘；

  失败只跳过该包，不阻断整次导入（与 Park 一致）。

* **去重**：同 `manifest.id` 比 `version`，高版本覆盖；同版本保留旧的并记一条日志。

* **站点记录**：`{"key":"<显示名>","name":"<显示名>","api":"hgx:<id>"}`。

  `type` 不参与判据（与现状一致，猫窝只看 `api` 形态）。

### 4.3 引擎与隔离



* `hgx-engine.js` 维护包缓存（读 `hgx-sources`）与**独立 worker 池**（默认 2 个），

  不复用 drpy 规则 worker：两者超时（6 s vs 12 s）、上下文生命周期不同。

* 每次调用在 worker 内 `vm.createContext` 新建上下文，注入 `host` 与**仅 ECMAScript 内建**；

  不暴露 `require/process/Buffer/fs/timers`。

* 超时由主线程看门狗负责：到点 `worker.terminate()` 并补一个新 worker，

  避免 `vm` 的 `timeout` 只能掐同步段、掐不住 `await` 之后的问题。

* 返回前统一 `JSON.stringify`：drpy 的 `send` 只吃字符串（Park 这里踩过）。

### 4.4 host shim



| 能力          | 实现要点                                                                                                         |
| ----------- | ------------------------------------------------------------------------------------------------------------ |
| `fetch`     | 默认 `sync-fetch`；移动端 `process.execPath` 不可执行时走 `sync-http` worker 通道（Park 已验证）                                |
| 重定向         | 手动跟随 ≤3 跳，**每跳都过白名单**；禁止降级到 http                                                                             |
| 私网          | 拒绝 RFC1918 /link-local/ `169.254.169.254` / `.local`                                                         |
| `htmlQuery` | `linkedom` 解析，最多返回 200 节点、单节点文本 8 KiB                                                                        |
| `crypto`    | `createHash('sha256')`、`randomBytes`、`createHmac`、`createCipheriv('aes-256-gcm')`、`createECDH('prime256v1')` |
| `storage`   | 读改写 + 原子 rename；键数 / 长度超限抛可读错误                                                                               |
| 超时          | fetch 单请求 8 s，整体 12 s                                                                                        |

### 4.5 动作映射



| 猫窝 action  | 入参（`ApiServer.callRaw`）                    | HGhubX 方法                                  | 出参转换                                |
| ---------- | ------------------------------------------ | ------------------------------------------ | ----------------------------------- |
| `home`     | `homeContent(true)`                        | `home({page:1,size})` + manifest channels  | `{class:[…], list:[…]}`             |
| `category` | `categoryContent(id, page, true, filters)` | `category({cate:id,page,size,order,sort})` | `{page,pagecount,limit,total,list}` |
| `search`   | `searchContent(wd, pg)`                    | `search({q:wd,page,size})`                 | `{list:[…]}`                        |
| `detail`   | `detailContent([id])`                      | `detail({id})`                             | `{list:[{vod_*}]}`，见 4.6            |
| `play`     | `playerContent(flag, id, flags)`           | `playback({id:videoId, ep})`               | `{parse:0,url,header}`              |

字段映射（`SourceVideoCard` → `vod_*`）：



| HGhubX                          | CatVod                           |
| ------------------------------- | -------------------------------- |
| `id`                            | `vod_id`（`String()`）             |
| `title`                         | `vod_name`                       |
| `cover`                         | `vod_pic`                        |
| `tags[]`                        | `vod_class` / `vod_tag`          |
| `score`                         | `vod_score`                      |
| `episode_count` / `is_finished` | `vod_remarks`（"更新至 N 集" / "已完结"） |
| `description`                   | `vod_content`                    |
| `author.name`                   | `vod_actor`（可选）                  |

### 4.6 播放地址的懒解析

猫窝前端 `PlayView.needsParse()` 的判据是 `parse===1 || url 不是 http`，

所以**占位地址必须是 http (s)**，否则会被误送去 `/api/parse`。



* `detail` 里每集写成 `第N集$https://hgx.invalid/<packId>/<videoId>/<ep>`；

  `.invalid` 是保留 TLD，永远解析不到，保证不会被真播。

* `play` 收到 `id` 后解析 path：`packId` 必须等于本站 `api` 的 id（防跨包），

  再调 `playback({id:videoId, ep})`，返回真实地址。

* `playCache` 以 `<packId>|<videoId>|<ep>` 为键，TTL 90 s（低于常见 HLS 令牌 2 min）；

  命中直接回，避免详情页点同一集重复打上游。

* 详情页**不预取**全部集地址：12 集就是 12 次上游请求，会把详情页拖到十几秒。

### 4.7 错误、健康与熔断



* 源脚本抛错 → `{"code":-1,"msg":"<可读原因>"}`；`ApiServer` 已有的

  `HealthRoutes.classify` 会把 "接口不支持 / 浏览器取页" 归到 `unsupported`，不累计源站失败。

* 导入期静态扫描：`network.mode === "browser"` 或源码含 `browserFetch` →

  站点标记 "需要浏览器取页，当前不可用"，宁可提前说清楚，不要每次调用超时。

* 慢源沿用 `markScriptSiteSlow` 的判据（撞满超时才降档，失败且过半不算），

  HPP 的超时值不同，阈值要按 12 s 单独给。

### 4.8 安全边界



* **白名单**：只允许 `manifest.network.origins` 中的 https 源；`fetch` 的每一跳都校验。

* **不验签**：v1 只记录 `keyId`，包的可信度等于源镜像的可信度；后续要验签再加。

* **不实现 browserFetch**：PC 后端没有 WebView，TV 有但跨进程桥成本高；

  这类源直接标不支持，等真有量再单独立项。

* **存储隔离**：一个包一个 JSON，路径由 `manifest.id` 白名单字符校验后拼接，防目录穿越。

### 4.9 各端载荷



| 端      | 要改的清单                                                      | 说明                                               |
| ------ | ---------------------------------------------------------- | ------------------------------------------------ |
| PC 插件  | `server/build-plugin-drpy.ps1` 的必需清单 + 顶层 `*.js` 全量复制 | `sync-http.js`、`sync-http-worker.js`、`park-*`、`hgx-*` 都有产物断言；漏 `sync-http` 会启动即崩 |
| Docker | `deploy/docker/Dockerfile.drpy`                            | 顶层 `*.js` 全量 COPY；`RUN test -f` 断言核心文件，少一个都构建失败 |
| fpk    | 与 PC 插件共用 drpy 包                                           | 随插件版本发布                                          |
| TV     | `client/apps/tv/build-drpy-payload.ps1` + `build-park-payload.ps1` | drpy/park 两个载荷都含 `sync-http*`；`hgx:` 与 `park:` 共用一个端口 |
| iOS    | `client/apps/ios/scripts/prepare-drpy-payload.sh`          | 顶层 `*.js` 全量复制 + 核心文件断言，已含 `sync-http*`、`park-*`、`hgx-*` |

Java 侧两处：`isScriptApi()` 加 `hgx:`；`callScriptRuntime()` 加

`hgxRuntimeAddr`（TV 由 `GatewayServer` 写 19332，PC/Docker 不写则回落 `jsRuntime`）。

### 4.10 与 Park 的差异



| 维度  | Park                          | HGhubX                              |
| --- | ----------------------------- | ----------------------------------- |
| 来源  | `park-sources/<key>.js` + 源镜像 | `hgx-sources/<id>.json`（含 manifest） |
| 执行  | 进程内、同步                        | worker 池 + 每调用新上下文，可异步              |
| DOM | `linkedom`                    | 同                                   |
| 网络  | `sync-fetch`                  | 同 + 按源白名单                           |
| 存储  | 有 store                       | 有，但配额更严                             |
| 播放  | detail 预取 + playCache         | 占位 URL 懒解析 + playCache              |
| 失败面 | 单文件脚本                         | manifest 校验 + 代码扫描 + 运行时            |

## 五、实施计划



| 阶段     | 内容                                             | 产出       | 估时       |
| ------ | ---------------------------------------------- | -------- | -------- |
| P0 数据面 | `hgxSources` 字段、`syncHgxSources`、包校验、`hgx:` 分派 | 导入后站点可见  | 1–1.5 人日 |
| P1 宿主  | `hgx-host`：fetch/htmlQuery/crypto/storage + 限额 | 单测通过     | 2–2.5 人日 |
| P2 映射  | 五个动作 + 字段映射 + 占位 URL/playCache                 | 端到端可播    | 1.5–2 人日 |
| P3 隔离  | worker 池、看门狗、健康分、错误分类                          | 死循环不拖垮进程 | 1–1.5 人日 |
| P4 四端  | 五处载荷 + TV 19332 路由 + 真机回归                      | 四端一致     | 1–1.5 人日 |

合计 **6.5–9 人日**（一人）。可选加项：签名验签 0.5 人日、封面解密 / HLS 解包 1–2 人日、

browserFetch 单独立项 3–5 人日。

## 六、测试与验收



1. **离线金标**：自写一个 `hgx-sources/demo-offline.json`（同一 schema、零网络、虚构内容），

   断言 `home/category/search/detail/play` 五个动作的结构与字段映射。

2. **本地 HTTP fixture**：起一个临时服务，提供分页列表、多集 m3u8、需要 header 的播放地址，

   验证懒解析、playCache 命中与过期。

3. **失败注入**：死循环（必须 12 s 被杀且 worker 重建）、超大响应（截断报错）、

   越权 origin（拒绝）、storage 超配额（可读错误）。

4. **端到端**：`dev-serve` 起临时实例，`/api/<site>/home|search|detail|play` 逐条断言；

   TV 用 `.76` 真机走 19332 载荷。

5. **门禁**：`npx vitest run` + `verify.ps1`；新增判据进 `tests/`，不靠手工。

## 七、风险与不做



| 风险                 | 说明                            | 缓解                                        |
| ------------------ | ----------------------------- | ----------------------------------------- |
| 协议还在演进             | 上游是 v1 草案，字段可能加               | 只实现 `schemaVersion/apiVersion` 稳定面，未知字段忽略 |
| 生态规模未知             | 源以私源为主，无公开索引                  | 先做 fixture + 1 个真实源，跑通再谈全量                |
| Node 与 QuickJS 语义差 | Node `vm` 比 QuickJS 宽松        | 只暴露 ECMAScript 内建；差异写进本文，不承诺 100% 等价      |
| 占位 URL 契约脆弱        | 前端若改 `needsParse` 判据会误送 parse | 加契约测试锁住 "hgx 占位地址不触发 parse"               |
| 同步 fetch 阻塞        | 单 worker 串行会排队                | 默认 2 worker + 队列上限，超限快速失败                 |
| 许可                 | 只按规范实现，不复制上游代码                | 接入前复核上游 LICENSE                           |

**明确不做**：独立容器 / 端口；把 HGhubX 翻成 drpy 规则；`browserFetch`；签名验签；

账号 / 评论 / 榜单 / 图文方法（前端没有入口）。

## 八、决策记录



* **ADR-01**：HGhubX v1 以 `drpy` 内第三引擎接入，不新增运行时。依据：Park 的

  `parkrt` 已被推翻；宿主原语可复用；发布面最少。

* **ADR-02**：详情页不预取播放地址，用 `https://hgx.invalid/...` 占位 + `play` 懒解析。

  依据：N 集 = N 次上游请求，详情页不可接受；占位必须是 http (s) 以避开 `needsParse`。

* **ADR-03**：`browserFetch` 与签名验签 v1 不做，导入期显式标记 "不支持"。

  依据：PC 后端无 WebView，跨端桥成本高于收益；自签只证明完整性，不解决信任源。

## 九、代码锚点



* 分派与导入：`ApiServer.java` 的 `call()`、`isScriptApi()`、`callScriptRuntime()`、

  `syncParkSources()`、导入处理里的 `parkSources` 分支。

* drpy 侧：`server/drpy/server.js` 的 `park:` 分支、`park-engine.js`、`park-host.js`。

* 移动端：`park-server.js`、`client/apps/tv/GatewayServer.java` 的 `parkRuntimeAddr` 发布、

  `client/apps/tv/build-park-payload.ps1`、`client/apps/ios/scripts/prepare-drpy-payload.sh`。

* 打包：`server/build-plugin-drpy.ps1`、`deploy/docker/Dockerfile.drpy`。

* 契约：`PlayView.needsParse()`、`api/playExtras.ts`。

* 相邻文档：[配置系统](./config-system.md)、[插件系统](./plugin-system.md)、

  [TV 接入](./tv-integration.md)、[iOS 运行时](./ios-runtime.md)。

## 十、实现记录（2026-12-11，G6 收口）

### 10.1 落点

| 层 | 文件 / 符号 | 说明 |
| --- | --- | --- |
| 引擎 | `server/drpy/hgx-engine.js` | 包缓存/校验、vm 上下文、五动作映射、占位 URL、playCache |
| 宿主 | `server/drpy/hgx-host.js` | `fetch` / `htmlQuery` / `crypto` / `storage` / `info` + 白名单与配额 |
| drpy 分派 | `server.js` 的 `hgx:` 分支；`park-server.js` 的 `hgx:` 分支 | 与 Park 同进程、同端口，不进规则 worker |
| 宿主路由 | `ApiServer.java` 的 `isScriptApi()` / `callScriptRuntime()` / `hgxRuntimeAddr()` / `syncHgxSources()` / 导入里的 `hgxSources` | `hgx:` 不可被当成相对路径补全 |
| 健康分类 | `HealthRoutes.java` 的 `classify()` | "需要浏览器取页" → `unsupported`，不累计源站故障 |
| 打包 | `build-plugin-drpy.ps1`、`Dockerfile.drpy`、`build-park-payload.ps1`、`prepare-drpy-payload.sh`、`drpy.manifest.json` | 五处载荷 + 环境变量 `HGXRT_SOURCES` / `HGXRT_STATE` / `HGXRT_SOURCE_BASE` |
| 测试 | `server/drpy/tests/hgx.test.mjs` + `tests/fixtures/hgx/demo.offline.json` | 23 条离线金标（五动作、字段映射、占位 URL、playCache、storage 持久、错误面） |

### 10.2 与设计稿的偏差（实测驱动，别再按设计稿改回去）

1. **动作超时 7 s，不是 12 s**。后端 `SCRIPT_RUNTIME_TIMEOUT_MS = 8 s`，引擎先超时
   才能回可读原因；`host.fetch` 单请求上限 6 s（同步 HTTP 阻塞在 C 层，`vm` 的
   timeout 掐不到它）。
2. **重定向终点不要求落在 `network.origins`**。实测黄果短剧（`com.zaka.hsck`）把
   `444.9949hsck.cc` 301 到 `444.abxck.cc`，按"每跳白名单"整包不可用；现在起点严格
   （必须是 origins + https），终点只要求 https / 非私网 / 无凭据。
   **但 301 到根路径会丢 query**：放行终点只救得了"以首页为入口"的动作（`home`），
   `search` / `detail` 这类参数化 URL 仍会被重定向成首页（表现为"搜什么都是首页列表"），
   必须由源包把 `BASE` 更新到新域 —— 这属于源侧维护，引擎不能替它猜域名。
3. **不自动调用 `init()`**。每次动作新建上下文，`init()` 里"写入 this 的状态"跨调用
   不存在；调用它只会白打一次上游。需要跨调用状态的包必须走 `host.storage`。
4. **没有独立 worker 池**。v1 的 `host.fetch` 是同步的，`vm.runInContext` 的 timeout
   在同步段有效；包代码里一旦出现死循环，超时能正常抛出。异步包（await + 长 await）
   才是 worker 看门狗的必要场景，等上游出现再加。
5. **`vm` 不是安全沙箱**。语法上看不到 `require/process/Buffer`，但仍能通过宿主对象
   的构造器摸回宿主 realm。v1 的信任前提是"源包可信度 = 源镜像可信度"（上游不验签），
   不可信包需要子进程隔离，单独立项。
6. **TV 走 node 载荷（19332），不走 QuickJS**。HGhubX 的 `host.fetch` 是同步接口，
   QuickJS 侧没有同步 HTTP 原语；`GatewayServer.ensureParkRuntime()` 因此同时写
   `hgxRuntimeAddr`。TV 载荷额外带 `sync-http.js` / `sync-http-worker.js`
   （没有 curl，`sync-fetch` 不可用时退到 worker_threads + fetch）。

### 10.3 已实测

* 离线金标 23/23；`npm test` 全绿（19 smoke + 19 worker + 44 compat + 23 hgx）。
* PC 端到端：`dev-serve` 临时实例导入带 `hgxSources` 的配置 → 包落到
  `{dataDir}/hgx-sources` → `/api/<site>/home|search|detail|play` 全部返回预期结构。
* 真实包 `com.zaka.hsck`（黄果短剧，用户提供）：**包里的域名已轮换**。原包写死的
  `444.9949hsck.cc` 现在 301 到 `https://444.abxck.cc/`（根路径，query 丢失）。按原包跑：
  `home` 50 条（重定向终点就是首页，碰巧能出）；`search` **无论关键词都返回首页那 50 条**
  （实测 `zzzzzz` 也是 50 条、id 与首页前 5 条完全相同 —— 假结果）；`detail` 的
  `/api.php/provide/vod/` 拿到首页 HTML，`JSON.parse` 直接抛错。
  把包内 `BASE` 改成 `https://444.abxck.cc` 后：14 个分类 / 首页 50 条（≈0.9–1.0 s）、
  `search` 短剧 3 条 / `zzzzzz` 0 条（≈0.86 s）、`detail` ≈0.84–2.0 s、`play` 取到
  `https://t27.cdn2020.com/.../index.m3u8`（Range 206），三步连跑 3 轮全通。
  **结论：引擎没问题，卡点在这个包写死的旧域名。**
* TV 真机（`.77`，`com.meow.tv.debug`）：`hgx:` 五动作全部通过（home/detail/play/search），
  且 `host.fetch` 在 Android 上可用（节点侧走 `sync-http` 的 worker 通道，实测
  `https://example.com` 返回 200/577B）。
* TV 真机跑**真实包**（`com.zaka.hsck`，换新域后的副本）：`home` 14 分类 / 50 条、
  `search`「短剧」3 条（0.98 s）、`detail` 1 集（0.73 s）、`play` 0.69 s 返回真实 m3u8；
  再用设备侧 `/api/proxy/stream` 拉该 m3u8，拿回 10 KB / 71 个分片 / `ENDLIST`
  —— 端到端可播，卡点只在源包域名。
* ★ 顺带修掉一个**升级回归**：`NodeService` 原来只在 `node-park/park-server.js`
  不存在时才解载荷 zip，导致引擎文件永远停在安装那一版 —— 新加的 `hgx:` 分支
  在节点侧不存在，`hgx:` 请求被 park 当站点 key，报「源不存在: <站点>」而 Java
  侧路由完全正常。现在每次启动都重解（0.81MB，<100ms），清空旧目录再写。

## 十一、红果短剧内置源（2026-12-18）

**结论：不新开运行时/引擎**（不做 park/HPP 协议引擎），把上游 `hongguo-web` v1.4.2
（MIT，`thl-sign.js` GPL-3.0-only）vendored 进 `server/drpy/hongguo/`，由 Node 门面
`hongguo-cms.js` 暴露成苹果 CMS 接口，Java 侧当「内置站」直接复用 `CmsSource.invoke`。
PC/Docker/TV/iOS 四处都跑同一份门面，独立使用时复用现有 Node 能力（drpy 插件 / 端内
node 模块）。

### 11.1 落点

| 层 | 文件 / 符号 | 说明 |
| --- | --- | --- |
| 上游内核 | `server/drpy/hongguo/**`（23 文件）+ `UPSTREAM.md` | 零第三方依赖，只用 Node 内置模块；无 `child_process`。补丁：`core/keystore.js` 的 `KEYS_FILE` 认 `HONGGUO_DATA_DIR`；`util/http.js` 新增流式下载 `downloadToFile`（不把整集缓冲进堆）；`core/mp4.js` 新增 `decryptTrackCoop` / 异步协作式 `stripEncryption`（分块拷贝 + 每 ~6ms 让出事件循环 + AbortSignal）；`service/stream.js` 接流式落盘、协作解密/减壳、abort 清理半成品 |
| 门面 | `server/drpy/hongguo-cms.js`；`server.js` 在 POST 分发前调用 | `GET /hongguo/cms`（`ac=list/detail` + `wd`）、`GET /hongguo/stream?vid=&quality=&sid=&duration=`（Range/206/416）、`GET /hongguo/danmaku?sid=&vid=&duration=`（1.6.2：B 站式 XML，`X-Danmaku-Total` 为已返回条数）、`GET /hongguo/health`（轻量：不 ensureCore/不碰 keystore/不注册设备，只回报 `coreLoaded/version/busy`）；不校验 `DRPY_TOKEN`（只读、只收 `vid` 不收任意 URL，与 `/health` 同级公开面） |
| 流保护（P0） | `hongguo-cms.js` 顶部串流任务池 | 同 `vid|quality` 单飞共享任务；新任务按 `HONGGUO_STREAM_CONCURRENCY`（默认 1，1..4）限流；排队上限 `HONGGUO_STREAM_QUEUE_MAX`（默认 4，0..32），满则 503 + `Retry-After: 2`；同一任务全部等待者断开（换集/退出）才 Abort 上游下载/解密并清理半成品；落盘后 Range 只读盘 |
| 后端路由 | `ApiServer.java`：`BUILTIN_CMS`（`红果→/hongguo/cms`）、`isBuiltinCmsSite()` / `builtinCmsBase()` | 无配置 override 时 `sitesJson` 输出 `api:"builtin:hongguo"`；`siteVisible/siteImplemented` 恒真；`callInner` 把 `directApi` 指到 Node 运行时，缺 Node 时回可操作提示；`sitesJson` 稳定排序 **豆瓣→内置源（红果）→其余**；前端 `stores/app.ts` `sortedSites` 同样把内置源固定紧跟豆瓣第二（导入多源/包排序后也不变） |
| SSRF 与超时 | `ApiServer.java`：`isRuntimeOwnUrl()`、`handleStreamInner()`、`handleTranscode()`；`CmsSource.invoke(...,readMs)` + `READ_MS_OVERRIDE` | 仅对「scheme+host+port 精确等于运行时基址且路径以 `/hongguo/` 开头」的 URL 放行回环（不放行 drpy 其他回环端点）；运行时自有流首包等头 300s、正文 120s；`CmsSource.READ_MS` 恢复 6s，仅内置源经重载按调用传 `BUILTIN_CMS_READ_MS=15s`（不拖慢普通采集站） |
| 数据目录 | 显式 `HONGGUO_DATA_DIR`；未设时门面按 `MEOW_DRPY_STATE/PARKRT_SOURCES/HGXRT_STATE/HPPRT_STATE` 同级 `hongguo/` 推出 | PC 插件 manifest：`{appData}/data/hongguo`；Docker：`/data/hongguo`（compose 挂卷）；TV：`files/gateway/hongguo`；iOS：`Documents/gateway/hongguo`。必须持久，否则丢 device_id 触发上游重注册频控 |
| 各端路由 | TV `GatewayServer.ensureDrpyRuntime` 写 `policy.drpyRuntimeAddr`；iOS `NodeBridge.writeEngineRuntimes` 增加写 `drpyRuntimeAddr` | iOS 的 `policy.jsRuntime` 可能被对齐到 pyrt（19331），不写 `drpyRuntimeAddr` 时门面和流地址放行都会打错/被拒 |
| 打包 | `deploy/payloads/drpy.json`、`drpy.manifest.json`（0.2.1）、`Dockerfile.drpy`、TV `build-drpy-payload.ps1` + 重打 zip、iOS `prepare-drpy-payload.sh` | 各处整目录打包并断言 `hongguo-cms.js` + 内核入口 |
| 测试 | `server/drpy/tests/hongguo.test.mjs`（31 条离线金标，已进 `npm test`） | 桩 client/stream + 真 Res/Device/keystore：列表/probe/翻页/搜索/详情/Range/415/502/400/轻量 health/keystore 落盘位置/P0 单飞/并发排队 503/断连 abort/health 不被阻塞 |

### 11.2 已实测（2026-12-18）

* 离线 `node tests/hongguo.test.mjs`：31 passed / 0 failed（含 P0：轻量 health 不加载内核、同 vid 单飞、并发槽+队列满 503、等待者断开 abort 上游任务并让出槽位、挂起任务期间 /health 快速响应）。
* P0 模块级实测：`downloadToFile` 1MB 整包/302 重定向/中途 abort 后临时文件清理通过；`decryptTrackCoop` 预取消抛 `ABORT_ERR`；`stripEncryption` 异常布局回落 false。
* P0 真实网络端到端（门面独立起服务，`/hongguo/cms` 搜「凤影昭昭」→详情 60 集→首集 `/hongguo/stream` Range 0-4095）：**206 / 4096B / `bytes 0-4095/12575268`**（1.79s，流式下载+协作解密+减壳全通）。
* 真实网络 + 真实 Java ApiServer（drpy 19397、Java 19877，env `MEOW_JS_RUNTIME/MEOW_DRPY_RUNTIME`）：
  `/api/sites` 出现 `{"name":"红果短剧","api":"builtin:hongguo","key":"红果"}`；
  `home` 1.14s（6 分类）；`category latest:short_play` 24 条（命中缓存 18ms）；
  `search 重生` 4.50s / 20 条；`detail` 2.01s / 1000 集（首集流地址
  `http://127.0.0.1:19397/hongguo/stream?vid=…`）；`play` 8ms；再经
  `/api/proxy/stream?url=…` + `Range: bytes=0-2047` 返回 **206 / 2048B /
  Content-Range: bytes 0-2047/6039301**（3.75s，解密+减壳+串流全通）。
* 注：上游 `search` 实测 2–5s；P0 起 `CmsSource.READ_MS` 默认恢复 6s，仅内置源按调用用 15s 读超时（`BUILTIN_CMS_READ_MS`），TV 弱机余量更足且不拖慢普通采集站。门面仍有列表/详情短缓存（`HONGGUO_CACHE_MAX_FILES=8`）。
* TV 真机（`.78`，Android 16 / SM-S9210，release 1.5.14 APK，2026-12-18）：
  端内网关 `/api/sites` 含 `红果|builtin:hongguo|unsupported=false`；
  `/api/红果/home` 4.60s、`category` 18ms/24 条、`search 重生` 4.82s/20 条、
  `detail` 0.74s/1000 集、`play` 5ms、`/api/proxy/stream` Range **206 / 2048B /
  6039301B**（11.84s）；UI 站点下拉出现「红果短剧」，切站后首页、60 集详情页、
  点击「立即播放」出画面且逐帧推进正常。
* TV 真机复验 P0（同上 `.78`，重打并覆盖安装 release APK）：
  `/api/sites` 顺序 **Douban(豆瓣) → 红果(红果短剧/builtin:hongguo)**（红果 index=1）；
  端内 Node 门面 `/hongguo/health` 返回 `coreLoaded:true, busy:{active:0,queued:0,limit:1,queueMax:4}`；
  `/api/红果/home` 恢复 6 个分类 tab（首次紧贴启动时可能命中 60s 失败短缓存，过期后恢复）；
  新集（第 2 集，未缓存）直连 `/hongguo/stream` Range 0-2047 → **206 / 2048B /
  `bytes 0-2047/11952236`**（3.23s，TV 弱机上新流式下载+协作解密+减壳全通）。
* TV 踩坑（已修）：启动预热 `siteKeysForWarmup` 把内置红果也拿去 `instance()`，
  导致 `/api/sites` 被标 `unsupported`（`cannot load spider 红果`）。现在
  `siteKeysForWarmup` / `warmInstance` / `computeUnsupportedReasons` 均跳过内置源。

### 11.3 按集弹幕（1.6.2，2026-12-19）

* 门面新增 `GET /hongguo/danmaku?sid=<seriesId>&vid=<videoId>&duration=<ms>`：校验 `sid`/`vid`
  为 10–30 位数字，`duration` 缺省时按 `sid` 用 `Client.getEpisodes` 反查本集时长，再调
  `Client.fetchAllDanmaku(sid, vid, durationMs)` 拼成 B 站式 XML；响应头 `X-Danmaku-Total`
  写本次实际返回条数（上游时间窗只是采样页，不能把上游 `danmaku_count` 全集累计值当条数）。
  缺参/参数非法 400，上游失败 502；成功但无弹幕返回合法空 XML（200）。
* `detail` 拼出的 `/hongguo/stream` 地址追加 `sid` 与本集 `duration`（毫秒）；前端
  `client/apps/web/src/utils/hongguoDanmaku.ts` 的 `hongguoDanmakuUrlFromPlayUrl` 只识别
  `/hongguo/stream`（支持绝对 URL 与带 base 的相对 URL），同参改写成 `/hongguo/danmaku`；
  `resolveDirectDanmakuTarget` 把红果派生目标排在通用 `play.danmaku` 之前，`PlayView.vue`
  在切集/回看时按当前集重新派生，不会串集。
* 前端单测 `client/apps/web/tests/hongguo-danmaku-url.test.ts` 覆盖 URL 派生与优先级（7 条用例）；
  `server/drpy` 离线金标仍为 31 条（`npm test` 通过）。
* `.76` / `.77` TV 真机：`/hongguo/danmaku?sid=...&vid=...` 返回 200 XML（第三测试剧目 105 条），
  红果搜索/详情/播放无回归；iOS 真机尚未逐端验证。

## 十二、猫源 `.js.md5` Node 整包配置源（1.6.2，2026-12-19）

### 12.1 结论与边界

猫源（Fongmi / 猫影视 / 猫爪 / xiugou-tv 系）不是一份 `config.all.json`，而是**单个
`.js.md5` 入口**：`index.js.md5` → 校验 `index.js`（引导壳）→ 校验 `index.config.js`
→ 引导壳启动远程真身 bundle → 读取 bundle 的 `/config` 展开站点。实现**不新增 sidecar、
不加新端口**，作为 drpy 内置引擎（`cat-engine.js` + `cat-worker.js`）随现有 Node 运行时
发布；入口复用「设置 → 搜索与源」配置地址，导入预览 / 合并 / 冲突 / 备份语义不变。

### 12.2 落点

| 层 | 文件 / 符号 | 说明 |
| --- | --- | --- |
| 引擎 | `server/drpy/cat-engine.js`、`server/drpy/cat-worker.js` | `importSource(url)` 下载校验并读 `/config`；每个源版本一个 `worker_threads` Worker，只监听 `127.0.0.1` 随机端口；`home/category/search/detail/play` 映射为 bundle HTTP 路由；profile 持久化在 `CATRT_DATA/sources/<id>/state/` |
| 配置展开 | `cat-engine.js` `buildCatConfigDoc` / `ApiServer.java` | 站点 `api` 统一为 `cat:node`，`key` 前缀 `cat_<sha256(entryUrl)[:12]>_`；`ext` 携带 `{bundleUrl,md5,configMd5,route,siteExt}`；源没有配置页时附加 `@settings`「猫源配置中心」伪站点 |
| 宿主分派 | `ApiServer.java` `isScriptApi()` / `callScriptRuntime()` / `catRuntimeAddr()` / `isCatSourceUrl()` / `handleCatProxy()` | `cat:` 走 Node 猫源运行时（优先 `drpyRuntimeAddr`，回落非 QuickJS 的 `jsRuntime` → `hgxRuntimeAddr` → `parkRuntimeAddr`）；`/api/config/import` 与探测端点识别 `.js.md5` 入口；`/api/cat/proxy` 只允许回环 `http://127.0.0.1:<port>/spider/...`，透传 Range / If-Range / Accept / User-Agent |
| 导入/代理路由 | `server/drpy/server.js`、`park-server.js` | `POST /cat/import` 供后端预览/导入；`GET /cat/proxy` 同源转发媒体；drpy 不可用时回落到 19332 同载荷 |
| 容量与超时 | `CATRT_DATA`（默认系统临时目录 `meow-catnode`，各端显式注入） | `CATRT_MAX_SOURCES` 默认 2（按最近使用淘汰，淘汰时 terminate Worker）；`CATRT_BOOT_TIMEOUT_MS` 90s、`CATRT_ACTION_TIMEOUT_MS` 6.5s、`CATRT_IMPORT_TIMEOUT_MS` 30s；脚本单文件上限 12 MiB、配置 4 MiB；bundle 单次响应上限 24 MiB |
| 安全与隔离 | `cat-worker.js` | Worker 屏蔽 bundle 的 console 输出、强制其内部 `net.Server.listen` 只绑 `127.0.0.1` 随机端口；cwd/网卡按源 id 隔离；响应超限/非 JSON/HTTP 非 2xx 转可读错误，不会把半截配置写入 `config.sites.json` |
| 各端打包 | `deploy/payloads/drpy.json`、`deploy/payloads/park.json`、`client/apps/tv/build-drpy-payload.ps1`、`build-park-payload.ps1`、`client/apps/ios/scripts/prepare-drpy-payload.sh`、`server/build-plugin-drpy.ps1`、`Dockerfile.drpy` | `*-engine.js` / `*-worker.js` 随 drpy 与 park 载荷打包（TV 与 iOS 的 Node 载荷均含 `cat-engine.js` + `cat-worker.js`）；`drpy.manifest.json` 0.2.3；PC 插件写 `CATRT_DATA={appData}/data/catnode` |
| 数据目录 | 各端注入 `CATRT_DATA` | PC：`{appData}/data/catnode`；Docker：`/data/catnode`（compose 挂卷）；TV：`files/gateway/catnode`；iOS：`Documents/gateway/catnode` |
| 测试与实测 | `server/drpy` 现有测试 + 1.6.2 真机验收 | 未单列猫源离线金标；`.76` MuMu TV（1.6.2 / Node 18.20.4.602）实测：预览 95 个猫源站点、合并导入 1.07s、总站点 44→139；`manjuhongguo` 搜索 5 条 / 详情 122 集 / 播放 5 个清晰度；`/api/cat/proxy` Range 206；TV WebView `readyState=4` 出画，升级 Node 602 后复验通过；原有 44 站与 `Douban` / `红果` 无回归 |

### 12.3 实测注意事项

* `.76` / `.77` 对测试猫源域名的 DNS 解析失败（`getaddrinfo ENOTFOUND`），主机可解析且
  真实入口 4 个文件与同内容 HTTP 镜像 MD5 一致；这只说明设备 DNS/网络限制，不代表引擎绕过
  了网络可达性要求。真实用户遇到时应检查网络 / DNS / 代理，失败时导入不会写入半截配置。
* 猫源 `/config` 里未启用的站点会被跳过；多个猫源同时导入时 `cat_` 前缀避免站点 key 冲突。
* 同一 Node 进程最多同时常驻 `CATRT_MAX_SOURCES` 个猫源版本，切站或搜索大量猫源时其余源按
  LRU 退出，下次访问需重新启动 Worker（首次启动可能等待数百毫秒到数秒）。

### 12.4 相邻文档

* [配置系统](./config-system.md) · [API 契约](./api-contract.md) · [架构](./architecture.md)
* [数据与状态](./data-state.md) · [Docker 部署](./docker.md) · [TV 接入](./tv-integration.md) · [iOS 运行时](./ios-runtime.md)