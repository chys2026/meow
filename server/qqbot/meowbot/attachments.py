"""群消息附件处理：图片、语音、文本/代码、PDF。

与 media.py 的分工：media 只管“下载图片 → data URL”，这里负责把一条消息的附件
归成一个可交给模型的 Bundle（图片走多模态，文本/转写走提示词）。

限制都是硬上限，避免一条消息把内存或上下文撑爆：
  · 图片默认最多 3 张、单张 ≤ 8MB；
  · 文本/代码单文件 ≤ 512KB，解码后截断到 attach_chars；
  · PDF ≤ 12MB，最多前 8 页；
  · 语音需要 QQBOT_ASR_URL（OpenAI 兼容 /audio/transcriptions）且镜像里有 ffmpeg。
"""

from __future__ import annotations

import io
import json
import logging
import re
import shutil
import subprocess
import tempfile
import urllib.request
import uuid
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

from . import media

log = logging.getLogger("meowbot.attachments")

MAX_TEXT_BYTES = 512 * 1024
MAX_PDF_BYTES = 12 * 1024 * 1024
MAX_PDF_PAGES = 8
MAX_ZIP_BYTES = 20 * 1024 * 1024
MAX_ZIP_ENTRIES = 500
MAX_ZIP_TOTAL = 50 * 1024 * 1024
MAX_ZIP_SINGLE = 20 * 1024 * 1024
MAX_ZIP_TEXT_FILES = 3
MAX_ZIP_TEXT_BYTES = 24 * 1024
ZIP_EXTS = {".zip", ".apk"}
LOG_EXTS = {".log", ".txt", ".json", ".jsonl", ".md", ".csv"}
_ERROR_LINE_RE = re.compile(
    r"(error|exception|fatal|failed|failure|timeout|timed out|refused|denied|crash|"
    r"报错|错误|失败|超时|拒绝|崩溃|异常)",
    re.I,
)

TEXT_EXTS = {
    ".txt", ".md", ".markdown", ".log", ".json", ".jsonl", ".yaml", ".yml",
    ".csv", ".ini", ".conf", ".cfg", ".toml", ".xml", ".html", ".htm",
    ".py", ".js", ".mjs", ".ts", ".vue", ".java", ".kt", ".go", ".rs",
    ".c", ".h", ".cpp", ".hpp", ".sh", ".bat", ".ps1", ".sql",
}
VOICE_EXTS = {".silk", ".slk", ".amr", ".m4a", ".mp3", ".ogg", ".wav"}


@dataclass
class Bundle:
    images: list[str] = field(default_factory=list)
    texts: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)

    def prompt_block(self) -> str:
        blocks: list[str] = []
        if self.texts:
            blocks.append("附件内容：\n" + "\n\n".join(self.texts))
        if self.notes:
            blocks.append("（" + "；".join(self.notes) + "）")
        return "\n\n".join(blocks)


def _attr(item, name):
    if isinstance(item, dict):
        return item.get(name)
    return getattr(item, name, None)


def _download(url: str, max_bytes: int) -> bytes | None:
    if not url.startswith(("http://", "https://")):
        return None
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = resp.read(max_bytes + 1)
        if len(data) > max_bytes:
            log.warning("附件超过上限，跳过：%d bytes", len(data))
            return None
        return data
    except Exception as exc:
        log.warning("附件下载失败：%s", exc)
        return None


def _decode(data: bytes) -> str:
    for encoding in ("utf-8", "gb18030", "latin-1"):
        try:
            return data.decode(encoding)
        except UnicodeDecodeError:
            continue
    return data.decode("utf-8", "ignore")


def _pdf_text(data: bytes, limit: int) -> str | None:
    try:
        from pypdf import PdfReader  # 延迟导入：没装也不影响其它附件
    except ImportError:
        log.warning("未安装 pypdf，PDF 无法解析")
        return None
    try:
        import io

        reader = PdfReader(io.BytesIO(data))
        pages = []
        for page in reader.pages[:MAX_PDF_PAGES]:
            pages.append(page.extract_text() or "")
        text = "\n".join(pages).strip()
        return text[:limit] if text else None
    except Exception as exc:
        log.warning("PDF 解析失败：%s", exc)
        return None


def _safe_zip_name(name: str) -> bool:
    clean = name.replace("\\", "/")
    return not (clean.startswith("/") or ".." in clean.split("/"))


def _zip_summary(data: bytes, filename: str, budget: int) -> tuple[str | None, str]:
    """只读 zip/apk 目录清单 + 小型日志摘要；防压缩炸弹和路径穿越。返回 (text, note)。"""
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except (zipfile.BadZipFile, OSError):
        return None, f"附件 {filename or '压缩包'} 打不开（不是有效压缩包或已损坏）"
    infos = [i for i in zf.infolist() if not i.is_dir()]
    if len(infos) > MAX_ZIP_ENTRIES:
        return None, f"压缩包文件太多（{len(infos)} 个，上限 {MAX_ZIP_ENTRIES}），先只发关键日志"
    total = sum(max(0, int(i.file_size or 0)) for i in infos)
    if total > MAX_ZIP_TOTAL:
        return None, f"压缩包解压后太大（{total // 1024 // 1024}MB），先只发关键日志"
    for info in infos:
        size = int(info.file_size or 0)
        compressed = int(info.compress_size or 0)
        if size > MAX_ZIP_SINGLE:
            return None, f"压缩包里有超大文件：{info.filename[:80]}"
        if compressed > 0 and size > 1024 * 1024 and size / compressed > 100:
            return None, f"压缩包压缩比异常，已跳过（{filename or '压缩包'}）"
    lower_name = (filename or "").lower()
    is_apk = lower_name.endswith(".apk")
    lines: list[str] = []
    if is_apk:
        names = [i.filename for i in infos]
        dex = sum(1 for n in names if n.endswith(".dex"))
        abis = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and "/" in n[4:]})
        lines.append(f"APK 概览：{len(infos)} 个条目，{total // 1024}KB 解压大小")
        lines.append(f"包含 AndroidManifest：{'AndroidManifest.xml' in names}；dex：{dex} 个；ABI：{', '.join(abis) or '未识别'}")
    else:
        lines.append(f"压缩包目录（{len(infos)} 个文件，约 {total // 1024}KB）：")
    shown = sorted(infos, key=lambda i: (-int(i.file_size or 0), i.filename))
    for info in shown[:60]:
        flag = "" if _safe_zip_name(info.filename) else " ⚠路径异常"
        lines.append(f"- {info.filename[:120]}（{int(info.file_size or 0) // 1024}KB）{flag}")
    if len(shown) > 60:
        lines.append(f"- …还有 {len(shown) - 60} 个文件")
    # 抽最多 3 个小型日志/文本，截取错误行，帮助模型定位问题。
    read_count = 0
    remaining = max(0, budget)
    for info in sorted(infos, key=lambda i: i.filename.lower()):
        if read_count >= MAX_ZIP_TEXT_FILES or remaining <= 0:
            break
        ext = Path(info.filename).suffix.lower()
        if ext not in LOG_EXTS or info.file_size > MAX_ZIP_TEXT_BYTES:
            continue
        if not _safe_zip_name(info.filename):
            continue
        try:
            raw = zf.read(info)[:MAX_ZIP_TEXT_BYTES]
        except Exception:
            continue
        text = _decode(raw)
        err_lines = [line.strip()[:200] for line in text.splitlines() if _ERROR_LINE_RE.search(line)]
        if err_lines:
            snippet = "\n".join(err_lines[:12])
        else:
            snippet = "\n".join(text.splitlines()[:12])
        snippet = snippet[: min(2500, remaining)]
        if snippet.strip():
            lines.append(f"【{info.filename[:80]} 摘要】\n{snippet}")
            remaining -= len(snippet)
            read_count += 1
    return "\n".join(lines), ""


def _asr(config, data: bytes, filename: str) -> str | None:
    """语音转写：ffmpeg 转 wav 16k mono，再走 OpenAI 兼容 /audio/transcriptions。"""
    if not config.asr_url:
        return None
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        log.warning("未找到 ffmpeg，语音无法转写")
        return None
    with tempfile.TemporaryDirectory(prefix="meow-voice-") as tmp:
        src = Path(tmp) / (filename or "voice.silk")
        src.write_bytes(data)
        wav = Path(tmp) / "voice.wav"
        try:
            subprocess.run(
                [ffmpeg, "-y", "-i", str(src), "-ar", "16000", "-ac", "1", str(wav)],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=30,
            )
        except Exception as exc:
            log.warning("ffmpeg 转码失败：%s", exc)
            return None
        wav_data = wav.read_bytes()
    return _asr_post(config, wav_data, "voice.wav")


def _asr_post(config, data: bytes, filename: str) -> str | None:
    boundary = "----meow" + uuid.uuid4().hex
    parts: list[bytes] = []

    def add(name: str, value: str) -> None:
        parts.append(
            (
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n"
                f"{value}\r\n"
            ).encode("utf-8")
        )

    parts.append(
        (
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n"
        ).encode("utf-8")
        + data
        + b"\r\n"
    )
    add("model", config.asr_model)
    parts.append(f"--{boundary}--\r\n".encode("utf-8"))
    body = b"".join(parts)
    headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}
    if config.asr_key:
        headers["Authorization"] = "Bearer " + config.asr_key
    req = urllib.request.Request(
        config.asr_url.rstrip("/") + "/audio/transcriptions",
        data=body,
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=config.asr_timeout) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        text = str(payload.get("text") or "").strip()
        return text or None
    except Exception as exc:
        log.warning("语音转写失败：%s", exc)
        return None


def collect(config, attachments) -> Bundle:
    """把一条消息的附件归成 Bundle；任何单项失败只记 note，不抛异常。"""
    bundle = Bundle()
    items = list(attachments or [])
    if not items:
        return bundle

    images = media.fetch_image_data_urls(items, max_images=config.max_images)
    bundle.images.extend(images)

    budget = config.attach_chars
    for item in items:
        mime = str(_attr(item, "content_type") or "").lower()
        url = str(_attr(item, "url") or "")
        filename = str(_attr(item, "filename") or "")
        ext = Path(filename).suffix.lower()
        if not url:
            continue
        if mime.startswith("image/"):
            continue  # 已在 media 里处理
        if mime == "voice" or mime.startswith("audio/") or ext in VOICE_EXTS:
            if not config.asr_url:
                bundle.notes.append("用户发了一条语音；当前没法转文字，请 TA 发文字或截图")
                continue
            data = _download(url, MAX_TEXT_BYTES * 4)
            if not data:
                bundle.notes.append("语音附件下载失败")
                continue
            text = _asr(config, data, filename or "voice.silk")
            if text:
                bundle.texts.append(f"【语音转写】{text[:budget]}")
                budget = max(0, budget - len(text))
            else:
                bundle.notes.append("语音没转写成功，请用户改发文字或截图")
            continue
        if mime in ("application/zip", "application/x-zip-compressed") or ext in ZIP_EXTS:
            data = _download(url, MAX_ZIP_BYTES)
            if not data:
                bundle.notes.append(f"压缩包下载失败或超过大小限制：{filename or '未命名'}")
                continue
            text, note = _zip_summary(data, filename, min(budget, config.attach_chars))
            if text:
                bundle.texts.append(f"【{filename or '压缩包'}】\n{text}")
                budget = max(0, budget - len(text))
            if note:
                bundle.notes.append(note)
            continue
        if mime == "application/pdf" or ext == ".pdf":
            data = _download(url, MAX_PDF_BYTES)
            if not data:
                bundle.notes.append(f"PDF 下载失败：{filename or '未命名'}")
                continue
            text = _pdf_text(data, min(budget, config.attach_chars))
            if text:
                bundle.texts.append(f"【{filename or 'PDF'}】\n{text}")
                budget = max(0, budget - len(text))
            else:
                bundle.notes.append(f"PDF 里没有可提取的文字：{filename or '未命名'}")
            continue
        if mime.startswith("text/") or ext in TEXT_EXTS:
            data = _download(url, MAX_TEXT_BYTES)
            if not data:
                bundle.notes.append(f"文本附件下载失败：{filename or '未命名'}")
                continue
            text = _decode(data)[: min(budget, config.attach_chars)]
            if text.strip():
                bundle.texts.append(f"【{filename or '附件'}】\n{text}")
                budget = max(0, budget - len(text))
            continue
        ext_label = ext or mime or "未知类型"
        bundle.notes.append(
            f"附件 {filename or '未命名'}（{ext_label}）暂时读不了；"
            "如果里面有关键报错，请直接贴文字或截图"
        )
    if bundle.texts:
        log.info("附件文本：%d 段 / %d 字", len(bundle.texts), sum(len(t) for t in bundle.texts))
    return bundle
