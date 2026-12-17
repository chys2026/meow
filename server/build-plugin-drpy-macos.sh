#!/bin/sh
# 构建 drpy 插件（macOS / Linux）。对等 server/build-plugin-drpy.ps1。
#
# 产物：build/plugins/drpy/
#   ├── server.js / host.js / lib/
#   ├── node_modules/          ← 依赖装进包（cheerio / sync-fetch / crypto-js）
#   └── manifest.json
#
# 与 pyrt 的差别只有一处：drpy 把 node_modules 装进包，pyrt 把 Python 依赖
# 装进 vendor/。两者都是"用户不该先自己装依赖"。
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SRC="$ROOT/drpy"
OUT="$ROOT/build/plugins/drpy"

[ -f "$SRC/server.js" ] || { echo "缺 $SRC/server.js" >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"

# 复制运行所需（排除仓库文件、测试与本机依赖）
cp -R "$SRC/." "$OUT/"
find "$OUT" -maxdepth 1 -name '.*' -exec rm -rf {} + 2>/dev/null || true
rm -rf "$OUT/tests" "$OUT/node_modules" "$OUT/.git"
find "$OUT" -name '__pycache__' -type d -prune -exec rm -rf {} + 2>/dev/null || true

# 打包后自检：这些文件少一个，drpy 都可能启动崩溃或整类源失效。
for f in server.js worker.js host.js sync-http.js sync-http-worker.js \
         park-engine.js park-host.js hgx-engine.js hgx-host.js \
         hpp-engine.js hpp-host.js; do
    [ -f "$OUT/$f" ] || { echo "drpy 插件缺 $f" >&2; exit 1; }
done

# manifest 由 plugin-manifests 统一维护
cp -f "$ROOT/plugin-manifests/drpy.manifest.json" "$OUT/manifest.json"

echo "  安装依赖（cheerio / sync-fetch / crypto-js）…"
(
    cd "$OUT"
    npm install --omit=dev --no-audit --no-fund 2>&1 | tail -2
)

SIZE=$(du -sm "$OUT" | cut -f1)
echo "完成: $OUT (${SIZE}MB)"
