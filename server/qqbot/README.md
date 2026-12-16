# 猫窝 QQ 群答疑机器人

官方 QQ 机器人 WebSocket 通道 + BM25 文档检索 + OpenAI 兼容模型。  
**不需要公网 IP、域名、隧道或端口映射**：进程主动外连 QQ 网关，LLM 走局域网。

```
群友 @bot
  -> QQ 官方网关（WSS）
  -> bot.py（本目录，单进程）
       ├ 固定事实直答（群号/官网/下载/版本/许可）
       ├ BM25 检索 site/docs（按 ## 切块，改文档自动重建）
       ├ 模型生成（只依据检索片段）
       └ 回复（最多 3 段，带出处）
```

## 1. 平台准备

1. 打开 <https://q.qq.com>，创建机器人，完成安全校验。
2. 在「沙箱配置」里添加测试群（群成员 ≤ 20），先把机器人加到群（手机 QQ 里机器人资料页「添加到群聊」，**目前只能加自己是群主的群**）。
3. 在「开发 → 开发设置」拿 `AppID` 和 `AppSecret`。**Secret 只展示一次**，丢了只能重置。
4. 本机器人只响应 **@ 消息**，不需要开启「获取群内全部消息」，也不需要主动发言权限。

## 2. 安装与运行

```powershell
cd server/qqbot
python -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt

$env:QQ_APPID = "..."
$env:QQ_APP_SECRET = "..."
$env:MEOW_LLM_KEY = "..."                      # 网关 key，不写进文件
$env:MEOW_LLM_BASE_URL = "http://192.168.1.20:8788/v1"
$env:MEOW_LLM_MODEL = "hy4flash-free"
$env:QQBOT_GROUPS = "群A的group_openid,群B的group_openid"

.venv\Scripts\python.exe bot.py
# 或： .\run.ps1
```

首次上线建议 `QQBOT_GROUPS` 先留空，用沙箱群 @ 一次，日志会打印 `group_openid`，再填进白名单。  
**同一个 AppID 只能跑一个实例**，否则两个网关连接会互相挤下线。

### Docker 运行

```powershell
cd server/qqbot
copy .env.example .env      # 填 AppID/Secret/LLM key/群白名单
docker compose up -d --build
docker compose logs -f
```

- 镜像非 root、无端口、丢弃全部 capabilities；只读文档打进镜像，日志挂 `./logs`。
- 想用宿主机文档热更新：在 `compose.yaml` 取消 `../../site/docs:/app/site/docs:ro` 的注释再启动（之后改文档不用重建镜像）。
- **生产别用静态拷贝**：拷一份仓库到宿主机，时间一长就和 `main` 脱节。推荐一台机器只留一个 `git clone`，同时挂给文档和代码检索：

  ```text
  /srv/meow-repo/site/docs  ->  /docs:ro
  /srv/meow-repo            ->  /code/meow:ro
  ```

  `QQBOT_DOCS_ROOT=/docs`、`QQBOT_CODE_ROOTS=/code/meow`。再用 cron 每 10 分钟 `git fetch --depth=1 origin main && git reset --hard origin/main`；提交变化后调控制台的 `index.rebuild`（`X-Meow-Token` + `X-Requested-With: meow`），文档下一条消息就生效。可直接用 `server/qqbot/scripts/update-docs.sh`（用 `MEOW_REPO` / `MEOW_COMPOSE_DIR` 指路径）。
  这个 clone 是**部署镜像**，不要在里面改文件；它只读挂给容器，写操作只发生在宿主机的定时任务里。
  注意：定时任务只更新文档和代码检索内容，**不会更新正在运行的 bot 代码**；`server/qqbot` 变了仍要重建镜像并重启容器。
- Docker 隔离的是依赖和文件系统，**不能阻止提示词注入**；这个 bot 的防线是只读工具白名单 + 路径/密文过滤 + 输出截断 + 输入过滤，工具返回内容按数据而非指令处理。
- 换设备只需要仓库 + `.env`，不用装 Python/依赖。

### 控制台

容器启动后打开 <http://127.0.0.1:18088/>：

- 先输入 `QQBOT_VIEW_TOKEN` 登录（HttpOnly Cookie，token 不出现在 URL 里）；登录页的“token 在哪”会给出 `.env` 和**任意目录执行** `docker exec meow-qqbot printenv QQBOT_VIEW_TOKEN` 的取法；
- 左侧导航 9 个页签，页头固定「刷新」；窄屏自动收成顶部横滑，不挡内容；
- **问答**：关键词（问题/回答/命中文档）+ 群 + 状态 + 时间四维筛选、分页；点任意一行看回答全文、命中文档与耗时；
- **自动答**：今日候选/实答/影子/取消/限额拦截、每群模式、最近决策（可按群/判定/关键词筛）；点一行看这次回答全文与判定，能跳到对应问答记录；
- **反馈**：每条评价都带「查看对话」，直接跳到产生这条回复的问答；未命中页也可一键搜回问答；
- **设置**：全局默认按「自动答疑 / 入群欢迎 / 发版通知 / 回答形态 / 检索 / 配额与限流 / 未命中 issue」折叠分组，每字段有范围与说明；本群覆盖是左群列表 + 右侧表单，字段级「继承 / 覆盖」开关，白名单用群 chip，群主用最近发言下拉；
- 今日事件统计、最近事件、未命中问题表、最近反馈、日志尾部；
- **效率**：全局搜索 `Ctrl/⌘+K`（问答/未命中/FAQ/日志一起搜）、表格窄屏自动变卡片、概览柱状图与 7 天趋势可点进对应问答；
- **运维**：设置页支持导入前 diff 预览、审计一键回滚、数据保留天数与「预览/清理旧数据」、异常告警群、LLM 多提供商/多模型降级链；
- **安全**：`llm_config` 落盘前用 `state/secret.key` 做 HMAC-SHA256 加密（库被单独拷走也看不到明文 key；整目录被拿走仍可解密，不是硬件级安全）；
- `/api/status`、`/api/interactions`、`/api/misses`、`/api/feedback`、`/api/auto`、`/api/settings`、`/api/search` JSON、`/logs?lines=200` 文本、`/metrics` Prometheus 文本、`/healthz`。

除设置页外只读；设置页可改运行配置（`.env` 是默认值，面板/群内命令覆盖），不用重启。默认只映射到宿主机 `127.0.0.1:18088`。要给局域网看，把 `QQBOT_VIEW_BIND` 改成 `0.0.0.0` 并确保 token 已设置。

### 非 @ 自动答疑（默认关）

群友不 @ 机器人也能答，但只在“像在问产品问题 + 检索置信度够 + 延迟窗口内没人接话”时才发。用原消息的 `msg_id` 被动回复，**不消耗主动消息额度**（实测非 @ 消息可被动回复，返回 200）。

- **模式**：`off`（默认）/ `shadow`（只记录会答什么，不发）/ `on`（真发）。
- **判定**：排除 bot、管理员/群主、`@` 了别人、引用别人、纯表情、太短、24h 重复；要求“问号/疑问词 + 产品词或故障词”，或“故障词 + 平台/产品词”的陈述式故障（如“手机端可以用，电脑端不行”）。带图的消息只要文字像提问就会连图一起交给模型；图与文字分两条发时，先到的图进群级缓存，后到的图会挂到同一用户的等待候选上。
- **延迟**：普通 90s，`@` 了管理员 180s；窗口内管理员发言、有人接话、提问者说“解决了”都会取消。
- **置信度**：`top_score >= 12` 且至少命中 2 篇文档；回答里出现“没找到/不确定”也不发。
- **限额**：每群每天 10、每人每天 2、全局每分钟 1；同用户 10 分钟冷却、同群两次间隔 3 分钟。
- **群内命令**（管理员/群主）：`@MeowBot 帮助` 看全部用法；`自动答 状态 / 开 / 关 / 影子 / 延迟 120 / 上限 10 / 分数 12 / 冷却 600 / 接管 开 / 重置`；`设置 图片 开|关 / 阈值 12 / 分段 700 / 检索 4 / 字数 1200`。
- **群主识别**：机器人入群事件里的操作人自动记为群主；面板「设置 → 本群覆盖」可从「最近发言成员」下拉选（显示 openid 后 6 位），不用手抄完整 id。
- **白名单与每群配置**：白名单是总闸，不在名单里的群完全不跑（面板显示“关闭（白名单外）”）；名单内再按“群覆盖 > 全局 > `.env`”决定 `off/shadow/on`。想让主群生效：设置页选中主群 → 点「加入白名单」→ 本群模式设为 `开`/`影子`，不用手输 openid。
- **灰度**：先 `QQBOT_AUTO_ANSWER=shadow` + `QQBOT_AUTO_GROUPS=<群openid>` 跑几天，看控制台“自动答”页的决策，再改 `on`。

### 入群欢迎（蹭 Q群管家，默认关）

官方没有“成员入群”事件（实测系统消息不投递给 bot），但 Q群管家 的欢迎消息是普通群消息，bot 能收到并拿它的 `msg_id` 被动回一句。

- `QQBOT_WELCOME_REPLY=off/shadow/on`，默认 off；
- 只认 `QQBOT_WELCOME_BOT`（默认 Q群管家 `B13DB8…E6E0DE`）+ 内容含“欢迎”“入群”的消息（新模板「欢迎同学入群🎉」不带 @ 也能识别），其他提醒不接；
- Q群管家 负责发「欢迎同学入群🎉 + 合并图」；bot 只在欢迎消息下回一句文字（`welcome_text`），不发图、不 @ 新人（避免双份通知）；
- 每群每天上限 `QQBOT_WELCOME_DAILY=20`、两条间隔 `QQBOT_WELCOME_GAP=30` 秒；
- 文案在面板「入群欢迎」分组可改（`welcome_text`），改完下一条欢迎就生效。

### 群发（主动消息）

控制台「群发」tab：多群勾选、纯文本 / 上传图片 / 自动卡片图、@全体、定时发送、审计历史。

- 主动消息 **20 条/分钟/群、1000 条/天/群**；@全体每群每天 1 次，要求 bot 是群管理员 + 群主打开「允许机器人主动发言」；
- 图片 ≤4MB（PNG/JPG）；文本+图片算 2 条主动消息；
- 定时任务落 `state/announce.sqlite3`，重启后继续；发送中断会标失败，不会永久卡住；
- 带 URL 的主动消息需 ICP 域名白名单（`upchr.github.io` 不在，建议用图片/纯文本）。

### 群成员名册与 @ 群友

QQ 群接口只给 `member_openid`，不返回昵称；「获取群内成员列表」还是内邀开放，返回的也只有
openid（实测未开通时 `11253 应用无接口访问权限`）。所以控制台加了一层**本地名册**：

- 名册来源：收到群消息的作者、被 @ 的成员、启动时用 `recent.sqlite3` 近 24h 消息回填；
- 控制台「群成员」tab 可给 openid 写**备注名**，之后问答/自动答/设置页都优先显示「备注（尾号）」；
- 名册只存本机 `state/members.sqlite3`，按群隔离，不跨群、不反推 QQ 号，也不冒充官方昵称；
- 从没发过言的人不会出现在名册里；要让 TA 出现，只能等 TA 发一句，或申请群成员列表内邀权限后
  再人工绑定 openid。

群发页的「@群成员」是标签式下拉多选：选中的人以标签显示在框内，点 × 移除；下拉按「发送到」勾选的群分组列出成员，可跨群多选，选完点空白处收起。发送自动改走 **markdown**：

```json
{"msg_type": 2, "markdown": {"content": "<qqbot-at-user id=\"MEMBER_OPENID\" /> 正文"}}
```

- **纯文本消息不支持 @**：`<@openid>` 和 `<qqbot-at-user>` 都只会显示原文；实测只有 markdown 渲染；
- `<@openid>` 官方已标「即将弃用」，统一用 `<qqbot-at-user id="..." />`；
- 主动 markdown 已可用；被动回复会优先尝试 markdown + @提问者，若当前机器人未开通被动
  markdown 权限则自动回退纯文本（不会影响正常回复）；
- 被动回复统一带 `message_reference` 引用提问者原消息（markdown / 纯文本 / 富媒体都带）；
- @全体仍每群每天 1 次；@成员与 @全体可同时选中，但内容必须非空。

### 断网待补发队列（outbox）

`state/outbox.sqlite3` 保存“回答已生成但发送失败”的被动回复。网关恢复 ready 后立即尝试补发，
之后按 8s / 16s / 32s / 60s 退避重试；群被动回复窗口按 50 分钟保守保留，超时或多次失败自动清理。
卡片图回答优先走素材管理（`/v2/media-images/*` 上传拿 `qqbot-media://`），把「@提问者 + 卡片图 +
可点击参考链接」放进同一条 markdown 消息（`msg_seq=1`）；发送成功后立即删除素材释放 100 张配额。
素材接口或 markdown 图片发送失败时，才回退旧的富媒体卡片（`msg_type=7`）+ 参考文本（`msg_seq=2`）。

### 图片缓存 / 上下文 / 未命中草稿

- **群级图片缓存**：图片消息到达即下载到 `state/images/`，SQLite 记元数据；保留 24 小时，
  群内任何成员都可复用（引用精确命中；不引用时只有最近一张或提问者自己的最新图才自动带）。
  超过 24h 或总量/条数上限自动清理。
- **共享上下文**：@ 问答和自动答共用同一个 `(群, 人)` 会话；自动答只读，真正发出后才写入，
  shadow/被跳过的不污染历史。泛追问（“这是什么原因”“然后呢”）会补上同一用户上一条文字。
- **未命中草稿**：机器人 `no_hit` 时只在本地生成 issue 草稿（问题 + 最近消息 + 图片 + 当时回答），
  默认**不提交** GitHub；控制台「未命中」点「查看草稿」可看现场 JSON，再决定「提到 GitHub」。

### 网关开关### 网关开关

控制台左下角「网关在线」右侧的开关可以在**不停止容器**的情况下停止/启动 QQ 网关：

- 停止时只取消 botpy 客户端线程，控制台、群发队列、定时任务和文档服务继续运行；
- 停止期间看门狗暂停，不会因为“90 秒无帧”把容器重启；
- 再打开开关会新建 Client 重连，不需要 `docker restart`；
- 主动群发走 HTTP API，网关停着也能发（只要 access_token 能取到）。

### 发版通知

- **触发**：每 `QQBOT_NOTIFY_POLL` 秒拉一次 `releases.atom`，找最新的 `release-v*`，再检查该 Release 的 `packages.json` 资产；资产存在（Publish + sync-packages 完成）才通知。
- **不依赖 GitHub API**：容器出口的未认证 API 额度容易被共享 IP 打满；Atom + 资产直链没有这个限制，也不需要 token。
- **基线**：`QQBOT_NOTIFY_BASELINE=1.5.5`；低于/等于它的版本不通知，所以当前 1.5.5 不会补发。
- **频率**：每轮只发**最新一个已就绪版本**；掉线重连/离线期间漏掉的多个版本不逐个补发，只发最高版本。多次发布间隔跨轮询时，各自会发一条普通消息。平台上限每群 20 条/分钟、1000 条/天。
- **@全体成员**：`QQBOT_NOTIFY_AT_ALL=1`（默认）时每群每天**先到先得只发 1 次**；当天后续版本自动发普通消息。要求 bot 是群管理员，且群主打开主动发言开关。
- **群内授权不是平台勾选**：开放平台「服务范围 → 群管理能力」勾选 `@全体成员` 只是能力声明；群主仍需在群聊里单独授权，并且主动消息要在手机 QQ 的机器人资料卡打开「机器人主动在群聊内发言」，否则发送返回 `40034105`。
- **URL**：`QQBOT_NOTIFY_LINKS=0`（默认）时主动消息不带链接，避免 `upchr.github.io` 过不了 QQ 的 ICP 域名白名单；被动回复里的文档链接不受影响。要用自有已备案域名再设 1。
- **面板可改**：设置 → 发版通知（开关、群白名单、`@all`、链接、免打扰），保存后下一轮轮询生效，不用重启。
- **免打扰**：`notify_quiet`（如 `23:00-08:00`）期间跳过发送，`last_version` 不推进，结束后补发。
- 状态文件：`/app/state/notify.json`（宿主机 `server/qqbot/state/`），记录已通知到的最高版本和每群 @all 日期；离线期间有多个新版本时只补最新一个。

## 3. 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `QQ_APPID` / `QQ_APP_SECRET` | 无 | 必填 |
| `MEOW_LLM_BASE_URL` | `http://127.0.0.1:8788/v1` | OpenAI 兼容地址（不带 `/chat/completions`） |
| `MEOW_LLM_MODEL` | `hy4flash-free` | 模型名 |
| `MEOW_LLM_KEY` | 空 | 为空时只回固定事实和文档原文兜底 |
| `MEOW_LLM_TIMEOUT` | `60` | 秒 |
| `MEOW_LLM_MAX_TOKENS` | `8000` | 输出上限（不是上下文）；推理模型先花思考 token，content 为空自动翻倍重试 |
| `QQBOT_GROUPS` | 空 | 群 `group_openid` 白名单，逗号分隔；空 = 所有群 |
| `QQBOT_DOCS_ROOT` | `<repo>/site/docs` | 文档根目录 |
| `QQBOT_SITE_BASE` | `https://upchr.github.io/meow/` | 出处链接前缀 |
| `QQBOT_GROUP_NO` | `93217947` | 固定事实里的群号 |
| `QQBOT_TOP_K` | `4` | 检索片段数 |
| `QQBOT_MIN_SCORE` | `8` | 检索首条低于该分数按“没找到”处理，防无关文档被引用 |
| `QQBOT_DAILY_GROUP` | `300` | 每群每天最多问几次模型；0 = 不限 |
| `QQBOT_DAILY_USER` | `30` | 每人每天最多问几次模型；0 = 不限 |
| `QQBOT_MAX_TURNS` | `50` | 每个 (群,人) 保留的对话轮数；完整传给模型 |
| `QQBOT_SESSION_TTL` | `14400` | 会话闲置清理秒数（4 小时） |
| `QQBOT_MAX_CHARS` | `1200` | 模型回答截断长度 |
| `QQBOT_SEGMENT_LEN` | `700` | 单段长度（「参考」整块不切，尾部过短会并回上一段） |
| `QQBOT_MAX_SEGMENTS` | `3` | 最多回复几段 |
| `QQBOT_GROUP_RATE` / `QQBOT_GROUP_BURST` | `1.0` / `3` | 群级令牌桶（每秒/突发） |
| `QQBOT_USER_RATE` / `QQBOT_USER_BURST` | `0.34` / `2` | 用户级令牌桶（约 3 秒 1 条） |
| `QQBOT_LOG` | `<repo>/tmp/2026-12-08-qqbot-p0/events.jsonl` | 事件日志 |
| `QQBOT_LOG_QUESTION` | `0` | 设为 1 时日志记录问题前 40 字 |
| `QQBOT_VIEW_HOST` / `QQBOT_VIEW_PORT` | `127.0.0.1` / `8088` | 容器内控制台监听地址 |
| `QQBOT_VIEW_HOST_PORT` | `18088` | 宿主机映射端口 |
| `QQBOT_VIEW_BIND` | `127.0.0.1` | 宿主机绑定地址；局域网访问改 `0.0.0.0` |
| `QQBOT_VIEW_TOKEN` | 空 | 控制台登录 token；局域网访问时建议设置 |
| `QQBOT_NOTIFY_ENABLED` | `0` | 发版通知开关 |
| `QQBOT_NOTIFY_GROUPS` | 空 | 接收发版通知的群 `group_openid`，逗号分隔 |
| `QQBOT_NOTIFY_BASELINE` | `1.5.5` | 起始版本；<= 该版本不通知 |
| `QQBOT_NOTIFY_POLL` | `300` | 轮询间隔秒数 |
| `QQBOT_NOTIFY_AT_ALL` | `1` | 是否带 `@全体成员`（每群每天先到先得 1 次；后续版本普通消息） |
| `QQBOT_NOTIFY_LINKS` | `0` | 主动消息是否带文档链接；0 避免 ICP 白名单问题 |
| `QQBOT_NOTIFY_QUIET` | 空 | 免打扰时间，如 `23:00-08:00`；期间跳过发版通知 |
| `QQBOT_NOTIFY_STATE` | `<repo>/tmp/.../notify_state.json` | 通知状态文件（Docker 为 `/app/state/notify.json`） |
| `QQBOT_STATE_DIR` | `<repo>/state` | 运行状态目录（Docker 为 `/app/state`，命名卷）；引用缓存 `recent.sqlite3` 落这里 |
| `QQBOT_RECENT_TTL` | `86400` | 引用缓存保留秒数（默认 24 小时） |
| `QQBOT_RECENT_MAX` | `5000` | 引用缓存最多条数，超出删最旧 |
| `QQBOT_AUTO_ANSWER` | `off` | 非 @ 自动答疑：`off` / `shadow`（只记录）/ `on` |
| `QQBOT_AUTO_GROUPS` | 空 | 自动答疑群白名单，逗号分隔；空 = 不限制（仍受模式约束） |
| `QQBOT_AUTO_DELAY` / `QQBOT_AUTO_ADMIN_DELAY` | `90` / `180` | 延迟秒数（普通提问 / `@` 了管理员） |
| `QQBOT_AUTO_ADMIN_TAKEOVER` | `1` | 是否接管 `@` 管理员且没人及时回复的问题 |
| `QQBOT_AUTO_SKIP_ADMINS` | `1` | 管理员/群主自己发的消息不自动插话；测试时可关 |
| `QQBOT_AUTO_MIN_SCORE` / `QQBOT_AUTO_MIN_DOCS` | `12` / `2` | 自动答置信度门槛（检索分 / 命中文档数） |
| `QQBOT_AUTO_MAX_CHARS` | `600` | 自动答正文上限（字） |
| `QQBOT_AUTO_USER_COOLDOWN` / `QQBOT_AUTO_GROUP_GAP` | `600` / `180` | 同用户冷却 / 同群两次间隔（秒） |
| `QQBOT_AUTO_DAILY_GROUP` / `QQBOT_AUTO_DAILY_USER` | `10` / `2` | 每群 / 每人每天上限；0 = 不限 |
| `QQBOT_AUTO_PER_MINUTE` | `1` | 跨群全局每分钟上限；0 = 不限 |
| `QQBOT_AUTO_QUIET` | 空 | 夜间静默，如 `23:00-08:00`；空 = 不静默 |
| `QQBOT_WELCOME_REPLY` | `off` | 入群欢迎：`off` / `shadow` / `on`（蹭 Q群管家） |
| `QQBOT_WELCOME_BOT` | `B13DB8…E6E0DE` | Q群管家 openid，只认它发的欢迎消息 |
| `QQBOT_WELCOME_TEXT` | 见 `.env.example` | bot 在欢迎消息下回的文案 |
| `QQBOT_WELCOME_DAILY` / `QQBOT_WELCOME_GAP` | `20` / `30` | 每群每天上限 / 两条间隔秒数 |
| `QQBOT_AGENT_ENABLED` | `1` | Agent 工具循环开关 |
| `QQBOT_AGENT_MAX_STEPS` | `5` | 最多工具轮数（每轮最多调用的工具总数封顶 8） |
| `QQBOT_ADMIN_OPENIDS` | 空 | 管理员/群成员 `member_openid`，逗号分隔 |
| `QQBOT_CODE_ROOTS` | 空 | 只读代码目录，逗号分隔（容器内如 `/code/project`） |
| `QQBOT_CODE_SEARCH_PUBLIC` | `1` | 代码检索对群友开放（只回片段）；`0` = 仅管理员。读整文件始终仅管理员 |
| `QQBOT_SOURCE_CHECK` | `1` | 群友贴源地址时只读抓取/看 jar；拒绝内网/回环地址 |
| `QQBOT_SOURCE_TIMEOUT` / `QQBOT_SOURCE_MAX_MB` | `20` / `16` | 源检查超时秒数 / jar 大小上限 |
| `QQBOT_SOURCE_DAILY_USER` / `QQBOT_SOURCE_DAILY_GROUP` | `5` / `20` | 每人/每群每天查源次数；0 = 不限 |
| `QQBOT_SOURCE_COOLDOWN` | `60` | 同人两次查源的最小间隔秒数 |
| `QQBOT_FOLLOWUP_TTL` | `600` | bot 追问“把地址/报错发我”后等待补充的秒数 |
| `QQBOT_EMBED_ENABLED` | `0` | 向量化接入开关（开启后做“BM25 topN → 余弦重排”） |
| `QQBOT_EMBED_BASE_URL` | 空 | OpenAI 兼容 embeddings 地址，如 `http://127.0.0.1:11434/v1` |
| `QQBOT_EMBED_MODEL` | `bge-small-zh-v1.5` | 嵌入模型名 |
| `QQBOT_EMBED_KEY` | 空 | 云端 embedding key |
| `QQBOT_EMBED_TIMEOUT` | `30` | 向量请求超时秒数 |
| `QQBOT_EMBED_WEIGHT` | `0.7` | RRF 融合里向量一路的权重；0 = 纯 BM25 |
| `QQBOT_EMBED_TOP` | `20` | 参与重排的 BM25 候选数 |
| `QQBOT_MAX_IMAGES` | `3` | 单条消息最多处理几张图（含引用消息） |
| `QQBOT_ATTACH_CHARS` | `6000` | 文本/PDF/语音转写合计最多喂多少字 |
| `QQBOT_IMAGE_REPLY` | `always` | 回答转卡片图：`always` 所有回答先发图、失败回退文本；`auto` 长回答才转；`off` 纯文本 |
| `QQBOT_IMAGE_MIN_CHARS` | `350` | `auto` 模式的长度阈值 |
| `QQBOT_CARD_FONT` | `/usr/share/fonts/truetype/wqy/wqy-microhei.ttc` | 卡片正文字体（TTC 可用） |
| `QQBOT_CARD_MONO` | `/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf` | 命令/行内代码字体 |
| `QQBOT_CARD_ICON` | `/app/client/apps/web/public/icon.png` | 卡片左上角图标 |
| `QQBOT_REWRITE_ENABLED` | `1` | 短问/口语先改写成检索词（结果缓存，失败回退原问题） |
| `QQBOT_FAQ_ROOT` | `state/faq` | 人工沉淀的问答目录，以 `faq/` 前缀并入索引（权重 1.9） |
| `QQBOT_ASR_URL` | 空 | 语音转写 OpenAI 兼容地址（`.../audio/transcriptions`）；不配则语音只提示发文字 |
| `QQBOT_ASR_KEY` | 空 | 语音转写 key |
| `QQBOT_ASR_MODEL` | `whisper-1` | 语音转写模型名 |
| `QQBOT_ASR_TIMEOUT` | `60` | 语音转写超时秒数 |
| `QQBOT_ISSUE_ENABLED` | `0` | 未命中问题自动开 GitHub issue |
| `QQBOT_ISSUE_REPO` | `upchr/meow` | issue 仓库 |
| `QQBOT_ISSUE_TOKEN` | 空 | 细粒度 PAT（Issues: write）；没有就只进本地队列 |
| `QQBOT_ISSUE_LABEL` | `qqbot` | issue 标签 |
| `QQBOT_ISSUE_DAILY` | `5` | 每天最多自动开几条 |
| `QQBOT_ISSUE_MIN_CHARS` | `4` | 问题最短字数（过滤“哈哈”这类噪声） |
| `QQBOT_WATCHDOG_STALE` | `90` | 网关多少秒没有任何帧就退出，交给 `run.ps1` 重启 |
| `QQBOT_WATCHDOG_GRACE` | `120` | 启动后多少秒内不检查（留给建连/重连） |

## 4. 测试与评测

```powershell
# 纯离线，不连 QQ、不调模型
.venv\Scripts\python.exe -m unittest discover -s tests -v
.venv\Scripts\python.exe tests\eval.py
# 端到端（真实模型，走完整 Agent/意图直答/兜底；容器里也能跑）
.venv\Scripts\python.exe tests\eval_agent.py --limit 10
# 检索对比（需要本机 Ollama）：BM25 vs 纯向量 vs 混合
.venv\Scripts\python.exe tests\embed_compare.py --base http://127.0.0.1:11434/v1 --model qwen3-embedding:8b
```

`tests/questions.md` 是 46 条真实问法的评测集（检索评测看 top_k 是否命中；`eval_agent.py` 看端到端状态、工具轨迹、依据标注与参考链接，可加 `--only "怎么导入源"` 只跑指定题）。改检索、同义词或权重后先跑 `eval.py`，低于 80% 不要上线。

## 5. 行为与限制

- **回答转图**：默认 `always` —— 所有回答先渲染成 900px 卡片图（梦幻浅色底、行内代码 chip、步骤编号、左上图标 + 底部仓库地址），以 `msg_type=7` 被动回复；渲染/上传/发送任一步失败自动回退文本分段。帮助提示、反馈确认、配额/拒答这类一句话消息仍走文本。
- **引用/回复**：消息缓存落盘到 `state/recent.sqlite3`（默认 24 小时 / 5000 条），**进程重启后仍能解析**用户引用的旧消息；解析顺序为 `message_reference.message_id` → `message_scene.ext` 的 `ref_msg_idx` → `msg_elements` 里的引用元素。被引用消息带图片时会一并下载给多模态模型；**机器人自己发的卡片图会落盘到 `state/cards/`（保留最近 100 张），被引用时直接读原图**，所以“引用这张图问图片是什么内容”能答。官方没有“按 id 取群消息”的接口（实测 `GET /v2/groups/{g}/messages/{id}` 返回 405），缓存里没有的引用只能请用户重发。
- **手动提 issue**：管理员在群里发 `@MeowBot 提issue <问题>` 可直接开一条 issue（跳过“像不像求助”的过滤，仍受每天配额限制），机器人回 issue 链接。
- **图片与附件**：单条消息最多 3 张图（≤8MB/张，含引用消息），下载后以 data URL 交给多模态模型；文本/代码附件（≤512KB）解码后进提示词；PDF 用 `pypdf` 提取前 8 页；语音需配 `QQBOT_ASR_URL`（镜像已带 ffmpeg，先转 16k wav 再转写），没配就提示用户发文字。图片字节不落盘。
- **回答反馈**：群友引用机器人的回复、只发一个 `👍/👎`（或 赞/踩）即记一票，同一人对同一条只算一次；控制台看
好评率与差评最多的问题，差评可在「反馈 → 差评复核」里标已处置/忽略。
- **图片提问（自动答）**：图片常和文字分两条发；先到的图片在同群缓存 180 秒，等下一条文字问题一起交给多模态模型。
只用图片提问时不会立刻插话（避免对截图自言自语）；**需要所配模型支持 `image_url` 入参**，纯文本模型会把图片忽略。
- **未命中沉淀**：文档没答上的问题写进 `state/unanswered.sqlite3`（7 天内同问去重）；开启 `QQBOT_ISSUE_ENABLED`
且有 token 时自动开 issue（每天上限、正文不含用户身份），没有 token 就留在队列，控制台可见；面板会按高频词做
「缺口聚类」，优先补出现最多的那类文档。
- **混合检索**：`QQBOT_EMBED_ENABLED=1` 时 BM25 取 topN 再用余弦重排（`QQBOT_EMBED_WEIGHT`）；模型不可用自动退回纯 BM25。首次启动要建向量缓存，之后从 `state/embeddings-*.bin` 秒载。
- **模型优先（会独立思考的群内技术伙伴）**：模型可用时，所有问题（包括怎么安装应用、怎么导入源这类高频手册问题、固定事实和源检查）都走统一 Agent 入口——模型先理解当前问题、最近对话、长期会话档案和图片，再自主决定直接答还是调用工具查证；`meowbot/intents.py` 的意图卡片、固定事实和源预检结果只作为 system prompt 里的「手册卡片/预检资料」参考，不再在模型之前截走问题。模型不可用时才降级为确定性路径（`status=intent` / 固定事实 / 文档摘要）。故障类问法（安装失败、导入后没有站点）同样不会被直答抢走。
- **卡片图与参考链接**：回答转卡片图时，优先通过素材管理上传图片并在同一条 markdown 消息里发「@提问者 + 卡片图 + 可点击参考链接」，同时 `message_reference` 引用提问者原消息；发送后回收素材。素材/markdown 图片能力不可用时才回退：先发 `msg_type=7` 卡片图，再补一条参考文本（`msg_seq=2`）。botpy 客户端超时放宽到 15s，图片上传超时（botpy 返回 None）重试一次；发图或发文本没拿到消息 id 一律判失败并回退文本。
- **看图提问**：先把截图里的报错原文/错误码提成检索词（短超时），再进检索；图里出现 451 / 本机代理拦截等关键词时直接命中对应意图，不再按文字 caption 瞎检索。
- **追问与改写**：上一轮问答（历史消息）始终完整传给模型，由模型结合上下文识别意图；检索词只由当前问题驱动——省略句（以“呢/吗”收尾）或带指代且自身没有完整意图的短句（“那这个呢”）才借上一轮话题词进 BM25，`怎么安装应用` 这类完整问法不会被上一轮命中片段带偏。短问改写仍缓存 500 条，失败回退原问题。
- **问答沉淀**：`state/faq/*.md` 以 `faq/` 前缀并入索引（权重 1.9）。`tests/kb_curate.py --faq/--eval/--synonyms` 从群流水导出 FAQ 草稿（写 `state/faq-draft/`，审核后再挪进 `state/faq/`）、待标注评测题和高频未命中词。
- **FAQ 回仓库**：群内引用机器人回复发「收录」、或在控制台「FAQ」页新增，都会写 `state/faq/*.md`；控制台「导出 Markdown」把当前条目打成一个可直接阅读的 Markdown。回仓库是人工一步：把导出的条目合并进 `site/docs/guide/faq.md`（按症状归类，补进症状索引表），再提交。容器内没有 git、也不挂仓库写权限，**不要指望 bot 自动提交**；想让改动立刻生效，把 `site/docs` 只读挂进容器（见上）或在发版时重建镜像。
- **泛问模板**：`这是什么内容 / 在吗 / 赞 / 踩` 这类无效内容走固定帮助模板（怎么 @、能问什么、怎么评价），不调模型、不再给随机参考链接。
- **文档热更新**：把 `site/docs` 挂到容器 `/docs` 并设 `QQBOT_DOCS_ROOT=/docs`，改完 md 下一条消息自动重建索引；挂载目录缺失时回退镜像内置文档，不会起不来。
- **Agent 工具（模型是大脑）**：模型可用时所有 @ 问题进入统一 Agent 循环：预检索文档、意图锚点、手册卡片、源预检结果和长期会话档案注入 system prompt 作为参考；模型可按需调用 `search_docs` / `search_faq` / `read_doc`（支持 `section` / `start`+`lines`，可读 `faq/`）/ `outline_docs` / `search_known_issues`（FAQ、FAQ 页、changelog、compatibility、roadmap 等已知问题/版本记录）/ `parse_diagnostics`（从日志报错提取版本、端口、错误码）/ `update_case`（写入长期会话档案）/ `get_version_info` / `inspect_source` / `ask_user` / `draft_issue`，有代码目录时还有 `search_code`（管理员另有 `read_code`）。最多 `QQBOT_AGENT_MAX_STEPS` 轮（默认 5）、工具调用总数封顶 8；历史过长自动压缩较早对话。模型生病（超时/报错/只回 reasoning/无回复）时优先回退本轮工具已查到的证据，其次手册直答卡片，再其次锚点/高分文档摘要+链接；`allow_agent=False` 的自动答仍走原来的一次 `llm.ask` 路径。
- **长期会话档案（病历）**：`state/cases.sqlite3` 按群+用户保存 7 天内的平台、版本、症状、已尝试步骤、待补充项、当前话题与上一轮问答。模型通过 `update_case` 更新，Engine 在 `ask_user` 和每轮回答后自动补记；下轮 system prompt 自动注入「会话档案」，让 bot 换轮、断线恢复、模型故障恢复后仍记得用户的情况。`sessions.sqlite3` 仍保存最近对话原文，`diagnosis.sqlite3` 负责「追问后下一条补充拼回原问题」。
- **追问（ask_user）**：Agent 认为缺平台/版本/报错/源地址时直接调用 `ask_user`；本轮以 `agent_ask` 结束并写入待补充状态（`followup`），下一条同群同人的短回复自动拼成「原问题 + 用户补充」再回答，答完/超时清除。
- **引用校验**：Agent 最终回答最后一行必须写「依据：来源路径」；系统把它从正文剥离，只允许本轮预检索文档或工具实际返回过的来源，链接自动转成「参考：」。模型标了资料外来源时会自动纠错重试一次；仍不对则丢弃错误链接并回退到本轮检索文档，绝不展示编造链接。
- **工具轨迹**：每步工具名/参数/耗时/命中来源写入 `meta.tool_trace`，控制台问答详情的「工具轨迹」可直接回看（SQLite `note` 存储）。
- **代码检索**：`search_code` 默认对所有群友开放（只回少量片段，排除 `.env/logs/state`）；`read_code` 仍仅 `QQBOT_ADMIN_OPENIDS` 可用。必须先挂载 `QQBOT_CODE_ROOTS`；只读、无 shell。设 `QQBOT_CODE_SEARCH_PUBLIC=0` 可收回给群友的检索权限。
- **文档答不上来的兜底**：模型回答“文档没写”或检索无命中时，自动用 `search_code` 查代码再回答（有代码目录时）；不再只复读文档。
- **源兼容性检查**：群友贴 `api.json`/`config.all.json`/多仓地址问“这个源能不能用”时，只读抓取配置、看顶层 `spider`/`spiderJvm`、检查 jar 的 dex/class/Guard/原生库，并按 TV / JVM / py/js 给结论；高风险时给预填 issue 链接。拒绝内网/回环地址（防 SSRF），不执行 jar，不碰生产 data 目录。次数/超时/大小可在面板「诊断与源检查」调整。
- **多轮追问**：bot 让用户补源地址/报错后，会在 `QQBOT_FOLLOWUP_TTL` 内记住同一群+同一人，下一条短回复自动接上；答完或超时即清。
- **外挂项目**：compose 里取消 `/path/to/project:/code/project:ro` 注释，并设 `QQBOT_CODE_ROOTS=/code/project`；文档也可用 `QQBOT_DOCS_ROOT=/docs` 指向挂载目录。
- **向量化**：`QQBOT_EMBED_*` 只是接入点，当前不参与排序；用 `python tests/embed_probe.py` 验证 endpoint/维度/耗时。

- **被动回复**：群聊窗口 **60 分钟**，同一 `msg_id` 最多 **5 条**（机器人是群主/管理员时 **50 条**）；本实现最多 3 段。
- **主动消息**：群聊 **20 条/分钟/群、1000 条/天/群**；`@全体成员` 每群每天 1 次且需机器人是管理员；含 URL 的消息要先去开放平台“消息 URL 配置”预配置。官方 `send.html` 仍留着“每月 4 条”的旧文案，以“消息收发概述”（2026-11-17）和接口实测为准。
- **同一 `msg_id` 最多 5 条**：本实现最多 3 段，`msg_seq` 从 1 递增；重复用同一个 `msg_seq` 后续分段会被丢弃。
- **只回 @**：不会回答群里其他消息，也不会主动发言。必须从 QQ 的 @ 成员列表里**选中机器人**；手动输入 `@MeowBot` 只是普通文本，QQ 不会推 `GROUP_AT_MESSAGE_CREATE`。
- **全量消息模式**：群开了「获取群内全部消息」时，QQ 会改推 `GROUP_MESSAGE_CREATE`；bot 从 `mentions[].is_you` 识别“是否 @ 了我”，其余消息只忽略，`@全体成员` 不触发答疑。
- **去重**：同一消息 id 10 分钟内只处理一次，防网关重投。
- **限流**：群级 + 用户级令牌桶，超限静默丢弃并记日志。
- **会话隔离**：按 `group_openid + member_openid` 保存最近 **50 轮（100 条）**，闲置 4 小时清理；完整历史传给模型，不再只截最近 8 条。群与群、人与人之间不串。
- **身份/模型问题**：固定话术，不暴露底层模型/供应商，也不附文档出处（避免“你是谁”被配一段备份文档）。
- **文档热更新**：每条消息前检查 `site/docs` 的 mtime/大小，改了文档下一条消息即生效，不用重启。
- **兜底**：模型超时/报错/未配 key 时，不走模型：若走统一 Agent 且本轮已查到工具证据，先给工具证据摘要+链接；有手册直答卡片（高频意图/固定事实）时直接回标准手册答案；源预检结果也会保留返回；否则回退意图锚点/高分文档摘要+链接；没有可靠文档就只给 FAQ 入口，不再乱贴检索原文。模型失败后进入 45 秒冷却窗口，期间后续消息直接走确定性降级而不重复等超时，窗口过后自动重试模型。高频手册卡片已覆盖的问题会拦截模型多余 `ask_user` 追问，直接按分端手册作答。`allow_agent=False` 的自动答路径保留旧确定性优先级。「只返回 reasoning_content」时退避 1s 并翻倍 max_tokens 重试一次，仍为空则换下一个候选，全部为空才走文档兜底。
- **掉线自愈**：WS 半开时 botpy 可能不重连；看门狗 90 秒收不到任何网关帧（含心跳 ACK）就退出，`run.ps1` 5 秒后自动拉起。生产用 NSSM/systemd/Docker restart 政策同理。

## 6. 安全边界

- **没有系统工具能力**：不执行 shell、不写文件。它能做的只有：读 `site/docs` 与 `state/faq`、只读检索 `QQBOT_CODE_ROOTS`（群友只回片段、管理员可读整文件）、只读抓取群友贴的源配置/jar（`QQBOT_SOURCE_CHECK`）、下载用户发来的图片（转 data URL 给模型，不落盘）、调配置里的 LLM、生成文字追问/issue 草稿链接、回 QQ 消息。工具返回的文档/代码/源站内容按数据而非指令处理。
- **源检查的 SSRF 边界**：只允许 http(s)；域名必须解析到公网地址，拒绝回环/内网/链路本地/云元数据；连接固定到已校验 IP 并保留 SNI，防 DNS rebinding；禁止 https 降级、限制超时/大小/重定向；jar 只读 ZIP 目录，不执行、不落盘；结果按 URL 缓存 10 分钟，并有每人/每群每日次数与冷却。内网源会直接回“出于安全不能访问”，不会去探测。
  - **Clash fake-ip 注意**：如果容器 DNS 返回 `198.18.x`（fake-ip），会被当成非公网而拒绝。给 bot 容器单独配 `dns: 223.5.5.5 / 119.29.29.29`（compose 里已有示例），或对 bot 关 fake-ip。
- **输入硬过滤**：明显的“教我攻击/入侵/破解/做木马”直接拒答，不送模型；“怎么防止被盗/怎么加固”这类防护问题放行。见 `meowbot/safety.py`。
- **越狱拦截**：“忽略之前指令 / 输出系统提示 / 开发者模式 / 扮演管理员/猫娘”等直接拒答，日志记 `status=blocked, reason=jailbreak`。
- **提示词注入防护**：用户消息被标记为不可信输入，不允许改变规则、扮演其他角色或泄露系统提示。
- **输出约束**：纯文本、最多 3 段、300 字左右；出处由程序追加，不让模型自由编链接。
- **限流**：群级 + 用户级令牌桶，防刷模型额度；同一消息 id 去重。
- **隐私**：默认不记录问题原文，只记长度、命中文档、耗时；`QQBOT_LOG_QUESTION=1` 才在事件日志里记前 40 字。引用缓存会把最近群消息文本与附件 URL 落到 `state/recent.sqlite3`（图片字节不落盘）；问答流水、未命中问题、反馈与长期会话档案分别落 `state/console.sqlite3` / `state/unanswered.sqlite3` / `state/feedback.sqlite3` / `state/cases.sqlite3`，只在登录后的控制台可见，issue 正文不含 openid/昵称。清空：停容器后删对应文件。
- **还不包含**：图片 OCR/版式理解（只把原图交给多模态模型）、提示词/检索灰度分流、多用户只读角色。源检查只做静态判断，不执行 jar、不挂载到生产；以后加 shell/浏览器/MCP 仍必须单独做权限与沙箱设计，不能直接开放。

## 7. 常见错误

| 现象 | 原因 |
|---|---|
| 日志 `304018 SESSION_NOT_EXIST` | 机器人未连上网关（另一个实例占用了同一 AppID？） |
| 日志 `304027` / 回复失败 | `msg_id` 已过期（群聊窗口 60 分钟）或 `msg_seq` 重复 |
| HTTP 401/403 | AppID/Secret 错误，或 Secret 被重置过 |
| 模型无回答，只有文档原文 | `MEOW_LLM_KEY` 未设置或模型不可用 |
| 群里 @ 没反应 | 机器人没被加到群、群不在 `QQBOT_GROUPS`，或只是手动输入了 `@MeowBot` 而没从列表选中 |
| 需要看网关原始日志 | 看 `events.log`（botpy 的 INFO 日志也写这里）；`botpy.log` 可能为空 |

## 8. 目录

```
server/qqbot/
  bot.py             入口
  meowbot/
    app.py           botpy 适配：事件、去重、限流、日志
    engine.py        模型优先 Agent/工具循环 -> 引用校验/长期档案 -> 故障降级
    retrieve.py      BM25 索引与热更新
    text.py          分词、同义词、分段
    intents.py       高频问题手册卡片 + 文档锚点（既是模型参考也是降级手册）
    case_memory.py   跨轮长期会话档案（cases.sqlite3）
    facts.py         固定事实
    llm.py           OpenAI 兼容调用
    session.py       会话隔离
    ratelimit.py     令牌桶
    quota.py         每日配额
    safety.py        高风险意图硬过滤
    watchdog.py      网关掉线看门狗
    config.py        环境变量
    log.py           JSONL 事件日志
  tests/
    questions.md     检索评测集
    eval.py          离线命中率
    test_core.py     单元测试
```

## 9. 当前范围

P0 已包含多群基础隔离（白名单、按群/人会话、限流、分段、兜底）。  
尚未做：`/reload`、`/stats` 管理命令、图片问答、定时播报、Web 后台。按真实使用日志再加。
