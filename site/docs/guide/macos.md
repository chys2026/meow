# macOS 桌面端

Mac 桌面应用，与 Windows 桌面端同构：Tauri 2 外壳 + 内嵌 Vue 前端 + 按需下载的 sidecar 插件。

> 不确定装哪个？先看 [快速开始 · 路线选择](/guide/quick-start#路线选择)。

## 装好它

按本机芯片选一个。不确定时：终端执行 `uname -m`，输出 `arm64` 是 Apple 芯片、`x86_64` 是 Intel；
或打开「关于本机」看「芯片」一行（Apple M 系列 / Intel）。

<DownloadTable platform="macos" />

打开 dmg，把「猫窝」拖进 Applications。安装包约 6 MB，**不含后端**。

<img src="/screenshots/macos-release-assets.png" alt="Releases 页的 macOS 资产：MeowTV_05_macos_arm64 与 MeowTV_05_macos_x64 两个 dmg；同页其余 MeowTV_05_* 是按架构分的插件，应用内在线安装" width="3105" height="984" loading="lazy" decoding="async">

同页其余 `MeowTV_05_*` 是**插件**，不用现在下：应用内「本机插件」会按当前芯片
（`packages-macos-arm64.json` / `packages-macos-x64.json`）自动匹配并在线安装；
只有网络不通时才手动下**对应架构**的 zip 再「导入本地包」。

::: tip 未签名，首次要右键打开
双击被拦下是正常的（没有 Apple 开发者签名）。在 Applications 里**右键 →「打开」**，
弹窗里再点一次「打开」即可，之后就能正常双击。
:::

## 装好之后

::: tip 第一次打开显示「后端未连接」是正常的
安装包里没有后端，得先有一个后端。下面两种途径**任选其一，不用都做**：
:::

<img src="/screenshots/desktop-settings-connect.png" alt="macOS 设置页总览：1 右上角「设置」；2.1「连接」里连外部后端；2.2「本机插件」里下载并启动影视后端；3 按需安装 Node / drpy / Python 等运行时插件" width="2154" height="1236" loading="lazy" decoding="async">

图中 **2.1** 和 **2.2** 是两条**互斥**的路，按你有没有现成后端选一个：

- **途径一（图 2.1）· 连外部后端**：已经在 Docker / NAS 上部署过本应用时走这条。设置 →「连接」→「后端地址」填 `http://192.0.2.10:30011`（同网段可点「扫描局域网」自动发现 30010 / 9979 的后端），后端设了令牌就一起填「写操作令牌」。这样本机插件可以停用，省内存。要点见 [局域网访问与令牌](/guide/web-docker#局域网访问与令牌)。
- **途径二（图 2.2）· 本机影视后端**：没有现成后端时走这条，按下面两步在本机下载并启动 JVM 后端。

**途径二第一步**：设置 →「本机插件」。**插件源地址留空即可**——应用内置官方源，列表会直接加载官方清单，正常点「下载」即可。

macOS 的插件按 **本机架构**分发（`packages-macos-arm64.json` / `packages-macos-x64.json`），
列表里只显示当前芯片能装的包，不用手动挑。

**途径二第二步**：列表里直接有「影视后端」，点「下载」。装完自动解压、校验、启用、启动，端口从 9979 起协商，健康检查通过后首页自动恢复。
如果源包里用的是 `.js` 源，再把「drpy 运行时」也装上（同一列表，几 MB），否则那些站点会显示不可用。

**图 3 · 按需装运行时插件**：弹幕聚合 / FFmpeg / Node / Python 按源包需要装，不是必须项。

::: tip 接下来：导入源包
后端起来只是有了「播放器」，站点（搜索 / 详情 / 播放地址）来自源包；导入后首页才有内容。
步骤见 [导入源包](/guide/source-pack)。
:::

::: details 插件清单里有什么

体积以更新清单里的 `size` 为准，这里只给量级。macOS 与 Windows 是同一套插件，按架构各打一份。

| 插件 | 作用 | 必需 | 大小量级 |
|---|---|---|---|
| 影视后端（`apiserver`） | 搜索 / 详情 / 播放 / 代理 | 是 | 约 31 MB |
| drpy 运行时 | 跑 `.js` 源、内置红果门面与猫源引擎，大型配置离不开 | 强烈建议 | 约 4 MB |
| 弹幕聚合（`danmu-api`） | 弹幕源从 1 个变 20+ | 否 | 约 10 MB |
| ffmpeg | 转码：片库和浏览器解不了的格式靠它 | 否 | 约 39 MB |
| Node 运行时 | `danmu-api` / `drpy` / 猫源引擎的依赖 | 装弹幕聚合或 drpy 前先装 | 约 30 MB |
| Python 运行时（`pyrt`） | 跑 `.py` 源 | 否 | 约 18 MB |

:::

装不上 / 起不来：见 [常见问题 · 安装与启动](/guide/faq#安装与启动)。

## 相关文档

- 升级应用与插件（含版本独立、回滚）：[升级与迁移](/guide/upgrade)
- 导入源包：[导入源包](/guide/source-pack)
- 插件机制与自建源：[插件与安装](/ecosystem/plugins)
- 备份插件数据（`data/`）：[备份与恢复](/guide/backup)
