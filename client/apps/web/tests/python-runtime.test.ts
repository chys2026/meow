/**
 * iOS 端内 CPython 运行时（2026-11-26）：
 *
 * 目标：`.py` 源不依赖局域网 pyrt，和 PC/Docker 一样本地执行；
 * 同时控制包体（裁剪标准库/dynload、只带 requests/bs4、AES 用纯 Python shim）。
 *
 * 这些是构建期契约：少一个环节 CI 的 IPA 就缺运行时，真机表现为 .py 源全挂。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'

const WEB = join(__dirname, '..')
const ROOT = join(WEB, '..', '..', '..')
const IOS = join(ROOT, 'client', 'apps', 'ios')
const read = (p: string) => readFileSync(p, 'utf8').replace(/\r\n/g, '\n')

const prep = read(join(IOS, 'scripts', 'prepare-python-payload.sh'))
const project = read(join(IOS, 'project.yml'))
const bridge = read(join(IOS, 'Meow', 'NodeBridge.swift'))
const pyrt = read(join(IOS, 'Meow', 'PythonRuntime.swift'))
const cbridge = read(join(IOS, 'Meow', 'MeowPython.c'))
const ci = read(join(ROOT, '.github', 'workflows', '_ios.yml'))

describe('载荷组装', () => {
  it('下载 Python-Apple-support 3.12 并裁剪标准库/dynload', () => {
    expect(prep).toContain('Python-${PV}-iOS-support')
    expect(prep).toContain('Python.xcframework/ios-arm64/Python.framework')
    // 大块无关目录必须裁掉（test 单项 ~27MB）
    for (const d of ['test', 'idlelib', 'tkinter', 'ensurepip', 'lib2to3']) {
      expect(prep).toContain(d)
    }
    expect(prep).toContain('_ssl.cpython-312-iphoneos.so')
    expect(prep).toContain('_sysconfigdata')
  })

  it('第三方只带纯 Python wheel，AES/Hash 用 shim', () => {
    expect(prep).toContain('requests urllib3 certifi idna charset-normalizer beautifulsoup4 soupsieve')
    expect(prep).toContain('--only-binary=:all:')
    expect(prep).toContain('python-shim/Crypto')
    expect(existsSync(join(IOS, 'python-shim', 'Crypto', 'Cipher', 'AES.py'))).toBe(true)
    expect(existsSync(join(IOS, 'python-shim', 'Crypto', 'Util', 'Padding.py'))).toBe(true)
  })

  it('加密兼容层覆盖到实际源用到的库（pyaes/cryptography/GCM/ARC4）', () => {
    // 110 个 py 源实测：Crypto 48（CBC 34/ECB 5/GCM 2/ARC4 1）、cryptography 19、pyaes 9
    expect(prep).toContain('python-shim/pyaes')
    expect(prep).toContain('python-shim/cryptography')
    for (const f of [
      ['Crypto', 'Cipher', 'ARC4.py'],
      ['Crypto', 'Cipher', 'AES.py'],
      ['cryptography', '__init__.py'],
      ['cryptography', 'fernet.py'],
      ['cryptography', 'hazmat', 'primitives', 'ciphers', '__init__.py'],
      ['pyaes', '__init__.py'],
      ['pyaes', 'LICENSE.txt'],
    ]) {
      expect(existsSync(join(IOS, 'python-shim', ...f))).toBe(true)
    }
    const aes = read(join(IOS, 'python-shim', 'Crypto', 'Cipher', 'AES.py'))
    expect(aes).toContain('MODE_GCM')
    expect(aes).toContain('class _GCM')
    // 非对称/序列化只给明确报错，不假装支持
    expect(read(join(IOS, 'python-shim', 'cryptography', 'hazmat', 'primitives',
      'asymmetric', '__init__.py'))).toContain('NotImplementedError')
    // 自测留下的 pycache 不许进包
    expect(prep).toContain('__pycache__')
  })

  it('pyrt.py 随 runtime 一起打包', () => {
    expect(prep).toContain('server/pyrt/.')
    expect(prep).toContain('"$RT/pyrt.py"')
  })

  it('C 扩展进 Frameworks/pyext（侧载器只递归签名 Frameworks）', () => {
    expect(prep).toContain('DYN="$OUT/pyext"')
    expect(project).toContain('build/python/pyext')
    expect(project).toContain('destination: frameworks')
    expect(pyrt).toContain('Frameworks/pyext')
  })
})

describe('Xcode 工程 / CI', () => {
  it('framework embed + runtime 资源 + 头文件路径', () => {
    expect(project).toContain('build/python/Python.framework')
    expect(project).toContain('path: build/python/runtime')
    expect(project).toContain('build/python/Python.framework/Headers')
    // 模拟器包不带 CPython（只有真机切片）
    expect(project).toContain('- MeowPython.c')
  })

  it('CI 缓存并校验 CPython 产物', () => {
    expect(ci).toContain('client/apps/ios/build/python')
    expect(ci).toContain('prepare-python-payload.sh')
    expect(ci).toContain('_ssl.cpython-312-iphoneos.so')
    expect(ci).toContain('Python.framework/Python')
  })
})

describe('运行时状态与裁剪提示', () => {
  const settings = read(join(WEB, 'src', 'views', 'SettingsView.vue'))
  const pyrtPy = read(join(ROOT, 'server', 'pyrt', 'pyrt.py'))

  it('运行时面板（RuntimeDepsPanel）覆盖 iOS：类型/健康/能力引导', () => {
    const panel = read(join(WEB, 'src', 'components', 'common', 'RuntimeDepsPanel.vue'))
    expect(panel).toContain("mode.value = 'ios'")
    expect(panel).toContain('jsRuntimePy')
    expect(panel).toContain('端内 CPython + drpy')
    expect(panel).toContain('端内 Node（仅 JS）')
    expect(panel).toContain('不含 lxml/pyquery')
    // 面板由设置页渲染
    expect(settings).toContain('<RuntimeDepsPanel')
  })

  it('裁剪版运行时对 lxml/pyquery 缺失给准确提示', () => {
    expect(pyrtPy).toContain('MEOW_PY_TRIM')
    expect(pyrtPy).toContain('未包含 lxml/pyquery')
    expect(pyrt).toContain('setenv("MEOW_PY_TRIM", "1", 1)')
  })
})

describe('启动链路', () => {
  it('C 桥在后台线程 Py_Initialize 并执行 pyrt', () => {
    expect(cbridge).toContain('Py_Initialize()')
    expect(cbridge).toContain('PyRun_FileExFlags')
    expect(cbridge).toContain('pthread_create')
  })

  it('drpy 就绪后拉起 Python，可用则 jsRuntime 指向 pyrt', () => {
    expect(bridge).toContain('PythonRuntime.startIfPossible()')
    expect(bridge).toContain('PythonRuntime.waitHealthy(timeout: 25)')
    expect(bridge).toContain('writeJsRuntime(url:')
    // 端内 loopback 地址允许升级，自定义远端保留
    expect(bridge).toContain('!t.hasPrefix("http://127.0.0.1:")')
    expect(pyrt).toContain('PYTHONHOME')
    expect(pyrt).toContain('PYRT_SCRIPTS')
    expect(pyrt).toContain('PYRT_DRPY')
  })
})
