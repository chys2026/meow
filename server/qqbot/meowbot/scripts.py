"""从回答里识别并提取可交付的脚本（PowerShell / bat）。

用户要“写个脚本”时，模型回答通常包含一段说明 + 脚本正文。这里做尽力而为的
结构识别：优先认「脚本文件名：xxx.ps1」标记，其次认代码围栏，最后按脚本特征行
启发式切出正文。识别失败返回 None，由调用方回退普通文本发送。
"""

from __future__ import annotations

import re

_FILENAME_LINE_RE = re.compile(
    r"(?m)^\s*(?:脚本文件名|文件名)\s*[:：]\s*(`?)([A-Za-z0-9_.\-\u4e00-\u9fff]+\.(?:ps1|bat|cmd))\1\s*$",
    re.I,
)
_ANY_FILENAME_RE = re.compile(r"([A-Za-z0-9_.\-\u4e00-\u9fff]+\.(?:ps1|bat|cmd))", re.I)
_FENCE_RE = re.compile(r"```[ \t]*(?:powershell|ps1|bat|cmd|bash|sh)?[ \t]*\n(.*?)\n```", re.S | re.I)
_PS_START_RE = re.compile(
    r"^\s*(?:\$[A-Za-z_][A-Za-z0-9_]*\s*=|param\s*\(|function\s+[A-Za-z]|"
    r"Set-StrictMode|Set-ExecutionPolicy|Get-Process|Write-Host|Copy-Item|Remove-Item)",
    re.I,
)
_BAT_START_RE = re.compile(
    r"^\s*(?:@echo\s+off|@if\b|set\s+\"?[A-Za-z_][A-Za-z0-9_]*=|"
    r"reg\s+(?:delete|add)\b|rmdir\s+/s|del\s+/[fq]|powershell\s+-)",
    re.I,
)
_SCRIPTISH_RE = re.compile(
    r"(?m)^\s*(?:\$|@echo|Write-Host|Copy-Item|Remove-Item|Get-Process|"
    r"New-Item|Test-Path|Read-Host|If\s*\(|reg\s+|rmdir\s+/s|del\s+/[fq])",
    re.I,
)


def _trim_refs(text: str) -> str:
    marker = text.rfind("\n参考：")
    if marker >= 0:
        return text[:marker].rstrip()
    if text.startswith("参考："):
        return ""
    return text.rstrip()


def _ext(name: str, code: str, summary: str) -> dict | None:
    name = (name or "").strip().strip("`\"'")
    code = (code or "").replace("\r\n", "\n").strip()
    if len(code) < 40:
        return None
    if len(_SCRIPTISH_RE.findall(code)) < 2:
        return None
    low = code.lower()
    ext = name.rsplit(".", 1)[-1].lower() if "." in name else ""
    if ext not in ("ps1", "bat", "cmd"):
        if "@echo off" in low or "%~dp0" in low or ("reg delete" in low and "write-host" not in low):
            ext, name = "bat", "meow-script.bat"
        else:
            ext, name = "ps1", "meow-script.ps1"
    if not name.lower().endswith("." + ext):
        name = f"{name}.{ext}"
    summary = (summary or "").strip()
    if len(summary) > 600:
        summary = summary[:600].rstrip() + "…"
    return {"filename": name[:80], "code": code[:12000], "summary": summary}


def extract_script(text: str) -> dict | None:
    """从回答正文提取脚本；返回 {filename, code, summary} 或 None。"""
    body = _trim_refs(str(text or ""))
    if not body.strip():
        return None

    m = _FILENAME_LINE_RE.search(body)
    if m:
        name = m.group(2)
        summary = body[: m.start()].strip()
        code = body[m.end() :].strip()
        # 去掉一些模型习惯的引导语/代码围栏
        fence = re.search(r"```.*", code, re.S)
        if fence and fence.start() < 120:
            fm = _FENCE_RE.search(code)
            if fm:
                code = fm.group(1)
        return _ext(name, code, summary)

    fm = _FENCE_RE.search(body)
    if fm:
        code = fm.group(1)
        name_m = _ANY_FILENAME_RE.search(body)
        summary = (body[: fm.start()] + " " + body[fm.end() :]).strip()
        return _ext(name_m.group(1) if name_m else "", code, summary)

    lines = body.splitlines()
    start = None
    for i, line in enumerate(lines):
        if len(line) > 300:
            continue
        if _PS_START_RE.search(line) or _BAT_START_RE.search(line):
            start = i
            break
    if start is None:
        return None
    summary_lines = lines[:start]
    # 摘要末尾的“下面是脚本/保存为 xxx.ps1”可保留；只去掉空行。
    summary = "\n".join(x for x in summary_lines if x.strip()).strip()
    if len(summary) > 600:
        summary = summary[:600].rstrip() + "…"
    name_m = _ANY_FILENAME_RE.search("\n".join(summary_lines))
    return _ext(name_m.group(1) if name_m else "", "\n".join(lines[start:]), summary)