# 快速开始

按你手头的设备选一条路。每条路都指向同一个目标：**起一个后端，导入源包，开始播放**。

## 路线选择

| 你的情况 | 走这条 | 预计耗时 |
|---|---|---|
| 有 NAS / 服务器 / 常开的电脑 | [Web / Docker](/guide/web-docker) | 5 分钟 |
| 用飞牛 fnOS | [fnOS 套件](/guide/fnos) | 3 分钟 |
| 只有 Windows 电脑 | [Windows 桌面端](/guide/pc) | 3 分钟 |
| 只有 Mac（Apple 芯片 / Intel） | [macOS 桌面端](/guide/macos) | 3 分钟 |
| 用 iPhone / iPad | [iOS 客户端（IPA 自签）](/guide/ios) | 5 分钟 |
| 想在电视或安卓手机上装客户端 | [TV 客户端](/guide/tv) | 5 分钟 |

已经有一台在跑后端（比如 NAS 上那套）：浏览器直接开它的 `30010`；PC / TV 装客户端后在「连接 → 后端地址」填它，要点见 [局域网访问与令牌](/guide/web-docker#局域网访问与令牌)。

## 一、Docker（最省事）

需要 Docker 与 Compose 插件。**不用 clone 仓库**——编排文件里的默认值都写好了，直接下载启动：

```bash
# 1. 取编排文件（默认值已内联，不需要 .env）
mkdir meow && cd meow
curl -O https://upchr.github.io/meow/docker-compose.yml

# 2. 起容器组（web / apiserver / drpy / pyrt / danmu_api），数据落在 ./data/
docker compose up -d

# 3. 浏览器打开（NAS / 服务器部署时把 localhost 换成那台机器的 IP）
#    http://localhost:30010
```

想连构建文件与示例配置一起拿（或要改源码构建）：`git clone` 后进 `deploy/docker` 用仓库里的同名编排。两者容器相同，但**数据目录不同**——下载版在编排文件旁的 `./data`，仓库版在仓库根的 `data/`，切换时把数据目录搬过去即可。

容器分工：

| 容器 | 内容 | 默认端口 |
|---|---|---|
| `web` | nginx + 静态文件（不含 JVM） | 30010 |
| `apiserver` | 后端（Java）+ 爬虫包 + ffmpeg（不含 nginx） | 30011，默认只绑本机 |
| `drpy` | JS 源的运行时（跑 `.js` 源） | 30013 |
| `pyrt` | Python 源运行时（`.py`） | 30014，默认只绑本机 |
| `danmu_api` | 弹幕聚合（可选） | 30012，默认只绑本机 |

**drpy 不建议省**：导入大型配置时，几百个 JS 源没有它会直接判「不可用」。
不需要弹幕聚合可以把 `MEOW_DANMAKU_API` 显式置空（写成 `MEOW_DANMAKU_API=`），
否则每次弹幕请求会先等一次超时才降级。

完整参数、反代、多架构与排障见 [Web / Docker](/guide/web-docker)。

## 二、飞牛 fnOS

1. 从 Releases 下载 `MeowTV_01_fnos_x86_<版本>.fpk` / `MeowTV_01_fnos_arm_<版本>.fpk`，应用中心 → 手动安装上传；或通过 FnDepot 第三方商店安装（两条路见 [飞牛 fnOS](/guide/fnos)）。

   <img src="/screenshots/fnos-release-assets.png" alt="Releases 页的飞牛资产：MeowTV_01_fnos_x86 与 MeowTV_01_fnos_arm 两个 fpk，按 NAS 架构选一个" width="3078" height="350" loading="lazy" decoding="async">

   不确定 NAS 架构时，在 NAS 终端执行 `uname -m`：`x86_64` 下 x86 包，`aarch64` 下 arm 包。

2. 装完从应用中心入口打开。
3. 在设置页导入源包：设置 →「搜索与源」→「配置源」填地址 → 点「读取」→「确认导入」，详见 [导入源包](/guide/source-pack)。

应用中心会按依赖安装 Node 22 运行时，弹幕插件装完即用。见 [飞牛 fnOS](/guide/fnos)。

## 三、Windows 桌面端

1. 从 [Releases](https://github.com/upchr/meow/releases) 下载 `MeowTV_04_win_setup_<版本>.exe`（安装版）
   或 `MeowTV_04_win_portable_<版本>.zip`（免安装便携版，解压后双击 meow-player.exe）。

   <img src="/screenshots/win-release-assets.png" alt="Releases 页的 Windows 资产：MeowTV_04_win_setup 是安装版，MeowTV_04_win_portable 是免安装版；其余 MeowTV_04_win_* 都是插件，装完在应用内下载" width="3069" height="585" loading="lazy" decoding="async">

   同一页其余 `MeowTV_04_win_*` 都是**插件**，不用现在下：应用内「本机插件」会在线安装，只有网络不通时才手动下载 zip 再「导入本地包」。

2. 首次打开会显示「后端未连接」。**这是设计如此**，不是安装失败：
   安装包不含后端插件。
3. 进入 设置 →「本机插件」，插件源**留空**（内置官方源）。正常情况列表里直接有「影视后端」，点「下载」即可。清单拉取失败、列表为空时，用离线安装（见 [PC 桌面端](/guide/pc)）。
4. 装完自动启动，首页恢复。

<img src="/screenshots/pc-install.png" alt="设置 →「本机插件」：插件源留空（标着「当前」），下面直接有「影视后端」" width="2163" height="1397" loading="lazy" decoding="async">

插件源留空即用内置官方源；自建或换镜像才需要填地址。
详细步骤与插件升级、回滚见 [PC 桌面端](/guide/pc)。

## 四、macOS 桌面端

1. 从 [Releases](https://github.com/upchr/meow/releases) 按芯片选：
   Apple 芯片（M1/M2/M3/M4）下 `MeowTV_05_macos_arm64_<版本>.dmg`，Intel 下 `MeowTV_05_macos_x64_<版本>.dmg`。

   <img src="/screenshots/macos-release-assets.png" alt="Releases 页的 macOS 资产：MeowTV_05_macos_arm64 与 MeowTV_05_macos_x64 两个 dmg；同页其余 MeowTV_05_* 是按架构分的插件，应用内在线安装" width="3105" height="984" loading="lazy" decoding="async">

   不确定芯片时执行 `uname -m`：`arm64` 是 Apple 芯片，`x86_64` 是 Intel。同页其余 `MeowTV_05_*` 是**插件**，装完在应用内按当前架构下载；只有网络不通时才手动下对应架构的 zip 导入。

2. 打开 dmg，把「猫窝」拖进 Applications。**未签名**，首次请右键 →「打开」；
   若提示「已损坏」，执行 `xattr -dr com.apple.quarantine /Applications/猫窝.app` 后再开。
3. 首次打开显示「后端未连接」是设计（纯壳）。进入 设置 →「本机插件」→ 插件源留空，
   列表里只显示**本机架构**可装的插件（影视后端 / drpy / Node 等），点「下载」。
4. 装完自动启动，首页恢复。

详细步骤、1.3.8 及以前旧壳「插件区为空」怎么处理见 [macOS 桌面端](/guide/macos)。

## 五、TV 客户端

1. 下载 `MeowTV_02_tv_<版本>.apk`，用 U 盘或 `adb install` 装到电视 / 盒子 / 安卓手机（同一个 APK，手机触屏可用）。

   <img src="/screenshots/tv-release-assets.png" alt="Releases 页的安卓 / TV 资产：MeowTV_02_tv 是应用本体；下面是按 ABI 分的 Node / Python 运行时模块 APK，应用内会按设备架构自动匹配" width="3069" height="528" loading="lazy" decoding="async">

   同页 `MeowTV_02_tv_node_*` / `MeowTV_02_tv_python_*` 是**运行时模块**，不是壳：应用内「运行时模块」会按设备 ABI 自动下载，正常不用手动下。手动下载时先看架构：`adb shell getprop ro.product.cpu.abi`（`arm64-v8a` / `armeabi-v7a` / `x86_64`）。

2. 打开应用，进入 设置 →「本机执行」→「配置地址」。
3. 填入源包里的 `config.all.json` 地址（源包里的站点清单文件），**点地址框右边的「导入到本机」**——只填不点不会导入。
4. 返回首页，等待站点加载。注意 TV 首启会自动装几个内置兜底站，**看到站点不等于导入成功**，到设置里核对站点数。

遥控器操作（电视）、触屏操作（手机）、扫码把后端地址推给电视见 [TV / 投影仪 / 手机](/guide/tv)。

## 六、iPhone / iPad

1. 从 [Releases](https://github.com/upchr/meow/releases) 下 `Meow-unsigned.ipa`（固定名，始终最新）；
   或把侧载源 `https://github.com/upchr/meow/releases/latest/download/altstore-source.json`
   加进 SideStore / LiveContainer，在「源」里直接装。

   <img src="/screenshots/ios-release-assets.png" alt="Releases 页的 iOS 资产：altstore-source.json 给侧载商店导入源；Meow-unsigned.ipa 是固定名、始终指向最新的未签名 IPA" width="3093" height="392" loading="lazy" decoding="async">

2. 用 SideStore / LiveContainer / Sideloadly 自签安装（免费 Apple ID 即可，签名 7 天有效）。
3. 打开 App → 设置 →「配置源」导入源包（与 PC 一样）；IPA 自带端内后端，不用另起 Docker。

签名、侧载商店导入与装完后的边界见 [iPhone / iPad](/guide/ios)。

## 下一步：导入源包

::: tip 先准备好源包
装完客户端默认只有豆瓣（元数据）和内置红果短剧（需 Node 运行时）等少量免配置入口；要覆盖常见影视站点，仍需导入源包（或 1.6.2 起支持猫源 `.js.md5` 入口）才能搜索与播放。
源包 = 站点清单（`config.all.json`）+ 爬虫包（`.jar` / `.dex`），电脑版会自动转换格式，详见 [导入源包](/guide/source-pack)。
:::

Web / PC 走 设置 →「搜索与源」，TV 走 设置 →「本机执行」；步骤、格式差异与自检见 [导入源包](/guide/source-pack)。

## 设置速查

记不住哪个开关在哪，按这张表找。分区名与客户端左侧一致，PC / TV 独有的分区标注在括号里。

| 分区 | 里面有什么 | 常见用途 | 详见 |
|---|---|---|---|
| 连接 | 后端地址、写操作令牌 | PC / TV 连远端后端；局域网写保护 | [局域网访问与令牌](/guide/web-docker#局域网访问与令牌) |
| 本机插件（PC） | 插件源、影视后端 / drpy / 弹幕 / ffmpeg | 首次安装、插件升级 | [PC 桌面端](/guide/pc) |
| 本机执行（TV） | 配置地址、导入到本机 | 端内直读源包 | [TV / 投影仪 / 手机](/guide/tv) |
| 运行时模块（TV） | Node 运行时、Python 运行时、弹幕组件 | 电视弹幕、`.js` / 猫源、`.py` 源 | [TV 运行时模块](/ecosystem/runtime-module) |
| 桌面端行为（PC） | 关闭窗口时最小化到托盘等 | 托盘习惯 | [PC 桌面端](/guide/pc) |
| 搜索与源 | 配置源导入、站点管理、结果缓存、噪音过滤 | 导入源包、调搜索 | [导入源包](/guide/source-pack) |
| 直播源 | 内置公共源、添加 m3u / txt、iptv-org 快捷添加 | 换直播源 | [点播与直播](/guide/vod-live) |
| 播放 | 自动连播、片头片尾、跳过中插广告 | 连播与跳片头 | [播放与弹幕](/guide/playback) |
| 弹幕 | 抓取优先级、屏蔽词、预取、缓存 | 调弹幕 | [播放与弹幕](/guide/playback#弹幕从哪来) |
| 外观 | 主题明暗、首页列数、续播卡、壁纸 | 首页与配色 | — |
| 存储 | 缓存配额 / 超限时 / 位置、后端弹幕缓存、历史条数 | 离线空间 | [片库与缓存](/guide/library#清理) |
| WebDAV | 多端同步、备份与还原 | 换机、多端 | [备份与恢复](/guide/backup) |
| AI | 启用、接口地址、模型、Key、上下文 | 接模型 | [AI 助手](/guide/ai#配模型) |
| 网络与加速 | 安全 DNS / DoH、HTTP/SOCKS5 出站代理、GitHub 加速 | 源站解析异常、源站被墙/限速、更新慢 | [常见问题](/guide/faq) |
| 更新 | 更新中心（壳 / 运行时模块 / fnOS 应用） | 升级 | [升级与迁移](/guide/upgrade) |
| 维护 | 运行日志、远程调试（TV）、恢复默认设置 | 排障 | [脚本与 AI 操作](/guide/automation) |
| 关于 | 版本号、版本历史 | 查版本 | [下载与版本](/reference/downloads) |

## 起不来时

1. 先看 [常见问题](/guide/faq)，覆盖了「后端未连接」「源全红」「能搜不能播」这几类。
2. Web 版按容器逐个排查，见 [常见问题 · Docker 专项](/guide/faq#docker-专项)。
3. 仍无头绪时提 Issue，附上版本号、端类型与日志片段。
