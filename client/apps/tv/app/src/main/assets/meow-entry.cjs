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
 * 数据根目录必须从 Java 明确写入的 app-files.txt 读，不能假设 payload 一定在
 * files/node-danmu：弹幕载荷可独立下载到 files/danmu-payload/<ver>，此时
 * __dirname/../gateway 会落到 files/danmu-payload/gateway（不存在），导致
 * PARKRT_SOURCES 等路径全部错位、park-engine 在 require 时直接抛错，最终
 * park 与 drpy 都不监听、红果整站空。
 */
function resolveFilesDir() {
  try {
    const marker = path.join(__dirname, 'app-files.txt')
    if (fs.existsSync(marker)) {
      const s = fs.readFileSync(marker, 'utf8').trim()
      if (s) return s
    }
  } catch (_) {
    /* 旧壳没写标记，退回目录结构推断 */
  }
  const parent = path.resolve(__dirname, '..')
  if (path.basename(parent) === 'files') return parent
  return path.resolve(parent, '..')
}
const FILES_DIR = resolveFilesDir()
const GATEWAY_DIR = path.join(FILES_DIR, 'gateway')

function envDefault(key, value) {
  if (!process.env[key]) process.env[key] = value
}

/*
 * 移动端引擎数据目录：wrapper 的 __dirname 取决于载荷来源（bundled 或下载版），
 * 统一以 FILES_DIR/gateway 为准。源脚本/状态放持久目录，不随载荷升级丢失。
 * cache 显式落到 gateway 下：Android 没有可写的 /tmp 和 /data/park-cache，
 * park-engine 默认值会 mkdirSync/mkdtempSync 直接抛错。
 */
envDefault('PARKRT_SOURCES', path.join(GATEWAY_DIR, 'park-sources'))
envDefault('HGXRT_SOURCES', path.join(GATEWAY_DIR, 'hgx-sources'))
envDefault('HGXRT_STATE', path.join(GATEWAY_DIR, 'hgx-state'))
envDefault('HPPRT_SOURCES', path.join(GATEWAY_DIR, 'hpp-sources'))
envDefault('HPPRT_STATE', path.join(GATEWAY_DIR, 'hpp-state'))
envDefault('PARKRT_CACHE', path.join(GATEWAY_DIR, 'cache', 'park'))
envDefault('HGXRT_CACHE', path.join(GATEWAY_DIR, 'cache', 'hgx'))
envDefault('HPPRT_CACHE', path.join(GATEWAY_DIR, 'cache', 'hpp'))
envDefault('HONGGUO_DATA_DIR', path.join(GATEWAY_DIR, 'hongguo'))
envDefault('CATRT_DATA', path.join(GATEWAY_DIR, 'catnode'))
envDefault('MEOW_DRPY_STATE', path.join(GATEWAY_DIR, 'drpy-runtime.json'))

/** 把关键失败同步到 App 的跨进程日志（投影仪没有 logcat，只能靠这个看现场）。 */
function procLog(level, tag, msg) {
  try {
    const dir = path.join(FILES_DIR, 'logs')
    fs.mkdirSync(dir, { recursive: true })
    const line = Date.now() + '|' + level + '|' + tag + '|'
      + String(msg).replace(/\r/g, ' ').replace(/\n/g, ' ⏎ ') + '\n'
    fs.appendFileSync(path.join(dir, 'process.log'), line)
  } catch (_) {
    /* 日志失败不影响启动 */
  }
}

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
process.on('uncaughtException', (e) => {
  console.log('[entry] uncaught: ' + ((e && e.stack) || e))
  procLog('error', 'node-js', 'uncaught: ' + ((e && e.stack) || e))
})
process.on('unhandledRejection', (e) => {
  console.log('[entry] unhandled rejection: ' + ((e && e.stack) || e))
  procLog('error', 'node-js', 'unhandledRejection: ' + ((e && e.stack) || e))
})

procLog('info', 'node-js', 'entry boot __dirname=' + __dirname + ' files=' + FILES_DIR)

;(async () => {
  // 1) 弹幕服务
  try {
    await import(pathToFileURL(path.join(__dirname, 'launch.js')).href)
    console.log('[entry] danmu started')
  } catch (e) {
    console.log('[entry] danmu failed: ' + (e && e.message))
    procLog('error', 'node-js', 'danmu failed: ' + ((e && e.stack) || e))
  }

  // 2) Park 服务（源脚本从 {gateway}/park-sources 读，导入源包时由 Java 下载）
  try {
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
    procLog('error', 'node-js', 'park failed: ' + ((e && e.stack) || e))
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
      process.on('exit', () => {
        try { fs.unlinkSync(process.env.MEOW_DRPY_STATE) } catch (e) { /* 文件可能还没写 */ }
      })
      await import(pathToFileURL(drpyEntry).href)
      console.log('[entry] drpy started on ' + drpyPort)
      procLog('info', 'node-js', 'drpy started on ' + drpyPort)
    } else {
      console.log('[entry] drpy payload missing: ' + drpyEntry)
      procLog('warn', 'node-js', 'drpy payload missing: ' + drpyEntry)
    }
  } catch (e) {
    console.log('[entry] drpy failed: ' + (e && e.message))
    procLog('error', 'node-js', 'drpy failed: ' + ((e && e.stack) || e))
  }
})()
