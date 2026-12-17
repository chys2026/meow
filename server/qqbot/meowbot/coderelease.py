"""发布版代码同步：把最新 release-v* tag 源码放到只读代码目录，供 bot 检索。

设计约束：
  · 只接受 release-v* tag，不跟 main（避免回答引用未发布实现）；
  · 源码从 GitHub codeload tarball 拉取，不依赖容器里的 git；
  · 同步采用“先解压到临时目录，再就地替换 repo 子项”，保留 repo / site/docs
    目录 inode，避免容器内 bind mount 在替换目录后失联；
  · 状态写 release.json，面板只读展示 + 手动触发；可选 24h 自动检查。
"""

from __future__ import annotations

import io
import json
import logging
import os
import re
import shutil
import tarfile
import time
import urllib.request
from pathlib import Path, PurePosixPath
from urllib.parse import urlparse

log = logging.getLogger("meowbot.coderelease")

TAG_RE = re.compile(r"^release-v\d+(?:\.\d+)+(?:[-+][A-Za-z0-9.-]+)?$")
MAX_TARBALL_BYTES = 160 * 1024 * 1024
MAX_FILES = 30000
MAX_TOTAL_BYTES = 320 * 1024 * 1024
USER_AGENT = "meowbot-code-release/1.0"


def release_dir(config) -> Path:
    return Path(getattr(config, "code_release_dir", "/code/meow-release"))


def repo_slug(config) -> str:
    return str(getattr(config, "code_release_repo", "upchr/meow") or "upchr/meow").strip("/")


def state_path(config) -> Path:
    return release_dir(config) / "release.json"


def read_state(config) -> dict:
    path = state_path(config)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def _write_state(config, data: dict) -> None:
    path = state_path(config)
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, path)
    except OSError as exc:
        log.debug("写 release 状态失败：%s", exc)


def status(config) -> dict:
    base = release_dir(config)
    repo_dir = base / "repo"
    state = read_state(config)
    enabled = repo_dir.is_dir() and any(repo_dir.iterdir())
    writable = os.access(base, os.W_OK) if base.exists() else False
    return {
        "enabled": enabled,
        "writable": writable,
        "dir": str(base),
        "repo_dir": str(repo_dir),
        "repo": repo_slug(config),
        "tag": str(state.get("tag") or ""),
        "synced_at": state.get("synced_at"),
        "checked_at": state.get("checked_at"),
        "ok": bool(state.get("ok", False)),
        "error": str(state.get("error") or ""),
        "files": int(state.get("files") or 0),
        "code_roots": [str(p) for p in getattr(config, "code_roots", ()) or ()],
    }


def fetch_latest_tag(repo: str, timeout: int = 15) -> str:
    url = f"https://github.com/{repo}/releases/latest"
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        final_url = resp.geturl()
    tag = urlparse(final_url).path.rstrip("/").rsplit("/", 1)[-1]
    if not TAG_RE.match(tag):
        raise ValueError(f"无法识别最新 release tag：{final_url}")
    return tag


def download_tarball(repo: str, tag: str, timeout: int = 60) -> bytes:
    if not TAG_RE.match(tag):
        raise ValueError("只允许同步 release-v* tag")
    url = f"https://codeload.github.com/{repo}/tar.gz/refs/tags/{tag}"
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    chunks: list[bytes] = []
    total = 0
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        while True:
            chunk = resp.read(256 * 1024)
            if not chunk:
                break
            total += len(chunk)
            if total > MAX_TARBALL_BYTES:
                raise ValueError(f"release 源码包过大（>{MAX_TARBALL_BYTES // 1048576} MB）")
            chunks.append(chunk)
    if not chunks:
        raise ValueError("release 源码包为空")
    return b"".join(chunks)


def _extract_tarball(data: bytes, dest: Path) -> int:
    """安全解压 GitHub tarball（去掉顶层目录，只允许普通文件和目录）。"""
    dest.mkdir(parents=True, exist_ok=True)
    files = 0
    total_bytes = 0
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tar:
        for member in tar:
            name = member.name.replace("\\", "/")
            parts = PurePosixPath(name).parts
            if not parts or name.startswith("/") or any(p in ("..", "") for p in parts):
                raise ValueError(f"源码包含非法路径：{member.name}")
            if len(parts) < 2:
                continue
            rel = Path(*parts[1:])
            target = dest / rel
            if member.isdir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            if not member.isfile():
                continue
            files += 1
            if files > MAX_FILES:
                raise ValueError("release 源码包文件数过多")
            total_bytes += int(member.size or 0)
            if total_bytes > MAX_TOTAL_BYTES:
                raise ValueError("release 源码解压后体积过大")
            target.parent.mkdir(parents=True, exist_ok=True)
            src = tar.extractfile(member)
            if src is None:
                continue
            with src, open(target, "wb") as out:
                shutil.copyfileobj(src, out)
    return files


def _remove(path: Path) -> None:
    if path.is_dir() and not path.is_symlink():
        shutil.rmtree(path)
    else:
        path.unlink(missing_ok=True)


def _move_children(src: Path, dst: Path, *, skip: set[str] | None = None) -> None:
    skip = skip or set()
    for child in list(src.iterdir()):
        if child.name in skip:
            continue
        target = dst / child.name
        if target.exists():
            _remove(target)
        shutil.move(str(child), str(target))


def _sync_tree(src_new: Path, dst_repo: Path) -> None:
    """把新源码合入 repo，保留 repo / site / site/docs 的目录 inode。"""
    dst_repo.mkdir(parents=True, exist_ok=True)
    for child in list(dst_repo.iterdir()):
        if child.name == "site":
            continue
        _remove(child)
    _move_children(src_new, dst_repo, skip={"site"})

    new_site = src_new / "site"
    dst_site = dst_repo / "site"
    if not new_site.is_dir():
        return
    dst_site.mkdir(parents=True, exist_ok=True)
    for child in list(dst_site.iterdir()):
        if child.name == "docs":
            continue
        _remove(child)
    _move_children(new_site, dst_site, skip={"docs"})

    new_docs = new_site / "docs"
    dst_docs = dst_site / "docs"
    dst_docs.mkdir(parents=True, exist_ok=True)
    if new_docs.is_dir():
        for child in list(dst_docs.iterdir()):
            _remove(child)
        _move_children(new_docs, dst_docs)


def sync(config, tag: str = "", tarball: bytes | None = None) -> dict:
    """同步最新（或指定）release 源码；失败写入状态后抛出异常。"""
    base = release_dir(config)
    repo = repo_slug(config)
    prev = read_state(config)
    tag = (tag or "").strip()
    try:
        base.mkdir(parents=True, exist_ok=True)
        if tag:
            if not TAG_RE.match(tag):
                raise ValueError("只允许同步 release-v* tag")
        else:
            tag = fetch_latest_tag(repo)
        data = tarball if tarball is not None else download_tarball(repo, tag)
        staging = base / f".staging-{os.getpid()}-{int(time.time())}"
        if staging.exists():
            shutil.rmtree(staging, ignore_errors=True)
        staging.mkdir(parents=True)
        try:
            new_tree = staging / "new"
            files = _extract_tarball(data, new_tree)
            _sync_tree(new_tree, base / "repo")
        finally:
            shutil.rmtree(staging, ignore_errors=True)
        now = time.time()
        state = {
            "tag": tag,
            "repo": repo,
            "synced_at": now,
            "checked_at": now,
            "ok": True,
            "error": "",
            "files": files,
        }
        _write_state(config, state)
        changed = prev.get("tag") != tag or not prev.get("ok")
        return {"ok": True, "changed": changed, **state}
    except Exception as exc:
        now = time.time()
        _write_state(
            config,
            {
                **prev,
                "repo": repo,
                "checked_at": now,
                "ok": False,
                "error": f"{type(exc).__name__}: {exc}"[:300],
            },
        )
        raise