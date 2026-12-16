"""管理操作审计：记录谁在面板上改了什么，支持回看与追溯。"""

from __future__ import annotations

import logging
import sqlite3
import threading
import time
from pathlib import Path

log = logging.getLogger("meowbot.audit")


class AuditLog:
    def __init__(self, path: Path | str):
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.execute(
            """
            CREATE TABLE IF NOT EXISTS audit (
                id      INTEGER PRIMARY KEY AUTOINCREMENT,
                ts      REAL NOT NULL,
                actor   TEXT NOT NULL DEFAULT 'admin',
                action  TEXT NOT NULL,
                target  TEXT NOT NULL DEFAULT '',
                detail  TEXT NOT NULL DEFAULT ''
            )
            """
        )
        self._db.execute("CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit(ts DESC)")
        self._db.commit()

    def record(self, action: str, target: str = "", detail: str = "", actor: str = "admin") -> int:
        try:
            with self._lock:
                cur = self._db.execute(
                    "INSERT INTO audit(ts,actor,action,target,detail) VALUES(?,?,?,?,?)",
                    (time.time(), actor[:60], action[:80], str(target or "")[:200], str(detail or "")[:600]),
                )
                self._db.commit()
                return int(cur.lastrowid or 0)
        except sqlite3.Error as exc:
            log.debug("audit record 失败：%s", exc)
            return 0

    def recent(self, limit: int = 50) -> list[dict]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id,ts,actor,action,target,detail FROM audit ORDER BY ts DESC LIMIT ?",
                    (max(1, min(300, int(limit))),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "id": int(r[0]), "ts": float(r[1]), "actor": r[2],
                "action": r[3], "target": r[4], "detail": r[5],
            }
            for r in rows
        ]

    def close(self) -> None:
        with self._lock:
            self._db.close()