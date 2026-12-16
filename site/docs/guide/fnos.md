# 飞牛 fnOS

把 Web 版打成 fnOS 原生套件（fpk），在应用中心安装与升级，不用自己维护 compose。

> 不确定装哪个？先看 [快速开始 · 路线选择](/guide/quick-start#路线选择)。

## 从 1.3.x 升级到 1.4.0（fpk 包名变更）

> 飞牛要求 fpk 使用开发者签名，本版包名从 `meow` 改为 **`meowtv`**。

1. 应用中心**卸载旧版「猫窝 Meow」**——卸载时**保留数据**（不要清除数据）；
2. 安装 1.4.0 新包（应用中心或 FnDepot）；
3. 首次启动自动迁移旧数据：源配置、观看进度、片库定义、弹幕配置全部带过来，无需重新导入；
4. 确认正常后可清理旧残留；共享目录 `meow/library` 里的影片文件不受影响。

> 升级后入口不变：应用中心网关 `/app/meowtv/` 与直连 `:30010`（自动跳转）都指向新版。

## 装好它

### 方式一：应用中心手动安装（推荐）

最快，也是不折腾时的默认做法。按机器架构选一个（文件名里的版本随发布变化）：

<DownloadTable platform="fnos" />

<img src="/screenshots/fnos-release-assets.png" alt="Releases 页的飞牛资产：MeowTV_01_fnos_x86 与 MeowTV_01_fnos_arm 两个 fpk，按 NAS 架构选一个" width="3078" height="350" loading="lazy" decoding="async">

不确定架构时在 NAS 终端执行 `uname -m`：`x86_64` 下 x86 包，`aarch64` 下 arm 包；
应用中心也会在安装阶段直接拒绝错架构的包。

打开应用中心 → 左下角「手动安装」→ 选择存储空间 → 「从电脑上传」（文件已在 NAS 上就选「从 NAS 添加」）。

<img src="/screenshots/fnos-manual-install.png" alt="飞牛应用中心「手动安装」：选存储空间，从电脑上传 fpk" width="2316" height="1364" loading="lazy" decoding="async">

::: tip 装不上的两种情况
- **架构不对**：x86 机器装 arm 包会直接拒绝
- **版本低于已装版本**：应用中心不允许降级，先卸载再装

:::

安装向导里的端口是**数值范围校验**（1024–65535），填字符串或超范围会卡在下一步。

### 方式二：FnDepot 第三方商店（想统一管理多个应用源时用）

[FnDepot](https://github.com/EWEDLCM/FnDepot) 是飞牛的第三方应用商店，本身也是一个应用；
装好后可以同时挂多个应用源，Meow 是其中一个。

1. 先按 FnDepot 仓库的说明把 FnDepot 装好
2. 打开 FnDepot → 左侧「外部源管理」→ 右上「添加源」
3. 源名称随意（如「CHRPLUS 应用源」），源地址填 `https://github.com/upchr/FnDepot`
   （国内访问慢可用 Gitee 镜像 `https://gitee.com/upchr/FnDepot`，自动同步自 GitHub）
4. 保存后等列表里状态变成「成功」，到「应用仓库」搜「猫窝」→ 进详情 → 「下载」

<img src="/screenshots/fndepot-add-source.png" alt="FnDepot 的「外部源管理」：左侧进入，右上「添加源」，列表里能看到每个源的同步状态" width="1944" height="1326" loading="lazy" decoding="async">

<img src="/screenshots/fndepot-meow-source.png" alt="添加 Meow 商店源：名称随意，源地址填 CHRPLUS 应用源的仓库根地址" width="1940" height="1323" loading="lazy" decoding="async">

<img src="/screenshots/fndepot-install-meow.png" alt="FnDepot 里的猫窝详情：来源 CHRPLUS 应用源，按机器架构自动匹配安装包" width="1947" height="1322" loading="lazy" decoding="async">

源同步失败（状态显示「全部失败」）时，先确认 NAS 能访问 GitHub。注意 Meow 的包体也在
GitHub Release 上（1.2.27 之后的镜像不再带包），NAS 连不上 GitHub 时无法安装/更新。

## 装好之后

::: tip 接下来：导入源包
界面能打开只是有了「播放器」，站点（搜索 / 详情 / 播放地址）来自源包；导入后首页才有内容。
步骤见 [导入源包](/guide/source-pack)。
:::

- 服务由应用中心托管，开机自启；Node 22 由应用中心按依赖自动安装（fpk 本身不带），弹幕插件装完即用
- 从应用中心入口打开走网关子路径（不用记端口）；升级应用不会覆盖应用数据目录里的弹幕设置

**用浏览器打开**，两条入口任选：

| 入口 | 地址 | 说明 |
|---|---|---|
| 应用中心网关 | `http://<主机IP>:<面板端口>/app/meowtv/` | **必须先登录 fnOS**；未登录显示 `invalid token`，这是 fnOS 网关的统一行为，不是应用故障 |
| 直连 | `http://<主机IP>:30010` | 免登录，局域网直接可用（会 307 到 `/app/meowtv/`）；分享给不进 fnOS 面板的设备用它 |

面板端口按设备不同：NAS 主机是 **5666**，OECT 一体机是 **8666**。不想记端口就用直连地址。

> 旧版本的直连 30010 会**黑屏**（页面资源带 `/app/meowtv/` 前缀、直连路由却不认前缀，JS 全部 404），升级到最新版即可修复；暂时没升级就用应用中心网关入口。

装不上 / 起不来：见 [常见问题 · fnOS 专项](/guide/faq#fnos-专项)。

### 连接后端

后端就在这台 NAS 上，不需要另起一台：

- **PC / TV / 手机**：设置 →「连接」→「后端地址」填 `http://<NAS IP>:30010`；后端设了写操作令牌就一并填。
- **浏览器**：直接开上面的应用中心网关或直连地址。

客户端侧细节见 [PC 桌面端](/guide/pc) 与 [TV / 投影仪 / 手机](/guide/tv)。

## 相关文档

- 升级 fpk 与降级（卸载先）:[升级与迁移](/guide/upgrade)
- 导入源包：[导入源包](/guide/source-pack)
- 打包与验证流程：开发文档 [构建与发版](/dev/build-release)
- 应用内更新清单：开发文档 [插件系统 · 清单规则](/dev/plugin-system)
