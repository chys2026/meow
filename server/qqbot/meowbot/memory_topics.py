"""群聊话题线程：观察、版本记录、模型摘要与相关性召回。"""

from __future__ import annotations

import json
import logging
import sqlite3
import time

from .memory_rank import jaccard as _jaccard, overlap as _overlap, tokens as _tokens, versions as _versions

log = logging.getLogger("meowbot.memory.topics")


class TopicMixin:
    def observe_topic(self, group: str, user: str, text: str) -> int:
        clean = " ".join(str(text or "").split()).strip()
        if not group or len(clean) < 4:
            return 0
        tokens = _tokens(clean)[:10]
        if not tokens:
            return 0
        versions = _versions(clean)
        now = time.time()
        with self._lock:
            rows = self._db.execute(
                "SELECT id,title,keywords,summary,participants,updated_ts,versions,msg_count,summary_ts"
                " FROM topics WHERE group_openid=? AND status='active' AND updated_ts >= ?"
                " ORDER BY updated_ts DESC LIMIT 30",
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
                    seen_versions = json.loads(best[6] or "[]")
                except ValueError:
                    kws, people, seen_versions = [], [], []
                merged = list(dict.fromkeys(kws + tokens))[:16]
                merged_versions = list(dict.fromkeys(seen_versions + versions))[:12]
                if user and user not in people:
                    people.append(user)
                summary_ts = float(best[8] or 0)
                summary = str(best[3] or "")
                if summary_ts <= 0:
                    summary = (summary + "；" + clean[:160]).strip("；")[-600:]
                msg_count = int(best[7] or 1) + 1
                self._db.execute(
                    "UPDATE topics SET keywords=?, summary=?, participants=?, updated_ts=?,"
                    " versions=?, msg_count=? WHERE id=?",
                    (json.dumps(merged, ensure_ascii=False), summary,
                     json.dumps(people[-10:], ensure_ascii=False), now,
                     json.dumps(merged_versions, ensure_ascii=False), msg_count, topic_id),
                )
            else:
                title = clean[:60]
                cur = self._db.execute(
                    "INSERT INTO topics(group_openid,title,keywords,summary,participants,created_ts,updated_ts,"
                    "versions,msg_count) VALUES(?,?,?,?,?,?,?,?,?)",
                    (
                        group, title, json.dumps(tokens, ensure_ascii=False),
                        clean[:300], json.dumps([user] if user else [], ensure_ascii=False),
                        now, now, json.dumps(versions, ensure_ascii=False), 1,
                    ),
                )
                topic_id = int(cur.lastrowid or 0)
                self._db.execute(
                    "DELETE FROM topics WHERE group_openid=? AND id NOT IN ("
                    " SELECT id FROM topics WHERE group_openid=? ORDER BY updated_ts DESC LIMIT 60)",
                    (group, group),
                )
            if topic_id:
                self._db.execute(
                    "INSERT INTO topic_messages(topic_id,group_openid,user_openid,text,ts)"
                    " VALUES(?,?,?,?,?)",
                    (topic_id, group, user or "", clean[:1000], now),
                )
                try:
                    self._db.execute(
                        "DELETE FROM topic_messages WHERE topic_id=? AND id NOT IN ("
                        " SELECT id FROM topic_messages WHERE topic_id=? ORDER BY ts DESC LIMIT 40)",
                        (topic_id, topic_id),
                    )
                except sqlite3.Error:
                    pass
            self._db.commit()
            return topic_id

    @staticmethod
    def _topic_row(r) -> dict:
        try:
            kws = json.loads(r[2] or "[]")
        except ValueError:
            kws = []
        try:
            people = json.loads(r[4] or "[]")
        except ValueError:
            people = []
        try:
            vers = json.loads(r[7] or "[]")
        except ValueError:
            vers = []
        return {
            "id": int(r[0]),
            "title": r[1],
            "keywords": kws if isinstance(kws, list) else [],
            "summary": r[3] or "",
            "participants": people if isinstance(people, list) else [],
            "created_ts": float(r[5]),
            "updated_ts": float(r[6]),
            "versions": vers if isinstance(vers, list) else [],
            "msg_count": int(r[8] or 1),
            "status": r[9] or "active",
            "conclusion": r[10] or "",
            "unresolved": r[11] or "",
            "summary_ts": float(r[12] or 0),
            "summary_msg_count": int(r[13] or 0),
            "group": r[14] if len(r) > 14 else "",
            "last_used_ts": float(r[15] or 0) if len(r) > 15 else 0.0,
            "hit_count": int(r[16] or 0) if len(r) > 16 else 0,
        }

    TOPIC_SELECT = (
        "SELECT id,title,keywords,summary,participants,created_ts,updated_ts,"
        "versions,msg_count,status,conclusion,unresolved,summary_ts,summary_msg_count,group_openid,"
        "last_used_ts,hit_count FROM topics"
    )

    def active_topics(self, group: str, limit: int = 5) -> list[dict]:
        now = time.time()
        try:
            with self._lock:
                rows = self._db.execute(
                    self.TOPIC_SELECT
                    + " WHERE group_openid=? AND status='active' AND updated_ts >= ?"
                    " ORDER BY updated_ts DESC LIMIT ?",
                    (group, now - self.topic_window, max(1, min(30, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [self._topic_row(r) for r in rows]

    def topic_messages(self, topic_id: int, limit: int = 40) -> list[dict]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT user_openid,text,ts FROM topic_messages WHERE topic_id=?"
                    " ORDER BY ts DESC LIMIT ?",
                    (int(topic_id), max(1, min(60, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {"user": r[0] or "", "text": r[1] or "", "ts": float(r[2] or 0)}
            for r in reversed(rows)
        ]

    def topics_needing_summary(self, limit: int = 5, max_age_hours: float = 24.0) -> list[dict]:
        now = time.time()
        try:
            with self._lock:
                rows = self._db.execute(
                    self.TOPIC_SELECT
                    + " WHERE status='active' AND updated_ts >= ? AND msg_count >= 3"
                    " AND msg_count > summary_msg_count ORDER BY updated_ts DESC LIMIT ?",
                    (now - max_age_hours * 3600, max(1, min(20, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for r in rows:
            item = self._topic_row(r)
            item["messages"] = self.topic_messages(item["id"], limit=30)
            out.append(item)
        return out

    def update_topic_summary(
        self, topic_id: int, *, title: str = "", summary: str = "",
        conclusion: str = "", unresolved: str = "", keywords: list[str] | None = None,
    ) -> bool:
        sets = ["summary_ts=?", "summary_msg_count=msg_count", "updated_ts=?"]
        args: list = [time.time(), time.time()]
        if title.strip():
            sets.append("title=?")
            args.append(title.strip()[:120])
        if summary.strip():
            sets.append("summary=?")
            args.append(summary.strip()[:600])
        if conclusion.strip():
            sets.append("conclusion=?")
            args.append(conclusion.strip()[:400])
        if unresolved.strip():
            sets.append("unresolved=?")
            args.append(unresolved.strip()[:400])
        if keywords:
            sets.append("keywords=?")
            args.append(json.dumps(list(dict.fromkeys(keywords))[:16], ensure_ascii=False))
        args.append(int(topic_id))
        try:
            with self._lock:
                cur = self._db.execute(
                    f"UPDATE topics SET {', '.join(sets)} WHERE id=? AND status='active'", args
                )
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def topic_context(
        self, group: str, query: str, limit: int = 3, *,
        current_version: str = "", embedder=None,
    ) -> list[dict]:
        topics = self.active_topics(group, limit=20)
        if not topics:
            return []
        old_embedder = self.embedder
        if embedder is not None:
            self.embedder = embedder
        try:
            ranked = self._rank_with_hybrid(
                query,
                topics,
                lambda t: " ".join(
                    [
                        str(t.get("title") or ""), str(t.get("summary") or ""),
                        str(t.get("conclusion") or ""), str(t.get("unresolved") or ""),
                        " ".join(t.get("keywords") or []),
                    ]
                ),
                versions_fn=lambda t: t.get("versions") or [],
                current_version=current_version,
            )
        finally:
            if embedder is not None:
                self.embedder = old_embedder
        q_tokens = _tokens(query)
        picked = []
        for score, _idx, topic, reason, hits, sem in ranked:
            if hits > 0 or sem >= 0.35 or len(topics) <= limit:
                item = dict(topic)
                item["_score"] = round(float(score), 4)
                item["_reason"] = reason
                picked.append(item)
            if len(picked) >= limit:
                break
        if not picked and not q_tokens:
            for score, _idx, topic, reason, _hits, _sem in ranked[:limit]:
                item = dict(topic)
                item["_score"] = round(float(score), 4)
                item["_reason"] = reason
                picked.append(item)
        return picked

