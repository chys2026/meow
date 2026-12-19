<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="猫窝 Meow" />
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <a href="https://github.com/upchr/meow/releases/latest"><img src="https://img.shields.io/github/v/release/upchr/meow?label=release" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/upchr/meow?label=license" alt="License" /></a>
  <img src="https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20iOS%20%7C%20Android%20%7C%20fnOS%20%7C%20Docker-2ea44f" alt="Platforms" />
  <a href="https://github.com/upchr/meow/stargazers"><img src="https://img.shields.io/github/stars/upchr/meow?label=stars" alt="Stars" /></a>
</p>

<p align="center">
  <a href="https://upchr.github.io/meow/">文档站</a>
  ·
  <a href="https://github.com/upchr/meow/releases/latest">下载</a>
  ·
  <a href="https://upchr.github.io/meow/reference/changelog.html">更新日志</a>
  ·
  <a href="https://upchr.github.io/meow/reference/contributing.html">参与贡献</a>
  ·
  <a href="#交流群">交流群</a>
  ·
  <a href="docs/00-目录索引.md">技术文档</a>
</p>

# 猫窝 Meow

> **AI 全链路开发声明**：代码、文档、测试与发版流程全程由 AI 驱动，作者精力有限无法逐版本人工验证；升级请自行斟酌风险，遇问题可提 issue 或降低版本处理。

**跨端影视客户端：手机、电脑、电视、NAS 同源同进度。** 支持弹幕、直播、个人片库、应用内投屏与 DLNA 投屏。

- 🎨 **同一份 UI**：浏览器、Windows / macOS、iOS、Android TV 共用一套 Vue 前端，界面、交互与设置一致。
- ⚙️ **同一套功能**：播放、弹幕、直播、片库缓存、AI 助手各端同步迭代，不分叉。
- 🔌 **同一份源能力**：同一套 spider jar 与配置语义，同一份源包各端都能加载。

> 本项目不提供任何内容源；影视内容、站点配置与弹幕数据由用户自行导入。

<p align="center">
  <img src="docs/screenshots/readme-home.jpg" width="32%" alt="首页 · 继续观看与分类" />
  <img src="docs/screenshots/readme-player.jpg" width="32%" alt="播放 · 弹幕与选集" />
  <img src="docs/screenshots/readme-search.jpg" width="32%" alt="搜索 · 多源结果" />
</p>

---

## 能做什么

1. 🔍 **找片：一次搜遍多个源** —— 首页推荐、分类分页与详情；跨源聚合搜索带结果缓存、失效源自动跳过，搜索历史、收藏与追更都记着。
2. ▶️ **播放：点开就播，卡了自动换线** —— HLS / DASH 与解析源；续播、0.5–3x 倍速、片头尾与中插跳过、选集连播、字幕（SRT / ASS / 内嵌）、画中画、DLNA 投屏。
3. 💬 **弹幕：多源兜底，样式随你调** —— 聚合弹幕自动降级，找不到可手动搜；屏蔽词、密度、透明度、字号、速度可调，本地缓存。
4. 📺 **直播：坏台自动跳，线路左右换** —— 站点聚合直播 + IPTV m3u/txt；换台、坏台自动跳过、左右切线路。
5. 🗂️ **片库与离线：自己的片，离线也能看** —— WebDAV / 本地 / SMB 片库，海报刮削、按需转码；单集或整季缓存，断点续传、离线优先。
6. 🔄 **跨端同源：手机看一半，电视接着看** —— 收藏、进度、历史、观看统计与偏好各端同步；WebDAV 快照备份与恢复。
7. 🤖 **AI 助手：会找片，也会排错** —— 直接查搜索、片源健康、播放地址、日志与缓存，给出能照做的结论；不接模型也能本地判断，接上模型更灵活。
8. 🧩 **各端形态：一套前端，到哪都一样** —— Web（Docker 四容器）、Windows / macOS 桌面（插件化 + 内置 MCP + 应用内更新）、iPhone / iPad、安卓 TV / 投影仪（端内网关 + 遥控导航 + 扫码配置；同一 APK 也能装手机 / 平板）、飞牛 fnOS。

已知限制：

- **源站时效**：不少源的播放地址绑定客户端 IP，几分钟后过期。
- **线路存活**：上游源经常整条失效，需要手动换线。
- **type 0 源**：需要浏览器解析，后端没有 WebView，Web 端不支持。
- **多画质**：只在播放失败页提供「换个画质」，没有常驻选择器。
- **部分投影仪**：Android 9 / armeabi-v7a 设备上聚合搜索可能崩溃，尚未修复。

---

## 下载安装

所有安装包都在 [GitHub Releases · 最新版](https://github.com/upchr/meow/releases/latest)（`latest` 始终指向最新一版），按设备选：

| 设备 | 装什么 | 怎么装 |
|---|---|---|
| 飞牛 fnOS | `MeowTV_01_fnos_x86_*.fpk` / `MeowTV_01_fnos_arm_*.fpk` | [飞牛指南](https://upchr.github.io/meow/guide/fnos.html) |
| 安卓电视 / 投影仪 / 手机 | `MeowTV_02_tv_*.apk` | [TV 指南](https://upchr.github.io/meow/guide/tv.html) |
| iPhone / iPad | `MeowTV_03_ios_*.ipa`（未签名，需自签） | [iPhone / iPad 指南](https://upchr.github.io/meow/guide/ios.html) |
| Windows | `MeowTV_04_win_setup_*.exe`（安装版）/ `MeowTV_04_win_portable_*.zip`（免安装） | [PC 指南](https://upchr.github.io/meow/guide/pc.html) |
| macOS | `MeowTV_05_macos_arm64_*.dmg`（Apple 芯片）/ `MeowTV_05_macos_x64_*.dmg`（Intel） | [macOS 指南](https://upchr.github.io/meow/guide/macos.html) |
| NAS / 服务器 / 浏览器 | 不下载：Docker 起后端，浏览器打开 `http://<主机>:30010` | [Web Docker](https://upchr.github.io/meow/guide/web-docker.html) |

不确定装哪个：看[快速开始 · 路线选择](https://upchr.github.io/meow/guide/quick-start.html)。完整资产清单与校验见[下载与版本](https://upchr.github.io/meow/reference/downloads.html)。

> 启动后需要在设置页导入你自己的源配置；本项目不自带任何源。

更完整的构建、源包和部署说明见[文档站](https://upchr.github.io/meow/)。

---

## 源生态与源包

猫窝不内置任何内容源；站点配置、爬虫包与令牌均由用户自行准备、导入和更新。当前支持的源生态与上游格式如下（上游仅表示格式/协议来源，不代表项目内置或背书其内容）：

| 源生态 | 站点形态 / 配置 | 支持说明 | 上游 |
|---|---|---|---|
| 🔌 CatVod / TVBox / Fongmi 爬虫包 | `csp_XXX`；`config.json` / `config.all.json` + `spider` jar | 支持 dex / class、站点级扩展 jar、加固 Guard 壳与 `spiderJvm` 兼容字段 | [Fongmi/TV](https://github.com/Fongmi/TV)、[FongMi/CatVodSpider](https://github.com/FongMi/CatVodSpider) |
| 🧩 drpy 规则源 | `api` 为 `.js` / `.mjs` 或 `js:` / `node:` 开头 | drpy Node 运行时执行（TV / iOS 端内运行时，PC / Docker 插件） | [hjdhnx/dr_py](https://github.com/hjdhnx/dr_py) |
| 🐍 Python 脚本源 | `api` 为 `.py` 或 `py:` 开头 | pyrt（CPython）执行；TV 装「Python 运行时」模块，iOS 端内自带，PC / Docker / 飞牛自带 pyrt | — |
| 🎡 Park 源 | `park:<key>`，顶层 `parkSources` | drpy 内置 Park 引擎，标准 DOM 插件；`index.json` + 逐文件下载 | [twobirdsfly/Hentai-Park](https://github.com/twobirdsfly/Hentai-Park) |
| 🧬 HGhubX 源包 | `hgx:<id>`，顶层 `hgxSources` | drpy 内置 HGhubX v1 引擎，整包 JSON（manifest + code） | [zxsos/HGhubX](https://github.com/zxsos/HGhubX) |
| ⚡ HPP 插件源 | `hpp:<id>`，顶层 `hppSources` | drpy 内置 HPP 1.0 引擎，单文件 ES 模块，支持 manifest / 插件目录 | [Minireel/HGhub](https://github.com/Minireel/HGhub)（HGhub Plugin Protocol） |
| 🐱 猫源整包配置 | `index.js.md5` 入口（同目录 `index.js` / `index.config.js` + 远程真身 bundle） | drpy 内置猫源引擎，Node Worker 隔离执行；导入后展开为标准站点，支持首页 / 分类 / 搜索 / 详情 / 播放 / 多清晰度；电脑 / 电视 / 手机 / 飞牛 / Docker / iOS 全端适配（需 Node 运行时） | [qfw66/xiugou-tv](https://github.com/qfw66/xiugou-tv)（`.js.md5` 入口形态） |
| 🍎 苹果CMS 直连 | `type: 1`，`api` 指向 CMS 接口（`/api.php/provide/vod`） | 后端按 `ac=list/detail` 直拉，不需要爬虫包 | [magicblack/maccms10](https://github.com/magicblack/maccms10) |
| 📦 多仓索引与源服务 | `{"urls":[...]}`；静态目录源服务 | 读取时探测各仓、选一个导入；可发布 `config.all.json` + 爬虫包 + `park-sources/` / `hgx-sources/` / `hpp-sources/`；`config.json` 支持图片包 / Base64 伪装 | [Fongmi/TV](https://github.com/Fongmi/TV) 的 `parseDepot` 语义 |
| 📺 直播源 | IPTV m3u / txt、站点聚合直播 | 设置页统一维护、刷新和排序 | — |

导入入口：`设置 →「搜索与源」` 填配置地址 → 读取 → 确认导入；TV 本机执行先在 `设置 →「本机执行」` 启动本机网关或使用折叠的快捷导入。猫源直接把 `.js.md5` 入口填在配置地址即可，不需要源服务；不要填 `index.js`（那是引导脚本）。

更多文档：[导入源包](https://upchr.github.io/meow/guide/source-pack.html) · [源包与配置格式](https://upchr.github.io/meow/ecosystem/source-format.html) · [源服务镜像](https://upchr.github.io/meow/ecosystem/source-service.html) · [`deploy/source-pack/`](deploy/source-pack/README.md)

---

## 仓库结构

```
meow/
├── client/          前端 + 各端壳
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 壳（Windows / macOS）
│   ├── apps/tv/        Android WebView 壳 + 端上 ExoPlayer + 本地 jar 执行
│   ├── apps/ios/       iOS 壳（端内 OpenJDK + 同一份前端）
│   ├── apps/fnos/      飞牛 fnOS 套件（meowd + fpk 打包）
│   └── brand/          图标单一源（SVG）+ 生成脚本
├── server/          后端宿主、源运行时、插件构建
│   ├── host/           ApiServer.java + routes + android.* stub
│   ├── drpy/           drpy 外挂 Node 运行时
│   ├── pyrt/           Python 源运行时
│   └── qqbot/          QQ 群答疑 bot（独立部署）
├── site/            文档站（VitePress）
├── deploy/          Docker、compose、standalone 与发版脚本
└── data/            运行时数据挂载目录
```

`node_modules/`、`build/`、`data/` 等本地产物不入库。

<details>
<summary><strong>本地开发与构建</strong>（点击展开）</summary>

```bash
# 后端：编译并启动到 127.0.0.1:9979
cd server/host && ./build.bat && ./start-api.bat

# 前端：Vite 默认把 /api 代理到 127.0.0.1:9979
cd client && pnpm install && pnpm dev
```

完整架构、构建与部署说明见[开发文档](https://upchr.github.io/meow/dev/)。

</details>

---

## 致谢与上游

本项目站在这些开源项目的肩膀上。按使用方式分三类，各自的许可与署名归原作者所有。

### A. 代码派生 / 嵌入组件

以下项目的代码或其产物直接进入本项目（部分受 Copyleft 约束，衍生分发时须遵守其许可）：

| 项目 | 用途 | 许可 |
|---|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | `com/github/catvod/` 派生源码与 QuickJS wrapper，TV 端契约（`/config.json` 九字段、`spider;md5` 语义） | GPL-3.0 |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | 弹幕聚合协议与二进制载荷、两段式取弹幕 | AGPL-3.0 |
| [FongMi/CatVodSpider](https://github.com/FongMi/CatVodSpider) | spider jar 的 class 结构与 `Class.forName` 动态加载模型参考 | — |
| [pxb1988/dex2jar](https://github.com/pxb1988/dex2jar) | dex→class 转换，用于 JVM 加载外部源包（`Dex2Jvm` 与插件内 tools） | Apache-2.0 |

<details>
<summary><strong>B. 随包分发的第三方运行时</strong>（点击展开）</summary>

以下运行时的二进制件随各端安装包分发（来自上游 Release 或按上游脚本构建），本项目不修改其授权条款：

| 项目 | 用途 | 许可 |
|---|---|---|
| [Oct4Pie/lib-openjdk-9-ios](https://github.com/Oct4Pie/lib-openjdk-9-ios) | iOS 端 JVM（OpenJDK 9 Zero 静态库），fork 自 openjdk/mobile | GPLv2+CPE |
| [openjdk/mobile](https://github.com/openjdk/mobile) | 上述 JVM 的上游源 | 双重许可 |
| [nodejs-mobile/nodejs-mobile](https://github.com/nodejs-mobile/nodejs-mobile) | TV `:node` 进程与 iOS drpy / 弹幕运行时 | MIT |
| [beeware/Python-Apple-support](https://github.com/beeware/Python-Apple-support) | iOS / TV 端 CPython 预编译件（`.py` 扩展源） | PSF |
| [videolan/vlc](https://github.com/videolan/vlc) | iOS 原生播放器 MobileVLCKit | LGPL |

> 各端随包运行时的完整许可与声明见 `client/apps/ios/THIRD-PARTY-NOTICES.md`。

</details>

<details>
<summary><strong>C. 只读参考</strong>（点击展开）</summary>

以下项目只作协议、契约与交互参考，不作为运行时依赖，公开库不包含其源码：

| 项目 | 参考了什么 |
|---|---|
| [xyoye/DanDanPlayForAndroid](https://github.com/xyoye/DanDanPlayForAndroid) | 弹幕轨道调度与密度控制 |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | 选线规则与季数感知过滤思路 |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | 用户态存储接口化思路 |
| [orion-lib/OrionTV](https://github.com/orion-lib/OrionTV) | TV 返回键三层语义、长按连发、控制条显隐 |
| [l429609201/misaka_danmu_server](https://github.com/l429609201/misaka_danmu_server) | 弹幕服务协议差异对比 |
| [motao123/webtv](https://github.com/motao123/webtv) | Android 客户端源管理、直播、drpy 支持机制对照 |
| [qfw66/xiugou-tv](https://github.com/qfw66/xiugou-tv) | 猫源 `.js.md5` 整包配置入口形态与播放 / 配置协议参考 |
| [Nwflower/Reims-Go](https://github.com/Nwflower/Reims-Go) | macOS 虚拟构建机方案 |
| [XingYunStar/NapCatQQ](https://github.com/XingYunStar/NapCatQQ) | QQ 群答疑 bot 方案（bot 独立部署，不入库） |

> 感谢以上所有项目，以及众多提供参考但未逐一标注的开源工作。

</details>

---

## 许可

本项目采用 [GNU General Public License v3.0](LICENSE)（GPL-3.0-only）开源：

- 可以自由使用、修改、分发，也可以商用。
- 分发时必须提供对应源码、保留版权与许可声明，并以相同许可授权衍生作品。
- 「猫窝 / Meow」名称与图标不随 GPL 授权，修改版本请使用不同名称与图标。
- 本项目不提供任何内容源，用户自行承担合规责任。

---

## 交流群

使用问题、Bug 反馈欢迎进群：猫窝 MeowTV（QQ 群 93217947），也可以[点击链接加入群聊](https://qm.qq.com/q/jSIVeE6uAw)。觉得好用的话，欢迎点个 Star ⭐

<p align="center">
  <img src="docs/qq-group.png" width="300" alt="猫窝 MeowTV QQ 群二维码（群号 93217947）" />
</p>

---

## ⭐ Star 趋势

<p align="center">
  <a href="https://star-history.com/#upchr/meow&Date">
    <img src="https://api.star-history.com/svg?repos=upchr/meow&type=Date" alt="Star History Chart" width="760">
  </a>
</p>
