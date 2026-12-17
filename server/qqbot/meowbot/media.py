"""QQ 附件里的图片下载：只取图片，限制大小和数量，转成 data URL 给多模态模型。"""

from __future__ import annotations

import base64
import logging
import urllib.request
from pathlib import Path

log = logging.getLogger("meowbot.media")

MAX_IMAGES = 1
MAX_BYTES = 8 * 1024 * 1024


def _attr(item, name):
    if isinstance(item, dict):
        return item.get(name)
    return getattr(item, name, None)


def _data_url(data: bytes, mime: str) -> str:
    return f"data:{mime};base64,{base64.b64encode(data).decode('ascii')}"


def _compress_image(data: bytes, mime: str, max_side: int = 1600) -> tuple[bytes, str]:
    """截图压缩：长边限制 + JPEG，让 8~12 张群截图也能进多模态上下文。"""
    try:
        import io
        from PIL import Image
        with Image.open(io.BytesIO(data)) as im:
            try:
                im.seek(0)
            except Exception:
                pass
            if max(im.size) <= max_side and len(data) <= 1_200_000:
                return data, mime
            rgb = im.convert("RGB")
            rgb.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)
            buf = io.BytesIO()
            rgb.save(buf, format="JPEG", quality=84, optimize=True)
            out = buf.getvalue()
            if out and len(out) < len(data):
                return out, "image/jpeg"
    except Exception as exc:
        log.debug("图片压缩失败，使用原图：%s", type(exc).__name__)
    return data, mime


def fetch_image_data_urls(
    attachments, max_images: int = MAX_IMAGES, max_bytes: int = MAX_BYTES,
    *, compress: bool = False, max_side: int = 1600,
) -> list[str]:
    images: list[str] = []
    for item in attachments or ():
        if len(images) >= max_images:
            break
        mime = str(_attr(item, "content_type") or "")
        url = str(_attr(item, "url") or "")
        try:
            size = int(_attr(item, "size") or 0)
        except (TypeError, ValueError):
            size = 0
        local_path = str(_attr(item, "local_path") or "")
        filename = str(_attr(item, "filename") or "").lower()
        if not mime:
            if filename.endswith((".jpg", ".jpeg")):
                mime = "image/jpeg"
            elif filename.endswith(".webp"):
                mime = "image/webp"
            elif filename.endswith(".gif"):
                mime = "image/gif"
            elif filename.endswith(".bmp"):
                mime = "image/bmp"
            elif local_path or filename.endswith(".png"):
                mime = "image/png"
        if not mime.startswith("image/"):
            continue
        if size and size > max_bytes:
            log.warning("图片过大，跳过：%s bytes", size)
            continue
        data = None
        if local_path:
            # 机器人自己发的卡片图：本地缓存，引用时直接读，不依赖 QQ 的附件 URL
            try:
                raw = Path(local_path).read_bytes()
                if 0 < len(raw) <= max_bytes:
                    data = raw
                else:
                    log.warning("本地卡片图不可用：%s", local_path)
            except OSError as exc:
                log.warning("本地卡片图读取失败：%s", exc)
        elif url.startswith(("http://", "https://")):
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
                with urllib.request.urlopen(req, timeout=15) as resp:
                    raw = resp.read(max_bytes + 1)
                if len(raw) > max_bytes:
                    log.warning("图片下载超过上限，跳过")
                else:
                    data = raw
            except Exception as exc:
                log.warning("图片下载失败：%s", exc)
        if not data:
            continue
        out_mime = mime
        if compress:
            data, out_mime = _compress_image(data, mime, max_side=max_side)
        images.append(_data_url(data, out_mime))
    return images
