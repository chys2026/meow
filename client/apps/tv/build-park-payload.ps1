# 打 TV 的 Park 载荷（node-payload-park.zip）
#
# 为什么单独一个载荷：TV 的 nodejs-mobile 载荷是上游 danmu_api（不能混入我们的
# 文件），而 nodejs-mobile 一进程只能 node_start 一次 —— 所以 park 作为
# 第二个模块解压到 payload/node-park，由 assets/meow-entry.cjs 在同一个
# node 进程里 require（见该文件头注释）。
#
# 内容：park-server.js + park-engine.js + park-host.js + node_modules/linkedom
# 源脚本（39 个 .js）**不打进来**：导入源包时由 Java 下载到 {appData}/park-sources
# （park-engine 的 PARKRT_SOURCES 默认指向那里，见 manifest 与 ApiServer.syncParkSources）。
#
# 用法：pwsh -File client/apps/tv/build-park-payload.ps1
param(
    [switch]$Clean
)

$ErrorActionPreference = 'Stop'
$tvDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repo = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $tvDir))   # client/apps/tv -> repo 根
$drpy = Join-Path $repo 'server\drpy'
$out = Join-Path $tvDir 'app\src\main\assets\node-payload-park.zip'
$tmp = Join-Path $repo 'build\.tmp\park-payload'

if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

# ★ 不再手写完整的引擎清单：*-engine.js / *-worker.js / *-host.js / sync-http*.js 全量带上。
#   新增引擎或 host 不需要改这里；新增“其它共享模块”会被 deploy/payloads/park.json
#   的未归属审计拦住，必须明确决定进不进 Park 载荷。
$files = @('park-server.js')
$files += (Get-ChildItem $drpy -File -Filter '*-engine.js' | ForEach-Object Name)
$files += (Get-ChildItem $drpy -File -Filter '*-worker.js' | ForEach-Object Name)
$files += (Get-ChildItem $drpy -File -Filter '*-host.js' | ForEach-Object Name)
$files += (Get-ChildItem $drpy -File -Filter 'sync-http*.js' | ForEach-Object Name)
$files = @($files | Sort-Object -Unique)
foreach ($f in $files) {
    $src = Join-Path $drpy $f
    if (-not (Test-Path $src)) { throw "缺少 $src（先提交 Park/HGhubX 引擎）" }
    Copy-Item $src (Join-Path $tmp $f) -Force
}

# 依赖：linkedom（纯 JS，无 WASM —— nodejs-mobile 的 V8 没编 WASM，undici 那类不能进）
$pkg = @'
{ "name": "meow-park-payload", "private": true, "dependencies": { "linkedom": "0.16.11" } }
'@
Set-Content -Path (Join-Path $tmp 'package.json') -Value $pkg -Encoding UTF8

Push-Location $tmp
try {
    npm install --omit=dev --no-audit --no-fund 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'npm install 失败（linkedom）' }
} finally {
    Pop-Location
}

if (Test-Path $out) { Remove-Item $out -Force }
# ★ 不能用 Compress-Archive：它把顶层文件排在 node_modules 之后，Android 的
#   ZipInputStream 解到尾部会丢 entry —— 实测设备上 node-park/ 只有
#   node_modules，park-server.js / park-engine.js / park-host.js 全丢，
#   park-server 起不来（1.5.6 真机复现，19332 无监听）。
#   用 .NET ZipArchive 显式控制顺序：顶层文件先写，再 node_modules。
#   entry 名统一 '/'（Windows 上 \\ 会让 Android 解出带反斜杠的怪文件名）。
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open($out, 'Create')
try {
    foreach ($f in @($files + @('package.json', 'package-lock.json'))) {
        $p = Join-Path $tmp $f
        if (Test-Path $p) {
            [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $p, $f, 'Optimal')
        }
    }
    $nm = Join-Path $tmp 'node_modules'
    if (Test-Path $nm) {
        foreach ($file in Get-ChildItem $nm -Recurse -File) {
            $rel = $file.FullName.Substring($tmp.Length + 1).Replace('\', '/')
            [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $file.FullName, $rel, 'Optimal')
        }
    }
} finally { $zip.Dispose() }

$mb = [math]::Round((Get-Item $out).Length / 1MB, 2)
Write-Host "  park 载荷: ${mb}MB → $out" -ForegroundColor Green
