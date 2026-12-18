#!/bin/sh
# macOS 构建（VM 与 CI 共用同一份）。
#
# 顺序：web 产物 → 后端插件 → tauri app/dmg → 英文名 → 断言。
# 与 Windows 的 build-gnu.ps1 分开：那边是 MinGW/MSVC 专用环境，
# 混在一起会互相污染（见 .cargo/config.toml 的说明）。
#
# 用法：
#   ARCH=x86_64 JAVA_HOME=/path/to/jdk17 sh build-macos.sh
#   ARCH=arm64  ... sh build-macos.sh
#   SKIP_PLUGINS=1 ... sh build-macos.sh     # 只出壳（调试用）
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO=$(CDPATH= cd -- "$ROOT/../../.." && pwd)
ARCH="${ARCH:-x86_64}"
SKIP_PLUGINS="${SKIP_PLUGINS:-0}"

# 兼容 units.json 的 args（--arch x86_64）与环境变量两种传法
while [ $# -gt 0 ]; do
    case "$1" in
        --arch) ARCH="$2"; shift 2 ;;
        --skip-plugins) SKIP_PLUGINS=1; shift ;;
        *) break ;;
    esac
done
# tauri = 用 Tauri 的 bundle_dmg（有 Finder 窗口美化，需要已登录的图形会话）
# hdiutil = 纯命令行 dmg（不依赖 Finder，可无人值守；VM 上更稳）
DMG_MODE="${DMG_MODE:-tauri}"

case "$ARCH" in
    x86_64) TARGET=x86_64-apple-darwin; DMG_ARCH=x64 ;;
    arm64)  TARGET=aarch64-apple-darwin; DMG_ARCH=arm64 ;;
    *) echo "ARCH 只支持 x86_64 / arm64" >&2; exit 2 ;;
esac

echo "[1/4] web 产物"
TAURI_CONFIG=""
cleanup_tauri_config() {
    if [ -n "${TAURI_CONFIG:-}" ]; then rm -f "$TAURI_CONFIG"; fi
}
trap cleanup_tauri_config EXIT
if [ "${MEOW_SKIP_WEB_BUILD:-0}" = "1" ]; then
    # CI 里复用 web job 的 artifact（与 _pc_shell.yml 的开关同名同语义）
    echo "  跳过（MEOW_SKIP_WEB_BUILD=1，复用已有 dist）"
    [ -s "$REPO/client/apps/web/dist/index.html" ] || { echo "缺少 web/dist，不能跳过" >&2; exit 1; }
    # Tauri 的 beforeBuildCommand 不认 MEOW_SKIP_WEB_BUILD，会再跑一次
    # `pnpm --filter @meow/web build`：两个架构并行时会同时清空同一个 dist
    # （ENOTEMPTY .../dist/wallpapers），也会让 dmg 打包的前端不再是外部 web job
    # 的 artifact。和 Windows 的 build-gnu.ps1 同款做法：用临时 --config 把
    # beforeBuildCommand 覆盖成 no-op（空串行为不稳）；每个进程用唯一临时文件，
    # 避免 arm64/x64 并行时互相覆盖配置。
    TAURI_CONFIG="$(mktemp "${TMPDIR:-/tmp}/meow-tauri-ci.XXXXXX")"
    printf '%s\n' '{"build":{"beforeBuildCommand":"echo skip-web-build: reuse dist from artifact"}}' > "$TAURI_CONFIG"
else
    (cd "$REPO/client" && pnpm --filter @meow/web build)
fi

if [ "$SKIP_PLUGINS" = "1" ]; then
    echo "[2/4] 跳过插件（SKIP_PLUGINS=1）"
else
    echo "[2/4] 后端插件"
    [ -n "${JAVA_HOME:-}" ] || { echo "需要 JAVA_HOME（JDK 17）" >&2; exit 1; }
    if [ -x "$REPO/server/build-plugin-macos.sh" ]; then
        sh "$REPO/server/build-plugin-macos.sh"
    else
        echo "  未找到 server/build-plugin-macos.sh，跳过"
    fi
fi

echo "[3/4] tauri build (target=$TARGET, dmg=$DMG_MODE)"
if [ "$DMG_MODE" = "hdiutil" ]; then
    BUNDLES="app"
else
    BUNDLES="app,dmg"
fi
if [ -n "$TAURI_CONFIG" ]; then
    (cd "$ROOT" && pnpm tauri build --target "$TARGET" --bundles "$BUNDLES" --config "$TAURI_CONFIG")
else
    (cd "$ROOT" && pnpm tauri build --target "$TARGET" --bundles "$BUNDLES")
fi

echo "[4/4] 重命名与断言"
VER=$(python3 - "$ROOT/src-tauri/tauri.conf.json" <<'PY'
import json, sys
print(json.load(open(sys.argv[1]))["version"])
PY
)
DMG_DIR="$ROOT/src-tauri/target/$TARGET/release/bundle/dmg"
OUT="$DMG_DIR/Meow-${VER}-macos-${DMG_ARCH}.dmg"
mkdir -p "$DMG_DIR"
if [ "$DMG_MODE" = "hdiutil" ]; then
    APP=$(find "$ROOT/src-tauri/target/$TARGET/release/bundle/macos" -maxdepth 1 -name '*.app' | head -1)
    [ -n "$APP" ] || { echo "找不到 .app" >&2; exit 1; }
    rm -f "$OUT"
    hdiutil create -volname "Meow" -srcfolder "$APP" -ov -format UDZO "$OUT" >/dev/null
    echo "  $OUT"
else
    SRC=$(find "$DMG_DIR" -maxdepth 1 -name '*.dmg' ! -name 'Meow-*' | head -1)
    if [ -n "$SRC" ]; then
        cp -f "$SRC" "$OUT"
        echo "  $OUT"
    fi
fi
TARGET="$TARGET" sh "$ROOT/verify-macos.sh" --plugins "$REPO/server/build/plugins"
