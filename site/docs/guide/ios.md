# iPhone / iPad

iPhone / iPad 现在有客户端了（IPA）。但官方只发布**未签名**的 `Meow-unsigned.ipa`：
要用自己的 Apple ID 签一次名才能装。不想签名就走 Safari 方案，功能一样，见方式二。

> 端内自带后端（JVM），**不需要**另起 Docker 或 PC 后端；装好导入源包就能用。

## 装它

### 方式一：自签侧载（推荐）

支持 URL 安装的侧载工具（LiveContainer / SideStore / Sideloadly 等）**直接填这条**：

```text
https://github.com/upchr/meow/releases/latest/download/Meow-unsigned.ipa
```

没法复制 URL 时，直接点 [下载 IPA](https://github.com/upchr/meow/releases/latest/download/Meow-unsigned.ipa)。

固定名始终指向最新版，不用换版本号。Releases 里同时有版本化的 `MeowTV_03_ios_<版本>.ipa`
（与固定名是同一个包）；固定名暂时取不到时，复制版本化那条的下载地址。想先下载再导入也行，文件在同一页。

<img src="/screenshots/ios-release-assets.png" alt="Releases 页：altstore-source.json 是侧载商店源；Meow-unsigned.ipa 是固定名、始终指向最新的未签名 IPA" width="3093" height="392" loading="lazy" decoding="async">

<img src="/screenshots/ios-release-versioned.png" alt="Releases 页的版本化 IPA：MeowTV_03_ios_<版本>.ipa，与固定名 Meow-unsigned.ipa 是同一个包" width="3051" height="564" loading="lazy" decoding="async">

**从源安装（SideStore / LiveContainer 推荐）**：不想每次手填 URL，就把下面这条源加到
SideStore 或 LiveContainer，之后在应用的「Browse / 源」里直接装、也能收到更新提示：

```text
https://github.com/upchr/meow/releases/latest/download/altstore-source.json
```

- 源里是**每个版本一条**记录：各带该版本自己的 IPA、版本号、更新说明（来自 CHANGELOG）。
  装新版本、回退旧版本都从同一条源里选，不用换地址。
- 测试包走独立通道：SideStore 设置 → **Beta Updates** 打开、轨道选 `nightly`，
  源里会多出 `x.y.z-nightly` 那条（固定链接，每次 CI 覆盖；不开 Beta 看不到）。
- SideStore：设置 → Sources → 加号 → 粘贴上面的源地址。
- LiveContainer：用带 SideStore 的版本（`LiveContainer+SideStore.ipa`），
  在 SideStore 里加同一个源，装好后从 LiveContainer 里启动。
- 上面那条取不到时（最新 Release 里暂时没有该资产），用镜像地址：
  `https://raw.githubusercontent.com/upchr/meow/updates/altstore-source.json`

<img src="/screenshots/ios-sideload-add-source.png" alt="侧载商店「添加源」：在手动添加里填入 Meow 的 altstore-source.json 地址，点「添加源」" width="1280" height="2781" class="mw-phone" loading="lazy" decoding="async">

<img src="/screenshots/ios-sideload-source-list.png" alt="侧载商店「源」页：猫窝 Meow 源下出现 1.5.3 的猫窝条目（com.meow.player.ios），右侧是「安装」" width="1280" height="2781" class="mw-phone" loading="lazy" decoding="async">

源不可用时退回上面的 IPA 直链，两种方式装的是同一个包。

1. 按 [LiveContainer / SideStore 侧载教程](https://livecontainer.github.io/zh-CN/docs/installation/lc_sidestore)
   装：一个免费 Apple ID 就够，签名 **7 天有效**，过期重签；付费开发者账号可到 1 年。
2. 首次打开若提示「未受信任的开发者」：设置 → 通用 → VPN 与设备管理 → 信任对应描述文件。

**手动装 IPA（不走源）**：已经下好文件时，在侧载商店的「App」页点右上角 `+`：

| 菜单项 | 填什么 |
|---|---|
| 通过 IPA 文件安装 | 选本地已下载的 `.ipa` 文件 |
| 通过链接安装 | `https://github.com/upchr/meow/releases/latest/download/Meow-unsigned.ipa`（固定名，始终最新） |

<img src="/screenshots/ios-sideload-apps.png" alt="侧载商店「App」页：右上角 + 号展开安装入口，下面列着已安装的应用" width="1280" height="2781" class="mw-phone" loading="lazy" decoding="async">

<img src="/screenshots/ios-sideload-install-menu.png" alt="安装入口展开后两项：通过 IPA 文件安装、通过链接安装" width="1266" height="349" loading="lazy" decoding="async">

::: tip 为什么没有直接能装的包
iOS 装 App 必须签名。项目没有付费开发者账号，也不上 App Store，
所以只能发未签名 IPA，由你自己签——这是平台限制，不是包坏了。
:::

### 方式二：Safari + 添加到主屏幕

不装 App 也能用：Safari 打开后端地址（`http://<后端 IP>:30010`），
「分享 → 添加到主屏幕」，以后从主屏图标进无地址栏全屏。
这种方式要另有一台机器跑后端（Docker / PC / 飞牛），见 [Web / Docker](/guide/web-docker)。

## 装好之后

::: tip 接下来：导入源包
装好只是有了「播放器」，站点（搜索 / 详情 / 播放地址）来自源包；导入后首页才有内容。
步骤见 [导入源包](/guide/source-pack)。
:::

IPA 是**独立端**：包内自带 Java 后端，源包在手机本机加载，断网也能搜（源站本身要联网）。
包内还带了 Node 运行时与弹幕聚合，与 TV 运行时模块同源。

1. 打开 App → 设置 →「搜索与源」→「配置地址」，填入源包地址 → 点「读取」→「确认导入」（和 PC 一样）。
2. 首页出现分类就说明导入成功。
3. 搜索/详情/播放走端内后端，不需要连别的设备。播放默认进端内 VLCKit 播放器
   （控制栏与弹幕仍是网页 UI），MKV / HEVC 不再依赖后端转码。

**加密源包**：1.5.12 起端内支持 AArch64 加固版（带 `.so` 的 Guard 壳包）解密，挂载与 PC 对齐；
纯 ARM32 壳包、guard 站点转发（companion 子进程）在 iOS 上仍不支持。

**排障**：设置 → 运行日志 → 右上角**诊断中心**，可看网络体检、一键排查结果与站点状态，
支持复制 / 导出诊断包；远程调试见下一节。

**iOS 壳默认使用端内后端**（`127.0.0.1:9978`），设置页的「后端地址」也可以改成同一
Wi-Fi 的 PC / NAS 后端（保存后壳会重建注入脚本并刷新；切回端内时自动对齐端内运行时）。
排障时可在「设置 → 维护 → 调试」临时打开远程调试，让同一 Wi-Fi 的 PC 带令牌直连网关；
App 切后台会被系统挂起。

平台边界（转码、格式、加密源、当后端等）见 [已知限制 · 在 iPhone 和 iPad 上](/reference/limits#在-iphone-和-ipad-上)。
装不上 / 起不来：见 [常见问题 · 安装与启动](/guide/faq#安装与启动)。

## 相关

- 导入源包：[导入源包](/guide/source-pack)
- 下载与版本：[下载与版本](/reference/downloads)
- 后续计划（含 iOS 改进项）：[应用计划](/reference/roadmap)
- 平台边界：[已知限制](/reference/limits)
- 技术契约（开发者）：[iOS 端接入](/dev/ios-integration)
