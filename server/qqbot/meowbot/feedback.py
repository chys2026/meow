"""回答反馈：群友引用机器人回复，只发 👍/👎（或 赞/踩）即记一票。

QQ 群消息没有 reaction API（频道才有），所以用“引用 + 单表情”当投票。
只记结构化结果（问题、票型、时间），不记投票人昵称；openid 只用于去重。
"""

from __future__ import annotations

import json
import logging
import sqlite3
import threading
import time
from pathlib import Path

log = logging.getLogger("meowbot.feedback")

VOTES = {
    "👍": "up",
    "👎": "down",
    "赞": "up",
    "踩": "down",
    "好评": "up",
    "差评": "down",
}


def detect_vote(text: str) -> str | None:
    """整条消息只有一个投票词才算，避免把“赞一下这个源”误判成反馈。"""
    compact = "".join((text or "").split())
    return VOTES.get(compact)


class FeedbackStore:
    def __init__(self, path: Path | str):
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS answers (
                group_openid TEXT NOT NULL,
                bot_msg_id   TEXT NOT NULL,
                question     TEXT NOT NULL DEFAULT '',
                status       TEXT NOT NULL DEFAULT '',
                ts           REAL NOT NULL,
                PRIMARY KEY (group_openid, bot_msg_id)
            );
            CREATE TABLE IF NOT EXISTS votes (
                group_openid TEXT NOT NULL,
                bot_msg_id   TEXT NOT NULL,
                voter        TEXT NOT NULL,
                vote         TEXT NOT NULL,
                ts           REAL NOT NULL,
                reason       TEXT NOT NULL DEFAULT '',
                UNIQUE (group_openid, bot_msg_id, voter)
            );
            CREATE INDEX IF NOT EXISTS idx_votes_ts ON votes(ts);
            CREATE TABLE IF NOT EXISTS reason_prompts (
                group_openid TEXT NOT NULL,
                voter        TEXT NOT NULL,
                bot_msg_id   TEXT NOT NULL,
                ts           REAL NOT NULL,
                PRIMARY KEY (group_openid, voter)
            );
            """
        )
        self._migrate()
        self._db.commit()

    def _migrate(self) -> None:
        cols = {row[1] for row in self._db.execute("PRAGMA table_info(votes)")}
        if "reason" not in cols:
            self._db.execute("ALTER TABLE votes ADD COLUMN reason TEXT NOT NULL DEFAULT ''")
        if "review_state" not in cols:
            self._db.execute(
                "ALTER TABLE votes ADD COLUMN review_state TEXT NOT NULL DEFAULT ''"
            )

    def record_answer(self, group: str, bot_mid: str, question: str, status: str) -> None:
        if not group or not bot_mid:
            return
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO answers(group_openid, bot_msg_id, question, status, ts) VALUES(?,?,?,?,?)"
                    " ON CONFLICT(group_openid, bot_msg_id) DO UPDATE SET"
                    " question=excluded.question, status=excluded.status",
                    (group, bot_mid, (question or "")[:300], status or "", time.time()),
                )
                self._db.commit()
        except sqlite3.Error as exc:
            log.warning("反馈记录失败：%s", exc)

    def vote(self, group: str, bot_mid: str, voter: str, vote: str) -> str | None:
        """记一票；同一人对同一条只算一次，重复返回 None。"""
        if vote not in ("up", "down"):
            return None
        try:
            with self._lock:
                cur = self._db.execute(
                    "INSERT OR IGNORE INTO votes(group_openid, bot_msg_id, voter, vote, ts) VALUES(?,?,?,?,?)",
                    (group, bot_mid, voter or "", vote, time.time()),
                )
                self._db.commit()
            return vote if cur.rowcount else None
        except sqlite3.Error as exc:
            log.warning("反馈写入失败：%s", exc)
            return None

    def ask_reason(self, group: str, bot_mid: str, voter: str) -> None:
        """差评后追问原因：记一条待回复，下一条消息按数字归因。"""
        if not group or not bot_mid or not voter:
            return
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO reason_prompts(group_openid, voter, bot_msg_id, ts) VALUES(?,?,?,?)"
                    " ON CONFLICT(group_openid, voter) DO UPDATE SET"
                    " bot_msg_id=excluded.bot_msg_id, ts=excluded.ts",
                    (group, voter, bot_mid, time.time()),
                )
                self._db.commit()
        except sqlite3.Error as exc:
            log.warning("追问原因失败：%s", exc)

    def take_prompt(self, group: str, voter: str, max_age: float = 900) -> str:
        """取出并清掉待归因记录，超过 max_age 视为过期。返回 bot_msg_id。"""
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT bot_msg_id, ts FROM reason_prompts WHERE group_openid=? AND voter=?",
                    (group, voter or ""),
                ).fetchone()
                if not row:
                    return ""
                self._db.execute(
                    "DELETE FROM reason_prompts WHERE group_openid=? AND voter=?", (group, voter)
                )
                self._db.commit()
            return row[0] if time.time() - row[1] <= max_age else ""
        except sqlite3.Error:
            return ""

    def set_reason(self, group: str, bot_mid: str, voter: str, reason: str) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE votes SET reason=? WHERE group_openid=? AND bot_msg_id=? AND voter=?"
                    " AND vote='down'",
                    (reason[:60], group, bot_mid, voter),
                )
                self._db.commit()
            return cur.rowcount > 0
        except sqlite3.Error:
            return False

    def reasons(self, limit: int = 8) -> list[dict]:
        """差评原因聚合：最近 30 天，按次数倒序。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT reason, COUNT(*) c FROM votes"
                    " WHERE vote='down' AND reason != '' AND ts > ?"
                    " GROUP BY reason ORDER BY c DESC LIMIT ?",
                    (time.time() - 30 * 86400, max(1, min(30, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [{"reason": r[0], "count": r[1]} for r in rows]

    def voted_reply_ids(self, limit: int = 200) -> list[str]:
        """控制台「有反馈」筛选用：最近有票的 bot_msg_id。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT DISTINCT bot_msg_id FROM votes ORDER BY ts DESC LIMIT ?",
                    (max(1, min(1000, limit)),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [r[0] for r in rows]

    def for_answer(self, group: str, bot_mid: str) -> dict:
        """控制台详情用：某条回答的赞/踩票与投票人（只给 openid 后 6 位由前端处理）。"""
        if not group or not bot_mid:
            return {"up": 0, "down": 0, "items": []}
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT vote, voter, ts, reason FROM votes"
                    " WHERE group_openid=? AND bot_msg_id=? ORDER BY ts",
                    (group, bot_mid),
                ).fetchall()
        except sqlite3.Error:
            return {"up": 0, "down": 0, "items": []}
        items = [{"vote": r[0], "voter": r[1], "ts": r[2], "reason": r[3]} for r in rows]
        return {
            "up": sum(1 for item in items if item["vote"] == "up"),
            "down": sum(1 for item in items if item["vote"] == "down"),
            "items": items,
        }

    def stats(self, *, group: str = "", days: int = 0) -> dict:
        """赞/踩统计；支持按群和最近天数过滤，供看板与群筛选联动。"""
        where = " WHERE 1=1"
        args: list = []
        if group:
            where += " AND group_openid=?"
            args.append(group)
        if days and int(days) > 0:
            where += " AND ts>=?"
            args.append(time.time() - int(days) * 86400)
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT vote, COUNT(*) FROM votes" + where + " GROUP BY vote", args
                ).fetchall()
                awhere = " WHERE 1=1"
                aargs: list = []
                if group:
                    awhere += " AND group_openid=?"
                    aargs.append(group)
                if days and int(days) > 0:
                    awhere += " AND ts>=?"
                    aargs.append(time.time() - int(days) * 86400)
                answered = self._db.execute(
                    "SELECT COUNT(*) FROM answers" + awhere, aargs
                ).fetchone()[0]
        except sqlite3.Error:
            return {"answered": 0, "up": 0, "down": 0, "rate": None, "votes": 0}
        counts = dict(rows)
        up, down = counts.get("up", 0), counts.get("down", 0)
        total = up + down
        return {
            "answered": answered,
            "up": up,
            "down": down,
            "votes": total,
            "rate": round(up / total, 3) if total else None,
        }

    def recent(self, limit: int = 10) -> list[dict]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT v.vote, v.ts, COALESCE(a.question,''), a.status, v.group_openid, v.bot_msg_id"
                    " FROM votes v LEFT JOIN answers a"
                    "   ON a.group_openid=v.group_openid AND a.bot_msg_id=v.bot_msg_id"
                    " ORDER BY v.ts DESC LIMIT ?",
                    (max(1, min(50, limit)),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "vote": r[0],
                "ts": r[1],
                "question": r[2],
                "status": r[3],
                "group": r[4],
                "bot_msg_id": r[5],
            }
            for r in rows
        ]

    def worst(self, limit: int = 5) -> list[dict]:
        """差评最多的问题，用来决定补哪块文档。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT COALESCE(a.question,''), COUNT(*) c FROM votes v"
                    " LEFT JOIN answers a ON a.group_openid=v.group_openid AND a.bot_msg_id=v.bot_msg_id"
                    " WHERE v.vote='down' GROUP BY a.question ORDER BY c DESC LIMIT ?",
                    (max(1, min(20, limit)),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [{"question": r[0], "down": r[1]} for r in rows if r[0]]

    def review_queue(self, limit: int = 30, state: str = "") -> list[dict]:
        """差评复核队列：👎 + 原因 + 原问题；state 为空时返回待处理与已处理。"""
        sql = (
            "SELECT v.group_openid, v.bot_msg_id, v.voter, v.ts, v.reason,"
            " v.review_state, COALESCE(a.question,''), COALESCE(a.status,'')"
            " FROM votes v LEFT JOIN answers a"
            " ON a.group_openid=v.group_openid AND a.bot_msg_id=v.bot_msg_id"
            " WHERE v.vote='down'"
        )
        args: list = []
        if state:
            sql += " AND v.review_state=?"
            args.append(state)
        sql += " ORDER BY v.ts DESC LIMIT ?"
        args.append(max(1, min(200, limit)))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "group": row[0],
                "bot_msg_id": row[1],
                "voter": row[2],
                "ts": row[3],
                "reason": row[4],
                "state": row[5],
                "question": row[6],
                "answer_status": row[7],
            }
            for row in rows
        ]

    def mark_review(self, group: str, bot_mid: str, voter: str, state: str) -> bool:
        if state not in ("done", "ignored", ""):
            return False
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE votes SET review_state=? WHERE group_openid=? AND bot_msg_id=?"
                    " AND voter=? AND vote='down'",
                    (state, group, bot_mid, voter),
                )
                self._db.commit()
                return cur.rowcount > 0
        except sqlite3.Error:
            return False

    def export(self) -> str:
        return json.dumps({"stats": self.stats(), "recent": self.recent(20)}, ensure_ascii=False)

    def close(self) -> None:
        with self._lock:
            self._db.close()

