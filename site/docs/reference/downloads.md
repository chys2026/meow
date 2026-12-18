# 下载与版本

<DownloadsPanel />

所有安装包都在 GitHub Releases。**文件名里的版本号随发布变化**（下文的 `<版本>` 就是它），
以 Releases 页实际资产为准。

## 下哪个

上方面板已经按设备给了一键下载；需要对照文件名与安装入口时展开下表。

<details>
<summary>按设备对照表（点击展开）</summary>

| 你要装在哪 | 下这个文件 | 怎么装 |
|---|---|---|
| 飞牛 fnOS | `MeowTV_01_fnos_x86_<版本>.fpk` / `MeowTV_01_fnos_arm_<版本>.fpk` | [飞牛](/guide/fnos) |
| 安卓电视 / 投影仪 / 手机 | `MeowTV_02_tv_<版本>.apk` | [TV](/guide/tv) |
| iPhone / iPad | `Meow-unsigned.ipa`（固定名，始终最新；未签名，要自己签） | [iPhone / iPad](/guide/ios) |
| Windows 电脑 | `MeowTV_04_win_setup_<版本>.exe`（安装版）<br>`MeowTV_04_win_portable_<版本>.zip`（免安装） | [PC](/guide/pc) |
| Mac（Apple 芯片） | `MeowTV_05_macos_arm64_<版本>.dmg` | [macOS 桌面端](/guide/macos) |
| Mac（Intel） | `MeowTV_05_macos_x64_<版本>.dmg` | 同上 |
| NAS / 服务器 | **不用下载**：Docker 起后端，浏览器打开 | [Docker](/guide/web-docker) |

</details>

- 不确定该走哪条路：先看 [快速开始 · 路线选择](/guide/quick-start#路线选择)。
- 已经装过、只是想升级：看 [升级与迁移](/guide/upgrade)，不用重新下。
- iPhone / iPad 的 IPA **没有签名**：要用自己的 Apple ID 自签一次（7 天有效），步骤见 [iPhone / iPad](/guide/ios)；不想签名就用 Safari。

## 去哪里下

- **最新发布**（一般点这个）：<https://github.com/upchr/meow/releases/latest>
- 全部版本与历史资产：<https://github.com/upchr/meow/releases>

打不开 GitHub 时：飞牛可以改走 [FnDepot 源](/guide/fnos)（Gitee 镜像只同步到旧版，
新版本以 GitHub 源为准），Docker 直接拉镜像；Windows、macOS、TV 与 iOS 目前只有 GitHub 一个下载点，换网络或代理再试。

## 资产清单

按 `MeowTV_0X` 序号排列（序号同时决定 Release 资产的排序）。

<div class="mw-assets">

| 文件 | 平台 · 说明 |
|---|---|
| `MeowTV_01_fnos_x86_<版本>.fpk` | 飞牛 fnOS x86_64 · 原生套件，约 44MB |
| `MeowTV_01_fnos_arm_<版本>.fpk` | 飞牛 fnOS arm64 · 原生套件，约 42MB |
| `MeowTV_02_tv_<版本>.apk` | TV / 投影仪 / 安卓手机 · 壳，release 签名，约 24MB |
| `MeowTV_02_tv_node_arm64_v8a_<node版本>.apk` | TV 运行时 · arm64-v8a · Node 模块（多数设备），约 50MB |
| `MeowTV_02_tv_node_armeabi_v7a_<node版本>.apk` | TV 运行时 · armeabi-v7a · Node 模块（老设备），约 46MB |
| `MeowTV_02_tv_node_x86_64_<node版本>.apk` | TV 运行时 · x86_64 · Node 模块（模拟器 / x86 盒子），约 54MB |
| `MeowTV_02_tv_python_arm64_v8a_<pyrt版本>.apk` | TV 运行时 · arm64-v8a · Python 模块（跑 `.py` 源），约 21MB |
| `MeowTV_02_tv_python_armeabi_v7a_<pyrt版本>.apk` | TV 运行时 · armeabi-v7a · Python 模块（老设备），约 16MB |
| `MeowTV_02_tv_python_x86_64_<pyrt版本>.apk` | TV 运行时 · x86_64 · Python 模块（模拟器 / x86 盒子），约 21MB |
| `MeowTV_03_ios_<版本>.ipa` | iPhone / iPad（iOS 15+）· 未签名，需 Apple ID 自签侧载，约 101MB |
| `Meow-unsigned.ipa` | 同上 · 固定名，与上一条同一份（sha256 相同），始终指向最新 |
| `MeowTV_04_win_setup_<版本>.exe` | Windows · 安装版（NSIS），带开始菜单与卸载，约 5.6MB |
| `MeowTV_04_win_portable_<版本>.zip` | Windows · 免安装便携版（含运行库 DLL），解压后双击即用，约 26MB（1.3.17 及更早叫 `win_bare`） |
| `MeowTV_05_macos_arm64_<版本>.dmg` | macOS Apple 芯片 · 未签名，右键打开，约 5.4MB |
| `MeowTV_05_macos_x64_<版本>.dmg` | macOS Intel · 未签名，右键打开，约 5.5MB |
| `packages.json` | 客户端「检查更新」读的清单，**不用手动下** |
| `packages-macos-arm64.json` / `packages-macos-x64.json` | macOS 按架构分的插件清单，应用内自动取，**不用手动下** |
| `altstore-source.json` | 侧载商店源（AltStore / SideStore / LiveContainer） |
| `SHA256SUMS.txt` | 所有资产的校验和 |

</div>

> **文件名统一为 `MeowTV_0X_<平台>_..._<版本>.<ext>`**（1.3.8 起唯一名）：
> `MeowTV_01 fnOS` / `MeowTV_02 TV` / `MeowTV_03 iOS` / `MeowTV_04 Windows` / `MeowTV_05 macOS`，
> 同时决定 Release 资产的排序。1.3.7 及以前是 `meow-setup-*` / `Meow-*-macos-*` 等旧名；
> 清单与在线更新会按版本自动指向正确文件，不需要手动换。

运行时模块不是壳：只有要在电视上跑 Node / Python 源（或弹幕插件）时才装，
装错架构会在安装阶段被拒。见 [TV 运行时模块](/ecosystem/runtime-module)。

插件包（桌面端用；应用内「本机插件」会自己装，**只有离线安装才手动下**）：

| 文件 | 说明 |
|---|---|
| `MeowTV_04_win_apiserver_<版本>.zip` | Windows 后端插件，约 46 MB；也可在「本机插件」里手动导入 |
| `MeowTV_04_win_drpy_<drpy版本>.zip` | JS 源运行时，约 4 MB |
| `MeowTV_04_win_node_<node版本>.zip` | Node 运行时，约 32 MB；装弹幕聚合前先装它 |
| `MeowTV_04_win_pyrt_<pyrt版本>.zip` | Python 源运行时，约 18 MB |
| `MeowTV_04_win_ffmpeg_<ffmpeg版本>.zip` | 转码，约 39 MB；片库 / 播放转码才需要 |
| `MeowTV_04_win_danmu_api_<danmu版本>.zip` | 弹幕聚合，约 11 MB |
| `MeowTV_05_macos_<arch>_<id>_<版本>.zip` | macOS 插件，同 6 个 `id`；按本机芯片分 `arm64` / `x64`，应用内自动匹配 |

插件文件名里的版本号是**各自的版本线**（`drpy` / `pyrt` / `node` / `ffmpeg` / `danmu_api` 各走各的），
和安装包的应用版本对不上是正常的；`apiserver` 跟应用版本一致。

::: warning 公开 Release 不含源包
没有 spider jar、没有站点配置、没有弹幕载荷（TV 运行时模块除外，它是执行环境）。
**主镜像 `meow-apiserver` 同样不含 spider jar**；`meow-sources` 源服务镜像自带默认源与主爬虫。
除内置的豆瓣元数据、红果短剧（需 Node 运行时）等少量免配置入口外，完整站点需要自己导入源包，见 [导入源包](/guide/source-pack)。
:::

## Docker 镜像

Web 形态不下载安装包，直接拉镜像：

| 镜像 | 内容 |
|---|---|
| `chrplus/meow-web` | nginx + 静态前端 |
| `chrplus/meow-apiserver` | JVM + ffmpeg（**不含 spider jar**，需在应用内导入源包） |
| `chrplus/meow-drpy` | JS 源运行时（**独立版本线**，不跟应用版本） |
| `chrplus/meow-pyrt` | Python 源运行时（**独立版本线**，跑 `.py` 源） |
| `logvar/danmu-api` | 弹幕聚合（上游镜像，独立版本线） |
| `chrplus/meow-sources` | 源服务：内置默认源集（**独立版本线**），见 [源包与配置格式](/ecosystem/source-format) |

- 默认拉 `latest`，跟随最新发布；要固定版本：`meow-web` / `meow-apiserver` 用 `MEOW_VERSION`，
  `meow-drpy` 用 `DRPY_VERSION`，`meow-pyrt` 用 `PYRT_VERSION`。
  `chrplus/meow-web` / `meow-apiserver` / `meow-drpy` 都含 amd64 + arm64，Docker 按本机架构自动选。
- `chrplus/meow-sources` 当前为 **2.2.3**（默认五仓，349 个站点条目；`latest` 同版本），
  要固定就写 `chrplus/meow-sources:2.2.3`。
- **升级要 `docker compose pull`**：`up -d` 看到本地已有同名镜像就不会重新拉，版本会一直停在旧的。
- `logvar/danmu-api`、`chrplus/meow-sources` 以及 drpy / pyrt 都是独立版本线，不受 `MEOW_VERSION` 影响。

## 校验

下载 `SHA256SUMS.txt`，与安装包放同一目录，然后：

```bash
sha256sum -c SHA256SUMS.txt
```

Windows PowerShell 单个文件：

```powershell
Get-FileHash .\MeowTV_04_win_setup_<版本>.exe -Algorithm SHA256
```

值与 `SHA256SUMS.txt` 中对应行一致即可。

## 版本号怎么读

- 安装包名里的是**应用版本**（壳 + 前端）。插件、源包格式各有自己的版本线，
  **数字对不上是正常的**，完整对照见 [版本兼容矩阵](/reference/compatibility#三个版本号)。
- 文档站显示的 <VersionBadge /> 是**源码版本**：站点按源码构建，可能领先于最近一次发布。
- 客户端「检查更新」读的是 `packages.json`，以它为准，不看文档站。

## 系统要求

| 端 | 要求 |
|---|---|
| Web | Docker 24+ 与 Compose 插件；2 GB 可用内存（转码另算，机器弱时 4K 会卡） |
| PC | Windows 10 1809 及以上 |
| macOS | 按芯片选 arm64 / x64 两份 dmg；未签名，首次右键打开 |
| TV | Android 8.0（API 26）及以上；壳与运行时模块的 minSdk 相同 |
| iOS | iOS 15 及以上；未签名 IPA，用 Apple ID 自签安装 |
| fnOS | 飞牛系统；x86_64 或 arm64 |

## 历史版本

Releases 页可以展开旧版本。应用内也能看：设置 →「关于」→ 版本历史
（数据源为 updates 分支的 `history.json`）。
跨大版本升级前建议先备份数据目录：

- Web：`MEOW_DATA` 挂载目录
- PC：`%APPDATA%\com.meow.player\data`
- fnOS：应用数据目录

## 相关

- 每版改了什么：[更新日志](/reference/changelog)
- 我的设备支持哪些能力：[版本兼容矩阵](/reference/compatibility)
- 装不上、起不来：[诊断手册](/reference/diagnostics)
- 装完下一步：[导入源包](/guide/source-pack)
