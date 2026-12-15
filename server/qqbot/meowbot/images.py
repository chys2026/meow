"""群级图片缓存（24 小时环形）：同一张图，任何群成员后续提问都能复用。

QQ 的附件 URL 带 rkey，过期后无法再下载；所以这里在图片消息到达时就把字节落到
`state/images/`，数据库只存元数据。24 小时后按时间清理，另设总大小/条数上限，避免
一个活跃群把盘吃满。

用途：
  · @ / 自动答遇到“这是什么原因”但图在上一条时，取最近图片；
  · 引用图片时优先用本地副本，不依赖已过期的 QQ URL；
  · 未命中 issue 草稿里记录图片消息与本地缓存路径。
"""

from __future__ import annotations

import hashlib
import logging
import re
import sqlite3
import threading
import time
import urllib.request
from pathlib import Path

log = logging.getLogger("meowbot.images")

MAX_BYTES = 8 * 1024 * 1024
KEEP_SEC = 24 * 3600
MAX_ROWS = 3000
MAX_TOTAL_BYTES = 256 * 1024 * 1024
CONTEXT_WINDOW = 180  # 自动带上最近图片的窗口；24h 只用于显式引用/草稿

_EXT = {
    "image/png": ".png",
    "image/jpeg": ".jpg",
    "image/webp": ".webp",
    "image/gif": ".gif",
    "image/bmp": ".bmp",
}


def _attr(item, name):
    return item.get(name) if isinstance(item, dict) else getattr(item, name, None)


def _mime(item) -> str:
    mime = str(_attr(item, "content_type") or "").strip().lower()
    if mime.startswith("image/"):
        return mime
    name = str(_attr(item, "filename") or "").lower()
    if name.endswith((".jpg", ".jpeg")):
        return "image/jpeg"
    if name.endswith(".webp"):
        return "image/webp"
    if name.endswith(".gif"):
        return "image/gif"
    if name.endswith(".bmp"):
        return "image/bmp"
    if name.endswith(".png"):
        return "image/png"
    return ""


class ImageStore:
    def __init__(
        self,
        path: Path | str,
        root: Path | str,
        *,
        keep_sec: float = KEEP_SEC,
        max_rows: int = MAX_ROWS,
        max_total_bytes: int = MAX_TOTAL_BYTES,
    ):
        self.keep_sec = float(keep_sec)
        self.max_rows = max(1, int(max_rows))
        self.max_total_bytes = max(1, int(max_total_bytes))
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.execute("PRAGMA journal_mode=WAL")
        self._db.execute("PRAGMA synchronous=NORMAL")
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS images (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                group_openid TEXT NOT NULL,
                message_id   TEXT NOT NULL DEFAULT '',
                idx          INTEGER NOT NULL DEFAULT 0,
                author       TEXT NOT NULL DEFAULT '',
                ts           REAL NOT NULL,
                path         TEXT NOT NULL,
                mime         TEXT NOT NULL DEFAULT '',
                size         INTEGER NOT NULL DEFAULT 0,
                filename     TEXT NOT NULL DEFAULT '',
                sha1         TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_images_group_ts
                ON images(group_openid, ts DESC);
            CREATE INDEX IF NOT EXISTS idx_images_message
                ON images(group_openid, message_id);
            """
        )
        self._db.commit()
        self._last_prune = 0.0
        self.prune()

    # -- 写入 ---------------------------------------------------------------

    def capture(self, group: str, message_id: str, author: str, attachments) -> int:
        """下载并缓存一条消息里的图片；返回新增数量。失败不影响答疑主流程。"""
        group = str(group or "").strip()
        message_id = str(message_id or "").strip()
        if not group or not message_id:
            return 0
        added = 0
        for idx, item in enumerate(attachments or []):
            if not isinstance(item, (dict, object)):
                continue
            mime = _mime(item)
            if not mime:
                continue
            try:
                size = int(_attr(item, "size") or 0)
            except (TypeError, ValueError):
                size = 0
            if size and size > MAX_BYTES:
                log.warning("群图过大跳过：%s bytes", size)
                continue
            data = self._read_bytes(item)
            if not data or len(data) > MAX_BYTES:
                continue
            digest = hashlib.sha1(data).hexdigest()
            ext = _EXT.get(mime, ".bin")
            rel = Path(digest[:2]) / f"{digest}{ext}"
            path = self.root / rel
            try:
                if not path.exists():
                    path.parent.mkdir(parents=True, exist_ok=True)
                    tmp = path.with_suffix(path.suffix + ".tmp")
                    tmp.write_bytes(data)
                    tmp.replace(path)
            except OSError as exc:
                log.warning("群图落盘失败：%s", exc)
                continue
            now = time.time()
            try:
                with self._lock:
                    exists = self._db.execute(
                        "SELECT 1 FROM images WHERE group_openid=? AND message_id=? AND idx=?",
                        (group, message_id, idx),
                    ).fetchone()
                    if exists:
                        continue
                    self._db.execute(
                        "INSERT INTO images(group_openid, message_id, idx, author, ts, path,"
                        " mime, size, filename, sha1) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        (
                            group, message_id, idx, str(author or ""), now,
                            str(path), mime, len(data),
                            str(_attr(item, "filename") or ""), digest,
                        ),
                    )
                    self._db.commit()
                added += 1
            except sqlite3.Error as exc:
                log.warning("群图入库失败：%s", exc)
        if added:
            self.prune()
        return added

    def _read_bytes(self, item) -> bytes | None:
        local_path = str(_attr(item, "local_path") or "")
        if local_path:
            try:
                return Path(local_path).read_bytes()
            except OSError as exc:
                log.warning("本地图片读取失败：%s", exc)
                return None
        url = str(_attr(item, "url") or "")
        if not url.startswith(("http://", "https://")):
            return None
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.read(MAX_BYTES + 1)
        except Exception as exc:
            log.warning("群图下载失败：%s", exc)
            return None

    # -- 读取 ---------------------------------------------------------------

    @staticmethod
    def _row(row) -> dict:
        keys = ("id", "group", "message_id", "idx", "author", "ts", "path", "mime",
                "size", "filename", "sha1")
        data = dict(zip(keys, row))
        data["attachment"] = {
            "content_type": data["mime"],
            "url": "",
            "local_path": data["path"],
            "size": data["size"],
            "filename": data["filename"],
        }
        return data

    def recent(
        self, group: str, *, since: float | None = None, limit: int = 20
    ) -> list[dict]:
        if time.time() - self._last_prune > 600:
            self.prune()
        cutoff = time.time() - self.keep_sec if since is None else float(since)
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id, group_openid, message_id, idx, author, ts, path, mime,"
                    " size, filename, sha1 FROM images"
                    " WHERE group_openid=? AND ts>=? ORDER BY ts DESC, id DESC LIMIT ?",
                    (group, cutoff, max(1, min(100, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [self._row(row) for row in rows if Path(row[6]).exists()]

    def for_message(self, group: str, message_id: str) -> list[dict]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id, group_openid, message_id, idx, author, ts, path, mime,"
                    " size, filename, sha1 FROM images"
                    " WHERE group_openid=? AND message_id=? ORDER BY idx",
                    (group, message_id),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [self._row(row) for row in rows if Path(row[6]).exists()]

    def context_images(
        self, group: str, *, window: float = CONTEXT_WINDOW, current_author: str = ""
    ) -> tuple[list[dict], bool]:
        """返回 (可用于本轮的图片, 是否因多图无法判断)。

        群里只有一张 → 任何人提问都可带上；多张时只有最新一张是提问者自己的才带，
        否则不猜，交给调用方追问“引用一下”。
        """
        items = self.recent(group, since=time.time() - window, limit=10)
        if not items:
            return [], False
        if len(items) == 1:
            return items, False
        if current_author and items[0]["author"] == current_author:
            return [items[0]], False
        return [], True

    # -- 清理 ---------------------------------------------------------------

    def count(self) -> int:
        try:
            with self._lock:
                row = self._db.execute("SELECT COUNT(*) FROM images").fetchone()
            return int(row[0] if row else 0)
        except sqlite3.Error:
            return 0

    def prune(self) -> None:
        self._last_prune = time.time()
        cutoff = time.time() - self.keep_sec
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id, path, size FROM images WHERE ts<?", (cutoff,)
                ).fetchall()
                self._delete_rows(rows)
                rows = self._db.execute(
                    "SELECT id, path, size FROM images ORDER BY ts DESC LIMIT -1 OFFSET ?",
                    (self.max_rows,),
                ).fetchall()
                self._delete_rows(rows)
                total = self._db.execute(
                    "SELECT COALESCE(SUM(size),0) FROM images"
                ).fetchone()[0]
                if total > self.max_total_bytes:
                    rows = self._db.execute(
                        "SELECT id, path, size FROM images ORDER BY ts ASC"
                    ).fetchall()
                    freed = 0
                    drop = []
                    for row in rows:
                        drop.append(row)
                        freed += int(row[2] or 0)
                        if total - freed <= self.max_total_bytes:
                            break
                    self._delete_rows(drop)
        except sqlite3.Error as exc:
            log.warning("群图清理失败：%s", exc)

    def _delete_rows(self, rows) -> None:
        if not rows:
            return
        for row in rows:
            try:
                Path(row[1]).unlink(missing_ok=True)
            except OSError:
                pass
            self._db.execute("DELETE FROM images WHERE id=?", (row[0],))
        self._db.commit()

    def close(self) -> None:
        with self._lock:
            self._db.close()