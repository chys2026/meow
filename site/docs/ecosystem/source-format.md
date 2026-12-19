# 源包与配置格式

源包的核心是一个 `config.all.json`。这一页说明它的字段：哪些必填、哪些只在特定端生效、
写错了会怎样。规范源包以 CatVod **dex** 为主入口。

::: warning 只为排障与自制源包
这里描述的是 CatVod / TVBox / Fongmi 系的通用配置格式。项目不提供任何真实配置，
示例中的域名与令牌都是占位符。
:::

::: tip 只想快速起点源服务？不用自制源包
社区维护的源服务镜像一条命令起（默认五仓、349 个站点条目），命令与坑位见
[导入源包 · 现成的源服务镜像](/guide/source-pack#现成的源服务镜像)。
本页「[源服务](#源服务-一个静态-nginx-目录)」一节则讲目录结构、字段规则与校验脚本。
:::

## 顶层结构

```json
{
  "spider": "https://example.com/spider-dex.jar;md5;<32位小写hex>",
  "sites": [],
  "parses": [],
  "lives": [],
  "rules": [],
  "ads": [],
  "proxy": [],
  "hosts": [],
  "doh": [],
  "headers": [],
  "parkSources": "https://example.com/packs/18no/park-sources/",
  "hgxSources": "https://example.com/packs/18no/hgx-sources/",
  "hppSources": "https://example.com/packs/18no/hpp-sources/"
}
```

| 键 | 必需 | 作用 |
|---|---|---|
| `spider` | 视源而定 | 爬虫 **dex** jar 地址；格式 `url;md5;<hex>` |
| `spiderJvm` | 否 | 猫窝自定义：可选的 class jar，JVM 优先读它；Fongmi/TV 忽略 |
| `sites` | ✅ | 站点表 |
| `parses` | ✅ | 解析器表 |
| `lives` | | 直播表 |
| `rules` | | HLS 分片广告过滤 |
| `ads` | | 整域屏蔽 |
| `proxy` | | 强制走代理的 host |
| `hosts` | | DNS 改写 |
| `doh` | | DNS over HTTPS |
| `headers` | | 默认请求头（Web / PC 扁平表，TV / Fongmi 按 host） |
| `parkSources` | 否 | 猫窝自定义：Park 源脚本目录（源服务的 `park-sources/`），导入时按目录里的 `index.json` 下载到本地；`park:` 开头的站点靠它取脚本 |
| `hgxSources` | 否 | 猫窝自定义：HGhubX 源包目录，导入时按 `index.json` 下载并校验，`hgx:` 站点靠它取包 |
| `hppSources` | 否 | 猫窝自定义：HPP 插件目录（单文件 ES 模块），`hpp:` 站点靠它取脚本 |

## `spider`

```
"spider": "https://example.com/spider-dex.jar;md5;d41d8cd98f00b204e9800998ecf8427e"
```

- 分号后是**该 jar 文件本身**的 MD5
- 已有同 MD5 缓存时复用，不重复下载
- 下载后 MD5 不匹配**拒绝加载**，不会用半截文件启动
- **规范要求 jar URL 必须带 `;md5;`**（或用版本化文件名）；不写会导致换 jar 后
  客户端继续用旧缓存

## `sites`

```json
{
  "key": "示例站",
  "name": "示例站",
  "type": 3,
  "api": "csp_Example",
  "ext": "com.example.app",
  "searchable": 1,
  "changeable": 1,
  "hide": 0,
  "indexs": 1,
  "timeout": 20
}
```

| 字段 | 说明 |
|---|---|
| `key` | **必须唯一**；同一个 jar 多个 ext 时要起不同 key（如 `Bili`、`Bili#2`） |
| `name` | 展示名 |
| `api` | `csp_XXX` 走 jar；脚本地址（`.js` / `.mjs`，可带 `?v=3`）走 drpy；`.py` / `py:` 走 Python 运行时；`park:<key>` 走内置 Park 引擎；`hgx:<id>` 走 HGhubX 引擎；`hpp:<id>` 走 HPP 引擎；`cat:node` 为猫源导入后生成的站点形态；其余 http(s) 当 CMS 直连 |
| `type` | CatVod 约定；`1` 表示 CMS 直连，`3` 表示 jar |
| `ext` | 传给 spider 的扩展参数；drpy 的 `./json/xxx.json` 会按配置文件地址补成绝对 URL |
| `searchable` | 是否参与聚合搜索 |
| `hide` | 是否在列表隐藏（仅 CatVod/Fongmi 客户端生效；猫窝宿主导入时丢弃） |
| `jar` | 可选：站点级 **dex** jar 地址；省略时由顶层 `spider` 提供 |

::: tip 站点 jar 可以省略
TV/Fongmi 在站点没有 `jar` 时会回退到顶层 `spider`；JVM 则优先 `spiderJvm`，
没有就用 `spider` 走 dex2jvm。只有某站确实需要另一个 dex jar 时才写站点级 `jar`。
:::

## `parses`

```json
[
  { "name": "Json聚合", "type": 3, "url": "Demo" },
  { "name": "Web聚合", "type": 3, "url": "Web" },
  { "name": "示例解析", "type": 1, "url": "https://example.com/parse?url=",
    "ext": { "flag": ["qq", "qiyi", "youku"] } }
]
```

| `type` | 行为 | 后端可行性 |
|---|---|---|
| `0` | WebView 嗅探 | ⚠️ Web/PC 用服务端抓 HTML 近似（苹果CMS `player_aaaa` / JSON 塞 m3u8）；纯 JS 拼地址拿不到 |
| `1` | `GET parseUrl + target` | ✅ |
| `2` | jar 的 `Json<Key>.parse` | 需要 jar 里有对应类 |
| `3` | jar 的 `Mix<Key>.parse` | 同上 |
| `4` | 超级解析（并发） | ❌ 猫窝后端当前不执行（`serverSideParse` 只收 0–3） |

`ext.flag` 是优先适配：命中 flag 的解析器优先；若一条都没命中会回退到全部可用 type（不是硬白名单）。flag 必须原样透传。

## `lives`

```json
[
  {
    "name": "示例直播",
    "type": 0,
    "url": "https://example.com/live.m3u",
    "epg": "https://example.com/epg.xml.gz",
    "ua": "okhttp/3.8.1",
    "timeout": 10,
    "playerType": 2
  }
]
```

- `type: 0`：纯 M3U / TXT
- `type: 3`：走 spider（jar 里要有 `Live` 类）
- `epg` 可选；客户端当前不解析节目单，写不写都不影响播放（见 [点播与直播](/guide/vod-live#节目单-epg)）

## `rules`：HLS 分片广告过滤

```json
[
  {
    "name": "示例规则",
    "hosts": ["lz", "ffzy"],
    "regex": ["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6.666667,[\\s\\S]*?#EXT-X-DISCONTINUITY"]
  }
]
```

语义：播放的 m3u8 host **包含** `hosts` 任一项时，用 `regex` 从清单里删掉匹配片段。
`rules` 与 `ads` 默认关闭，需在设置页打开「广告分片过滤」（`policy.filterAds=true`）才生效。

::: warning `hosts` 是子串匹配
`"lz"` 会匹配 `hd.lz.example.com`。写得太短会误伤正常分片。
:::

另有一层 `ads` 是整域拒绝（`["static-ad.example.com"]`），与 `rules` 语义不同，
不要混用。

## `proxy`：强制代理

```json
["raw.githubusercontent.com", "googlevideo.com", ".*nivod.*"]
```

命中的请求强制走客户端代理：TV / Fongmi 读这份表并自行代理；Web / PC 后端只把它
透传给 CatVod 配置，不按此表代理。支持正则（如 `.*nivod.*`）。

> 这是**源配置里的按 host 代理表**；应用自己的全局出站代理在设置页「网络与加速 → 代理」
> （存 `policy.json`），两者不是一回事。全局代理对所有后端出站生效，局域网/本机仍直连。

## `hosts`：DNS 改写

```json
[
  "hls.example.com=hls.example.com.cdn.example.net",
  "cdn9.example.xyz=gcore.jsdelivr.net"
]
```

格式 `<原域名>=<替换域名>`。注意这是**域名改写不是代理**：请求仍直连，只换解析结果。
常用于限区域源与绕开不可达域名。

## `doh`：DNS over HTTPS

```json
[{ "name": "Google", "url": "https://dns.google/dns-query", "ips": ["8.8.4.4", "8.8.8.8"] }]
```

`ips` 是 DoH 服务的**引导 IP**，避免「解析 DoH 域名本身又要 DNS」的循环。

## `headers`：默认请求头

Web / PC 后端读扁平表（全局生效，不按 host 过滤）：

```json
[{ "User-Agent": "okHttp/Mod-1.5.0.0" }]
```

TV / Fongmi 读标准 `Header[]` 结构（按 host 匹配）：

```json
[{ "host": "hls.example.com", "header": { "User-Agent": "okHttp/Mod-1.5.0.0" } }]
```

某些源校验特定 UA 或 Referer，在这里补；spider 自己带的头优先。

## 多仓索引

```json
{
  "urls": [
    { "url": "https://example.com/site-a/config.json", "name": "仓 A" },
    "https://example.com/site-b/config.json"
  ]
}
```

两种写法都认：对象 `{url,name}` 与**裸字符串**（影视仓/饭太硬生态常见）。
裸字符串没有名字时，仓名取 URL 的主机名。

导入时**只取第一个仓**（与 Fongmi 的 `VodConfig.parseDepot` 一致）；其余仓在
「多仓探测」列表里给出，点「切到这个仓」再导入——同一时刻只有一个仓生效。
多仓本质是收藏夹，全部合并会让同名站点互相覆盖、搜索目标翻几倍。

探测结果会落盘到数据目录的 `config.depot.json`（索引地址、仓列表、当前仓、
探测时间），所以**重启后设置页仍能直接列仓切换**，不用重新粘贴索引地址；
列表超过 24 小时只提示刷新，不会自动删。

## 伪装配置：图片包与 base64

生态里配置常被伪装成非 JSON，后端会剥两层：

- **图片包**：JPEG 头 + `**` + base64 JSON（饭太硬 `/tv` 实测）。取最后一个 `**`
  之后的尾巴，先按 JSON 试、再按 base64（MIME/URL 两种字母表）解。
- **整段 base64**：解出来必须是 JSON 才算，否则报原始解析错误。

导入失败时看提示「返回的不是 JSON（可能是加密/二进制内容）」——先确认地址返回的是
配置本身，而不是网页或加密包。

## 苹果CMS 直连

站点写成：

```json
{ "key": "示例CMS", "name": "示例CMS", "type": 1, "api": "https://example.com/api.php/provide/vod" }
```

后端按 CMS 协议直接拉 `ac=list` / `ac=detail`，不需要 jar。

两个实测坑：

- `ac=detail` 返回里通常**没有** `vod_play_url` 数组那种结构，播放信息要看具体站实现
- 多数站**静默忽略** `type_id`：请求分类后要校验返回条目的 `type_id` 是否等于请求值，
  不认就只提供「最新更新」

## 猫源入口（`.js.md5`）

**猫源**（猫爪 / 猫影视 / xiugou-tv 系 Node 整包配置源）不是一份 `config.all.json`，
导入时直接把入口地址作为配置地址填进「设置 → 搜索与源」即可：

```text
https://example.com/cat/index.js.md5
```

入口 URL 必须以 `.js.md5` 结尾。1.6.2 起后端会按约定推导并校验同目录下的文件：

| 地址 | 作用 |
|---|---|
| `index.js.md5` | 入口校验文件，内容是 `index.js` 的 MD5 |
| `index.js` | 引导壳，下载后按 MD5 校验 |
| `index.config.js.md5` | 配置校验文件，内容是 `index.config.js` 的 MD5 |
| `index.config.js` | 引导配置，校验后启动猫源 bundle 并读取它的 `/config` |

导入流程复用普通配置源的「读取预览 → 确认导入 → 合并/替换/冲突处理 → 备份」整条链路。
后端会把猫源 `/config` 里的启用站点展开成标准的 `sites` 表（`api` 为 `cat:node`，
`key` 自动带 `cat_<源哈希>_` 前缀避免多个猫源互相覆盖）。常见误解：

- **填的是 `.js.md5`，不是 `index.js`**：`index.js` 是引导脚本本体，不是配置入口。
- 猫源需要 **Node 运行时**（TV 装 Node 模块；PC 先装 Node 再装 drpy；Docker 用 drpy 容器；
  iOS 走随包 Node payload），QuickJS 不能运行猫源。
- 首次导入会下载校验索引文件、引导脚本、配置和远程真身 bundle，耗时取决于网络；
  入口、引导文件或真身域名不可达/被 DNS 拦截时，导入会直接报错而不写入半截配置。
- 猫源脚本由独立 Worker 加载执行，支持首页、分类、搜索、详情、播放与多清晰度；是否提供
  弹幕取决于猫源本身，不保证每部片都有。

## 源服务：一个静态 nginx 目录

源服务不解析配置，也不改 jar，只做两件事：**按原样提供 JSON，按原样提供 jar**。

```text
sources/
├── config.all.json       # 唯一入口（单仓）或多仓索引 {"urls":[…]}
├── source-pack.json      # 产物清单 / hash / profile
├── spider-dex.jar        # 主爬虫（dex）
├── spider.jar            # 主爬虫 class 版（旧 JVM 兼容，可选）
├── spider-ext-dex.jar    # 站点级扩展爬虫（dex，可选）
├── spider-ext.jar        # 站点级扩展 class 版（旧 JVM 兼容，可选）
├── config.jvm.json       # 旧 JVM 兼容 profile（可选）
├── config.tv.json        # 旧 TV 兼容 profile（可选）
├── packs/                # 多仓：每仓一套配置 + jar（可选）
│   └── <仓名>/
│       ├── config.all.json
│       ├── spider-ext-dex.jar
│       └── park-sources/     # Park 源脚本（index.json + <key>.js）
└── SHA256SUMS.txt
```

### 目录/字段规则

| 规则 | 要求 |
|---|---|
| 唯一入口 | `config.all.json` |
| 顶层 `spider` | 绝对 `http(s)` URL，必须是 **dex** jar，带 `;md5;` |
| 站点级 `jar` | 可选；省略用顶层；写了必须是 **dex** |
| `spiderJvm` | 可选 class jar，仅 JVM 优化/旧版兼容；Fongmi/TV 忽略 |
| 地址 | 禁止 `file:`、相对路径、`127.0.0.1`、`localhost` |
| 缓存 | 配置 `Cache-Control: no-cache`；jar URL 带 md5/版本号 |
| 编码 | UTF-8，无 BOM |
| 扩展爬虫 | 独立站点用站点级 `jar`；不要假设它会自动合并进主 jar |

### `api` 与 `jar` 的关系

```text
站点有 jar → 用站点 jar 找 api 对应的类
站点无 jar → 用顶层 spider 主 jar 找
```

`api: "csp_AppRJ"` 映射到 `com.github.catvod.spider.AppRJ`。  
`key` / `name` 只用于展示和唯一标识，**不参与选类**。

### `park-sources/`（Park 源脚本）

`parkSources` 指向的目录，**必须带 `index.json`**（文件名数组），客户端导入时按它逐个下载：

```json
["huangdou.js", "xhamster.js", "sources.json"]
```

| 规则 | 要求 |
|---|---|
| 文件名 | 只接受 `<key>.js`（`[a-z0-9_-]+`）与 `sources.json`，其余忽略（防路径穿越） |
| 内容 | `.js` 必须含 `Park.register`，否则不落盘 |
| 落点 | 导入后存到数据目录 `{dataDir}/park-sources`（PC 为 `{appData}/data/park-sources`），Park 引擎按 `PARKRT_SOURCES` 读 |
| 更新 | 重导即更新（与 jar 同一套语义，单个文件失败跳过、不阻断导入） |

`park:` 站点的脚本 key 就是文件名去掉 `.js`：`api: "park:huangdou"` → `huangdou.js`。

### `source-pack.json`

机器可读清单，源服务健康检查和校验脚本依赖它：

```json
{
  "schema": "meow-source-pack/1",
  "entry": "config.all.json",
  "primaryRuntime": "dex",
  "profiles": {
    "all": { "config": "config.all.json", "runtimes": ["fongmi", "android", "jvm"] }
  },
  "artifacts": [
    {
      "name": "spider-dex.jar",
      "role": "dex-spider",
      "bytes": 820924,
      "md5": "<md5>",
      "sha256": "<sha256>"
    }
  ]
}
```

### 跑起来 / 自己做镜像

官方镜像、挂载自有源包、用公开骨架自建镜像，三条路、加仓加直播、落地页入口与排错
都收在独立一页：[源服务镜像（使用 / 自制）](/ecosystem/source-service)。

- **官方镜像**：一条 `docker run`，内置默认源，不挂载就能用；
- **挂载源包**：`-v /path/to/sources:/mounted-sources:ro`，不重建镜像；
- **自建镜像**：公开骨架 + 自己的 `default-sources` + `docker build`。

本页只保留配置格式与字段规则；镜像怎么跑、怎么二开看上面那页。

### 校验与更新

```bash
python3 deploy/source-pack/validate.py --dir /path/to/sources \
  --base-url http://<HOST>:18080
```

更新 jar 时：

1. 替换文件；
2. 重算 md5，更新 `config.all.json` 的 `spider`（及站点级 `jar`）；
3. 更新 `source-pack.json` / `SHA256SUMS.txt`；
4. 跑校验脚本和 `curl` 回验。

换挂载源包文件后要重启容器（原因见上一节）；改镜像自带源或 nginx 规则要改 `default-sources/` /
`nginx.sources.conf` 后重新 `docker build`（骨架在公开库，默认源数据在私仓）。

### Fongmi 兼容提示

- `spiderJvm` 是未知字段，Fongmi 忽略，不影响 dex 导入。
- 猫窝 `proxy` 是字符串数组；Fongmi 期望对象数组，会忽略；给第三方用时可以删掉。
- `parses` 里的 `Demo` / `Web` 是猫窝内置名；给 Fongmi 用时改成标准解析 URL。
- 站点级 `jar` 必须是 dex；class-only 站点 jar 在 Fongmi/TV 上无法加载。

## 排障顺序

配置导入后不生效时，按这个顺序查：

1. JSON 本身是否合法（多余的逗号、注释、BOM）
2. `sites[].key` 是否重复
3. `api` 前缀与形态是否匹配（`csp_` / `.js` / CMS URL）
4. `spider` 的 MD5 是否与文件一致
5. 站点级 `jar` 是不是误用了 class（TV/Fongmi 只认 dex）、有没有漏
6. 地址是否是 `127.0.0.1`（在电视/容器里指设备自己）

更细的字段语义与 Fongmi 消费路径见开发文档 [TV 接入与 Fongmi](/dev/tv-integration)。
