"""问答流水：给控制台看的“触发点 → 机器人做了什么”。

只落本地 SQLite（state/console.sqlite3），登录后的控制台可见；不写进公开日志。
字段覆盖：用户问题、状态、工具、命中文档、耗时、回复形态（图/文）、引用命中方式。
"""

from __future__ import annotations

import sqlite3
import threading
import time
from pathlib import Path

MAX_ROWS = 3000
KEEP_DAYS = 7

COLUMNS = (
    "id", "ts", "group", "user", "question", "status", "tools", "hits", "top",
    "llm_ms", "total_ms", "reply_len", "images", "delivery", "quote", "note", "answer",
    "reply_id", "card_path", "top_score", "docs", "reason", "meta",
)

# SELECT 顺序与 COLUMNS 对齐（group_openid/user_openid 在库里叫别名）
SELECT_SQL = (
    "SELECT id, ts, group_openid, user_openid, question, status, tools, hits, top,"
    " llm_ms, total_ms, reply_len, images, delivery, quote, note, answer,"
    " reply_id, card_path, top_score, docs, reason, meta FROM interactions"
)


def _row(row) -> dict:
    return dict(zip(COLUMNS, row))


class InteractionStore:
    def __init__(self, path: Path | str, max_rows: int = MAX_ROWS):
        self.max_rows = max_rows
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS interactions (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                ts           REAL NOT NULL,
                group_openid TEXT NOT NULL DEFAULT '',
                user_openid  TEXT NOT NULL DEFAULT '',
                question     TEXT NOT NULL DEFAULT '',
                status       TEXT NOT NULL DEFAULT '',
                tools        TEXT NOT NULL DEFAULT '',
                hits         INTEGER NOT NULL DEFAULT 0,
                top          TEXT NOT NULL DEFAULT '',
                llm_ms       INTEGER NOT NULL DEFAULT 0,
                total_ms     INTEGER NOT NULL DEFAULT 0,
                reply_len    INTEGER NOT NULL DEFAULT 0,
                images       INTEGER NOT NULL DEFAULT 0,
                delivery     TEXT NOT NULL DEFAULT '',
                quote        TEXT NOT NULL DEFAULT '',
                note         TEXT NOT NULL DEFAULT '',
                answer       TEXT NOT NULL DEFAULT '',
                reply_id     TEXT NOT NULL DEFAULT '',
                card_path    TEXT NOT NULL DEFAULT '',
                top_score    REAL NOT NULL DEFAULT 0,
                docs         INTEGER NOT NULL DEFAULT 0,
                reason       TEXT NOT NULL DEFAULT '',
                meta         TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_interactions_ts ON interactions(ts);
            CREATE INDEX IF NOT EXISTS idx_interactions_group ON interactions(group_openid, ts);
            CREATE INDEX IF NOT EXISTS idx_interactions_status ON interactions(status, ts);
            CREATE INDEX IF NOT EXISTS idx_interactions_reply ON interactions(group_openid, reply_id);
            """
        )
        self._db.commit()
        # 老库补列（CREATE TABLE IF NOT EXISTS 不会改已有表）
        for ddl in (
            "ALTER TABLE interactions ADD COLUMN answer TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE interactions ADD COLUMN reply_id TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE interactions ADD COLUMN card_path TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE interactions ADD COLUMN top_score REAL NOT NULL DEFAULT 0",
            "ALTER TABLE interactions ADD COLUMN docs INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE interactions ADD COLUMN reason TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE interactions ADD COLUMN meta TEXT NOT NULL DEFAULT ''",
        ):
            try:
                self._db.execute(ddl)
                self._db.commit()
            except sqlite3.Error:
                pass

    def record(
        self,
        *,
        group: str,
        user: str,
        question: str,
        status: str,
        tools: str = "",
        hits: int = 0,
        top: str = "",
        llm_ms: int = 0,
        total_ms: int = 0,
        reply_len: int = 0,
        images: int = 0,
        delivery: str = "",
        quote: str = "",
        note: str = "",
        answer: str = "",
        reply_id: str = "",
        card_path: str = "",
        top_score: float = 0.0,
        docs: int = 0,
        reason: str = "",
        meta: str = "",
    ) -> int:
        try:
            with self._lock:
                cur = self._db.execute(
                    "INSERT INTO interactions(ts, group_openid, user_openid, question, status, tools,"
                    " hits, top, llm_ms, total_ms, reply_len, images, delivery, quote, note, answer,"
                    " reply_id, card_path, top_score, docs, reason, meta)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        time.time(),
                        group or "",
                        user or "",
                        (question or "")[:2000],
                        status or "",
                        tools or "",
                        int(hits or 0),
                        top or "",
                        int(llm_ms or 0),
                        int(total_ms or 0),
                        int(reply_len or 0),
                        int(images or 0),
                        delivery or "",
                        quote or "",
                        note or "",
                        (answer or "")[:2000],
                        reply_id or "",
                        card_path or "",
                        float(top_score or 0),
                        int(docs or 0),
                        reason or "",
                        (meta or "")[:8000],
                    ),
                )
                self._db.commit()
                if self._db.total_changes % 32 == 0:
                    self._prune()
                return int(cur.lastrowid or 0)
        except sqlite3.Error:
            pass
        return 0

    def _prune(self) -> None:
        cutoff = time.time() - KEEP_DAYS * 86400
        self._db.execute("DELETE FROM interactions WHERE ts < ?", (cutoff,))
        count = self._db.execute("SELECT COUNT(*) FROM interactions").fetchone()[0]
        if count > self.max_rows:
            self._db.execute(
                "DELETE FROM interactions WHERE id IN ("
                " SELECT id FROM interactions ORDER BY ts ASC LIMIT ?)",
                (count - self.max_rows,),
            )
        self._db.commit()

    def recent(self, limit: int = 30) -> list[dict]:
        return self.query(limit=limit)

    @staticmethod
    def _filters(
        q: str = "",
        group: str = "",
        status: str = "",
        since: float = 0.0,
        until: float = 0.0,
        user: str = "",
        has_image: bool = False,
        reply_ids: list[str] | None = None,
    ) -> tuple[str, list]:
        """面板筛选用；全部走参数绑定，不做字符串拼用户输入。"""
        where: list[str] = []
        args: list = []
        if since:
            where.append("ts>=?")
            args.append(float(since))
        if until:
            where.append("ts<?")
            args.append(float(until))
        if group:
            where.append("group_openid=?")
            args.append(group)
        if status:
            where.append("status=?")
            args.append(status)
        if user:
            where.append("user_openid=?")
            args.append(user)
        if has_image:
            where.append("images>0")
        text = " ".join((q or "").split())
        if text:
            like = f"%{text}%"
            where.append("(question LIKE ? OR answer LIKE ? OR top LIKE ? OR note LIKE ?)")
            args.extend([like, like, like, like])
        if reply_ids is not None:
            if not reply_ids:
                where.append("0")
            else:
                marks = ",".join("?" for _ in reply_ids)
                where.append(f"reply_id IN ({marks})")
                args.extend(reply_ids)
        sql = (" WHERE " + " AND ".join(where)) if where else ""
        return sql, args

    def query(
        self,
        *,
        limit: int = 30,
        offset: int = 0,
        q: str = "",
        group: str = "",
        status: str = "",
        since: float = 0.0,
        until: float = 0.0,
        user: str = "",
        sort: str = "time",
        has_image: bool = False,
        reply_ids: list[str] | None = None,
    ) -> list[dict]:
        sql_where, args = self._filters(
            q=q, group=group, status=status, since=since, until=until, user=user,
            has_image=has_image, reply_ids=reply_ids,
        )
        order = {
            "slow": "total_ms DESC",
            "score": "top_score ASC, ts DESC",
        }.get(sort, "ts DESC")
        try:
            with self._lock:
                rows = self._db.execute(
                    SELECT_SQL + sql_where + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                    (*args, max(1, min(200, limit)), max(0, int(offset))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [_row(row) for row in rows]

    def count(
        self,
        *,
        q: str = "",
        group: str = "",
        status: str = "",
        since: float = 0.0,
        until: float = 0.0,
        user: str = "",
        has_image: bool = False,
        reply_ids: list[str] | None = None,
    ) -> int:
        sql_where, args = self._filters(
            q=q, group=group, status=status, since=since, until=until, user=user,
            has_image=has_image, reply_ids=reply_ids,
        )
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT COUNT(*) FROM interactions" + sql_where, args
                ).fetchone()
            return int(row[0]) if row else 0
        except sqlite3.Error:
            return 0

    def statuses(self, since: float = 0.0) -> list[dict]:
        """筛选下拉用：出现的状态与条数。"""
        sql = "SELECT status, COUNT(*) FROM interactions"
        args: list = []
        if since:
            sql += " WHERE ts>=?"
            args.append(float(since))
        sql += " GROUP BY status ORDER BY COUNT(*) DESC"
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [{"status": row[0], "count": int(row[1])} for row in rows]

    def get(self, interaction_id: int) -> dict | None:
        try:
            with self._lock:
                row = self._db.execute(
                    SELECT_SQL + " WHERE id=?", (int(interaction_id),)
                ).fetchone()
        except (sqlite3.Error, TypeError, ValueError):
            return None
        return _row(row) if row else None

    def by_reply(self, group: str, reply_id: str) -> int | None:
        if not group or not reply_id:
            return None
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT id FROM interactions WHERE group_openid=? AND reply_id=?"
                    " ORDER BY ts DESC LIMIT 1",
                    (group, reply_id),
                ).fetchone()
        except sqlite3.Error:
            return None
        return int(row[0]) if row else None

    def users(self, group: str, limit: int = 30) -> list[dict]:
        """本群最近发言成员（面板选群主用；只给 openid，不暴露昵称）。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT user_openid, COUNT(*) AS n, MAX(ts) FROM interactions"
                    " WHERE group_openid=? AND user_openid<>''"
                    " GROUP BY user_openid ORDER BY MAX(ts) DESC LIMIT ?",
                    (group, max(1, min(100, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {"user": row[0], "count": int(row[1]), "last_ts": float(row[2])}
            for row in rows
        ]

    def groups(self, since: float = 0.0, limit: int = 100) -> list[dict]:
        """出现过的群 + 条数（面板群下拉用，替代手填 openid）。"""
        sql = (
            "SELECT group_openid, COUNT(*), MAX(ts), SUM(images>0) FROM interactions"
            " WHERE group_openid<>''"
        )
        args: list = []
        if since:
            sql += " AND ts>=?"
            args.append(float(since))
        sql += " GROUP BY group_openid ORDER BY MAX(ts) DESC LIMIT ?"
        args.append(max(1, min(300, limit)))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [
            {"group": r[0], "count": int(r[1]), "last_ts": float(r[2]), "images": int(r[3] or 0)}
            for r in rows
        ]

    def trend(self, hours: int = 24) -> list[dict]:
        """最近 N 小时逐小时条数，缺的补 0（前端直接画柱）。"""
        hours = max(1, min(72, hours))
        now = time.time()
        start = now - hours * 3600
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT CAST(ts / 3600 AS INTEGER) h, COUNT(*),"
                    " SUM(status IN ('llm','agent')), SUM(status='no_hit'), SUM(status='fallback')"
                    " FROM interactions WHERE ts>=? GROUP BY h",
                    (start,),
                ).fetchall()
        except sqlite3.Error:
            rows = []
        bucket = {int(r[0]): r for r in rows}
        current = int(now // 3600)
        out = []
        for offset in range(hours - 1, -1, -1):
            h = current - offset
            row = bucket.get(h)
            out.append(
                {
                    "hour": h,
                    "label": time.strftime("%H:00", time.localtime(h * 3600)),
                    "total": int(row[1]) if row else 0,
                    "llm": int(row[2] or 0) if row else 0,
                    "no_hit": int(row[3] or 0) if row else 0,
                    "fallback": int(row[4] or 0) if row else 0,
                }
            )
        return out

    def trend_days(self, days: int = 7) -> list[dict]:
        days = max(1, min(30, days))
        start = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1)) - (days - 1) * 86400
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT strftime('%Y-%m-%d', ts, 'unixepoch', 'localtime') d, COUNT(*),"
                    " SUM(status='no_hit'), SUM(status IN ('llm','agent'))"
                    " FROM interactions WHERE ts>=? GROUP BY d",
                    (start,),
                ).fetchall()
        except sqlite3.Error:
            rows = []
        bucket = {r[0]: r for r in rows}
        out = []
        for offset in range(days - 1, -1, -1):
            day = time.strftime("%Y-%m-%d", time.localtime(start + offset * 86400 + 43200))
            row = bucket.get(day)
            out.append(
                {
                    "day": day,
                    "label": day[5:],
                    "total": int(row[1]) if row else 0,
                    "no_hit": int(row[2] or 0) if row else 0,
                    "llm": int(row[3] or 0) if row else 0,
                }
            )
        return out

    def percentile(self, since: float = 0.0, pct: float = 95) -> int:
        """耗时分位数（毫秒），概览用 p95 比平均值更能暴露长尾。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT total_ms FROM interactions WHERE total_ms>0 AND ts>=?"
                    " ORDER BY total_ms",
                    (float(since),),
                ).fetchall()
        except sqlite3.Error:
            return 0
        values = [r[0] for r in rows]
        if not values:
            return 0
        index = min(len(values) - 1, int(round((pct / 100) * (len(values) - 1))))
        return int(values[index])

    def neighbors(self, interaction_id: int) -> dict:
        """抽屉「上一条/下一条」：按 id 相邻，跨筛选也能连着翻。"""
        try:
            with self._lock:
                prev = self._db.execute(
                    "SELECT id FROM interactions WHERE id<? ORDER BY id DESC LIMIT 1",
                    (int(interaction_id),),
                ).fetchone()
                nxt = self._db.execute(
                    "SELECT id FROM interactions WHERE id>? ORDER BY id ASC LIMIT 1",
                    (int(interaction_id),),
                ).fetchone()
        except (sqlite3.Error, TypeError, ValueError):
            return {"prev": None, "next": None}
        return {
            "prev": int(prev[0]) if prev else None,
            "next": int(nxt[0]) if nxt else None,
        }

    def export_rows(self, limit: int = 5000, **filters) -> list[dict]:
        """CSV 导出：同一套筛选，最多 5000 行。"""
        sql_where, args = self._filters(**filters)
        try:
            with self._lock:
                rows = self._db.execute(
                    SELECT_SQL + sql_where + " ORDER BY ts DESC LIMIT ?",
                    (*args, max(1, min(5000, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [_row(row) for row in rows]

    def stats_range(self, start: float, end: float) -> dict:
        """任意时间窗统计（日报用）。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT status, COUNT(*) FROM interactions WHERE ts>=? AND ts<?"
                    " GROUP BY status",
                    (float(start), float(end)),
                ).fetchall()
                total = self._db.execute(
                    "SELECT COUNT(*) FROM interactions WHERE ts>=? AND ts<?",
                    (float(start), float(end)),
                ).fetchone()[0]
        except sqlite3.Error:
            return {"total": 0, "statuses": {}}
        return {"total": int(total or 0), "statuses": dict(rows)}

    def today_stats(self) -> dict:
        start = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
        try:
            with self._lock:
                total = self._db.execute(
                    "SELECT COUNT(*) FROM interactions WHERE ts>=?", (start,)
                ).fetchone()[0]
                avg = self._db.execute(
                    "SELECT AVG(total_ms) FROM interactions WHERE ts>=? AND total_ms>0", (start,)
                ).fetchone()[0]
                images = self._db.execute(
                    "SELECT COUNT(*) FROM interactions WHERE ts>=? AND delivery='image'", (start,)
                ).fetchone()[0]
                statuses = self._db.execute(
                    "SELECT status, COUNT(*) FROM interactions WHERE ts>=? GROUP BY status", (start,)
                ).fetchall()
                quotes = self._db.execute(
                    "SELECT COUNT(*) FROM interactions WHERE ts>=? AND quote<>''", (start,)
                ).fetchone()[0]
        except sqlite3.Error:
            return {"total": 0, "avg_ms": 0, "images": 0, "quotes": 0, "statuses": {}}
        return {
            "total": int(total or 0),
            "avg_ms": int(avg or 0),
            "images": int(images or 0),
            "quotes": int(quotes or 0),
            "statuses": dict(statuses),
        }

    def close(self) -> None:
        with self._lock:
            self._db.close()
