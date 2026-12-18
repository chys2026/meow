# 内置红果短剧内核（vendored）

这里不是 Meow 自研代码，而是把开源项目 **[sunnysky123/hongguo-web](https://github.com/sunnysky123/hongguo-web)**
的服务端核心整段搬进 drpy（Node）运行时，给「红果短剧」内置源用。

- 上游版本：hongguo-web **v1.4.2**
- 上游提交：`35dd1efdeca15aeb898e392d275bb17528844ee4`（2026-12-17）
- 许可：MIT（根目录 `LICENSE`）；`server/src/core/thl-sign.js` 内的签名算法区域
  为 **GPL-3.0-only**（文件头自带 SPDX 标注，来自 never88gone/THLRedGuo 等）。
  Meow 整体是 GPL-3.0-only，兼容；分发时两份许可以及本说明必须保留。
- 零第三方依赖：只 require Node 内置模块（`crypto/fs/http/https/path/url/zlib`），
  所以能跑在 nodejs-mobile 18.20.4（无 JIT/WASM、不能 fork/exec）里。

## 搬了哪些文件

只抄了被 `hongguo-cms.js`（门面）用到的闭包，**没有**抄上游的 `launcher.js` /
`main.js` / `server.js` HTTP 服务 / `download.js` / `share-link.js` / `selftest`：

- `server/src/core/`：`device.js` `keystore.js` `pure-sign.js` `safeguards.js` `spade.js` `mp4.js` `thl-sign.js`
- `server/src/service/`：`client.js` `stream.js` `res.js` `app-source.js` `playback-device.js` `upstream-guard.js`
- `server/src/util/`：`common.js` `config.js` `crypto.js` `http.js` `json.js` `log.js` `season.js`
- `server/config/config.json`（上游接口域名 / 固定 query，缺失会直接不可用）
- `package.json`（仅用于版本号读取）、`LICENSE`

目录结构与上游一一致（`server/drpy/hongguo/server/config/config.json` 正是上游
`Config` 模块按 `__dirname` 推算的默认配置路径），所以后续同步上游只需覆盖文件。

## 唯一改动（补丁）

`server/src/core/keystore.js`：`KEYS_FILE` 支持环境变量 `HONGGUO_DATA_DIR`。
上游把它写死在「进程 cwd」下的 `server/config/apikeys.json`；在 Meow 各端 cwd 不是
插件目录（iOS 是弹幕载荷目录、TV 是 node-danmu 载荷目录，升级会被整包重解），
设备身份（`device_id`）放那里会丢，上游会认为换了设备。Meow 门面在 require 前把
`HONGGUO_DATA_DIR` 指向本机持久目录（`<gateway 或 data>/hongguo`），
`HONGGUO_STREAM_CACHE` 也随 `runtime.data_dir` 落到该目录下的 `stream-cache/`。

## 怎么用

不在本目录里直接 `require('server.js')`。入口是同级的 `../hongguo-cms.js`：
它复用这里的 `service/client` 做搜索/榜单/详情、`service/stream` + `service/res`
做解密与 Range 串流，对外只暴露三个路由（挂载在 drpy `server.js`）：

- `GET /hongguo/cms?ac=list|detail...`：苹果 CMS 门面（Java `CmsSource` / 前端用）
- `GET /hongguo/stream?vid=&q=`：取解密后的单集 mp4（支持 Range）
- `GET /hongguo/health`：内核是否可用（含 device_id 来源、数据目录）