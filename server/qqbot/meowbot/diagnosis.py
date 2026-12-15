"""待补充信息的跨轮状态：bot 问“把地址/平台/日志发我”后，下一条能接上。

为什么不用会话历史
------------------
`Sessions` 存的是问答正文，没有“我在等什么”的语义；用户隔几分钟回一句
“tv”或一个 URL 时，模型不一定知道这是在回答上一问。这里只存一条待补充
记录（群+人），带 TTL，命中后把原问题和新补充拼给引擎，答完即清。
"""

from __future__ import annotations

import sqlite3
import threading
import time
from pathlib import Path

TTL_DEFAULT = 600


class DiagnosisStore:
    def __init__(self, path: Path | str, ttl: int = TTL_DEFAULT):
        self.ttl = max(30, int(ttl or TTL_DEFAULT))
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS pending (
                group_openid TEXT NOT NULL,
                user_openid  TEXT NOT NULL,
                topic        TEXT NOT NULL DEFAULT '',
                question     TEXT NOT NULL DEFAULT '',
                missing      TEXT NOT NULL DEFAULT '',
                created_ts   REAL NOT NULL,
                updated_ts   REAL NOT NULL,
                PRIMARY KEY(group_openid, user_openid)
            );
            CREATE INDEX IF NOT EXISTS idx_pending_updated ON pending(updated_ts);
            """
        )
        self._db.commit()

    def set(self, group: str, user: str, topic: str, question: str, missing: str = "") -> None:
        now = time.time()
        with self._lock:
            self._db.execute(
                "INSERT INTO pending(group_openid,user_openid,topic,question,missing,created_ts,updated_ts)"
                " VALUES(?,?,?,?,?,?,?)"
                " ON CONFLICT(group_openid,user_openid) DO UPDATE SET"
                " topic=excluded.topic, question=excluded.question, missing=excluded.missing,"
                " updated_ts=excluded.updated_ts",
                (group, user, topic, question, missing, now, now),
            )
            self._db.commit()

    def get(self, group: str, user: str) -> dict | None:
        now = time.time()
        with self._lock:
            row = self._db.execute(
                "SELECT topic,question,missing,created_ts,updated_ts FROM pending"
                " WHERE group_openid=? AND user_openid=?",
                (group, user),
            ).fetchone()
            if not row:
                return None
            if now - float(row[4]) > self.ttl:
                self._db.execute(
                    "DELETE FROM pending WHERE group_openid=? AND user_openid=?", (group, user)
                )
                self._db.commit()
                return None
            return {
                "topic": row[0] or "",
                "question": row[1] or "",
                "missing": row[2] or "",
                "created_ts": float(row[3]),
                "updated_ts": float(row[4]),
            }

    def clear(self, group: str, user: str) -> None:
        with self._lock:
            self._db.execute(
                "DELETE FROM pending WHERE group_openid=? AND user_openid=?", (group, user)
            )
            self._db.commit()

    def prune(self) -> int:
        cutoff = time.time() - self.ttl
        with self._lock:
            cur = self._db.execute("DELETE FROM pending WHERE updated_ts < ?", (cutoff,))
            self._db.commit()
            return cur.rowcount or 0

    def close(self) -> None:
        with self._lock:
            self._db.close()