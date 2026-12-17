"""近期消息缓存：解析“回复/引用某条消息”。

QQ 群消息事件只带被引用消息的 id（有时只有 `message_scene.ext` 里的 `ref_msg_idx`），
官方没有“按 id 取群消息”的接口（实测 `GET /v2/groups/{g}/messages/{id}` 返回 405），
所以只能自己缓存。必须落盘：实测用户引用的常是重启前几分钟的消息，进程内缓存一重启
就全丢，表现就是“机器人说没看到你引用的那条”。

落盘位置默认 `<state_dir>/recent.sqlite3`，只存文本与附件元数据（不存图片字节）。
"""

from __future__ import annotations

import json
import logging
import sqlite3
import threading
import time
from dataclasses import dataclass
from pathlib import Path

log = logging.getLogger("meowbot.cache")

DEFAULT_TTL = 24 * 3600
DEFAULT_MAX_SIZE = 5000


@dataclass(frozen=True)
class CachedMessage:
    group: str
    mid: str
    author: str
    content: str
    attachments: tuple[dict, ...] = ()
    ts: float = 0.0

    @property
    def has_image(self) -> bool:
        return any(
            str(item.get("content_type") or "").startswith("image/")
            for item in self.attachments
        )

    @property
    def is_bot(self) -> bool:
        return self.author == "bot"


class RecentMessages:
    """按 (group_openid, message_id) 缓存；另建 msg_idx 索引供 ref_msg_idx 回查。"""

    def __init__(
        self,
        path: Path | str | None = None,
        ttl: float = DEFAULT_TTL,
        max_size: int = DEFAULT_MAX_SIZE,
    ):
        self.ttl = ttl
        self.max_size = max_size
        self._lock = threading.Lock()
        self._puts = 0
        target = ":memory:" if path is None else str(path)
        if target != ":memory:":
            Path(target).parent.mkdir(parents=True, exist_ok=True)
        try:
            self._db = self._connect(target)
        except sqlite3.Error as exc:
            # 状态目录只读/权限不对时不能让 bot 起不来，退化成进程内缓存。
            log.warning("消息缓存无法落盘（%s），退化为内存缓存：%s", target, exc)
            self._db = self._connect(":memory:")
        try:
            self._prune(now=time.time())
        except sqlite3.Error as exc:
            log.warning("消息缓存清理失败（不影响使用）：%s", exc)

    @staticmethod
    def _connect(target: str) -> sqlite3.Connection:
        db = sqlite3.connect(target, check_same_thread=False, timeout=10)
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("PRAGMA synchronous=NORMAL")
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS messages (
                group_openid TEXT NOT NULL,
                message_id   TEXT NOT NULL,
                author       TEXT NOT NULL DEFAULT '',
                content      TEXT NOT NULL DEFAULT '',
                attachments  TEXT NOT NULL DEFAULT '[]',
                msg_idx      TEXT NOT NULL DEFAULT '',
                ts           REAL NOT NULL,
                PRIMARY KEY (group_openid, message_id)
            );
            CREATE INDEX IF NOT EXISTS idx_messages_idx ON messages(group_openid, msg_idx);
            CREATE INDEX IF NOT EXISTS idx_messages_ts ON messages(ts);
            """
        )
        db.commit()
        return db

    # -- 写入 ---------------------------------------------------------------

    def put(
        self,
        group: str,
        mid: str,
        author: str,
        content: str,
        attachments=(),
        msg_idx: str = "",
    ) -> None:
        if not group or not mid:
            return
        now = time.time()
        payload = json.dumps(list(attachments or ()), ensure_ascii=False)
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO messages(group_openid, message_id, author, content, attachments, msg_idx, ts)"
                    " VALUES(?,?,?,?,?,?,?)"
                    " ON CONFLICT(group_openid, message_id) DO UPDATE SET"
                    "   author=excluded.author, content=excluded.content,"
                    "   attachments=excluded.attachments,"
                    "   msg_idx=CASE WHEN excluded.msg_idx<>'' THEN excluded.msg_idx ELSE messages.msg_idx END,"
                    "   ts=excluded.ts",
                    (
                        group,
                        mid,
                        author or "",
                        (content or "").strip(),
                        payload,
                        msg_idx or "",
                        now,
                    ),
                )
                self._db.commit()
                self._puts += 1
                if self._puts % 64 == 0:
                    self._prune(now=now)
        except sqlite3.Error as exc:
            # 缓存写失败不影响答疑主流程。
            log.warning("消息缓存写入失败：%s", exc)

    def _prune(self, now: float) -> None:
        """过期清理 + 超量时删最旧的，避免无限增长（必须在持锁时调用）。"""
        cutoff = now - self.ttl
        self._db.execute("DELETE FROM messages WHERE ts < ?", (cutoff,))
        count = self._db.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
        if count > self.max_size:
            self._db.execute(
                "DELETE FROM messages WHERE rowid IN ("
                "  SELECT rowid FROM messages ORDER BY ts ASC LIMIT ?)",
                (count - self.max_size,),
            )
        self._db.commit()

    # -- 读取 ---------------------------------------------------------------

    def get(self, group: str, mid: str) -> CachedMessage | None:
        if not group or not mid:
            return None
        return self._get_where(group, "message_id=?", mid)

    def get_by_idx(self, group: str, idx: str) -> CachedMessage | None:
        if not group or not idx:
            return None
        return self._get_where(group, "msg_idx=?", idx)

    def _get_where(self, group: str, clause: str, value: str) -> CachedMessage | None:
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT group_openid, message_id, author, content, attachments, ts"
                    f" FROM messages WHERE group_openid=? AND {clause}"
                    " ORDER BY ts DESC LIMIT 1",
                    (group, value),
                ).fetchone()
        except sqlite3.Error as exc:
            log.warning("消息缓存读取失败：%s", exc)
            return None
        if row is None:
            return None
        if time.time() - row[5] > self.ttl:
            return None
        try:
            attachments = tuple(json.loads(row[4] or "[]"))
        except (TypeError, ValueError):
            attachments = ()
        return CachedMessage(
            group=row[0],
            mid=row[1],
            author=row[2],
            content=row[3],
            attachments=attachments,
            ts=row[5],
        )

    def previous_any(
        self, group: str, before_ts: float | None = None, window: float = 180,
        exclude_mid: str = "",
    ) -> CachedMessage | None:
        """同群最近一条非 bot 文字消息（跨用户）；用于群里刚讨论完 A 的事，B 接着问。"""
        if not group:
            return None
        before = time.time() if before_ts is None else float(before_ts)
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT group_openid, message_id, author, content, attachments, ts"
                    " FROM messages WHERE group_openid=? AND author<>'bot' AND ts<=?"
                    " AND message_id<>? AND TRIM(content)<>''"
                    " ORDER BY ts DESC, rowid DESC LIMIT 1",
                    (group, before, exclude_mid or ""),
                ).fetchone()
        except sqlite3.Error:
            return None
        if not row or before - float(row[5]) > window:
            return None
        try:
            attachments = tuple(json.loads(row[4] or "[]"))
        except (TypeError, ValueError):
            attachments = ()
        return CachedMessage(
            group=row[0], mid=row[1], author=row[2], content=row[3],
            attachments=attachments, ts=float(row[5]),
        )

    def timeline(
        self, group: str, before_ts: float | None = None, limit: int = 8
    ) -> list[CachedMessage]:
        """按时间正序返回最近若干条消息，供 issue 草稿记录现场。"""
        before = time.time() if before_ts is None else float(before_ts)
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT group_openid, message_id, author, content, attachments, ts"
                    " FROM messages WHERE group_openid=? AND ts<=?"
                    " ORDER BY ts DESC LIMIT ?",
                    (group, before, max(1, min(300, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for row in reversed(rows):
            try:
                attachments = tuple(json.loads(row[4] or "[]"))
            except (TypeError, ValueError):
                attachments = ()
            out.append(
                CachedMessage(
                    group=row[0], mid=row[1], author=row[2], content=row[3],
                    attachments=attachments, ts=float(row[5]),
                )
            )
        return out

    def previous(
        self, group: str, author: str, before_ts: float | None = None,
        window: float = 180, exclude_mid: str = "",
    ) -> CachedMessage | None:
        """同一群、同一人、最近一条有文字的消息；用于“这是什么原因”这类泛问补上文。"""
        if not group or not author:
            return None
        before = time.time() if before_ts is None else float(before_ts)
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT group_openid, message_id, author, content, attachments, ts"
                    " FROM messages WHERE group_openid=? AND author=? AND ts<=?"
                    " AND message_id<>? AND TRIM(content)<>''"
                    " ORDER BY ts DESC, rowid DESC LIMIT 1",
                    (group, author, before, exclude_mid or ""),
                ).fetchone()
        except sqlite3.Error:
            return None
        if not row or before - float(row[5]) > window:
            return None
        try:
            attachments = tuple(json.loads(row[4] or "[]"))
        except (TypeError, ValueError):
            attachments = ()
        return CachedMessage(
            group=row[0], mid=row[1], author=row[2], content=row[3],
            attachments=attachments, ts=float(row[5]),
        )

    def members(self) -> list[tuple[str, str, float, float, int]]:
        """近缓存内出现过的群成员（group, member, first_ts, last_ts, 消息数）。

        名册启动回填用：QQ 没有公开的群成员昵称接口，只能先把见过的人补进本地表。
        """
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT group_openid, author, MIN(ts), MAX(ts), COUNT(*)"
                    " FROM messages WHERE author<>'' AND author<>'bot'"
                    " GROUP BY group_openid, author"
                ).fetchall()
        except sqlite3.Error:
            return []
        return [(str(r[0]), str(r[1]), float(r[2]), float(r[3]), int(r[4])) for r in rows]

    def close(self) -> None:
        with self._lock:
            self._db.close()
