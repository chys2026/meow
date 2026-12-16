"""发送失败待补发队列：网络抖动恢复后自动补发。

QQ 群被动回复窗口现在最长 60 分钟（官方 2026-11 更新；部分旧文档仍写 5 分钟，
所以这里按 50 分钟保守保留）。消息生成成功但发送失败时落盘，网关恢复/容器重启
后由 outbox worker 重试；避免“回答已经生成但用户永远看不到”。
"""

from __future__ import annotations

import sqlite3
import threading
import time
from pathlib import Path

OUTBOX_TTL_DEFAULT = 3300.0
OUTBOX_MAX_ATTEMPTS_DEFAULT = 40


class OutboxStore:
    def __init__(
        self,
        path: Path | str,
        ttl: float = OUTBOX_TTL_DEFAULT,
        max_attempts: int = OUTBOX_MAX_ATTEMPTS_DEFAULT,
    ):
        self.ttl = max(60.0, float(ttl or OUTBOX_TTL_DEFAULT))
        self.max_attempts = max(1, int(max_attempts or OUTBOX_MAX_ATTEMPTS_DEFAULT))
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS outbox (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                created_ts    REAL NOT NULL,
                group_openid  TEXT NOT NULL,
                member_openid TEXT NOT NULL DEFAULT '',
                msg_id        TEXT NOT NULL,
                text          TEXT NOT NULL,
                question      TEXT NOT NULL DEFAULT '',
                status        TEXT NOT NULL DEFAULT '',
                prefer_image  INTEGER NOT NULL DEFAULT 1,
                start_seq     INTEGER NOT NULL DEFAULT 1,
                attempts      INTEGER NOT NULL DEFAULT 0,
                next_retry_ts REAL NOT NULL DEFAULT 0,
                last_error    TEXT NOT NULL DEFAULT '',
                delivered_ts  REAL NOT NULL DEFAULT 0,
                delivery      TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_outbox_pending
                ON outbox(delivered_ts, next_retry_ts, created_ts);
            """
        )
        self._db.commit()
        # 旧库补列：已经发过“稍等”回执（seq=1）的待补发消息需要从 seq=2 开始，避免被平台丢重。
        try:
            cols = {row[1] for row in self._db.execute("PRAGMA table_info(outbox)").fetchall()}
            if "start_seq" not in cols:
                self._db.execute("ALTER TABLE outbox ADD COLUMN start_seq INTEGER NOT NULL DEFAULT 1")
                self._db.commit()
        except sqlite3.Error:
            pass

    def enqueue(
        self,
        *,
        group: str,
        member: str,
        msg_id: str,
        text: str,
        question: str = "",
        status: str = "",
        prefer_image: bool = True,
        start_seq: int = 1,
        now: float | None = None,
        next_retry_ts: float | None = None,
    ) -> int:
        if not group or not msg_id or not text:
            return 0
        ts = time.time() if now is None else float(now)
        retry_at = ts if next_retry_ts is None else float(next_retry_ts)
        with self._lock:
            cur = self._db.execute(
                "INSERT INTO outbox(created_ts, group_openid, member_openid, msg_id,"
                " text, question, status, prefer_image, start_seq, next_retry_ts)"
                " VALUES(?,?,?,?,?,?,?,?,?,?)",
                (
                    ts,
                    group,
                    member or "",
                    msg_id,
                    text,
                    (question or "")[:2000],
                    status or "",
                    1 if prefer_image else 0,
                    max(1, int(start_seq or 1)),
                    retry_at,
                ),
            )
            self._db.commit()
            return int(cur.lastrowid or 0)

    def _prune_locked(self, now: float) -> None:
        self._db.execute(
            "DELETE FROM outbox WHERE"
            " (delivered_ts > 0 AND delivered_ts < ?)"
            " OR (delivered_ts = 0 AND (created_ts < ? OR attempts >= ?))",
            (now - 86400.0, now - self.ttl, self.max_attempts),
        )

    def pending(self, now: float | None = None, limit: int = 10) -> list[dict]:
        ts = time.time() if now is None else float(now)
        with self._lock:
            self._prune_locked(ts)
            self._db.commit()
            rows = self._db.execute(
                "SELECT id, created_ts, group_openid, member_openid, msg_id, text,"
                " question, status, prefer_image, start_seq, attempts"
                " FROM outbox WHERE delivered_ts=0 AND created_ts>=?"
                " AND attempts<? AND next_retry_ts<=?"
                " ORDER BY created_ts ASC, id ASC LIMIT ?",
                (ts - self.ttl, self.max_attempts, ts, max(1, int(limit))),
            ).fetchall()
        return [
            {
                "id": int(r[0]),
                "created_ts": float(r[1]),
                "group_openid": r[2],
                "member_openid": r[3] or "",
                "msg_id": r[4],
                "text": r[5] or "",
                "question": r[6] or "",
                "status": r[7] or "",
                "prefer_image": bool(r[8]),
                "start_seq": int(r[9] or 1),
                "attempts": int(r[10] or 0),
            }
            for r in rows
        ]

    def mark_delivered(self, row_id: int, delivery: str, now: float | None = None) -> None:
        ts = time.time() if now is None else float(now)
        with self._lock:
            self._db.execute(
                "UPDATE outbox SET delivered_ts=?, delivery=?, last_error='' WHERE id=?",
                (ts, delivery or "", int(row_id)),
            )
            self._db.commit()

    def mark_failed(self, row_id: int, error: str = "", now: float | None = None) -> None:
        ts = time.time() if now is None else float(now)
        with self._lock:
            row = self._db.execute(
                "SELECT attempts FROM outbox WHERE id=?", (int(row_id),)
            ).fetchone()
            attempts = int((row or [0])[0] or 0) + 1
            delay = min(60.0, 8.0 * (2 ** min(attempts - 1, 3)))
            self._db.execute(
                "UPDATE outbox SET attempts=?, next_retry_ts=?, last_error=? WHERE id=?",
                (attempts, ts + delay, str(error or "")[:300], int(row_id)),
            )
            self._db.commit()

    def pending_count(self, now: float | None = None) -> int:
        ts = time.time() if now is None else float(now)
        with self._lock:
            row = self._db.execute(
                "SELECT COUNT(*) FROM outbox WHERE delivered_ts=0 AND created_ts>=?"
                " AND attempts<?",
                (ts - self.ttl, self.max_attempts),
            ).fetchone()
        return int(row[0]) if row else 0

    def close(self) -> None:
        with self._lock:
            self._db.close()