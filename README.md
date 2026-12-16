<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="猫窝 Meow" />
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <a href="https://upchr.github.io/meow/">文档站</a>
  ·
  <a href="https://github.com/upchr/meow/releases/latest">下载</a>
  ·
  <a href="#交流群">交流群</a>
  ·
  <a href="docs/00-目录索引.md">技术文档</a>
</p>

# 猫窝 Meow

> **⚠️ AI 全链路开发声明**
> 本项目的代码、文档、测试与发版流程全程由 AI 驱动完成，作者精力有限无法逐版本验证！版本升级请自行斟酌风险：如遇问题可提issue反馈或降低版本处理。

跨端影视客户端：**手机、电脑、电视、NAS 同源同进度**，支持弹幕、直播、个人片库、应用内投屏与 DLNA 投屏等。

同一套 JVM 宿主 + 同一份 spider jar，同时服务浏览器、Windows｜macOS 桌面端、iOS 和 Android TV。后端负责加载第三方内容源、聚合搜索、弹幕聚合与代理播放；各端共用同一份 Vue 前端，功能、风格样式统一！

> 本项目不提供任何内容源，用户自行承担合规责任。影视内容、站点配置与弹幕数据均来自第三方，由用户自行导入；本项目只提供播放与加载能力。

<p align="center">
  <img src="site/docs/public/screenshots/preview-1.jpg" width="32%" alt="首页 · 继续观看与分类" />
  <img src="site/docs/public/screenshots/preview-4.jpg" width="32%" alt="播放 · 弹幕与选集" />
  <img src="site/docs/public/screenshots/preview-2.jpg" width="32%" alt="搜索 · 多源结果" />
</p>

```
浏览器 / PC / 电视 / 手机 / NAS ──→ 同一个 JVM 宿主 + 同一份 spider jar + 同一套配置语义
                │
                └─→ 各端共用同一份 Vue 前端（功能、风格统一）
```

---

## 能做什么

| 模块 | 能力 |
|---|---|
| 跨端同源 | 收藏、进度、历史、观看统计与偏好跨端同步；WebDAV 备份与恢复 |
| 浏览与搜索 | 首页推荐、分类、详情、聚合搜索、搜索历史、收藏与追剧更新 |
| 播放 | HLS/DASH、解析播放、自动/手动换线、续播、倍速、片头尾跳过、字幕、画中画、DLNA |
| 弹幕与直播 | 多源弹幕降级、屏蔽与密度控制、直播换台、坏台自动跳过、IPTV m3u/txt |
| 片库与缓存 | WebDAV / 本地 / SMB 片库、海报刮削、单集/整季离线缓存、断点续传 |
| 源与配置 | CatVod spider jar、drpy JS、苹果CMS、多仓索引、`/config.json` 导入；站点健康与停用 |
| 设置与 AI | 外观/网络/弹幕/播放/搜索/数据维护；AI 助手（规则 + 检索 + 模型层） |
| 多端形态 | Web 四容器；PC 插件化 + 内置 MCP；TV 端内网关 + 遥控导航 + 扫码配置，同一 APK 也可装手机/平板 |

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
| NAS / 服务器 / 浏览器 | 不下载：Docker 起后端，浏览器打开 `http://<主机>:30010` | [Web Docker](https://upchr.github.io/meow/guide/web-docker.html) |
| 飞牛 fnOS | `MeowTV_01_fnos_x86_*.fpk` / `MeowTV_01_fnos_arm_*.fpk` | [飞牛指南](https://upchr.github.io/meow/guide/fnos.html) |
| Windows | `MeowTV_04_win_setup_*.exe`（安装版）/ `MeowTV_04_win_portable_*.zip`（免安装） | [PC 指南](https://upchr.github.io/meow/guide/pc.html) |
| macOS | `MeowTV_05_macos_arm64_*.dmg`（Apple 芯片）/ `MeowTV_05_macos_x64_*.dmg`（Intel） | [macOS 指南](https://upchr.github.io/meow/guide/macos.html) |
| iPhone / iPad | `MeowTV_03_ios_*.ipa`（未签名，需自签） | [iPhone / iPad 指南](https://upchr.github.io/meow/guide/ios.html) |
| 安卓电视 / 投影仪 / 手机 | `MeowTV_02_tv_*.apk` | [TV 指南](https://upchr.github.io/meow/guide/tv.html) |

不确定装哪个：看[快速开始 · 路线选择](https://upchr.github.io/meow/guide/quick-start.html)。完整资产清单与校验见[下载与版本](https://upchr.github.io/meow/reference/downloads.html)。

> 启动后需要在设置页导入你自己的源配置；本项目不自带任何源。

更完整的构建、源包和部署说明见[文档站](https://upchr.github.io/meow/)。

---

## 源包

源包由用户自行准备，仓库不附带任何站点配置、spider jar 或第三方令牌。支持 CatVod / TVBox / Fongmi 系 spider jar、drpy `.js`、苹果CMS 直连、多仓索引和 `/config.json`。

现成的聚合源、源服务镜像、导入步骤与校验脚本见：

- [导入源包](https://upchr.github.io/meow/guide/source-pack.html)
- [源服务与生态](https://upchr.github.io/meow/ecosystem/source-service.html)
- [`deploy/source-pack/`](deploy/source-pack/README.md)

---

## 仓库结构

```
meow/
├── client/          前端 + 桌面壳 + TV 壳
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 壳
│   ├── apps/tv/        Android WebView 壳 + 端上 ExoPlayer + 本地 jar 执行
│   └── brand/          图标单一源（SVG）+ 生成脚本
├── server/          后端宿主、drpy 运行时、插件构建
├── site/            文档站（VitePress）
├── deploy/          Docker、compose、standalone 与发版脚本
└── data/            运行时数据挂载目录
```

`node_modules/`、`build/`、`data/` 等本地产物不入库。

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

使用问题、Bug 反馈可以扫码加入猫窝 MeowTV（QQ 群：93217947），也可以[点击链接加入群聊](https://qm.qq.com/q/jSIVeE6uAw)。（感觉好用的话，期待你的小星星⭐️。感谢～）：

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
