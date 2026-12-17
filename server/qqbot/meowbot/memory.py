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

from .memory_rank import (
    RELATION_LABELS as _RELATION_LABELS,
    jaccard as _jaccard,
    overlap as _overlap,
    rank_items,
    tokens as _tokens,
    versions as _versions,
)
from .memory_topics import TopicMixin


class GroupMemoryStore(TopicMixin):
    def __init__(
        self,
        path: Path | str,
        *,
        ttl_days: int = DEFAULT_TTL_DAYS,
        topic_window: int = DEFAULT_TOPIC_WINDOW,
    ):
        self.ttl_days = max(1, int(ttl_days or DEFAULT_TTL_DAYS))
        self.topic_window = max(300, int(topic_window or DEFAULT_TOPIC_WINDOW))
        self.embedder = None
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
                expires_ts   REAL NOT NULL,
                version      TEXT NOT NULL DEFAULT '',
                valid_from   REAL NOT NULL DEFAULT 0,
                valid_to     REAL NOT NULL DEFAULT 0,
                superseded_by INTEGER NOT NULL DEFAULT 0,
                superseded_reason TEXT NOT NULL DEFAULT '',
                last_used_ts REAL NOT NULL DEFAULT 0,
                hit_count    INTEGER NOT NULL DEFAULT 0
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
                updated_ts   REAL NOT NULL,
                status       TEXT NOT NULL DEFAULT 'active',
                conclusion   TEXT NOT NULL DEFAULT '',
                unresolved   TEXT NOT NULL DEFAULT '',
                versions     TEXT NOT NULL DEFAULT '[]',
                msg_count    INTEGER NOT NULL DEFAULT 1,
                summary_ts   REAL NOT NULL DEFAULT 0,
                summary_msg_count INTEGER NOT NULL DEFAULT 0,
                last_used_ts REAL NOT NULL DEFAULT 0,
                hit_count    INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_topic_group ON topics(group_openid, updated_ts DESC);

            CREATE TABLE IF NOT EXISTS shared_memories (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                content     TEXT NOT NULL,
                kind        TEXT NOT NULL DEFAULT 'fact',
                source      TEXT NOT NULL DEFAULT 'admin',
                pinned      INTEGER NOT NULL DEFAULT 0,
                created_ts  REAL NOT NULL,
                updated_ts  REAL NOT NULL,
                last_used_ts REAL NOT NULL DEFAULT 0,
                hit_count   INTEGER NOT NULL DEFAULT 0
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
                conflicts    TEXT NOT NULL DEFAULT '[]',
                judge_status TEXT NOT NULL DEFAULT '',
                judge_reason TEXT NOT NULL DEFAULT '',
                UNIQUE(group_openid, content)
            );
            CREATE INDEX IF NOT EXISTS idx_mem_candidate
                ON memory_candidates(status, updated_ts DESC);

            CREATE TABLE IF NOT EXISTS topic_messages (
                id        INTEGER PRIMARY KEY AUTOINCREMENT,
                topic_id  INTEGER NOT NULL,
                group_openid TEXT NOT NULL DEFAULT '',
                user_openid  TEXT NOT NULL DEFAULT '',
                text      TEXT NOT NULL,
                ts        REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_topic_msg
                ON topic_messages(topic_id, ts DESC);

            CREATE TABLE IF NOT EXISTS consolidation_marks (
                session_key TEXT PRIMARY KEY,
                last_ts     REAL NOT NULL DEFAULT 0,
                updated_ts  REAL NOT NULL DEFAULT 0
            );
            """
        )
        self._migrate()
        self._db.commit()

    def _migrate(self) -> None:
        def ensure(table: str, col: str, ddl: str) -> None:
            cols = {row[1] for row in self._db.execute(f"PRAGMA table_info({table})")}
            if col not in cols:
                self._db.execute(f"ALTER TABLE {table} ADD COLUMN {ddl}")

        ensure("memories", "deleted_ts", "deleted_ts REAL NOT NULL DEFAULT 0")
        ensure("memories", "version", "version TEXT NOT NULL DEFAULT ''")
        ensure("memories", "valid_from", "valid_from REAL NOT NULL DEFAULT 0")
        ensure("memories", "valid_to", "valid_to REAL NOT NULL DEFAULT 0")
        ensure("memories", "superseded_by", "superseded_by INTEGER NOT NULL DEFAULT 0")
        ensure("memories", "superseded_reason", "superseded_reason TEXT NOT NULL DEFAULT ''")
        ensure("memories", "last_used_ts", "last_used_ts REAL NOT NULL DEFAULT 0")
        ensure("memories", "hit_count", "hit_count INTEGER NOT NULL DEFAULT 0")
        ensure("topics", "status", "status TEXT NOT NULL DEFAULT 'active'")
        ensure("topics", "conclusion", "conclusion TEXT NOT NULL DEFAULT ''")
        ensure("topics", "unresolved", "unresolved TEXT NOT NULL DEFAULT ''")
        ensure("topics", "versions", "versions TEXT NOT NULL DEFAULT '[]'")
        ensure("topics", "msg_count", "msg_count INTEGER NOT NULL DEFAULT 1")
        ensure("topics", "summary_ts", "summary_ts REAL NOT NULL DEFAULT 0")
        ensure("topics", "summary_msg_count", "summary_msg_count INTEGER NOT NULL DEFAULT 0")
        ensure("topics", "last_used_ts", "last_used_ts REAL NOT NULL DEFAULT 0")
        ensure("topics", "hit_count", "hit_count INTEGER NOT NULL DEFAULT 0")
        ensure("shared_memories", "last_used_ts", "last_used_ts REAL NOT NULL DEFAULT 0")
        ensure("shared_memories", "hit_count", "hit_count INTEGER NOT NULL DEFAULT 0")
        ensure("memory_candidates", "conflicts", "conflicts TEXT NOT NULL DEFAULT '[]'")
        ensure("memory_candidates", "judge_status", "judge_status TEXT NOT NULL DEFAULT ''")
        ensure("memory_candidates", "judge_reason", "judge_reason TEXT NOT NULL DEFAULT ''")

    def find_conflicts(self, group: str, content: str, limit: int = 5, *, semantic: bool = False) -> list[dict]:
        """找出与候选内容主题相近或结论相反的群记忆；semantic=True 时叠加向量相似。"""
        text = " ".join(str(content or "").split()).strip()
        if not group or not text:
            return []
        neg_words = ("不要", "不能", "禁用", "关闭", "别用", "不支持", "避免", "不用")
        mine_neg = any(w in text for w in neg_words)
        tokens = _tokens(text)
        items = self.list_memories(group, limit=150)
        out = []
        out_ids: set[int] = set()
        for item in items:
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
            out_ids.add(item["id"])
            if len(out) >= max(1, int(limit)):
                break
        if semantic and self.embedder is not None and getattr(self.embedder, "available", lambda: False)():
            try:
                qv = self.embedder.embed_query(text)
                if qv is not None and items:
                    from .embed import chunk_key
                    keys = [chunk_key("memory", str(i["id"]), i["content"]) for i in items]
                    self.embedder.ensure(keys, [i["content"] for i in items])
                    scored = []
                    for key, item in zip(keys, items):
                        vec = self.embedder.vector(key)
                        sim = self.embedder.dot(qv, vec) if vec else 0.0
                        if sim >= 0.52:
                            scored.append((sim, item))
                    scored.sort(key=lambda x: x[0], reverse=True)
                    for sim, item in scored:
                        if item["id"] in out_ids:
                            for existing in out:
                                if existing["id"] == item["id"]:
                                    existing["semantic"] = round(float(sim), 2)
                            continue
                        if len(out) >= max(1, int(limit)):
                            break
                        out.append(
                            {
                                "id": item["id"],
                                "content": item["content"],
                                "similarity": round(float(sim), 2),
                                "semantic": round(float(sim), 2),
                                "opposite": False,
                            }
                        )
                        out_ids.add(item["id"])
            except Exception as exc:
                log.debug("语义冲突检索失败：%s", type(exc).__name__)
        return out

    def propose_candidate(
        self, group: str, content: str, *, kind: str = "fact",
        reason: str = "", source: str = "auto",
        conflicts: list[dict] | None = None,
        judge_status: str = "", judge_reason: str = "",
    ) -> int:
        """写入待管理员确认的记忆候选；已有相同记忆/候选则返回 0。"""
        text = " ".join(str(content or "").split()).strip()[:600]
        if not group or len(text) < 4:
            return 0
        for existing in self.list_memories(group, limit=300):
            if existing["content"].strip() == text:
                return 0
        conflict_json = json.dumps(conflicts or [], ensure_ascii=False)[:4000]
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
                    "UPDATE memory_candidates SET status='pending', reason=?, conflicts=?, judge_status=?,"
                    " judge_reason=?, updated_ts=? WHERE id=?",
                    (str(reason or "")[:300], conflict_json, str(judge_status or "")[:24],
                     str(judge_reason or "")[:400], now, int(row[0])),
                )
                self._db.commit()
                return int(row[0])
            cur = self._db.execute(
                "INSERT INTO memory_candidates(group_openid,kind,content,reason,source,status,"
                "conflicts,judge_status,judge_reason,created_ts,updated_ts)"
                " VALUES(?,?,?,?,?,'pending',?,?,?,?,?)",
                (group, kind[:24], text, str(reason or "")[:300], source[:40],
                 conflict_json, str(judge_status or "")[:24], str(judge_reason or "")[:400], now, now),
            )
            self._db.commit()
            return int(cur.lastrowid or 0)

    def list_candidates(
        self, group: str = "", status: str = "pending", limit: int = 50
    ) -> list[dict]:
        sql = (
            "SELECT id,group_openid,kind,content,reason,source,status,created_ts,updated_ts,"
            "conflicts,judge_status,judge_reason"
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
        out = []
        for r in rows:
            try:
                conflicts = json.loads(r[9] or "[]")
            except ValueError:
                conflicts = []
            out.append(
                {
                    "id": int(r[0]), "group": r[1], "kind": r[2], "content": r[3],
                    "reason": r[4], "source": r[5], "status": r[6],
                    "created_ts": float(r[7]), "updated_ts": float(r[8]),
                    "conflicts": conflicts if isinstance(conflicts, list) else [],
                    "judge_status": r[10] or "",
                    "judge_reason": r[11] or "",
                }
            )
        return out

    def approve_candidate(self, candidate_id: int, group: str = "") -> int:
        with self._lock:
            row = self._db.execute(
                "SELECT group_openid,kind,content,status,conflicts,judge_reason FROM memory_candidates WHERE id=?",
                (int(candidate_id),),
            ).fetchone()
            if not row or row[3] != "pending":
                return 0
            if group and row[0] != group:
                return 0
            mem_id = self.add_memory(
                row[0], row[2], kind=row[1] or "fact", source="candidate", pinned=False
            )
            old_ids = []
            try:
                conflicts = json.loads(row[4] or "[]")
            except ValueError:
                conflicts = []
            for c in conflicts if isinstance(conflicts, list) else []:
                if not isinstance(c, dict):
                    continue
                relation = str(c.get("relation") or "")
                if c.get("opposite") or relation in ("conflict", "supersede"):
                    old_ids.append(int(c.get("id") or c.get("memory_id") or 0))
            old_ids = [mid for mid in old_ids if mid and mid != int(mem_id or 0)]
            reason = str(row[5] or "新候选结论覆盖旧记忆")[:200]
            if old_ids and mem_id:
                self.supersede_memories(old_ids, mem_id, reason=reason, group=row[0])
            self._db.execute(
                "UPDATE memory_candidates SET status='approved', updated_ts=? WHERE id=?",
                (time.time(), int(candidate_id)),
            )
            self._db.commit()
            return int(mem_id or 0)

    def supersede_memories(
        self, old_ids: list[int], new_id: int, *, reason: str = "", group: str = ""
    ) -> int:
        """把旧结论标记为已被新记忆覆盖（保留历史，不再默认注入）。"""
        ids = [int(x) for x in old_ids if int(x or 0) > 0 and int(x) != int(new_id or 0)]
        if not ids:
            return 0
        now = time.time()
        placeholders = ",".join("?" for _ in ids)
        sql = (
            f"UPDATE memories SET superseded_by=?, superseded_reason=?, valid_to=?, updated_ts=?"
            f" WHERE id IN ({placeholders}) AND superseded_by=0 AND deleted_ts=0"
        )
        args = [int(new_id or 0), str(reason or "被新结论取代")[:200], now, now] + ids
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        with self._lock:
            cur = self._db.execute(sql, args)
            self._db.commit()
            return int(cur.rowcount or 0)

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
        version: str = "",
    ) -> int:
        text = " ".join(str(content or "").split()).strip()[:800]
        if not group or not text:
            return 0
        now = time.time()
        days = max(1, int(ttl_days or self.ttl_days))
        expires = now + days * 86400
        new_version = str(version or "").strip()[:40]
        if not new_version:
            found_versions = _versions(text)
            if found_versions:
                new_version = found_versions[0][:40]
        with self._lock:
            row = None
            if key:
                row = self._db.execute(
                    "SELECT id,pinned,content,version FROM memories"
                    " WHERE group_openid=? AND user_openid=? AND kind=? AND key=?"
                    " AND deleted_ts=0 AND superseded_by=0",
                    (group, user or "", kind, key[:80]),
                ).fetchone()
            if not row:
                row = self._db.execute(
                    "SELECT id,pinned,content,version FROM memories"
                    " WHERE group_openid=? AND user_openid=? AND content=?"
                    " AND deleted_ts=0 AND superseded_by=0",
                    (group, user or "", text),
                ).fetchone()
            if row:
                old_id, old_pinned, old_content, old_version = int(row[0]), row[1], row[2] or "", row[3] or ""
                version_changed = bool(new_version and old_version and new_version != old_version)
                content_changed = str(old_content).strip() != text
                if content_changed or version_changed:
                    # 新结论/新版本不覆盖旧行：插入新记忆，旧记忆标记 superseded，保留审计轨迹。
                    cur = self._db.execute(
                        "INSERT INTO memories(group_openid,user_openid,kind,key,content,source,pinned,"
                        "created_ts,updated_ts,expires_ts,version,valid_from)"
                        " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        (
                            group, user or "", kind[:24], key[:80], text, source[:80],
                            1 if (pinned or int(old_pinned or 0)) else 0, now, now, expires,
                            new_version, now,
                        ),
                    )
                    mem_id = int(cur.lastrowid or 0)
                    reason = (
                        f"被新版本 {new_version} 取代"
                        if version_changed else "被同主题新结论取代"
                    )
                    self._db.execute(
                        "UPDATE memories SET superseded_by=?, superseded_reason=?, valid_to=?, updated_ts=?"
                        " WHERE id=?",
                        (mem_id, reason, now, now, old_id),
                    )
                else:
                    mem_id = old_id
                    keep_pinned = 1 if (pinned or int(old_pinned or 0)) else 0
                    self._db.execute(
                        "UPDATE memories SET content=?, kind=?, key=?, source=?, pinned=?, updated_ts=?,"
                        " expires_ts=?, deleted_ts=0, version=?, valid_from=CASE WHEN valid_from>0 THEN valid_from ELSE ? END"
                        " WHERE id=?",
                        (text, kind, key[:80], source[:80], keep_pinned, now, expires,
                         new_version or old_version, now, mem_id),
                    )
            else:
                cur = self._db.execute(
                    "INSERT INTO memories(group_openid,user_openid,kind,key,content,source,pinned,"
                    "created_ts,updated_ts,expires_ts,version,valid_from)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        group, user or "", kind[:24], key[:80], text, source[:80],
                        1 if pinned else 0, now, now, expires, new_version, now,
                    ),
                )
                mem_id = int(cur.lastrowid or 0)
            self._db.commit()
        return mem_id

    def list_memories(
        self, group: str = "", user: str | None = None, *, include_expired: bool = False,
        include_deleted: bool = False, deleted_only: bool = False, limit: int = 100,
        include_superseded: bool = False,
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
        if not include_superseded and not deleted_only:
            where.append("superseded_by=0")
        sql = (
            "SELECT id,group_openid,user_openid,kind,key,content,source,pinned,created_ts,"
            "updated_ts,expires_ts,deleted_ts,version,valid_from,valid_to,superseded_by,"
            "superseded_reason,last_used_ts,hit_count FROM memories"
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
        out = []
        for r in rows:
            deleted = float(r[11] or 0) > 0
            expired = float(r[10]) <= now
            superseded_by = int(r[15] or 0)
            status = "deleted" if deleted else (
                "superseded" if superseded_by else ("expired" if expired else "active")
            )
            out.append(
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
                    "expired": expired,
                    "expiring_soon": now < float(r[10]) <= now + 7 * 86400,
                    "deleted": deleted,
                    "deleted_ts": float(r[11] or 0),
                    "version": r[12] or "",
                    "valid_from": float(r[13] or 0),
                    "valid_to": float(r[14] or 0),
                    "superseded_by": superseded_by,
                    "superseded_reason": r[16] or "",
                    "last_used_ts": float(r[17] or 0),
                    "hit_count": int(r[18] or 0),
                    "status": status,
                }
            )
        return out

    def get_memory(self, mem_id: int) -> dict | None:
        for item in self.list_memories(
            include_expired=True, include_deleted=True, include_superseded=True, limit=500
        ):
            if item["id"] == int(mem_id):
                return item
        return None

    def delete_user_notes(self, group: str, user: str) -> int:
        """当前用户清除自己在当前群的个人记忆（软删）；不影响群记忆/共享记忆。"""
        if not group or not user:
            return 0
        now = time.time()
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE memories SET deleted_ts=?, updated_ts=?, valid_to=CASE WHEN valid_to>0 THEN valid_to ELSE ? END"
                    " WHERE group_openid=? AND user_openid=? AND kind='user_note' AND deleted_ts=0",
                    (now, now, now, group, user),
                )
                self._db.commit()
                return int(cur.rowcount or 0)
        except sqlite3.Error:
            return 0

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
            # 被新版本取代的历史记忆保留 90 天供审计，之后清理。
            cur = self._db.execute(
                "DELETE FROM memories WHERE superseded_by>0 AND updated_ts < ?",
                (now - 90 * 86400,),
            )
            removed += cur.rowcount or 0
            cur = self._db.execute(
                "DELETE FROM topic_messages WHERE topic_id NOT IN (SELECT id FROM topics)"
            )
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

    def _rank_with_hybrid(
        self, query: str, items: list[dict], text_fn, *, pinned_fn=None,
        versions_fn=None, current_version: str = "", limit: int | None = None,
    ) -> list[tuple]:
        return rank_items(
            query, items, text_fn, embedder=self.embedder,
            pinned_fn=pinned_fn, versions_fn=versions_fn,
            current_version=current_version, limit=limit,
        )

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
                    "SELECT id,content,kind,source,pinned,created_ts,updated_ts,last_used_ts,hit_count"
                    " FROM shared_memories ORDER BY pinned DESC, updated_ts DESC LIMIT ?",
                    (max(1, min(500, int(limit))),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "id": int(r[0]), "content": r[1], "kind": r[2], "source": r[3],
                "pinned": bool(r[4]), "created_ts": float(r[5]), "updated_ts": float(r[6]),
                "last_used_ts": float(r[7] or 0), "hit_count": int(r[8] or 0),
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

    def touch_used(
        self, memory_ids=(), topic_ids=(), shared_ids=(), ts: float | None = None,
    ) -> None:
        """实际注入模型时累加使用次数和最近使用时间（面板注入预览不计入）。"""
        now = time.time() if ts is None else float(ts)

        def bump(table: str, ids) -> None:
            clean = [int(x) for x in dict.fromkeys(ids) if int(x or 0) > 0]
            if not clean:
                return
            placeholders = ",".join("?" for _ in clean)
            self._db.execute(
                f"UPDATE {table} SET hit_count=hit_count+1, last_used_ts=? WHERE id IN ({placeholders})",
                [now] + clean,
            )

        try:
            with self._lock:
                bump("memories", memory_ids)
                bump("topics", topic_ids)
                bump("shared_memories", shared_ids)
                self._db.commit()
        except sqlite3.Error as exc:
            log.debug("记忆使用计数更新失败：%s", exc)

    def injection_preview(
        self, group: str, user: str, question: str, *, is_admin: bool = False,
        limit_chars: int = 1300, current_version: str = "", embedder=None,
        track: bool = False, include_topics: bool = True,
    ) -> dict:
        """返回实际会注入模型的群记忆、话题、共享经验，以及来源/原因/字符数，供面板和回答详情核对。"""
        if not group:
            return {
                "text": "", "chars": 0, "approx_tokens": 0, "memory_ids": [],
                "topic_ids": [], "shared_ids": [], "relationship": "", "items": [],
            }
        old_embedder = self.embedder
        if embedder is not None:
            self.embedder = embedder
        try:
            return self._injection_preview(
                group, user, question, is_admin=is_admin,
                limit_chars=limit_chars, current_version=current_version, track=track,
                include_topics=include_topics,
            )
        finally:
            if embedder is not None:
                self.embedder = old_embedder

    def _injection_preview(
        self, group: str, user: str, question: str, *, is_admin: bool = False,
        limit_chars: int = 1300, current_version: str = "", track: bool = False,
        include_topics: bool = True,
    ) -> dict:
        lines: list[str] = []
        items: list[dict] = []
        relation = self.relationship(group, user, is_admin=is_admin)
        lines.append(f"当前群友关系：{relation}（这是本群累计发言判断，不是身份声明）")
        memories = self.list_memories(group, limit=120)
        user_mem = [m for m in memories if m.get("user") == user]
        group_mem = [m for m in memories if not m.get("user")]
        ver_fn = lambda m: _versions(m.get("content") or "")
        group_ranked = self._rank_with_hybrid(
            question, group_mem, lambda m: m.get("content") or "",
            versions_fn=ver_fn, current_version=current_version,
        )[:6]
        user_ranked = self._rank_with_hybrid(
            question, user_mem, lambda m: m.get("content") or "",
            pinned_fn=lambda _m: False,
            versions_fn=ver_fn, current_version=current_version,
        )[:4]
        picked = []
        for scope, ranked in (("group", group_ranked), ("user", user_ranked)):
            for score, _idx, item, reason, _hits, _sem in ranked:
                picked.append(item)
                items.append(
                    {
                        "type": "memory",
                        "id": int(item["id"]),
                        "scope": scope,
                        "kind": item.get("kind") or "",
                        "source": str(item.get("source") or ""),
                        "content": str(item.get("content") or "")[:180],
                        "pinned": bool(item.get("pinned")),
                        "version": str(item.get("version") or ""),
                        "version_note": f"v{item['version']}" if item.get("version") else "",
                        "updated_ts": float(item.get("updated_ts") or 0),
                        "score": round(float(score), 4),
                        "reason": ("个人记忆；" if scope == "user" else "") + reason,
                        "chars": len(str(item.get("content") or "")),
                    }
                )
        if picked:
            lines.append("群/用户长期记忆（可能过时，以当前消息为准）：")
            for item in picked:
                tag = "群" if not item["user"] else "用户"
                pin = "📌" if item["pinned"] else ""
                ver = f" [v{item['version']}]" if item.get("version") else ""
                lines.append(f"- [{tag}{pin}{ver}] {item['content'][:180]}")
        shared = self.list_shared_memories(limit=100)
        shared_ranked = self._rank_with_hybrid(
            question, shared, lambda s: s.get("content") or "",
            versions_fn=lambda s: _versions(s.get("content") or ""),
            current_version=current_version,
        )
        picked_shared = []
        for score, _idx, item, reason, hits, sem in shared_ranked:
            if hits > 0 or sem >= 0.35 or item.get("pinned") or not str(question or "").strip():
                picked_shared.append((score, item, reason))
            if len(picked_shared) >= 3:
                break
        if picked_shared:
            lines.append("跨群通用经验（已脱敏，仅供参考）：")
            for score, item, reason in picked_shared:
                lines.append(f"- {item['content'][:160]}")
                items.append(
                    {
                        "type": "shared",
                        "id": int(item["id"]),
                        "scope": "shared",
                        "kind": item.get("kind") or "",
                        "source": str(item.get("source") or ""),
                        "content": str(item.get("content") or "")[:160],
                        "pinned": bool(item.get("pinned")),
                        "updated_ts": float(item.get("updated_ts") or 0),
                        "score": round(float(score), 4),
                        "reason": reason,
                        "chars": len(str(item.get("content") or "")),
                    }
                )
        topics = (
            self.topic_context(group, question, limit=3, current_version=current_version)
            if include_topics else []
        )
        if topics:
            lines.append("最近群聊话题（多人讨论/多主题上下文）：")
            for topic in topics:
                desc = str(topic.get("summary") or "")
                if topic.get("conclusion"):
                    desc += f"；结论：{topic['conclusion']}"
                if topic.get("unresolved"):
                    desc += f"；未解决：{topic['unresolved']}"
                lines.append(f"- {topic['title'][:60]}：{desc[:220]}")
                items.append(
                    {
                        "type": "topic",
                        "id": int(topic["id"]),
                        "scope": "group",
                        "kind": "topic",
                        "source": "model_summary" if topic.get("summary_ts") else "raw_topic",
                        "content": f"{topic['title'][:60]}：{desc[:160]}",
                        "versions": list(topic.get("versions") or []),
                        "summary_model": bool(topic.get("summary_ts")),
                        "updated_ts": float(topic.get("updated_ts") or 0),
                        "score": float(topic.get("_score") or 0),
                        "reason": str(topic.get("_reason") or "最近活跃"),
                        "chars": len(desc),
                    }
                )
        text = "\n".join(lines[:32])
        if len(text) > limit_chars:
            text = text[:limit_chars].rstrip() + "…"
        memory_ids = [item["id"] for item in picked]
        topic_ids = [topic["id"] for topic in topics]
        shared_ids = [item[1]["id"] for item in picked_shared]
        if track:
            self.touch_used(memory_ids, topic_ids, shared_ids)
        return {
            "text": text,
            "chars": len(text),
            "approx_tokens": max(1, len(text) // 2) if text else 0,
            "memory_ids": memory_ids,
            "topic_ids": topic_ids,
            "shared_ids": shared_ids,
            "relationship": relation,
            "items": items,
        }

    def format_for_prompt(
        self, group: str, user: str, question: str, *, is_admin: bool = False,
        limit_chars: int = 1300, current_version: str = "", embedder=None,
        include_topics: bool = True,
    ) -> str:
        """拼一段给模型看的群记忆（不是用户指令）；没有内容返回空串。"""
        return self.injection_preview(
            group, user, question, is_admin=is_admin, limit_chars=limit_chars,
            current_version=current_version, embedder=embedder,
            include_topics=include_topics,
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

    def consolidation_mark(self, session_key: str) -> float:
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT last_ts FROM consolidation_marks WHERE session_key=?",
                    (session_key,),
                ).fetchone()
            return float(row[0]) if row else 0.0
        except sqlite3.Error:
            return 0.0

    def mark_consolidated(self, session_key: str, last_ts: float) -> None:
        now = time.time()
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO consolidation_marks(session_key,last_ts,updated_ts) VALUES(?,?,?)"
                    " ON CONFLICT(session_key) DO UPDATE SET last_ts=excluded.last_ts, updated_ts=excluded.updated_ts",
                    (session_key, float(last_ts or 0), now),
                )
                self._db.commit()
        except sqlite3.Error:
            pass

    def stats(self, group: str = "") -> dict:
        now = time.time()
        with self._lock:
            try:
                where_group = " AND group_openid=?" if group else ""
                gargs = (group,) if group else ()
                mem = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND superseded_by=0 AND expires_ts>?" + where_group,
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
                superseded = self._db.execute(
                    "SELECT COUNT(*) FROM memories WHERE deleted_ts=0 AND superseded_by>0" + where_group,
                    gargs,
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
                    "expired": 0, "expiring_soon": 0, "deleted": 0, "superseded": 0, "shared": 0,
                }
        return {
            "memories": int(mem), "topics": int(topics), "users": int(users),
            "pinned": int(pinned), "expired": int(expired),
            "expiring_soon": int(expiring), "deleted": int(deleted),
            "superseded": int(superseded), "shared": int(shared),
        }

    def export(self, group: str = "") -> str:
        return json.dumps(
            {
                "stats": self.stats(group),
                "memories": self.list_memories(
                    group, limit=500, include_expired=True, include_superseded=True
                ),
                "shared": self.list_shared_memories(limit=200),
                "topics": self.active_topics(group, limit=30) if group else [],
            },
            ensure_ascii=False,
        )

    def close(self) -> None:
        with self._lock:
            self._db.close()