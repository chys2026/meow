# 打包 drpy 运行时插件：server/drpy/ -> build/plugins/drpy/（含 node_modules）
#
# 为什么需要这一步：drpy 的运行时代码是**我们自己的源码**（可入库），
# 而 build/plugins/ 整体被 .gitignore 排除（构建产物）。所以发布前必须
# 从源码目录复制一次，并把依赖装进去——否则插件 zip 里没有 cheerio。
#
# 用法： .\build-plugin-drpy.ps1 [-Clean]
param([switch]$Clean)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $root 'drpy'
$out = Join-Path $root 'build\plugins\drpy'

if (-not (Test-Path $src)) { throw "找不到源码目录：$src" }
# ★ 每次都清空 staging：默认只覆盖会让“源码里已删除的文件”永久留在包里，
#   用户装到的插件和仓库源码对不上。构建缓存由 CI 的 plugins-out 负责。
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Force -Path $out | Out-Null

# ★ 核心文件断言只保留“少一个就启动崩溃/整类源失效”的：
#   worker.js 是线程执行体；sync-http* 被 host/park/hgx 直接 require；
#   两个引擎文件漏了对应前缀的源全挂。新增普通文件不需要改这里。
$required = @('server.js', 'worker.js', 'host.js',
              'sync-http.js', 'sync-http-worker.js',
              'park-engine.js', 'park-host.js',
              'hgx-engine.js', 'hgx-host.js',
              'hpp-engine.js', 'hpp-host.js',
              'cat-engine.js', 'cat-worker.js')

# ★ 不再手写“要复制哪些文件”的清单：整棵源码树复制，只排除测试/本机依赖/缓存。
#   2026-12-12 的 0.9.26 事故就是清单漏了 sync-http*.js；只要新增文件还在
#   server/drpy 下，这里就会自动带上。文件集真源是 deploy/payloads/drpy.json。
$excludeDirs = @('tests', 'node_modules', '__pycache__', '.git')
Get-ChildItem $src -Force | Where-Object {
    -not $_.Name.StartsWith('.') -and
    -not ($_.PSIsContainer -and $excludeDirs -contains $_.Name)
} | ForEach-Object {
    Copy-Item $_.FullName (Join-Path $out $_.Name) -Recurse -Force
}

foreach ($f in $required) {
    if (-not (Test-Path (Join-Path $out $f))) {
        throw "插件产物缺少：$f（打包后自检失败）"
    }
}
# manifest 由 plugin-manifests 统一维护（和其他插件同一套来源）。
# release 脚本按 build/plugins/<id>/manifest.json 取版本，缺了会打成 0.0.0。
$mf = Join-Path $root 'plugin-manifests\drpy.manifest.json'
if (Test-Path $mf) { Copy-Item $mf (Join-Path $out 'manifest.json') -Force }

Write-Host "  安装依赖（cheerio / sync-fetch / crypto-js）…"
Push-Location $out
try {
    npm install --omit=dev --no-audit --no-fund | Out-Null
} finally {
    Pop-Location
}

$mb = [math]::Round((Get-ChildItem $out -Recurse -File | Measure-Object Length -Sum).Sum / 1MB, 1)
Write-Host "  drpy 插件: ${mb}MB → $out" -ForegroundColor Green
