#!/bin/sh
# 构建 ffmpeg 插件（macOS）。对等 server/build-plugin-ffmpeg.ps1。
#
# 产物：build/plugins/ffmpeg/{ffmpeg, manifest.json}
# manifest 是 tool 型：inject 把 {pluginDir}/ffmpeg 写进 policy.json 的 ffmpegPath。
#
# 下载源：evermeet.cx（x86_64 静态构建）。arm64 换 osxexperts / 自编。
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT="$ROOT/build/plugins/ffmpeg"
CACHE="$ROOT/build/.tmp/ffmpeg-dl"
ARCH="${ARCH:-x86_64}"
case "$ARCH" in
    x86_64) FF_ASSET=x64 ;;
    arm64)  FF_ASSET=arm64 ;;
    *) echo "ARCH 只支持 x86_64 / arm64" >&2; exit 2 ;;
esac
BIN_URL="${FFMPEG_URL:-https://github.com/eugeneware/ffmpeg-static/releases/latest/download/ffmpeg-darwin-$FF_ASSET}"

mkdir -p "$OUT" "$CACHE"

if [ ! -s "$OUT/ffmpeg" ] || [ "$(du -m "$OUT/ffmpeg" | cut -f1)" -lt 20 ]; then
    echo "  下载 ffmpeg（约 80MB）：$BIN_URL"
    curl -L --fail --retry 3 -o "$OUT/ffmpeg" "$BIN_URL"
fi
chmod +x "$OUT/ffmpeg"

# tool 型 manifest：exec 不带扩展名，look_local 在 Windows 会自动补 .exe；
# macOS 直接用文件名。value 里的路径不带后缀，Windows 侧由 ps1 生成自己的 manifest。
cat > "$OUT/manifest.json" <<'JSON'
{
  "id": "ffmpeg",
  "name": "FFmpeg 转码器",
  "version": "9.0.3",
  "capability": "tool",
  "required": false,
  "fatal": false,
  "tool": true,
  "exec": "ffmpeg",
  "args": [],
  "autostart": false,
  "inject": {
    "target": "{appData}/data/policy.json",
    "key": "ffmpegPath",
    "value": "{pluginDir}/ffmpeg"
  }
}
JSON

SIZE=$(du -m "$OUT" | cut -f1)
echo "  ffmpeg 插件: ${SIZE}MB → $OUT"
"$OUT/ffmpeg" -hide_banner -version 2>&1 | head -1
