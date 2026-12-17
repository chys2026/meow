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
# 版本对比/免安装释义不是“怎么安装”教程，交给模型结合下载文档解释。
_NOT_COMPARE = r"(?!.*(区别|对比|差异|哪个好用|选哪个|选什么|什么意思|是什么意思|免安装|便携版|portable))"
# 要写卸载脚本/命令时不能拿“怎么卸载”固定卡片打发。
_NOT_SCRIPT = r"(?!.*(脚本|一键|批处理|powershell|power shell|\.ps1|\.bat|\.cmd|命令))"


def _p(pattern: str, guard: bool = False, compare: bool = False, script: bool = False) -> re.Pattern:
    """编译意图正则；guard=True 时整条分支都要通过“非故障”检查。"""
    if guard:
        pattern = "(?:" + pattern + ")" + _NOT_FAULT
    if compare:
        pattern = "(?:" + pattern + ")" + _NOT_COMPARE
    if script:
        pattern = "(?:" + pattern + ")" + _NOT_SCRIPT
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
        name="install_plugin",
        pattern=_p(
            r"(?:插件|本机插件|运行时模块).{0,10}(?:怎么装|怎么安装|如何安装|安装|下载|在哪|入口)|"
            r"(?:怎么|如何|在哪).{0,8}(?:装|安装|下载).{0,8}(?:插件|运行时)",
            guard=True, compare=True,
        ),
        answer=(
            "插件不是单独安装一个应用：先把猫窝装好，再到应用内安装：\n"
            "· PC / macOS：设置 →「本机插件」→ 影视后端 / drpy / 弹幕 / ffmpeg / Python 按需点「下载」；插件源留空就是官方源。\n"
            "· TV / 手机：设置 →「运行时模块」按需装 Node / Python / 弹幕运行时。\n"
            "· 离线安装：下载对应 zip →「导入本地包」。\n"
            "首次打开显示「后端未连接」是正常的，装影视后端后自动恢复。\n"
            "步骤见：{doc:guide/pc.md}\n"
            "插件说明：{doc:ecosystem/plugins.md}"
        ),
        docs=("ecosystem/plugins.md", "guide/pc.md"),
        direct=True,
    ),
    Intent(
        name="install_ios",
        pattern=_p(r"(ios|iphone|ipad|苹果手机|苹果平板).{0,12}(怎么装|怎么安装|如何安装|安装|下载)"
           , guard=True, compare=True),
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
           , guard=True, compare=True),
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
           , guard=True, compare=True),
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
           , guard=True, compare=True),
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
           , guard=True, compare=True),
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
        pattern=_p(r"(飞牛|fnos).{0,12}(怎么装|怎么安装|如何安装|安装|部署)", guard=True, compare=True),
        answer=(
            "飞牛 fnOS 在应用中心手动安装 fpk（x86 / arm 按 NAS 架构选），也可用 FnDepot：\n"
            "步骤见：{doc:guide/fnos.md}\n\n"
            "下载页：{doc:reference/downloads.md}"
        ),
        docs=("guide/fnos.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="backend_config",
        pattern=_p(
            r"(?:本地|本机|外部|远程)?后端.{0,10}(?:怎么配置|怎么配|怎么连接|怎么填|地址在哪|在哪填|在哪设置|怎么设置)|"
            r"(?:配置|连接|填写).{0,8}后端(?:地址)?"
            , guard=True),
        answer=(
            "桌面端（PC / macOS）二选一：\n"
            "· 连外部后端：设置 →「连接」→ 后端地址填 http://<NAS/主机IP>:30011（同网段可点扫描发现，有令牌一起填）。\n"
            "· 用本机后端：设置 →「本机插件」→ 下载「影视后端」并启动，插件源留空即可。\n"
            "TV / 手机 / iOS：在设置或首配页填同一个后端地址（如 http://192.168.x.x:30011）。\n"
            "注意：后端默认可能只监听 127.0.0.1；手机/电视连不上时看局域网访问说明。\n"
            "详见：{doc:guide/pc.md}\n"
            "局域网与令牌：{doc:guide/web-docker.md}"
        ),
        docs=("guide/pc.md", "guide/web-docker.md"),
        direct=True,
    ),
    Intent(
        name="install_generic",
        pattern=_p(r"怎么安装|如何安装|安装教程|安装应用|怎么装|咋装|怎么装猫窝|怎么装应用|怎么装这个|"
            r"装哪个版本|装哪个包|装什么版本|安装步骤|怎么下载安装", guard=True, compare=True),
        answer=(
            "按你的设备选一条路装（不用重复装多个客户端）：\n"
            "1. 有 NAS / 服务器 / 常开电脑：Web / Docker 部署，浏览器开 30010\n"
            "2. 飞牛 fnOS：应用中心装套件\n"
            "3. 只有 Windows：装 Windows 桌面端；只有 Mac：装 macOS 桌面端\n"
            "4. 安卓手机 / 电视 / 投影：装 TV 客户端；iPhone / iPad：装 iOS 客户端\n\n"
            "各端安装步骤：{doc:guide/quick-start.md}\n\n"
            "下载页：{doc:reference/downloads.md}\n\n"
            "装好后在「设置 → 搜索与源」导入源包：{doc:guide/source-pack.md}"
        ),
        docs=("guide/quick-start.md", "reference/downloads.md"),
        direct=True,
    ),
    Intent(
        name="source_runtime",
        pattern=_p(
            r"(?:js|\.js|drpy|park|py|python|\.py)\s*源|"
            r"(?:js|py|python|drpy)\s*运行时|(?:js|py|python)\s*源.{0,6}(?:怎么用|怎么跑|用什么|要装)"
        ),
        answer=(
            "猫窝的源按类型走不同运行时：\n"
            "· .js / drpy 源：需要 drpy 运行时（PC 本机插件装 drpy 和 Node；TV 运行时模块装 Node；Docker 起 drpy 容器）。\n"
            "· .py 源：需要 pyrt / Python 运行时（PC 插件装 Python 运行时；TV 装对应运行时模块；Docker 起 pyrt 容器）。\n"
            "· csp_ 源走 dex/jar 爬虫包；CMS 直连站直接走后端。\n"
            "导入入口一样：设置 →「搜索与源」填 config.all.json 地址读取导入；缺对应运行时站点会显示不可用。\n"
            "源包说明：{doc:guide/source-pack.md}\n"
            "格式与运行时：{doc:ecosystem/source-format.md}"
        ),
        docs=("guide/source-pack.md", "ecosystem/source-format.md"),
        direct=True,
    ),
    Intent(
        name="import_source",
        pattern=_p(r"怎么导入源|如何导入源|怎么导入.{0,4}源包|怎么导入配置|导入源包|怎么加源|"
            r"怎么添加源|怎么换源|怎么切换源|怎么切源|怎么换仓|怎么切仓|怎么配置源|源包怎么导入|源怎么用"
           , guard=True),
        answer=(
            "所有端入口相同：设置 →「搜索与源」→ 填配置地址 → 点「读取」→ "
            "选切换/并入 → 点「确认导入」。\n"
            "现成聚合源（多仓索引）：https://upchr.github.io/meow-sources-hub/vod\n\n"
            "打开后挑一个仓点「切到这个仓」再导入，同一时刻只有一个仓生效；\n"
            "Pages 打不开用 raw：https://raw.githubusercontent.com/upchr/meow-sources-hub/main/docs/vod-raw\n\n"
            "完整步骤和导入后自检：{doc:guide/source-pack.md}"
        ),
        docs=("guide/source-pack.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="cast_dlna",
        pattern=_p(r"投屏|dlna|投到电视|投到投影|投到屏幕|多屏互动", guard=True),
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
            r"设置|怎么调|调一下|怎么关|关闭|开关)|屏蔽词|屏蔽.{0,4}弹幕|清屏", guard=True),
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
        pattern=_p(r"字幕", guard=True),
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
        name="downgrade",
        pattern=_p(
            r"(?:怎么|如何|怎样).{0,3}降级|降级.{0,6}(?:到|回|旧版|版本|步骤|方法|怎么|教程)|"
            r"退回旧版|装回旧版", guard=True),
        answer=(
            "降级前先备份数据目录，各端做法：\n"
            "· Docker：.env 里把 MEOW_VERSION 改回旧 tag → docker compose pull && docker compose up -d\n"
            "· PC：卸载后装旧安装包（卸载默认保留 %APPDATA%\\com.meow.player）\n"
            "· TV：adb install -d <旧 apk>（必须同签名）\n"
            "· 飞牛 fnOS：应用中心先卸载再装旧 fpk（卸载向导选保留数据）\n"
            "注意：降级到旧 JVM 可能不认 dex 源包，要改用 class 版 config.jvm.json 或把 spider 指回 class jar。\n"
            "详见：{doc:guide/upgrade.md}"
        ),
        docs=("guide/upgrade.md",),
        direct=True,
    ),
    Intent(
        name="settings_overview",
        pattern=_p(
            r"设置页.{0,8}(?:配置项|各配置|选项|怎么设置|什么意思|有什么用|在哪)|"
            r"各配置项|设置项|设置都有什么|设置在哪", guard=True),
        answer=(
            "设置页各端名称略有差异，常见分区：\n"
            "· 连接 / 本机插件：外部后端地址、本机影视后端、运行时与插件\n"
            "· 搜索与源：导入/切换源包、站点管理、源更新\n"
            "· 搜索与播放 / 弹幕：搜索开关、播放器、弹幕密度、屏蔽词、弹幕源\n"
            "· 片库 / 缓存：WebDAV / SMB / 本地目录、缓存配额与缓存位置\n"
            "· 网络与加速：HTTP / SOCKS5 代理、安全 DNS、更新加速\n"
            "· AI：模型地址、Key、场景路由\n"
            "· 更新 / 关于：检查更新、版本历史、许可证\n"
            "· 运行日志：日志、诊断中心（链路 / 指标 / 体检 / 诊断包）\n"
            "你问具体哪一项，我再给对应步骤。\n"
            "常见问题：{doc:guide/faq.md}"
        ),
        docs=("guide/faq.md", "guide/pc.md"),
        direct=True,
    ),
    Intent(
        name="uninstall",
        pattern=_p(r"(怎么|如何|怎样).{0,3}卸载|卸载.{0,6}(应用|猫窝|软件|数据|干净|教程|步骤)|"
            r"彻底.{0,4}(清理|删除|卸载)|卸载后", script=True),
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
    Intent(
        name="no_play_lines",
        pattern=_p(r"能搜.{0,4}(到|出).{0,4}(但|却)?.{0,4}(没有|没|无).{0,3}(线路|播放源|播放)|"
            r"(有|能搜到).{0,4}(详情|片子).{0,4}(没有|没).{0,3}(线路|播放源|源)|"
            r"只.{0,2}有.{0,3}(简介|海报).{0,4}(没有|没).{0,3}(播放|线路)|"
            r"立即播放.{0,4}(灰|点不了|不可用)"),
        answer=(
            "这个源只给了简介/海报，没有播放地址（不是客户端坏了）。\n"
            "处理：点详情页的「在其它源搜索《片名》」换一个源；或用左上角站点名切换站点。\n"
            "如果所有线路都点不了，回详情页换线路/换源再试。\n\n"
            "详见：{doc:guide/vod-live.md}"
        ),
        docs=("guide/vod-live.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="playback_spin",
        pattern=_p(r"(点|开始).{0,2}播放.{0,6}(一直)?(转圈|黑屏|没反应|播不了)|"
            r"(一直|老是).{0,4}(转圈|黑屏)|"
            r"播.{0,6}(几分钟|一半|一会).{0,2}(就断|断了|停了)|"
            r"有声音.{0,3}没画面|"
            r"(播放|播.{0,2}).{0,4}(卡顿|很卡|太卡|缓冲)"),
        answer=(
            "播不了/转圈/黑屏按顺序排查：\n"
            "1. 换线路（播放页「线路」或左右键），再不行回详情页换源\n"
            "2. 源站播放地址常常绑 IP 且几分钟过期：播几分钟就断时重新进详情页拿新地址，或换源\n"
            "3. Web 后端不支持需要 WebView 解析的源（type: 0）\n"
            "4. 有声音没画面：编码不支持，播放失败页点「换个画质」；PC/TV 可试原生播放器\n"
            "5. 倍速 1.25x 以上会自动压码率，压到最低仍跟不上会回 1x（保护，不是 bug）\n"
            "6. 看诊断：设置 → 运行日志 → 诊断中心；TV 无声音/不支持编码可点「用原生播放器打开」或转码\n\n"
            "详见：{doc:guide/faq.md}\n"
            "播放与错误码：{doc:guide/playback.md}"
        ),
        docs=("guide/playback.md", "guide/faq.md", "reference/diagnostics.md"),
        direct=True,
    ),
    Intent(
        name="network_lan",
        pattern=_p(r"(手机|电视|电脑|投影|其它设备).{0,10}(访问不了|连不上|打不开|进不去|连接不上).{0,6}(后端|服务|猫窝|地址|网页|页面)|"
            r"后端未连接|局域网.{0,4}(访问|连接|打不开)|"
            r"127\.0\.0\.1.{0,6}(连不上|访问不了)"),
        answer=(
            "同一局域网其它设备连不上后端，先看监听地址：\n"
            "· Docker：默认只绑 127.0.0.1（APISERVER_BIND），要局域网访问改 0.0.0.0 并重启\n"
            "· PC 后端：默认只绑 127.0.0.1，手机/电视连不上是预期；跨设备请连 Docker/NAS 后端，"
            "或改插件清单 MEOW_BIND 并设 MEOW_AUTH_TOKEN\n"
            "对外开放时一定设置 MEOW_AUTH_TOKEN，并确认部署机防火墙放行对应端口。\n"
            "Docker 端口被占：改 .env 的 APISERVER_PORT / WEB_PORT；fnOS 在安装向导改；"
            "PC 后端会从 9979 自动协商到 9985。\n\n"
            "详见：{doc:guide/faq.md}"
        ),
        docs=("guide/faq.md", "guide/web-docker.md"),
        direct=True,
    ),
    Intent(
        name="ai_usage",
        pattern=_p(r"ai\s*助手.{0,10}(怎么用|怎么开|在哪|入口|怎么配|配置|模型|不配|没配)|"
            r"(怎么|如何|在哪).{0,4}(配|配置|开启|用).{0,4}(ai|模型)|"
            r"ai.{0,4}(能查|能干什么|能做什么|支持什么)|仅本地判断|配模型|模型怎么填"),
        answer=(
            "AI 助手入口：桌面右下角星标或 Ctrl/Cmd+K；手机底部导航「AI」；TV 遥控器菜单键。"
            "回答页/直播页不提供 AI 对话，播放失败先看错误页诊断。\n"
            "配模型：设置 →「AI」→ 勾「启用」→ 选「快速填入」或手填地址/模型/Key → 点「测试连接」。\n"
            "没配模型显示「仅本地判断」：/搜索、/播放、/缓存、/诊断、/日志 这些斜杠命令仍可用；"
            "「换个源」等上下文追问才需要模型。\n\n"
            "完整说明：{doc:guide/ai.md}"
        ),
        docs=("guide/ai.md",),
        direct=True,
    ),
    Intent(
        name="live_source",
        pattern=_p(r"直播.{0,10}(怎么用|怎么加|添加|配置|源|频道|没台|黑屏|怎么换台|怎么换线)|"
            r"(iptv|m3u).{0,8}(添加|怎么用|配置|源)|直播源"),
        answer=(
            "直播入口：宽屏顶栏「直播」，手机底部「直播」；频道主要是 IPTV 播放列表（m3u/txt）。\n"
            "添加直播源：设置 →「直播源」→ 填「名字（可留空）+ 地址」→ 保存前会真拉一遍，解析不出频道不保存；"
            "也可用「快捷添加 iptv-org」。台多了可在设置里开多源合并。\n"
            "换台用 ↑/↓ 或遥控器上下，切线路用 ←/→；4.5 秒没画面会自动先换线再换台。"
            "每条源可点「测试」，超过一周没更新会提示停更；版权与稳定性由第三方源负责。\n\n"
            "详见：{doc:guide/vod-live.md}"
        ),
        docs=("guide/vod-live.md", "guide/playback.md"),
        direct=True,
    ),
    Intent(
        name="transcode",
        pattern=_p(r"(怎么|如何|为什么|为啥).{0,6}转码|转码.{0,8}(失败|怎么开|开启|不支持|是什么|干嘛)|"
            r"直连.{0,6}转码|ffmpeg"),
        answer=(
            "片库播放永远先直连，只有播不了时播放页才自动转码（提示「直连播不了，正在启动转码」）。\n"
            "转码起播通常十几秒，可边转边看；产物写在后端缓存目录，不改源文件。\n"
            "后端需要 ffmpeg：Docker 镜像与 PC 插件自带；TV 本地网关可能没有（可换后端或改用原生播放器）。\n"
            "桌面 Chrome/Edge/Safari 对 MKV/AVI/WebM/FLV 等容器会直接转码；Android/Firefox 能解 MKV/H.265 会先直连。"
            "4K 可中途起转、断了续转；10-bit/Hi10P 自动兜底。\n\n"
            "详见：{doc:guide/library.md}"
        ),
        docs=("guide/library.md", "guide/faq.md"),
        direct=True,
    ),
    Intent(
        name="library_poster",
        pattern=_p(r"(片库|海报|刮削).{0,8}(没海报|没有海报|不显示海报|匹配错|刮削失败|怎么刮削|重新搜刮|目录|文件名)|"
            r"海报.{0,6}(不显示|没有|匹配错|怎么弄|怎么补)|重新搜刮|解除绑定"),
        answer=(
            "片库海报是自动刮削的：进目录先出文件名，右上角「正在补海报…」显示进度。\n"
            "剧集用目录名匹配，单片电影用文件名里的片名+年份；搜不到就把目录/文件名改成豆瓣正式片名，"
            "在详情页点「重新搜刮」；匹配错了可点「解除绑定」再重刮。\n"
            "提示「豆瓣限流，海报稍后自动重试」时等几分钟或点「刷新」，不是命名问题。\n\n"
            "详见：{doc:guide/library.md}"
        ),
        docs=("guide/library.md",),
        direct=True,
    ),
    # ---- 以下只做文档锚点：模型可用时强制带上这些文档，不可用时从中降级 ----
    Intent(
        name="what_is_meow",
        pattern=_p(r"应用原理|什么原理|怎么实现的|应用亮点|有什么亮点|亮点是什么|"
            r"猫窝是什么|什么是猫窝|这是什么应用|这软件是什么|软件原理"),
        docs=("guide/what-is-meow.md", "dev/architecture.md"),
    ),
    Intent(
        name="source_ecosystem",
        pattern=_p(r"源生态|源包格式|爬虫包|spider|dex源|源服务|drpy|pyrt"),
        docs=("ecosystem/source-format.md", "ecosystem/plugins.md", "guide/source-pack.md"),
    ),
    Intent(
        name="source_issue",
        pattern=_p(r"源包|导入源|没有站点|切仓|聚合源|多仓|源站|缺.{0,4}spider|站点全红|"
            r"站点.{0,4}(全红|全挂|全空|不可用)|源.{0,4}(返回空|没结果|不返回)|只剩.{0,3}(2|两)个站"),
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