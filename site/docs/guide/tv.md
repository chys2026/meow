# TV / 投影仪 / 手机

Android TV 客户端是一个播放器壳 + 端上原生播放器 + 本地执行环境。
同一个 APK 也能装进**安卓手机 / 平板**（触屏操作，布局自动切竖屏）。

> 不确定装哪个？先看 [快速开始 · 路线选择](/guide/quick-start#路线选择)。

::: tip iPhone / iPad 装不了这个 APK
iOS 有独立客户端（未签名 IPA，自签安装），见 [iPhone / iPad](/guide/ios)；
不想装 App 就用 Safari 打开 Web 版，步骤见 [Web / Docker](/guide/web-docker#在-iphone-和-ipad-上)。
:::

## 装好它

电视、盒子、安卓手机都是同一个 APK：

<DownloadTable platform="tv" />

<img src="/screenshots/tv-release-assets.png" alt="Releases 页的安卓 / TV 资产：MeowTV_02_tv 是应用本体；下面是按 ABI 分的 Node / Python 运行时模块 APK，应用内会按设备架构自动匹配" width="3069" height="528" loading="lazy" decoding="async">

`MeowTV_02_tv_*_node_*` / `*_python_*` 是**运行时模块**，不是壳：正常在应用内按设备 ABI
自动下载。要手动下时先确认架构：

```bash
adb shell getprop ro.product.cpu.abi   # arm64-v8a / armeabi-v7a / x86_64
```

装法任选一种：

| 方式 | 步骤 |
|---|---|
| U 盘 | 拷到 U 盘，用电视的文件管理器安装 |
| adb | `adb install -r MeowTV_02_tv_<版本>.apk` |
| 手机 / 平板 | 直接安装同一个 APK（文件管理器点开，或 `adb install`） |

最低 Android 8.0（API 26），投影仪常见的 Android 9 / armeabi-v7a 能装
（32 位低端机的限制见页尾）。本项目不投应用市场，只提供 APK。

## 装好之后

::: tip 接下来：导入源包
装好只是有了「播放器」，站点（搜索 / 详情 / 播放地址）来自源包；导入后首页才有内容。
两种方式任选：本机执行（电视自己读源包）或连后端（电视只当播放器）。
:::

<img src="/screenshots/tv-settings-connect.png" alt="TV 设置页「连接」：2.1 扫描局域网，连接 Docker / NAS 上已部署的后端；2.2 启用本机执行，让电视自己启动本机网关；下面是运行时模块状态" width="1533" height="863" loading="lazy" decoding="async">

两条路都在设置 →「连接」里：**2.1 扫描局域网**连外部后端（适合 Docker / NAS 部署）；
**2.2 启用本机执行**让电视自己起本机网关（高配设备更稳，不依赖别的机器）。

### 方式一：本机执行（推荐，零依赖）

设置 →「本机执行」→「配置地址」→ 填入源包 `config.all.json` 的 URL，
**点「导入到本机」**（只填不点不会导入）→ 返回首页等待站点加载。要求：

- 配置地址必须电视能访问到（不要写 `127.0.0.1`）
- 源包要是**电视版**：导入后站点全红，多半拿到的是电脑版格式，换电视版，或在电脑上起后端后改用「方式二：连后端」
- 本机执行只收电视能直接跑的源；`.js` 源装了 Node 运行时后可本机跑（默认 Node，低内存可在「运行时模块」切 QuickJS），没装时走 QuickJS；CMS 直连站要连「后端」
- 首启会自动装内置兜底站——**看到站点不等于你的源包导入成功**，核对站点数

源包本身怎么准备见 [导入源包](/guide/source-pack)。

### 方式二：连后端（电视只当播放器）

对电视性能要求最低，源包只维护一份。先在局域网机器上起 [Docker 后端](/guide/web-docker)
或 PC 后端，设置 →「后端地址」→ 填 `http://<主机IP>:30011`（PC 默认 9979），
后端设了令牌就一起填。要点见 [局域网访问与令牌](/guide/web-docker#局域网访问与令牌)。

装好后的首页长这样（电视横屏，顶栏 + 分类胶囊 + 海报墙，焦点停在分类胶囊上）：

<img src="/screenshots/tv.png" alt="电视上的横屏首页：顶栏（直播 / 片库 / 收藏 / 历史 / AI / 设置）、分类胶囊与海报墙，焦点停在分类胶囊上" width="1400" height="788" loading="lazy" decoding="async">

### 手机 / 平板（触屏操作）

同一个 APK 直接装在安卓手机或平板上（Android 8.0+）就是一台触屏客户端：
首页、搜索、播放、弹幕与电视版一致，布局自动切竖屏，底部是「首页 / 直播 / AI / 设置 / 我的」导航。

<img src="/screenshots/android-phone.png" alt="安卓手机上的 TV 版：顶栏站点与搜索、分类胶囊、海报墙与底部导航" width="720" height="1520" loading="lazy" decoding="async">

触屏和遥控器不同（遥控器按键表见 [播放与弹幕 · 遥控器操作](/guide/playback#遥控器操作)）：

- 单击画面只呼出 / 收起控制栏
- 双击左 / 右 1/3 快退 / 快进 ±10 秒，双击中区暂停 / 继续
- 长按左 / 右 1/3 是 2× 快退 / 快进（只在播放中生效）
- 直播页用底栏的「频道 / 上一个 / 下一个」换台

播放页左上角有屏幕内的「返回」按钮，竖屏和普通横屏都显示（1.2.16 起恢复）；
大屏横屏电视上仍隐藏，用遥控器的「返回」。

::: details 扫码配置（不用在电视上敲遥控器）

手机扫码可以把**后端地址 + 配置地址**一次推给电视。入口在设置页「扫码填写」（弹层标题「手机扫码填写」）：

- 页面显示当前访问令牌，需要时手填
- 顶部先显示电视当前状态：版本、站点数、本机网关还是外部后端；两个地址框预填电视上的当前值
- 推送后地址会直接填进设置页的「后端地址 / 配置地址」输入框（没填的那项不动，不会清空电视上的值）
- 配置本身仍要在电视上点「读取 → 确认导入」才会生效，不用重启
- 同一页可以读电视端运行日志：按级别 / 模块 / 条数筛选，可勾「包含落盘文件」（重启前的也在），支持复制与导出 `.txt`
- 「导入进度」可回读切仓/导入的后端摘要（进行中会显示阶段与已用秒数）

:::

::: details 运行时模块（Node / Python 运行时 · 弹幕组件）

TV 的弹幕与脚本源走运行时模块（独立 APK：Node 跑在单独的 `:node` 进程，Python 跑在 Chaquopy 进程）。
设置 →「运行时模块」：先装 Node 运行时（自动识别架构），再装弹幕组件（模块没装时按钮是灰的）；
有 `.py` 源还要装 Python 运行时。
组件说明、版本线与清单校验见 [TV 运行时模块](/ecosystem/runtime-module)。

<img src="/screenshots/tv-runtime-modules.png" alt="TV 设置页「运行时」：Node 运行时（约 60MB，按 CPU 架构单独安装）、Python 运行时（约 20MB）与弹幕组件（约 10MB）三项，各自有检查更新 / 重启 / 卸载" width="1533" height="863" loading="lazy" decoding="async">

三个模块相互独立：Node 运行时给弹幕与 `.js` 源；Python 运行时给 `.py` 源；弹幕组件是业务载荷，
换载荷不用重装模块。下载时应用会按设备 ABI 自动匹配，装错架构会在安装阶段被拒。

装了 Node 运行时后，`.js` 源默认走 Node（与 PC 同一套 drpy，兼容 `import` / npm 包）；
设置里会出现「`.js` 引擎」选项，可切到 QuickJS 省内存（需要模块系统的源仍会自动用 Node）。
Node 没运行时不显示这个选项，`.js` 自动走 QuickJS。

:::

装不上 / 起不来、播不动 / 没声音：见 [常见问题 · TV 专项](/guide/faq#tv-专项)；
投影仪 32 位设备的资源限制见 [已知限制](/reference/limits)。

## 相关文档

- 升级 APK 与运行时模块：[升级与迁移](/guide/upgrade)
- 准备源包：[导入源包](/guide/source-pack)
- 弹幕组件细节：[TV 运行时模块](/ecosystem/runtime-module)
- 遥控器与播放操作：[播放与弹幕](/guide/playback)
