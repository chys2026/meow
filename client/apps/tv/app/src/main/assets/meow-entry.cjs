// TV node 入口（wrapper）
//
// nodejs-mobile 一进程只能 node_start 一次（iOS NodeBridge 同款限制），
// 所以弹幕与 Park 服务必须在同一个 node 进程里串起来 —— 与 iOS 的
// meow-entry.cjs 同一形态。失败各自只记日志：弹幕挂了不影响 park，
// park 挂了不影响弹幕，更不带走 App。
//
// 目录约定（NodeService 解压后）：
//   <payload>/launch.js           弹幕启动器（copyLauncher 从 assets 拷）
//   <payload>/node-park/          park 载荷（node-payload-park.zip 解压）
//     ├── park-server.js          HTTP 服务（监听 19332）
//     ├── park-engine.js          引擎
//     ├── park-host.js            Park 契约宿主
//     └── node_modules/linkedom
const path = require('path')
const fs = require('fs')
const { pathToFileURL } = require('url')

/*
 * nodejs-mobile 的 process.execPath 不是可执行文件（与 iOS 同款），
 * sync-fetch 会先 exec 失败再退到 worker —— 每次 req() 白付一次失败。
 * 直接强制 worker 路径（sync-http.js 认这个环境变量）。
 */
process.env.MEOW_SYNC_HTTP = process.env.MEOW_SYNC_HTTP || 'worker'
/*
 * 弹幕与 drpy 同进程：不要在开机时预建 drpy worker（每个 40–80MB），
 * 按需长出来，宁可第一轮搜索多付一次 ~50ms。
 */
process.env.DRPY_PREWARM = process.env.DRPY_PREWARM || '0'

/*
 * launch.js 是 ESM（import 语法），CJS 里 require 会抛 ERR_REQUIRE_ESM ——
 * 必须用动态 import()。import() 返回 Promise，await 后 event loop 继续，
 * 服务（HTTP 监听）挂住进程。
 */
// 共享进程保护：drpy / 弹幕 / park / hgx 任一模块的未捕获异常不能带走整个
// node 进程（用户要的是「弹幕别凉」）。只记日志，进程继续；native 崩溃仍会带走。
process.on('uncaughtException', (e) => console.log('[entry] uncaught: ' + ((e && e.stack) || e)))
process.on('unhandledRejection', (e) => console.log('[entry] unhandled rejection: ' + ((e && e.stack) || e)))

;(async () => {
  // 1) 弹幕服务
  try {
    await import(pathToFileURL(path.join(__dirname, 'launch.js')).href)
    console.log('[entry] danmu started')
  } catch (e) {
    console.log('[entry] danmu failed: ' + (e && e.message))
  }

  // 2) Park 服务（源脚本从 {dataDir}/park-sources 读，导入源包时由 Java 下载）
  //    wrapper 在 files/node-danmu/，dataDir = files/gateway → 相对 ../gateway/park-sources
  try {
    if (!process.env.PARKRT_SOURCES) {
      process.env.PARKRT_SOURCES = path.join(__dirname, '..', 'gateway', 'park-sources')
    }
    // HGhubX 包与状态：包由 Java 的 syncHgxSources 落盘，storage 落在 gateway/hgx-state
    // （持久、和配置同目录，清数据/备份都跟 config 走）。
    if (!process.env.HGXRT_SOURCES) {
      process.env.HGXRT_SOURCES = path.join(__dirname, '..', 'gateway', 'hgx-sources')
    }
    if (!process.env.HGXRT_STATE) {
      process.env.HGXRT_STATE = path.join(__dirname, '..', 'gateway', 'hgx-state')
    }
    // 红果门面数据目录：存 device_id/keystore 与列表缓存。必须放持久可写目录
    // （node-drpy 载荷每次启动整包重解，放载荷目录会每升级一次重新注册设备）。
    if (!process.env.HONGGUO_DATA_DIR) {
      process.env.HONGGUO_DATA_DIR = path.join(__dirname, '..', 'gateway', 'hongguo')
    }
    console.log('[entry] park sources -> ' + process.env.PARKRT_SOURCES)
    console.log('[entry] hgx sources -> ' + process.env.HGXRT_SOURCES)
    const park = path.join(__dirname, 'node-park', 'park-server.js')
    if (fs.existsSync(park)) {
      await import(pathToFileURL(park).href)
      console.log('[entry] park started')
    } else {
      console.log('[entry] park payload missing: ' + park)
    }
  } catch (e) {
    console.log('[entry] park failed: ' + (e && e.message))
  }

  // 3) drpy 服务（普通 `.js` 源的 Node 通道；与 park/hgx 同进程）
  //    端口由 Java 探测后写 node-drpy/port.txt —— node_start 没有 env 参数。
  //    pool 压到 2：每个 worker 40-80MB，TV/低端盒子别把弹幕挤爆；
  //    单任务 6s 超时与后端一致，慢源快速失败而不是拖住线程。
  try {
    const drpyDir = path.join(__dirname, 'node-drpy')
    const drpyEntry = path.join(drpyDir, 'server.js')
    if (fs.existsSync(drpyEntry)) {
      let drpyPort = 19342
      try {
        const p = parseInt(String(fs.readFileSync(path.join(drpyDir, 'port.txt'), 'utf8')).trim(), 10)
        if (p > 0) drpyPort = p
      } catch (e) {
        /* 没端口文件就用默认 */
      }
      process.env.DRPY_PORT = String(drpyPort)
      process.env.DRPY_BIND = '127.0.0.1'
      process.env.DRPY_POOL = process.env.DRPY_POOL || '2'
      process.env.DRPY_TASK_TIMEOUT = process.env.DRPY_TASK_TIMEOUT || '6000'
      process.env.DRPY_MAX_QUEUE = process.env.DRPY_MAX_QUEUE || '20'
      /*
       * 状态文件：node 与网关是两个进程，写不了对方的 policy.json。
       * server.js 在 listen 成功后把 {addr} 写到这里，ApiServer 每次请求前读。
       * 放 gateway 目录是为了清数据/备份配置时一起走。
       */
      if (!process.env.MEOW_DRPY_STATE) {
        process.env.MEOW_DRPY_STATE = path.join(__dirname, '..', 'gateway', 'drpy-runtime.json')
      }
      process.on('exit', () => {
        try { fs.unlinkSync(process.env.MEOW_DRPY_STATE) } catch (e) { /* 文件可能还没写 */ }
      })
      await import(pathToFileURL(drpyEntry).href)
      console.log('[entry] drpy started on ' + drpyPort)
    } else {
      console.log('[entry] drpy payload missing: ' + drpyEntry)
    }
  } catch (e) {
    console.log('[entry] drpy failed: ' + (e && e.message))
  }
})()
