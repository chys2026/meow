"""问题意图路由：把高频、答案确定的问法直接对到站点文档上。

设计目标（2026-12-16）：
  · 站点文档就是客服手册。高频简单问题（怎么安装、怎么导入源、451 拦截…）
    有确定答案时直接给文档里的结论 + 链接，不赌 BM25/模型；
  · 其余问题由 `docs` 给出「应该读哪几篇文档」的锚点，检索时强制带上，
    模型可用时基于它们增强补充，模型不可用时也只从它们里挑片段降级。

匹配只看用户问题文本；`direct=True` 且命中的意图不调模型。
"""

from __future__ import annotations

import re
from dataclasses import dataclass


@dataclass(frozen=True)
class Intent:
    name: str
    pattern: re.Pattern
    answer: str = ""              # 支持 {doc:相对路径} 占位符，渲染成文档链接
    docs: tuple[str, ...] = ()    # 强制带进检索上下文的站点文档（相对 site/docs）
    direct: bool = False          # True = 直接回答，不调模型


# 故障类问法不抢“怎么安装/怎么导入”的直答，留给检索/模型或专门意图。
_NOT_FAULT = r"(?!.*(失败|报错|不了|不上|没反应|空白|黑屏|损坏|闪退|为0|没有站点|全是红|没了))"


def _p(pattern: str, guard: bool = False) -> re.Pattern:
    """编译意图正则；guard=True 时整条分支都要通过“非故障”检查。"""
    if guard:
        pattern = "(?:" + pattern + ")" + _NOT_FAULT
    return re.compile(pattern, re.I)

INTENTS: tuple[Intent, ...] = (
    Intent(
        name="play_blocked_451",
        pattern=_p(r"X-Meow-Block|ssrf_blocked|本机代理拦截|安全策略.{0,10}(拦截|拒绝)|"
            r"(代理|策略).{0,6}拦截.{0,6}(地址|播放|源)"),
        answer=(
            "这不是源站拒绝，也不是解码问题：请求被本机流代理的安全策略拦了"
            "（HTTP 451，响应头 X-Meow-Block: ssrf 或 redirect）。\n"
            "常见原因：源给出的播放地址是回环/内网地址（127.0.0.1、192.168.x、10.x、169.254.x 等），"
            "或者清单地址 30x 跳转到了内网地址。\n\n"
            "处理：\n"
            "1. 先换一个源或换线路（多数是该源解析出的地址不可用）\n"
            "2. 设置 → 运行日志 → 诊断中心，看链路和日志\n"
            "3. 找管理员反馈时带上这条报错和源名\n\n"
            "说明：{doc:reference/diagnostics.md}"
        ),
        docs=("reference/diagnostics.md", "dev/network-egress.md"),
        direct=True,
    ),
    Intent(
        name="install_ios",
        pattern=_p(r"(ios|iphone|ipad|苹果手机|苹果平板).{0,12}(怎么装|怎么安装|如何安装|安装|下载)"
           , guard=True),
        answer=(
            "iPhone / iPad 装 iOS 客户端（IPA 自签）：\n"
            "步骤见：{doc:guide/ios.md}\n"
            "下载页：{doc:reference/downloads.md}\n"
            "装不上/签名失败/打开黑屏看常见问题：{doc:guide/faq.md}"
        ),
        docs=("guide/ios.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="install_macos",
        pattern=_p(r"(macos|macbook|苹果电脑|\bmac\b).{0,12}(怎么装|怎么安装|如何安装|安装|下载)"
           , guard=True),
        answer=(
            "Mac 装 macOS 桌面端：\n"
            "步骤见：{doc:guide/macos.md}\n"
            "下载页：{doc:reference/downloads.md}\n"
            "提示已损坏/打不开看常见问题：{doc:guide/faq.md}"
        ),
        docs=("guide/macos.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="install_windows",
        pattern=_p(r"(windows|\bwin\b|\bpc\b|桌面端|电脑).{0,12}(怎么装|怎么安装|如何安装|安装|下载)"
           , guard=True),
        answer=(
            "Windows 电脑装桌面端（安装版 exe 或免安装便携版 zip）：\n"
            "步骤见：{doc:guide/pc.md}\n"
            "下载页：{doc:reference/downloads.md}\n"
            "装完连不上后端看常见问题：{doc:guide/faq.md}"
        ),
        docs=("guide/pc.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="install_tv_android",
        pattern=_p(r"(安卓|android|apk|电视|投影|\btv\b).{0,12}(怎么装|怎么安装|如何安装|安装|下载)"
           , guard=True),
        answer=(
            "安卓手机 / 电视 / 投影装 TV 客户端：\n"
            "步骤见：{doc:guide/tv.md}\n"
            "下载页：{doc:reference/downloads.md}\n"
            "遥控器焦点/返回键看常见问题：{doc:guide/faq.md}"
        ),
        docs=("guide/tv.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="install_docker",
        pattern=_p(r"(docker|nas|服务器|群晖|绿联|极空间).{0,12}(怎么装|怎么安装|如何安装|怎么部署|部署|安装)"
           , guard=True),
        answer=(
            "NAS / 服务器走 Web / Docker 部署，数据落在 ./data：\n"
            "编排、端口与反代见：{doc:guide/web-docker.md}\n"
            "快速开始（含各平台路线）：{doc:guide/quick-start.md}"
        ),
        docs=("guide/web-docker.md", "guide/quick-start.md"),
        direct=True,
    ),
    Intent(
        name="install_fnos",
        pattern=_p(r"(飞牛|fnos).{0,12}(怎么装|怎么安装|如何安装|安装|部署)", guard=True),
        answer=(
            "飞牛 fnOS 在应用中心手动安装 fpk（x86 / arm 按 NAS 架构选），也可用 FnDepot：\n"
            "步骤见：{doc:guide/fnos.md}\n"
            "下载页：{doc:reference/downloads.md}"
        ),
        docs=("guide/fnos.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="install_generic",
        pattern=_p(r"怎么安装|如何安装|安装教程|安装应用|怎么装|咋装|怎么装猫窝|怎么装应用|怎么装这个|"
            r"装哪个版本|装哪个包|装什么版本|安装步骤|怎么下载安装", guard=True),
        answer=(
            "按你的设备选一条路装（不用重复装多个客户端）：\n"
            "1. 有 NAS / 服务器 / 常开电脑：Web / Docker 部署，浏览器开 30010\n"
            "2. 飞牛 fnOS：应用中心装套件\n"
            "3. 只有 Windows：装 Windows 桌面端；只有 Mac：装 macOS 桌面端\n"
            "4. 安卓手机 / 电视 / 投影：装 TV 客户端；iPhone / iPad：装 iOS 客户端\n\n"
            "各端安装步骤：{doc:guide/quick-start.md}\n"
            "下载页：{doc:reference/downloads.md}\n"
            "装好后在「设置 → 搜索与源」导入源包：{doc:guide/source-pack.md}"
        ),
        docs=("guide/quick-start.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="import_source",
        pattern=_p(r"怎么导入源|如何导入源|怎么导入.{0,4}源包|怎么导入配置|导入源包|怎么加源|"
            r"怎么添加源|怎么换源|怎么配置源|源包怎么导入|源怎么用"
           , guard=True),
        answer=(
            "所有端入口相同：设置 →「搜索与源」→ 填配置地址 → 点「读取」→ "
            "选切换/并入 → 点「确认导入」。\n"
            "现成聚合源（多仓索引）：https://upchr.github.io/meow-sources-hub/vod\n"
            "打开后挑一个仓点「切到这个仓」再导入，同一时刻只有一个仓生效；"
            "Pages 打不开用 raw：https://raw.githubusercontent.com/upchr/meow-sources-hub/main/docs/vod-raw\n\n"
            "完整步骤和导入后自检：{doc:guide/source-pack.md}"
        ),
        docs=("guide/source-pack.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="cast_dlna",
        pattern=_p(r"投屏|dlna|投到电视|投到投影|投到屏幕|多屏互动"),
        answer=(
            "投屏入口：播放页「更多 → 投屏到电视」，会搜索同一局域网里的 DLNA 设备（最多约 3 秒），"
            "只有这一集有可直接播放的地址时才出现。\n"
            "连上后本机自动暂停，电视开始播；地址会经本机后端转一道，电视不用直连源站。\n"
            "找不到设备：先确认电视和这台设备在同一个局域网，并且电视开了投屏 / DLNA。\n\n"
            "说明：{doc:guide/playback.md}"
        ),
        docs=("guide/playback.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="danmaku_style",
        pattern=_p(r"弹幕.{0,10}(太多|太吵|太密|刷屏|屏蔽|过滤|密度|透明度|字号|滚动|显示区域|样式|"
            r"设置|怎么调|调一下|怎么关|关闭|开关)|屏蔽词|屏蔽.{0,4}弹幕|清屏"),
        answer=(
            "弹幕太多太吵：播放页「更多 → 弹幕设置」调密度（稀疏 / 标准 / 密集，"
            "对应 18/12/9 秒滚动和 55%/70%/85% 区域），也能调透明度、字号、滚动时长和显示区域。\n"
            "屏蔽词：设置 →「弹幕」，逗号或换行分隔；底栏「弹」是弹幕总开关。\n"
            "纯符号和 1.5 秒内重复刷屏的弹幕会自动过滤；"
            "手动改过滚动时长或显示区域后，密度会显示为「自定义」。\n\n"
            "说明：{doc:guide/playback.md}"
        ),
        docs=("guide/playback.md",),
        direct=True,
    ),
    Intent(
        name="subtitle",
        pattern=_p(r"字幕"),
        answer=(
            "片源带外挂字幕时会自动显示第一份能用的，SRT / ASS 可直接显示。\n"
            "有字幕轨时，播放页「更多 → 字幕」循环切换：关 → 第 1 条 → 第 2 条 → 关，按钮上会显示当前状态。\n"
            "字幕只来自片源，不能在本机选字幕文件；片源没给就没有字幕入口。"
            "字幕不显示先确认片源本身是否带字幕。\n\n"
            "说明：{doc:guide/playback.md}"
        ),
        docs=("guide/playback.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="library_add",
        pattern=_p(r"(片库|媒体库).{0,10}(怎么添加|怎么加|添加|怎么挂载|挂载|怎么用|怎么配|怎么设置)|"
            r"添加片库|新建片库|(webdav|smb|alist|服务器目录|本地目录).{0,10}(片库|挂载|怎么添加|怎么用|怎么配)"),
        answer=(
            "入口：顶部「片库」→ 右上「添加片库」。\n"
            "类型选 WebDAV、SMB 或本地目录 / 服务器目录（Alist 也走 WebDAV，填 http://主机:5244/dav）；"
            "群晖 WebDAV 地址要带 /dav，Nextcloud 带 /remote.php/dav/files/用户名，"
            "SMB 地址写到共享名，如 smb://192.168.1.19/视频。\n"
            "填好名称、地址、根路径、账号密码（SMB 必要时填域）→ 先「测试连接」→ 保存；"
            "SMB / WebDAV 可「浏览目录…」直接选中。飞牛远程挂载选「服务器目录」，不用再填 WebDAV / SMB 账号。\n\n"
            "详见：{doc:guide/library.md}"
        ),
        docs=("guide/library.md",),
        direct=True,
    ),
    Intent(
        name="webdav_sync",
        pattern=_p(r"webdav.{0,12}(备份|同步|还原|恢复|多端|换机|不是备份|怎么用|怎么配|设置)|"
            r"(备份|同步|还原|恢复|多端|换机).{0,8}webdav|用\s*webdav"),
        answer=(
            "设置 →「WebDAV」是快照式同步，不是增量备份：同步观看历史、搜索历史、偏好与片库配置，"
            "快照里随带一份收藏（收藏变更不单独触发快照）；多端同时改会互相覆盖，片库文件与离线缓存不同步。\n"
            "「还原到某个时间点」只还原偏好与辅助数据；「导入备份」是全量还原，会用备份里的收藏覆盖本地。\n"
            "同步失败不报错也不阻塞播放；重要数据请再额外留一份本地备份。\n\n"
            "步骤见：{doc:guide/backup.md}"
        ),
        docs=("guide/backup.md",),
        direct=True,
    ),
    Intent(
        name="sync_collect",
        pattern=_p(r"(收藏|观看进度|播放进度|观看记录|播放记录|观看历史|播放历史|历史记录).{0,10}"
            r"(同步|跨端|多端|不同步|不共享|丢失|没了|怎么迁|迁移|备份|存在哪|在哪存)|"
            r"(同步|跨端|多端).{0,6}(收藏|观看进度|播放进度|观看记录|播放记录)"),
        answer=(
            "收藏和观看进度以各端本机 localStorage 为权威，后端 data/ 里的 state-favorites.json / "
            "state-progress.json 只是跨端同步副本：连同一个后端时多端能同步；"
            "换了后端或清掉本机 localStorage 不会同步回来，也不可恢复。\n"
            "不要只靠 WebDAV 或后端 data/，重要数据请额外留一份本地备份。\n\n"
            "详见：{doc:guide/backup.md}"
        ),
        docs=("guide/backup.md",),
        direct=True,
    ),
    Intent(
        name="offline_cache",
        pattern=_p(r"离线(观看|缓存|下载|播放|看|模式)?|下载到本机|下载整季|缓存整季|"
            r"缓存.{0,6}(一集|整季|整部|到本地|到本机|怎么用|怎么下)|怎么缓存|"
            r"断网.{0,6}(看|播|观看)|没有网.{0,6}(看|播)|我的缓存"),
        answer=(
            "入口：播放页「更多 → 下载到本机」（单集）或「下载整季」，详情页「缓存整季」（整季）；"
            "缓存在后端数据目录，后台任务可退出页面，进度看顶部「片库 → 我的缓存」。\n"
            "完整下完的集开播直接走本地（显示「离线播放（本机缓存）」）；"
            "断网/失败在「未下完」点「继续下载」，从缺失分片续传。\n"
            "注意：Web 部署缓存在服务器上，手机断网访问不到；要真离线用 PC 端（后端在本机）"
            "或电视端卡片详情「存到U盘」。片库里的文件不走这套缓存。\n"
            "配额/清理：设置 →「存储」→「缓存配额 / 超限时 / 缓存位置」。\n\n"
            "详见：{doc:guide/library.md}"
        ),
        docs=("guide/library.md",),
        direct=True,
    ),
    Intent(
        name="tv_remote",
        pattern=_p(r"(遥控器|遥控).{0,10}(焦点|移不到|移不动|移不过去|输入框)|"
            r"(焦点|输入框).{0,6}(移不到|移不动|进不去|选不中)|"
            r"遥控器.{0,6}(怎么用|怎么操作|按键|返回键|怎么返回)|"
            r"返回键.{0,6}(怎么用|在哪|作用)|电视.{0,6}(遥控器|焦点)"),
        answer=(
            "遥控器操作（电视 / 投影）：方向键移动焦点，OK 进入；播放页 OK 暂停 / 继续，"
            "按「下」唤出控制栏，按「上」静音，左 / 右快退快进，返回键逐层退出；直播页上 / 下换台。\n"
            "遥控器移不到地址输入框：改用设置页「扫码填写」，手机扫码推送配置；"
            "或先切到后端模式，在手机 / 电脑上完成配置。\n\n"
            "按键表：{doc:guide/playback.md}\n"
            "TV 配置与扫码：{doc:guide/tv.md}"
        ),
        docs=("guide/tv.md", "guide/playback.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="uninstall",
        pattern=_p(r"(怎么|如何|怎样).{0,3}卸载|卸载.{0,6}(应用|猫窝|软件|数据|干净|教程|步骤)|"
            r"彻底.{0,4}(清理|删除|卸载)|卸载后"),
        answer=(
            "卸载本身不会删数据，要清干净得手动删目录：\n"
            "· Web / Docker：docker compose down（不要加 -v），数据在编排文件旁 ./data 或仓库根 data/，删掉才干净\n"
            "· PC：系统「已安装的应用」卸载；%APPDATA%\\com.meow.player 默认保留，彻底清手动删\n"
            "· TV：系统里卸载，应用私有目录随卸载清空，重装要重新导入源包\n"
            "· 飞牛 fnOS：应用中心卸载，向导默认保留数据，要清空需显式选「删除数据」\n\n"
            "详见：{doc:guide/upgrade.md}"
        ),
        docs=("guide/upgrade.md",),
        direct=True,
    ),
    Intent(
        name="upgrade_fnos",
        pattern=_p(r"(飞牛|fnos).{0,12}(怎么|如何|怎样|在哪)?.{0,4}(升级|更新)", guard=True),
        answer=(
            "飞牛 fnOS 升级：应用弹框 / 应用中心升级 / 应用内「设置 → 更新」；"
            "更新中心统一管壳、Node / Python 运行时与 fnOS 应用。\n"
            "从 1.3.x 升到 1.4.0 注意 fpk 包名从 meow 改为 meowtv，"
            "升级后入口不变（应用中心网关 /app/meowtv/ 或直连 :30010）；NAS 连不上 GitHub 时无法更新。\n"
            "升级前先备份数据目录。\n\n"
            "fnOS 安装与升级：{doc:guide/fnos.md}\n"
            "各端升级与数据保留：{doc:guide/upgrade.md}"
        ),
        docs=("guide/fnos.md", "guide/upgrade.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="upgrade_howto",
        pattern=_p(r"(怎么|如何|怎样).{0,4}(升级|更新)|(升级|更新).{0,2}(步骤|方法|教程|怎么弄|在哪)|"
            r"更新中心|检查更新|(升级|更新)到最新|怎么更到最新|在线更新", guard=True),
        answer=(
            "升级前先记下当前版本并备份数据目录；各端升级方式：\n"
            "· Web / Docker：cd deploy/docker && docker compose pull && docker compose up -d"
            "（data/ 不覆盖；.env 钉了 MEOW_VERSION 要先改成新 tag）\n"
            "· PC：设置 →「更新」→ 检查并安装；插件列表里逐个升级\n"
            "· TV：装新 MeowTV_02_tv_<版本>.apk 覆盖安装（同签名保留数据）；运行时在 设置 →「运行时」单独更新\n"
            "· 飞牛 fnOS：应用弹框 / 应用中心升级 / 应用内 设置 →「更新」\n"
            "设置 →「更新」里的更新中心统一管壳、Node / Python 运行时与 fnOS 应用。\n\n"
            "详见：{doc:guide/upgrade.md}"
        ),
        docs=("guide/upgrade.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="issue_report",
        pattern=_p(r"提\s*issue|提个?\s*bug|提bug|报\s*bug|报个\s*bug|提交\s*(issue|bug)|"
            r"怎么反馈|如何反馈|反馈.{0,4}(问题|bug)|issue.{0,6}(模板|地址|在哪|怎么提|要带)"),
        answer=(
            "提 Issue 到 GitHub：https://github.com/upchr/meow/issues ，先搜有没有重复，"
            "再按模板选：客户端 Bug / 源与站点 / 功能请求。\n"
            "最省事：设置 → 运行日志（诊断）→ 右上「诊断中心」→「诊断包」→「下载诊断包」，"
            "把 zip 直接拖进 Issue 输入框（已脱敏，不含 token 和完整播放地址）。\n"
            "不方便导包至少写：版本号（设置 → 关于）、端类型、复现步骤、必现还是偶尔；"
            "源的问题注明同一配置在其它客户端是否正常。\n"
            "不要贴源包、spider jar、站点配置、真实域名或 token。\n\n"
            "详见：{doc:reference/contributing.md}"
        ),
        docs=("reference/contributing.md", "reference/diagnostics.md"),
        direct=True,
    ),
    Intent(
        name="pc_pan_login",
        pattern=_p(r"(电脑|pc|windows).{0,10}网盘.{0,12}(扫码|登录|不弹|弹不出|二维码|授权)|"
            r"网盘.{0,10}(不弹|弹不出|扫码登录).{0,10}(电脑|pc|windows)|电脑端.{0,8}网盘"),
        answer=(
            "PC 端播放网盘资源不弹扫码登录，通常不是播放错误，别按 media/src/fake 去换线或转码。\n"
            "先确认：① 哪个网盘（115 / 夸克 / 百度 / 阿里等）、是分享链接还是转存文件；"
            "② PC 用的是内置播放器还是外部浏览器（内嵌播放器可能拉不起网盘授权页）；"
            "③ 同一链接在手机浏览器打开是否要扫码。\n"
            "可以先用浏览器打开分享页完成登录，或改用 WebDAV / 直链；"
            "若确实缺网盘扫码流程，记下网盘类型、PC 版本和复现步骤提 Issue。\n\n"
            "详见：{doc:guide/faq.md}"
        ),
        docs=("guide/faq.md", "guide/library.md"),
        direct=True,
    ),
    # ---- 以下只做文档锚点：模型可用时强制带上这些文档，不可用时从中降级 ----
    Intent(
        name="source_issue",
        pattern=_p(r"源包|导入源|没有站点|切仓|聚合源|多仓|源站|缺.{0,4}spider|站点全红"),
        docs=("guide/source-pack.md", "guide/faq.md"),
    ),
    Intent(
        name="pan_login",
        pattern=_p(r"网盘|夸克|扫码登录|二维码"),
        docs=("guide/faq.md", "guide/library.md"),
    ),
    Intent(
        name="playback_issue",
        pattern=_p(r"播不了|不能播|播放失败|黑屏|转圈|卡住|没声音|没有线路|播不动|播放中断|换线"),
        docs=("guide/playback.md", "guide/faq.md", "reference/diagnostics.md"),
    ),
    Intent(
        name="danmaku",
        pattern=_p(r"弹幕"),
        docs=("guide/playback.md",),
    ),
    Intent(
        name="library",
        pattern=_p(r"片库|转码|扫描|海报|媒体库"),
        docs=("guide/library.md", "reference/limits.md"),
    ),
    Intent(
        name="backup",
        pattern=_p(r"备份|迁移|换机器|换设备|换电脑"),
        docs=("guide/backup.md",),
    ),
    Intent(
        name="upgrade",
        pattern=_p(r"升级|更新版本|怎么更新|更新后|旧版本"),
        docs=("guide/upgrade.md", "guide/faq.md", "reference/downloads.md"),
    ),
    Intent(
        name="proxy_network",
        pattern=_p(r"代理|端口|跨域|局域网|连不上|后端未连接|网络"),
        docs=("guide/faq.md", "guide/web-docker.md"),
    ),
    Intent(
        name="diagnostics",
        pattern=_p(r"诊断|日志|错误码|哪里看"),
        docs=("reference/diagnostics.md", "guide/faq.md"),
    ),
    Intent(
        name="ai_assistant",
        pattern=_p(r"ai\s*助手|助手.{0,4}(配置|模型)|配模型"),
        docs=("guide/ai.md",),
    ),
    Intent(
        name="tv_issue",
        pattern=_p(r"遥控器|遥控|电视.{0,6}(卡|黑屏|没反应|播不了|闪退|装不上)|投影.{0,6}(闪退|没反应|播不了)"),
        docs=("guide/tv.md", "guide/playback.md", "guide/faq.md"),
    ),
)


def match(question: str) -> Intent | None:
    """按顺序匹配第一条意图。空问题返回 None。"""
    text = (question or "").strip()
    if not text:
        return None
    for intent in INTENTS:
        if intent.pattern.search(text):
            return intent
    return None


def render(intent: Intent, config) -> str:
    """把 {doc:路径} 渲染成站点文档链接。"""
    def repl(m: re.Match) -> str:
        return config.doc_url(m.group(1).strip())

    return re.sub(r"\{doc:([^}]+)\}", repl, intent.answer)


def is_question_self_contained(question: str) -> bool:
    """问题是否自带完整意图（有操作词/主题词）。

    只用于决定“检索词要不要借上一轮话题”：历史消息无论如何都会传给模型做上下文，
    这里不判断模型看不看得到上下文，只判断当前问题本身能不能独立检索。
    """
    text = (question or "").strip()
    if not text:
        return False
    if re.search(
        r"安装|导入|下载|更新|升级|备份|迁移|代理|端口|遥控|"
        r"投屏|字幕|弹幕|卸载|收藏|进度|WebDAV|离线|"
        r"怎么装|怎么用|怎么弄|怎么配|怎么改|怎么设置|怎么办|为什么|报错|失败|打不开|连不上",
        text,
    ):
        return True
    return any(i.direct and i.pattern.search(text) for i in INTENTS)