# 检索评测集

每行一个真实问法，`期望命中文档` 可写多个（用 `|` 分隔），命中任一即算通过。
改检索/同义词/权重后先跑 `python tests/eval.py`，命中率低于 80% 不要上线。

| 问题 | 期望命中文档 |
|---|---|
| 播放一直转圈怎么办 | guide/faq.md \| guide/playback.md |
| 换了线路还是播不了 | guide/playback.md \| guide/faq.md |
| 弹幕不显示怎么弄 | guide/playback.md \| guide/faq.md |
| 怎么导入源包 | guide/source-pack.md |
| 怎么安装应用 | guide/quick-start.md \| reference/downloads.md |
| 怎么导入源 | guide/source-pack.md |
| 源包导入后没有站点 | guide/source-pack.md \| guide/faq.md |
| Docker 怎么部署 | guide/web-docker.md |
| 飞牛 fnOS 怎么升级 | guide/fnos.md |
| 端口被占用怎么办 | guide/faq.md \| guide/web-docker.md |
| 片库怎么添加 | guide/library.md |
| 片库转码很卡 | guide/library.md \| reference/limits.md |
| 怎么备份数据 | guide/backup.md |
| 换机器怎么迁移 | guide/backup.md |
| 怎么更新版本 | guide/upgrade.md |
| 设置页连不上后端 | guide/faq.md |
| AI 助手怎么配模型 | guide/ai.md |
| TV 遥控器返回键怎么用 | guide/playback.md \| guide/tv.md |
| iOS 怎么安装 | guide/ios.md |
| macOS 提示已损坏打不开 | guide/macos.md \| guide/faq.md |
| 有诊断日志吗 | reference/diagnostics.md \| guide/faq.md |
| 支持哪些平台 | reference/compatibility.md \| guide/what-is-meow.md |

## 真实群聊问题（2026-12 从 console / auto 记录补充，按群友原话去隐私整理）

| 问题 | 期望命中文档 |
|---|---|
| 怎么在线更新 | guide/upgrade.md |
| 怎么卸载 | guide/upgrade.md |
| 怎么升级到最新版 | guide/upgrade.md |
| 飞牛端，设置页源点读取都没反应 | guide/fnos.md \| guide/source-pack.md \| guide/faq.md |
| 应用如何使用，导入源等。 | guide/quick-start.md \| guide/source-pack.md |
| http代理配置教程 | guide/faq.md \| guide/web-docker.md |
| 是不是要设置代理？ | guide/faq.md \| guide/web-docker.md |
| 这个源在NAS可以用，在电视端为啥不可以用呀 | guide/playback.md \| guide/faq.md \| reference/limits.md |
| 缺少对应的spider类，新版，源是正常的，出来就2个 | guide/source-pack.md \| guide/faq.md |
| 导入源包后只出来 2 个站，提示缺少对应的 spider 类 | guide/source-pack.md \| guide/faq.md |
| 源包导入后全是红的 | guide/faq.md \| guide/source-pack.md |
| 聚合源只显示 69 个站 | guide/source-pack.md \| guide/faq.md |
| 更新后源地址都不见了，导入不了任何源地址 | guide/faq.md \| guide/upgrade.md |
| 怎么提issue | reference/contributing.md \| reference/diagnostics.md |
| 电脑端播放网盘资源不弹扫码登录移动端可以 | guide/faq.md |
| 网盘扫码登录弹不出来 | guide/faq.md |
| docker 启动的py？ | guide/web-docker.md \| ecosystem/runtime-module.md \| guide/faq.md |
| TV 遥控器移不到地址输入框 | guide/tv.md \| guide/faq.md \| guide/playback.md |
| 投屏找不到设备 | guide/playback.md \| guide/faq.md |
| 弹幕怎么加屏蔽词 | guide/playback.md |
| 字幕不显示怎么办 | guide/playback.md \| guide/faq.md |
| 离线缓存怎么看 | guide/library.md |
| 片库怎么添加 WebDAV | guide/library.md |
| 怎么添加本地目录的片库 | guide/library.md |
| 收藏和观看进度怎么多端同步 | guide/backup.md |
| 怎么用 WebDAV 备份数据 | guide/backup.md |
| windows 免安装版和安装版有什么区别 | guide/pc.md \| reference/downloads.md |
| 写一个猫窝一键卸载清除脚本 | guide/upgrade.md |
| 插件怎么安装 | ecosystem/plugins.md \| guide/pc.md |
| 怎么配置外部后端 | guide/web-docker.md \| guide/pc.md |
| 怎么降级 | guide/upgrade.md |
