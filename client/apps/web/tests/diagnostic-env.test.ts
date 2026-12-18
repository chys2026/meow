import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { collectClientEnv } from '../src/compat/diagnosticEnv'
import {
  buildDiagnosticSnapshot,
  envGroups,
  formatDiagnosticEnvText,
  sanitizeEndpoint,
  type DiagnosticSnapshot,
} from '../src/utils/diagnosticEnv'

const ROOT = join(__dirname, '..')
const ORIGINAL_UA = navigator.userAgent

function resetEnv(): void {
  document.documentElement.dataset.shell = 'web'
  document.documentElement.dataset.form = 'desktop'
  delete (window as any).__TAURI_INTERNALS__
  delete (window as any).__TAURI__
  delete (window as any).meowTv
  delete (window as any).meowIos
  localStorage.clear()
}

afterEach(() => {
  resetEnv()
  try {
    delete (navigator as any).userAgentData
  } catch {
    /* ignore */
  }
  try {
    Object.defineProperty(navigator, 'userAgent', { configurable: true, value: ORIGINAL_UA })
  } catch {
    /* ignore */
  }
})

describe('本机环境采集：原生信息与降级口径', () => {
  it('TV deviceInfo() 提供内核/架构/位数/WebView 与构建号', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'tv'
    document.documentElement.dataset.form = 'tv-large'
    ;(window as any).meowTv = {
      deviceInfo: () =>
        JSON.stringify({
          manufacturer: 'Xiaomi',
          model: 'MiTV-4',
          android: '9',
          sdk: 28,
          kernel: '4.9.233-perf',
          arch: 'arm64-v8a',
          abis: ['arm64-v8a', 'armeabi-v7a'],
          bits: 64,
          webview: 'Android WebView 66.0.3359.158',
          webviewKernel: 'Chromium 66.0.3359.158',
          appVersion: '1.5.14',
          appBuild: 1514,
        }),
    }
    const env = await collectClientEnv()
    expect(env.shell).toBe('tv')
    expect(env.simulatedTo).toBeNull()
    expect(env.deviceModel).toBe('Xiaomi MiTV-4')
    expect(env.osName).toContain('Android 9')
    expect(env.osName).toContain('SDK 28')
    expect(env.kernel).toBe('4.9.233-perf')
    expect(env.arch).toBe('arm64')
    expect(env.bits).toBe('64 位')
    expect(env.engine).toBe('Android WebView 66.0.3359.158')
    expect(env.webviewKernel).toBe('Chromium 66.0.3359.158')
    expect(env.shellVersion).toBe('1.5.14')
    expect(env.shellBuild).toBe('1514')
  })

  it('旧版 TV 壳没有 deviceInfo()：不猜内核/架构/位数', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'tv'
    ;(window as any).meowTv = { appVersion: () => '1.2.0' }
    const env = await collectClientEnv()
    expect(env.shellVersion).toBe('1.2.0')
    expect(env.kernel).toBe('未知（旧版壳未提供）')
    expect(env.arch).toBe('未知（旧版壳未提供）')
    expect(env.bits).toBe('未知（旧版壳未提供）')
  })

  it('iOS 桥的系统/内核/架构/构建字段直接透传', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'ios'
    document.documentElement.dataset.form = 'phone'
    ;(window as any).meowIos = {
      version: '1.5.14',
      build: '1514',
      systemName: 'iOS',
      systemVersion: '18.1',
      deviceModel: 'iPhone',
      machine: 'iPhone16,1',
      kernel: 'Darwin 24.1.0',
      arch: 'arm64',
      bits: 64,
      engine: 'WKWebView (WebKit)',
      runtime: 'OpenJDK 9 Zero',
    }
    const env = await collectClientEnv()
    expect(env.shell).toBe('ios')
    expect(env.deviceModel).toBe('iPhone (iPhone16,1)')
    expect(env.osName).toBe('iOS 18.1')
    expect(env.kernel).toBe('Darwin 24.1.0')
    expect(env.arch).toBe('arm64')
    expect(env.bits).toBe('64 位')
    expect(env.engine).toBe('WKWebView (WebKit)')
    expect(env.shellBuild).toBe('1514')
    expect(env.runtime).toBe('OpenJDK 9 Zero')
  })

  it('PC Tauri(WebView2)：识别 Chromium 内核版本，不冒充 Edge 浏览器', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'tauri'
    ;(window as any).__TAURI_INTERNALS__ = {}
    Object.defineProperty(navigator, 'userAgent', {
      configurable: true,
      value:
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.86 Safari/537.36 Edg/131.0.2903.86',
    })
    const env = await collectClientEnv({
      platform: 'windows-x64',
      os: 'Windows',
      osVersion: '11 23H2',
      kernel: '10.0.26100',
      arch: 'x64',
      bits: 64,
      appVersion: '1.5.14',
      build: '1514',
    })
    expect(env.webviewKernel).toBe('Chromium 131.0.6778.86')
    expect(env.engine).toBe('WebView2 (Chromium 131.0.6778.86)')
  })

  it('fnOS 托管页：识别 fpk，展示应用版本与 Java/Node/Python 依赖', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'fpk'
    document.documentElement.dataset.form = 'desktop'
    const env = await collectClientEnv(undefined, {
      installedVersion: '1.5.14',
      info: {
        app: 'meow',
        version: '1.5.14',
        deps: {
          java: { ok: true, version: '21.0.2' },
          node: { ok: false, version: null },
          python: { ok: true, version: '3.12.4' },
        },
      },
    })
    expect(env.shell).toBe('fpk')
    expect(env.shellVersion).toBe('1.5.14')
    expect(env.runtime).toBe('fnOS 依赖：Java 21.0.2 · Node 缺失 · Python 3.12.4')
    // 芯片架构/内核仍属浏览器所在机器，不能被 NAS 依赖顶替
    expect(env.kernel).toBe('未知（浏览器不提供）')
  })

  it('Web 浏览器：UA-CH 补系统/架构/位数，内核明确写未知', async () => {
    resetEnv()
    Object.defineProperty(navigator, 'userAgentData', {
      configurable: true,
      value: {
        platform: 'Windows',
        brands: [{ brand: 'Google Chrome', version: '131.0.6778.86' }],
        getHighEntropyValues: async () => ({
          architecture: 'x86',
          bitness: '64',
          platformVersion: '15.0.0',
          uaFullVersion: '131.0.6778.86',
          fullVersionList: [{ brand: 'Google Chrome', version: '131.0.6778.86' }],
        }),
      },
    })
    const env = await collectClientEnv()
    expect(env.shell).toBe('web')
    expect(env.osName).toBe('Windows 11 (15.0.0)')
    expect(env.arch).toBe('x86')
    expect(env.bits).toBe('64 位')
    expect(env.engine).toBe('Chrome 131.0.6778.86 (Chromium)')
    expect(env.webviewKernel).toBe('Chromium 131.0.6778.86')
    expect(env.kernel).toBe('未知（浏览器不提供）')
  })
})

describe('本机环境快照与文本', () => {
  it('地址脱敏去掉用户信息、query 和 hash', () => {
    expect(sanitizeEndpoint('http://user:pass@192.168.1.2:9979/base/?token=abc#x')).toBe(
      'http://192.168.1.2:9979/base',
    )
    expect(sanitizeEndpoint('')).toBe('')
  })

  it('后端 env 解析为可读宿主信息并纳入复制文本', async () => {
    resetEnv()
    const snap = await buildDiagnosticSnapshot({
      profile: { provider: 'remote', base: 'http://u:p@10.0.0.2:9979/?token=x', mode: '' },
      boot: null,
      health: {
        ok: true,
        version: '1.5.14',
        docker: true,
        uptime: 90061,
        heapMaxMB: 256,
        heapUsedMB: 80,
        threads: 42,
        dataDir: '/data/meow',
        authRequired: true,
        authSource: 'env',
        now: Date.now() + 120_000,
        sites: 48,
        configuredSites: 50,
        ext: 12,
        disabledCount: 1,
        spiderJar: true,
        capabilities: ['trace'],
        jsRuntimeBreaker: 'closed',
        jsRuntimePy: 'no',
        jsRuntimeFails: 0,
        pyRuntimeState: 'running',
        env: {
          os: 'Linux',
          osRelease: 'Debian GNU/Linux 12',
          kernel: '6.1.0-fnos',
          arch: 'amd64',
          bits: '64',
          java: '17.0.9',
          javaVendor: 'Eclipse Adoptium',
        },
      } as any,
      skipFetch: true,
    })
    const groups = envGroups(snap)
    const backend = groups.find((g) => g.title === '当前后端')!
    const map = Object.fromEntries(backend.rows.map((r) => [r.label, r.value]))
    expect(map['类型']).toBe('外部后端（手填地址） · 已连接')
    expect(map['地址']).toBe('http://10.0.0.2:9979')
    expect(map['版本/部署']).toBe('1.5.14 · Docker 容器')
    expect(map['宿主']).toBe('系统 Debian GNU/Linux 12 · 内核 6.1.0-fnos · x64 / 64 位')
    expect(map['JVM/资源']).toContain('Java 17.0.9')
    expect(map['JVM/资源']).toContain('堆上限 256MB（已用 80MB）')
    expect(map['JVM/资源']).toContain('线程 42')
    expect(map['源与站点']).toContain('站点 48')
    expect(map['源与站点']).toContain('配置 50')
    expect(map['源与站点']).toContain('jar 正常')
    expect(map['鉴权']).toBe('已开启（环境变量）')
    expect(map['时钟偏差']).toContain('本机慢')
    expect(map['数据目录']).toBe('/data/meow')

    const runtime = groups.find((g) => g.title === '运行时')!
    const runtimeMap = Object.fromEntries(runtime.rows.map((r) => [r.label, r.value]))
    expect(runtimeMap['JS 熔断']).toBe('closed（未熔断）')
    expect(runtimeMap['PY 能力']).toBe('不支持')
    expect(runtimeMap['Python 引擎']).toBe('运行中')
    expect(groups.find((g) => g.title === '运行时与插件')).toBeUndefined()
    const pluginGroup = groups.find((g) => g.title === '插件')!
    expect(pluginGroup.rows[0].value).toContain('当前端不使用本机插件')

    const text = formatDiagnosticEnvText(snap)
    expect(text).toContain('## 猫窝运行环境')
    expect(text).toContain('WebView 内核:')
    expect(text).toContain('后端宿主: 系统 Debian GNU/Linux 12')
    expect(text).toContain('源与站点: 站点 48')
    expect(text).toContain('鉴权: 已开启（环境变量）')
    expect(text).toContain('时钟偏差:')
    expect(text).toContain('数据目录: /data/meow')
    expect(text).toContain('当前后端: 外部后端（手填地址） · 已连接')
    expect(text).not.toContain('token=')
    expect(text).not.toContain('u:p@')
  })

  it('后端部署形态优先读 env.deploy：k3s/containerd 不误报宿主机', async () => {
    resetEnv()
    const snap = await buildDiagnosticSnapshot({
      profile: { provider: 'same-origin', base: '', mode: '' },
      boot: null,
      health: {
        ok: true,
        version: '1.5.14',
        docker: false,
        env: { os: 'Linux', osRelease: 'Debian 12', deploy: 'kubernetes' },
      } as any,
      skipFetch: true,
    })
    const backend = envGroups(snap).find((g) => g.title === '当前后端')!
    expect(backend.rows.find((r) => r.label === '版本/部署')?.value).toBe('1.5.14 · Kubernetes 容器')

    const embedded = await buildDiagnosticSnapshot({
      profile: { provider: 'ios-embedded', base: 'http://127.0.0.1:9978', mode: '' },
      boot: null,
      health: { ok: true, version: '1.5.14', docker: false } as any,
      skipFetch: true,
    })
    const eb = envGroups(embedded).find((g) => g.title === '当前后端')!
    expect(eb.rows.find((r) => r.label === '版本/部署')?.value).toBe('1.5.14 · 端内进程')
  })

  it('PC 外部后端时额外展示本机插件状态；模拟身份明确标记', () => {
    const snap: DiagnosticSnapshot = {
      generatedAt: 1_700_000_000_000,
      client: {
        shell: 'tauri',
        realShell: 'web',
        simulatedTo: 'tauri',
        form: 'desktop',
        deviceModel: 'PC',
        osName: 'Windows 11 · 10.0.22631',
        kernel: '10.0.22631',
        arch: 'x64',
        bits: '64 位',
        engine: 'Edge 131.0 (Chromium)',
        webviewKernel: 'Chromium 131.0.6778.86',
        viewport: '1440×900 · DPR 1',
        shellVersion: '1.5.14',
        shellBuild: '未知（旧版壳未提供）',
        webVersion: '1.5.14',
        runtime: '未知（旧版壳未提供）',
      },
      backend: {
        provider: 'remote',
        providerLabel: '外部后端（手填地址）',
        base: 'http://nas:9979',
        pageOrigin: 'http://localhost:5173',
        connected: true,
        healthOk: true,
        version: '1.5.14',
        deploy: 'Docker 容器',
        os: 'Linux',
        kernel: '6.1.0',
        arch: 'arm64',
        bits: '64 位',
        java: 'Java 17 · 堆上限 256MB',
        heapMaxMB: 256,
        heapUsedMB: 80,
        threads: 42,
        uptimeSec: 100,
        sources: '站点 48 · 扩展 12 · jar 正常',
        auth: '未开启',
        clockSkewSec: 0,
        dataDir: '/data/meow',
        capabilities: [],
        runtime: 'JS 熔断：closed（未熔断） · PY 能力：支持',
        localNote: '影视后端：运行中 1.5.14',
      },
      pluginsApplicable: true,
      plugins: [
        { id: 'apiserver', name: '影视后端', version: '1.5.14', status: '运行中', required: true, tool: false },
        { id: 'drpy', name: 'JS 运行时', version: '0.9.0', status: '已停用', required: false, tool: true },
      ],
    }
    const groups = envGroups(snap)
    const backend = groups.find((g) => g.title === '当前后端')!
    expect(backend.rows.find((r) => r.label === '本机插件')?.value).toBe('影视后端：运行中 1.5.14')
    const client = groups.find((g) => g.title === '客户端')!
    expect(client.rows[0].value).toContain('开发模拟；真实壳：Web 浏览器')
    const text = formatDiagnosticEnvText(snap)
    expect(text).toContain('端型: PC (Tauri)（开发模拟；真实壳 Web 浏览器）')
    expect(text).toContain('JS 运行时 0.9.0 [已停用]')
    expect(text).toContain('本机插件: 影视后端：运行中 1.5.14')
  })

  it('TV 本机网关版本为字面量 unknown 时按壳版本兜底', async () => {
    resetEnv()
    document.documentElement.dataset.shell = 'tv'
    document.documentElement.dataset.form = 'tv-large'
    ;(window as any).meowTv = { appVersion: () => '1.5.14' }
    const snap = await buildDiagnosticSnapshot({
      profile: { provider: 'tv-local', base: 'http://127.0.0.1:9978', mode: '' },
      boot: null,
      health: { ok: true, version: 'unknown' },
      skipFetch: true,
    })
    const backend = envGroups(snap).find((g) => g.title === '当前后端')!
    expect(backend.rows.find((r) => r.label === '版本/部署')?.value).toBe('1.5.14（随壳） · 端内进程')
  })

  it('运行时活体探测优先于 health 的 unknown，并与插件分组显示', async () => {
    resetEnv()
    const snap = await buildDiagnosticSnapshot({
      profile: { provider: 'remote', base: 'http://127.0.0.1:9979', mode: '' },
      boot: null,
      health: {
        ok: true,
        version: '1.5.14',
        jsRuntimeBreaker: 'closed',
        jsRuntimePy: 'unknown',
        jsRuntimeFails: 0,
        pyRuntimeState: 'running',
        pyRuntimeAddr: 'http://127.0.0.1:19331',
      },
      runtimeStatus: {
        url: 'http://127.0.0.1:9330/?token=secret',
        ok: true,
        py: 'yes',
        breaker: 'closed',
        fails: 0,
      },
      skipFetch: true,
    })
    const groups = envGroups(snap)
    const runtime = groups.find((g) => g.title === '运行时')!
    const map = Object.fromEntries(runtime.rows.map((r) => [r.label, r.value]))
    expect(map['JS 运行时']).toContain('可用')
    expect(map['JS 运行时']).toContain('http://127.0.0.1:9330')
    expect(map['JS 运行时']).not.toContain('token=')
    expect(map['PY 能力']).toBe('支持')
    expect(map['Python 引擎']).toBe('运行中')
    const text = formatDiagnosticEnvText(snap)
    expect(text).toContain('运行时:\n  JS 运行时: 可用')
    expect(text).toContain('插件: 当前端不使用本机插件')
  })
})

describe('诊断中心落点与单一数据源', () => {
  const diag = readFileSync(join(ROOT, 'src/views/DiagnosticsView.vue'), 'utf8')
  const settings = readFileSync(join(ROOT, 'src/views/SettingsView.vue'), 'utf8')

  it('本机环境是诊断中心最左默认页签，而不是设置页', () => {
    expect(diag).toContain('data-env-panel')
    expect(diag).toContain("const TABS = ['env', 'trace', 'metrics', 'doctor', 'net', 'bundle'] as const")
    expect(diag).toContain("const tab = ref<Tab>('env')")
    expect(diag).toContain('复制环境信息')
    expect(diag).toContain('buildDiagnosticSnapshot')
    expect(diag).toContain('formatDiagnosticEnvText')
    expect(diag).toContain('env: env ? { ...env, envText: formatDiagnosticEnvText(env) } : null')
  })

  it('iOS 复制诊断复用同一份环境快照', () => {
    expect(settings).toContain('buildDiagnosticSnapshot')
    expect(settings).toContain('formatDiagnosticEnvText(envSnap)')
  })

  it('诊断快照会等 fnOS 身份探测落定，避免冷启动误报成普通 Web', () => {
    const util = readFileSync(join(ROOT, 'src/utils/diagnosticEnv.ts'), 'utf8')
    expect(util).toContain('await probeCapability()')
    expect(util).toContain('fpkInstalled.value?.version')
  })
})