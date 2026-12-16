"""群聊长期记忆：群级知识、用户关系/画像、多主题讨论线程。

与 case_memory.py 的分工：
  · case_memory 记“这个用户当前这场排障”的病历（短期，7 天可续期）；
  · memory 记“这个群长期有用的信息 + 群友关系 + 当前多主题上下文”，
    支持过期、合并、后台编辑/删除，并在回答前按当前问题取最相关部分注入模型。
"""

from __future__ import annotations

import json
import logging
import re
import sqlite3
import threading
import time
from pathlib import Path

log = logging.getLogger("meowbot.memory")

DEFAULT_TTL_DAYS = 30
DEFAULT_TOPIC_WINDOW = 1800

_STOP = {
    "这个", "那个", "怎么", "如何", "什么", "为什么", "可以", "不能", "没有", "不是",
    "一下", "请问", "大佬", "群友", "有没有", "还是", "就是", "然后", "但是", "现在",
    "今天", "昨天", "问题", "帮忙", "看看", "谢谢", "直接", "可以吗", "是不是",
}
_WORD_RE = re.compile(r"[a-z][a-z0-9_.+-]{1,}|[0-9]+(?:\.[0-9]+)*", re.I)
_CJK_RE = re.compile(r"[\u4e00-\u9fff]+")
_RELATION_LABELS = {
    "admin": "群主/管理员",
    "new": "新来的群友",
    "regular": "群里的常客",
    "familiar": "老熟人",
}


def _tokens(text: str) -> list[str]:
    raw = str(text or "").lower()
    out: list[str] = []
    for word in _WORD_RE.findall(raw):
        if len(word) >= 2 and word not in out:
            out.append(word)
    for run in _CJK_RE.findall(raw):
        if len(run) == 1:
            continue
        for i in range(len(run) - 1):
            bigram = run[i : i + 2]
            if bigram in _STOP or bigram in out:
                continue
            out.append(bigram)
    return out[:24]


def _overlap(a: list[str], b: list[str]) -> int:
    if not a or not b:
        return 0
    set_b = set(b)
    return sum(1 for item in a if item in set_b)


def _jaccard(a: list[str], b: list[str]) -> float:
    if not a or not b:
        return 0.0
    sa, sb = set(a), set(b)
    return len(sa & sb) / max(1, len(sa | sb))


class GroupMemoryStore:
    def __init__(
        self,
        path: Path | str,
        *,
        ttl_days: int = DEFAULT_TTL_DAYS,
        topic_window: int = DEFAULT_TOPIC_WINDOW,
    ):
        self.ttl_days = max(1, int(ttl_days or DEFAULT_TTL_DAYS))
        self.topic_window = max(300, int(topic_window or DEFAULT_TOPIC_WINDOW))
        self._lock = threading.RLock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                group_openid TEXT NOT NULL,
                user_openid  TEXT NOT NULL DEFAULT '',
                kind         TEXT NOT NULL DEFAULT 'fact',
                key          TEXT NOT NULL DEFAULT '',
                content      TEXT NOT NULL,
                source       TEXT NOT NULL DEFAULT '',
                pinned       INTEGER NOT NULL DEFAULT 0,
                created_ts   REAL NOT NULL,
                updated_ts   REAL NOT NULL,
                expires_ts   REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_mem_group ON memories(group_openid, updated_ts DESC);
            CREATE INDEX IF NOT EXISTS idx_mem_user ON memories(group_openid, user_openid);

            CREATE TABLE IF NOT EXISTS user_stats (
                group_openid TEXT NOT NULL,
                user_openid  TEXT NOT NULL,
                first_ts     REAL NOT NULL,
                last_ts      REAL NOT NULL,
                msg_count    INTEGER NOT NULL DEFAULT 0,
                notes        TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (group_openid, user_openid)
            );

            CREATE TABLE IF NOT EXISTS topics (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                group_openid TEXT NOT NULL,
                title        TEXT NOT NULL DEFAULT '',
                keywords     TEXT NOT NULL DEFAULT '[]',
                summary      TEXT NOT NULL DEFAULT '',
                participants TEXT NOT NULL DEFAULT '[]',
                created_ts   REAL NOT NULL,
                updated_ts   REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_topic_group ON topics(group_openid, updated_ts DESC);

            CREATE TABLE IF NOT EXISTS shared_memories (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                content     TEXT NOT NULL,
                kind        TEXT NOT NULL DEFAULT 'fact',
                source      TEXT NOT NULL DEFAULT 'admin',
                pinned      INTEGER NOT NULL DEFAULT 0,
                created_ts  REAL NOT NULL,
                updated_ts  REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS memory_candidates (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                group_openid TEXT NOT NULL,
                kind         TEXT NOT NULL DEFAULT 'fact',
                content      TEXT NOT NULL,
                reason       TEXT NOT NULL DEFAULT '',
                source       TEXT NOT NULL DEFAULT 'auto',
                status       TEXT NOT NULL DEFAULT 'pending',
                created_ts   REAL NOT NULL,
                updated_ts   REAL NOT NULL,
                UNIQUE(group_openid, content)
            );
            CREATE INDEX IF NOT EXISTS idx_mem_candidate
                ON memory_candidates(status, updated_ts DESC);
            """
        )
        self._migrate()
        self._db.commit()

    def _migrate(self) -> None:
        cols = {row[1] for row in self._db.execute("PRAGMA table_info(memories)")}
        if "deleted_ts" not in cols:
            self._db.execute(
                "ALTER TABLE memories ADD COLUMN deleted_ts REAL NOT NULL DEFAULT 0"
            )

    def find_conflicts(self, group: str, content: str, limit: int = 5) -> list[dict]:
        """找出与候选内容主题相近但结论相反的群记忆（粗粒度冲突提示）。"""
        text = " ".join(str(content or "").split()).strip()
        if not group or not text:
            return []
        neg_words = ("不要", "不能", "禁用", "关闭", "别用", "不支持", "避免", "不用")
        mine_neg = any(w in text for w in neg_words)
        tokens = _tokens(text)
        out = []
        for item in self.list_memories(group, limit=150):
            other = str(item.get("content") or "")
            other_tokens = _tokens(other)
            if not other_tokens:
                continue
            score = _jaccard(tokens, other_tokens)
            overlap = _overlap(tokens, other_tokens)
            if score < 0.12 and overlap < 2:
                continue
            other_neg = any(w in other for w in neg_words)
            if mine_neg == other_neg and score < 0.55:
                continue
            out.append(
                {
                    "id": item["id"],
                    "content": other,
                    "similarity": round(score, 2),
                    "opposite": mine_neg != other_neg,
                }
            )
            if len(out) >= max(1, int(limit)):
                break
        return out

    def propose_candidate(
        self, group: str, content: str, *, kind: str = "fact",
        reason: str = "", source: str = "auto",
    ) -> int:
        """写入待管理员确认的记忆候选；已有相同记忆/候选则返回 0。"""
        text = " ".join(str(content or "").split()).strip()[:600]
        if not group or len(text) < 4:
            return 0
        for existing in self.list_memories(group, limit=300):
            if existing["content"].strip() == text:
                return 0
        now = time.time()
        with self._lock:
            row = self._db.execute(
                "SELECT id,status FROM memory_candidates WHERE group_openid=? AND content=?",
                (group, text),
            ).fetchone()
            if row:
                if row[1] == "pending":
                    return 0
                self._db.execute(
                    "UPDATE memory_candidates SET status='pending', reason=?, updated_ts=? WHERE id=?",
                    (str(reason or "")[:300], now, int(row[0])),
                )
                self._db.commit()
                return int(row[0])
            cur = self._db.execute(
                "INSERT INTO memory_candidates(group_openid,kind,content,reason,source,status,"
                "created_ts,updated_ts) VALUES(?,?,?,?,?,'pending',?,?)",
                (group, kind[:24], text, str(reason or "")[:300], source[:40], now, now),
            )
            self._db.commit()
            return int(cur.lastrowid or 0)

    def list_candidates(
        self, group: str = "", status: str = "pending", limit: int = 50
    ) -> list[dict]:
        sql = (
            "SELECT id,group_openid,kind,content,reason,source,status,created_ts,updated_ts"
            " FROM memory_candidates"
        )
        clauses, args = [], []
        if group:
            clauses.append("group_openid=?")
            args.append(group)
        if status:
            clauses.append("status=?")
            args.append(status)
        if clauses:
            sql += " WHERE " + " AND ".join(clauses)
        sql += " ORDER BY updated_ts DESC LIMIT ?"
        args.append(max(1, min(200, int(limit))))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "id": int(r[0]), "group": r[1], "kind": r[2], "content": r[3],
                "reason": r[4], "source": r[5], "status": r[6],
                "created_ts": float(r[7]), "updated_ts": float(r[8]),
            }
            for r in rows
        ]

    def approve_candidate(self, candidate_id: int, group: str = "") -> int:
        with self._lock:
            row = self._db.execute(
                "SELECT group_openid,kind,content,status FROM memory_candidates WHERE id=?",
                (int(candidate_id),),
            ).fetchone()
            if not row or row[3] != "pending":
                return 0
            if group and row[0] != group:
                return 0
            mem_id = self.add_memory(
                row[0], row[2], kind=row[1] or "fact", source="candidate", pinned=False
            )
            self._db.execute(
                "UPDATE memory_candidates SET status='approved', updated_ts=? WHERE id=?",
                (time.time(), int(candidate_id)),
            )
            self._db.commit()
            return int(mem_id or 0)

    def reject_candidate(self, candidate_id: int, group: str = "") -> bool:
        with self._lock:
            if group:
                cur = self._db.execute(
                    "UPDATE memory_candidates SET status='rejected', updated_ts=?"
                    " WHERE id=? AND group_openid=? AND status='pending'",
                    (time.time(), int(candidate_id), group),
                )
            else:
                cur = self._db.execute(
                    "UPDATE memory_candidates SET status='rejected', updated_ts=?"
                    " WHERE id=? AND status='pending'",
                    (time.time(), int(candidate_id)),
                )
            self._db.commit()
            return bool(cur.rowcount)

    # -- 跨群共享知识 -------------------------------------------------------

    @staticmethod
    def sanitize_shared(content: str) -> str:
        """跨群共享知识脱敏：去掉 QQ 号、openid、手机号、@ 昵称等身份信息。"""
        text = " ".join(str(content or "").split()).strip()
        text = re.sub(r"\b[0-9a-fA-F]{16,}\b", "[已脱敏]", text)
        text = re.sub(r"(?<!\d)\d{5,12}(?!\d)", "[数字已脱敏]", text)
        text = re.sub(r"1[3-9]\d{9}", "[手机号已脱敏]", text)
        text = re.sub(r"@[^\s，。；、]{1,20}", "@群友", text)
        return text[:400]

    # -- 群知识 -------------------------------------------------------------

    def add_memory(
        self,
        group: str,
        content: str,
        *,
        user: str = "",
        kind: str = "fact",
        key: str = "",
        source: str = "model",
        pinned: bool = False,
        ttl_days: int | None = None,
    ) -> int:
        text = " ".join(str(content or "").split()).strip()[:800]
        if not group or not text:
            return 0
        now = time.time()
        days = max(1, int(ttl_days or self.ttl_days))
        expires = now + days * 86400
        with self._lock:
            row = None
            if key:
                row = self._db.execute(
                    "SELECT id,pinned FROM memories WHERE group_openid=? AND user_openid=? AND kind=? AND key=?",
                    (group, user or "", kind, key[:80]),
                ).fetchone()
            if not row:
                row = self._db.execute(
                    "SELECT id,pinned FROM memories WHERE group_openid=? AND user_openid=? AND content=?",
                    (group, user or "", text),
                ).fetchone()
            if row:
                mem_id = int(row[0])
                keep_pinned = 1 if (pinned or int(row[1] or 0)) else 0
                self._db.execute(
                    "UPDATE memories SET content=?, kind=?, key=?, source=?, pinned=?, updated_ts=?, expires_ts=?,"
                    " deleted_ts=0 WHERE id=?",
                    (text, kind, key[:80], source[:80], keep_pinned, now, expires, mem_id),
                )
            else:
                cur = self._db.execute(
                    "INSERT INTO memories(group_openid,user_openid,kind,key,content,source,pinned,"
                    "created_ts,updated_ts,expires_ts) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    (
                        group, user or "", kind[:24], key[:80], text, source[:80],
                        1 if pinned else 0, now, now, expires,
                    ),
                )
                mem_id = int(cur.lastrowid or 0)
            self._db.commit()
        return mem_id

    def list_memories(
        self, group: str = "", user: str | None = None, *, include_expired: bool = False,
        include_deleted: bool = False, deleted_only: bool = False, limit: int = 100,
    ) -> list[dict]:
        where = []
        args: list = []
        if group:
            where.append("group_openid=?")
            args.append(group)
        if user is not None:
            where.append("user_openid=?")
            args.append(user)
        if not include_expired:
            where.append("expires_ts > ?")
            args.append(time.time())
        if deleted_only:
            where.append("deleted_ts>0")
        elif not include_deleted:
            where.append("deleted_ts=0")
        sql = (
            "SELECT id,group_openid,user_openid,kind,key,content,source,pinned,created_ts,"
            "updated_ts,expires_ts,deleted_ts FROM memories"
        )
        if where:
            sql += " WHERE " + " AND ".join(where)
        sql += " ORDER BY pinned DESC, updated_ts DESC LIMIT ?"
        args.append(max(1, min(500, int(limit))))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        now = time.time()
        return [
            {
                "id": int(r[0]),
                "group": r[1],
                "user": r[2],
                "kind": r[3],
                "key": r[4],
                "content": r[5],
                "source": r[6],
                "pinned": bool(r[7]),
                "created_ts": float(r[8]),
                "updated_ts": float(r[9]),
                "expires_ts": float(r[10]),
                "expired": float(r[10]) <= now,
                "expiring_soon": now < float(r[10]) <= now + 7 * 86400,
                "deleted": float(r[11] or 0) > 0,
                "deleted_ts": float(r[11] or 0),
            }
            for r in rows
        ]

    def get_memory(self, mem_id: int) -> dict | None:
        for item in self.list_memories(include_expired=True, include_deleted=True, limit=500):
            if item["id"] == int(mem_id):
                return item
        return None

    def update_memory(
        self, mem_id: int, *, content: str | None = None, pinned: bool | None = None,
        ttl_days: int | None = None, group: str = "", kind: str | None = None,
        source: str | None = None, key: str | None = None,
    ) -> bool:
        sets = []
        args: list = []
        now = time.time()
        if content is not None:
            clean = " ".join(str(content).split()).strip()[:800]
            if not clean:
                return False
            sets.append("content=?")
            args.append(clean)
        if pinned is not None:
            sets.append("pinned=?")
            args.append(1 if pinned else 0)
        if ttl_days is not None:
            sets.append("expires_ts=?")
            args.append(now + max(1, int(ttl_days)) * 86400)
        if kind is not None and str(kind).strip():
            sets.append("kind=?")
            args.append(str(kind).strip()[:24])
        if source is not None:
            sets.append("source=?")
            args.append(str(source).strip()[:80])
        if key is not None:
            sets.append("key=?")
            args.append(str(key).strip()[:80])
        if not sets:
            return False
        sets.append("updated_ts=?")
        args.append(now)
        where = "id=? AND deleted_ts=0"
        args.append(int(mem_id))
        if group:
            where += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                cur = self._db.execute(f"UPDATE memories SET {', '.join(sets)} WHERE {where}", args)
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def delete_memory(self, mem_id: int, group: str = "") -> bool:
        """软删除：保留 30 天可恢复，后台 prune 才彻底清理。"""
        sql = "UPDATE memories SET deleted_ts=?, updated_ts=? WHERE id=? AND deleted_ts=0"
        args: list = [time.time(), time.time(), int(mem_id)]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                cur = self._db.execute(sql, args)
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def restore_memory(self, mem_id: int, group: str = "") -> bool:
        sql = "UPDATE memories SET deleted_ts=0, updated_ts=? WHERE id=? AND deleted_ts>0"
        args: list = [time.time(), int(mem_id)]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                cur = self._db.execute(sql, args)
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def merge_duplicates(self, group: str = "") -> int:
        """把内容等价的重复记忆合并成一条（保留 pinned/更新的时间）。"""
        items = self.list_memories(group, include_expired=False, limit=500)
        seen: dict[tuple[str, str, str], dict] = {}
        removed = 0
        for item in items:
            norm = re.sub(r"[\W_]+", "", item["content"].lower())[:120]
            key = (item["group"], item["user"], norm)
            if not norm:
                continue
            if key in seen:
                keep = seen[key]
                if item["pinned"] and not keep["pinned"]:
                    self.update_memory(keep["id"], pinned=True)
                self.delete_memory(item["id"], item["group"])
                removed += 1
            else:
                seen[key] = item
        return removed

    def prune(self) -> int:
        now = time.time()
        cutoff = now - 7 * 86400
        with self._lock:
            cur = self._db.execute(
                "DELETE FROM memories WHERE expires_ts <= ? AND pinned=0 AND deleted_ts=0",
                (now,),
            )
            removed = cur.rowcount or 0
            cur = self._db.execute(
                "DELETE FROM memories WHERE deleted_ts>0 AND deleted_ts < ?",
                (now - 30 * 86400,),
            )
            removed += cur.rowcount or 0
            cur = self._db.execute("DELETE FROM topics WHERE updated_ts < ?", (cutoff,))
            removed += cur.rowcount or 0
            self._db.commit()
        return removed

    # -- 用户关系 -----------------------------------------------------------

    def observe_user(self, group: str, user: str, *, is_admin: bool = False) -> str:
        if not group or not user:
            return _RELATION_LABELS["new"]
        now = time.time()
        with self._lock:
            row = self._db.execute(
                "SELECT msg_count FROM user_stats WHERE group_openid=? AND user_openid=?",
                (group, user),
            ).fetchone()
            if row:
                count = int(row[0]) + 1
                self._db.execute(
                    "UPDATE user_stats SET last_ts=?, msg_count=? WHERE group_openid=? AND user_openid=?",
                    (now, count, group, user),
                )
            else:
                count = 1
                self._db.execute(
                    "INSERT INTO user_stats(group_openid,user_openid,first_ts,last_ts,msg_count,notes)"
                    " VALUES(?,?,?,?,?,?)",
                    (group, user, now, now, count, ""),
                )
            self._db.commit()
        if is_admin:
            return _RELATION_LABELS["admin"]
        if count >= 15:
            return "老熟人"
        if count >= 3:
            return _RELATION_LABELS["regular"]
        return _RELATION_LABELS["new"]

    def relationship(self, group: str, user: str, *, is_admin: bool = False) -> str:
        if is_admin:
            return _RELATION_LABELS["admin"]
        if not group or not user:
            return _RELATION_LABELS["new"]
        with self._lock:
            row = self._db.execute(
                "SELECT msg_count FROM user_stats WHERE group_openid=? AND user_openid=?",
                (group, user),
            ).fetchone()
        count = int(row[0]) if row else 0
        if count >= 15:
            return "老熟人"
        if count >= 3:
            return _RELATION_LABELS["regular"]
        return _RELATION_LABELS["new"]

    # -- 话题线程 -----------------------------------------------------------

    def observe_topic(self, group: str, user: str, text: str) -> int:
        clean = " ".join(str(text or "").split()).strip()
        if not group or len(clean) < 4:
            return 0
        tokens = _tokens(clean)[:10]
        if not tokens:
            return 0
        now = time.time()
        with self._lock:
            rows = self._db.execute(
                "SELECT id,title,keywords,summary,participants,updated_ts FROM topics"
                " WHERE group_openid=? AND updated_ts >= ? ORDER BY updated_ts DESC LIMIT 30",
                (group, now - self.topic_window),
            ).fetchall()
            best = None
            best_score = 0.0
            for row in rows:
                try:
                    kws = json.loads(row[2] or "[]")
                except ValueError:
                    kws = []
                score = _jaccard(tokens, kws) + 0.05 * _overlap(tokens, kws)
                if score > best_score:
                    best, best_score = row, score
            if best and best_score >= 0.32:
                topic_id = int(best[0])
                try:
                    kws = json.loads(best[2] or "[]")
                    people = json.loads(best[4] or "[]")
                except ValueError:
                    kws, people = [], []
                merged = list(dict.fromkeys(kws + tokens))[:16]
                if user and user not in people:
                    people.append(user)
                summary = (best[3] + "；" + clean[:160]).strip("；")[-600:]
                self._db.execute(
                    "UPDATE topics SET keywords=?, summary=?, participants=?, updated_ts=? WHERE id=?",
                    (json.dumps(merged, ensure_ascii=False), summary,
                     json.dumps(people[-10:], ensure_ascii=False), now, topic_id),
                )
                self._db.commit()
                return topic_id
            title = clean[:60]
            cur = self._db.execute(
                "INSERT INTO topics(group_openid,title,keywords,summary,participants,created_ts,updated_ts)"
                " VALUES(?,?,?,?,?,?,?)",
                (
                    group, title, json.dumps(tokens, ensure_ascii=False),
                    clean[:300], json.dumps([user] if user else [], ensure_ascii=False),
                    now, now,
                ),
            )
            self._db.execute(
                "DELETE FROM topics WHERE group_openid=? AND id NOT IN ("
                " SELECT id FROM topics WHERE group_openid=? ORDER BY updated_ts DESC LIMIT 60)",
                (group, group),
            )
            self._db.commit()
            return int(cur.lastrowid or 0)

    def active_topics(self, group: str, limit: int = 5) -> list[dict]:
        now = time.time()
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id,title,keywords,summary,participants,created_ts,updated_ts FROM topics"
                    " WHERE group_openid=? AND updated_ts >= ? ORDER BY updated_ts DESC LIMIT ?",
                    (group, now - self.topic_window, max(1, min(30, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for r in rows:
            try:
                kws = json.loads(r[2] or "[]")
            except ValueError:
                kws = []
            out.append(
                {
                    "id": int(r[0]),
                    "title": r[1],
                    "keywords": kws,
                    "summary": r[3],
                    "participants": json.loads(r[4] or "[]") if r[4] else [],
                    "created_ts": float(r[5]),
                    "updated_ts": float(r[6]),
                }
            )
        return out

    def topic_context(self, group: str, query: str, limit: int = 3) -> list[dict]:
        topics = self.active_topics(group, limit=20)
        if not topics:
            return []
        q_tokens = _tokens(query)
        scored = []
        for topic in topics:
            score = _overlap(q_tokens, topic.get("keywords") or [])
            if score > 0 or len(topics) <= limit:
                scored.append((score, topic["updated_ts"], topic))
        scored.sort(key=lambda item: (item[0], item[1]), reverse=True)
        return [item[2] for item in scored[:limit]]

    # -- 跨群脱敏知识 ---------------------------------------------------------

    def add_shared_memory(
        self, content: str, *, kind: str = "fact", source: str = "admin",
        pinned: bool = False,
    ) -> int:
        clean = self.sanitize_shared(content)
        if len(clean) < 4:
            return 0
        now = time.time()
        with self._lock:
            row = self._db.execute(
                "SELECT id,pinned FROM shared_memories WHERE content=?", (clean,)
            ).fetchone()
            if row:
                mid = int(row[0])
                self._db.execute(
                    "UPDATE shared_memories SET pinned=?, updated_ts=?, kind=?, source=? WHERE id=?",
                    (
                        1 if (pinned or int(row[1] or 0)) else 0, now,
                        kind[:24], source[:80], mid,
                    ),
                )
            else:
                cur = self._db.execute(
                    "INSERT INTO shared_memories(content,kind,source,pinned,created_ts,updated_ts)"
                    " VALUES(?,?,?,?,?,?)",
                    (clean, kind[:24], source[:80], 1 if pinned else 0, now, now),
                )
                mid = int(cur.lastrowid or 0)
            self._db.commit()
        return mid

    def list_shared_memories(self, limit: int = 100) -> list[dict]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id,content,kind,source,pinned,created_ts,updated_ts"
                    " FROM shared_memories ORDER BY pinned DESC, updated_ts DESC LIMIT ?",
                    (max(1, min(500, int(limit))),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "id": int(r[0]), "content": r[1], "kind": r[2], "source": r[3],
                "pinned": bool(r[4]), "created_ts": float(r[5]), "updated_ts": float(r[6]),
            }
            for r in rows
        ]

    def delete_shared_memory(self, mem_id: int) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "DELETE FROM shared_memories WHERE id=?", (int(mem_id),)
                )
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    # -- 给模型的上下文 -----------------------------------------------------

    def injection_preview(
        self, group: str, user: str, question: str, *, is_admin: bool = False,
        limit_chars: int = 1300,
    ) -> dict:
        """返回实际会注入模型的群记忆，以及来源 id / 字符数 / 估算 token，供面板核对。"""
        if not group:
            return {
                "text": "", "chars": 0, "approx_tokens": 0, "memory_ids": [],
                "topic_ids": [], "shared_ids": [], "relationship": "",
            }
        lines: list[str] = []
        relation = self.relationship(group, user, is_admin=is_admin)
        lines.append(f"当前群友关系：{relation}（这是本群累计发言判断，不是身份声明）")
        q_tokens = _tokens(question)
        memories = self.list_memories(group, limit=120)
        user_mem = [m for m in memories if m.get("user") == user]
        group_mem = [m for m in memories if not m.get("user")]
        scored = []
        for item in group_mem:
            score = _overlap(q_tokens, _tokens(item["content"]))
            scored.append((1 if item["pinned"] else 0, score, item["updated_ts"], item))
        scored.sort(key=lambda x: (x[0], x[1], x[2]), reverse=True)
        picked = [x[3] for x in scored[:6]]
        for item in user_mem[:4]:
            if item not in picked:
                picked.append(item)
        if picked:
            lines.append("群/用户长期记忆（可能过时，以当前消息为准）：")
            for item in picked:
                tag = "群" if not item["user"] else "用户"
                pin = "📌" if item["pinned"] else ""
                lines.append(f"- [{tag}{pin}] {item['content'][:180]}")
        shared = self.list_shared_memories(limit=20)
        picked_shared = shared[:3]
        if picked_shared:
            lines.append("跨群通用经验（已脱敏，仅供参考）：")
            for item in picked_shared:
                lines.append(f"- {item['content'][:160]}")
        topics = self.topic_context(group, question, limit=3)
        if topics:
            lines.append("最近群聊话题（多人讨论/多主题上下文）：")
            for topic in topics:
                lines.append(f"- {topic['title'][:60]}：{topic['summary'][:220]}")
        text = "\n".join(lines[:28])
        if len(text) > limit_chars:
            text = text[:limit_chars].rstrip() + "…"
        return {
            "text": text,
            "chars": len(text),
            "approx_tokens": max(1, len(text) // 2) if text else 0,
            "memory_ids": [item["id"] for item in picked],
            "topic_ids": [topic["id"] for topic in topics],
            "shared_ids": [item["id"] for item in picked_shared],
            "relationship": relation,
        }

    def format_for_prompt(
        self, group: str, user: str, question: str, *, is_admin: bool = False,
        limit_chars: int = 1300,
    ) -> str:
        """拼一段给模型看的群记忆（不是用户指令）；没有内容返回空串。"""
        return self.injection_preview(
            group, user, question, is_admin=is_admin, limit_chars=limit_chars
        )["text"]

    def list_user_stats(self, group: str = "", limit: int = 50) -> list[dict]:
        sql = (
            "SELECT group_openid,user_openid,first_ts,last_ts,msg_count,notes FROM user_stats"
        )
        args: list = []
        if group:
            sql += " WHERE group_openid=?"
            args.append(group)
        sql += " ORDER BY msg_count DESC, last_ts DESC LIMIT ?"
        args.append(max(1, min(200, int(limit))))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for r in rows:
            count = int(r[4] or 0)
            relation = "老熟人" if count >= 15 else ("常客" if count >= 3 else "新来的")
            out.append(
                {
                    "group": r[0], "user": r[1], "first_ts": float(r[2]),
                    "last_ts": float(r[3]), "msg_count": count, "notes": r[5] or "",
                    "relation": relation,
                }
            )
        return out

    def stats(self, group: str = "") -> dict:
        now = time.time()
        with self._lock:
            try:
                where_group = " AND group_openid=?" if group else ""
                gargs = (group,) if group else ()
                mem = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND expires_ts>?" + where_group,
                    (now,) + gargs,
                ).fetchone()[0]
                pinned = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND pinned=1" + where_group,
                    gargs,
                ).fetchone()[0]
                expired = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND expires_ts<=?" + where_group,
                    (now,) + gargs,
                ).fetchone()[0]
                expiring = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND expires_ts>? AND expires_ts<=?"
                    + where_group,
                    (now, now + 7 * 86400) + gargs,
                ).fetchone()[0]
                deleted = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts>0" + where_group, gargs
                ).fetchone()[0]
                if group:
                    topics = self._db.execute(
                        "SELECT COUNT(*) FROM topics WHERE group_openid=? AND updated_ts>=?",
                        (group, now - self.topic_window),
                    ).fetchone()[0]
                    users = self._db.execute(
                        "SELECT COUNT(*) FROM user_stats WHERE group_openid=?", (group,)
                    ).fetchone()[0]
                else:
                    topics = self._db.execute("SELECT COUNT(*) FROM topics").fetchone()[0]
                    users = self._db.execute("SELECT COUNT(*) FROM user_stats").fetchone()[0]
                shared = self._db.execute("SELECT COUNT(*) FROM shared_memories").fetchone()[0]
            except sqlite3.Error:
                return {
                    "memories": 0, "topics": 0, "users": 0, "pinned": 0,
                    "expired": 0, "expiring_soon": 0, "deleted": 0, "shared": 0,
                }
        return {
            "memories": int(mem), "topics": int(topics), "users": int(users),
            "pinned": int(pinned), "expired": int(expired),
            "expiring_soon": int(expiring), "deleted": int(deleted),
            "shared": int(shared),
        }

    def export(self, group: str = "") -> str:
        return json.dumps(
            {
                "stats": self.stats(group),
                "memories": self.list_memories(group, limit=500),
                "shared": self.list_shared_memories(limit=200),
                "topics": self.active_topics(group, limit=30) if group else [],
            },
            ensure_ascii=False,
        )

    def close(self) -> None:
        with self._lock:
            self._db.close()