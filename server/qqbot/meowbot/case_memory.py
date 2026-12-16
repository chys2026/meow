"""长期会话病历：让 MeowBot 跨轮、跨会话记住用户的情况。

`Sessions` 保存最近几轮问答原文，`DiagnosisStore` 只保存“当前在等用户补什么”。
这里保存一份可被模型读写的轻量病历：平台、版本、症状、已尝试步骤、待补充项、
当前话题和上一轮问答。它不是规则状态机，只是给模型的大脑提供持续记忆；模型
通过 update_case 工具更新，Engine 在每次回答后自动补上最后一轮问答。
"""

from __future__ import annotations

import json
import re
import sqlite3
import threading
import time
from pathlib import Path

CASE_TTL_DEFAULT = 7 * 24 * 3600
CASE_FIELDS = ("topic", "platform", "version", "symptom", "tried", "missing", "notes")
SHORT_VERSION_RE = re.compile(r"^(?:v|ver\.?|版本[:：]?\s*)?v?(\d+\.\d+(?:\.\d+)?)$", re.I)


class CaseStore:
    def __init__(self, path: Path | str, ttl: int = CASE_TTL_DEFAULT):
        self.ttl = max(60, int(ttl or CASE_TTL_DEFAULT))
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS cases (
                group_openid TEXT NOT NULL,
                user_openid  TEXT NOT NULL,
                slots        TEXT NOT NULL DEFAULT '{}',
                summary      TEXT NOT NULL DEFAULT '',
                updated_ts   REAL NOT NULL,
                PRIMARY KEY(group_openid, user_openid)
            );
            CREATE INDEX IF NOT EXISTS idx_cases_updated ON cases(updated_ts);
            """
        )
        self._db.commit()

    def get(self, group: str, user: str) -> dict | None:
        now = time.time()
        with self._lock:
            row = self._db.execute(
                "SELECT slots,summary,updated_ts FROM cases"
                " WHERE group_openid=? AND user_openid=?",
                (group, user),
            ).fetchone()
            if not row:
                return None
            if now - float(row[2]) > self.ttl:
                self._db.execute(
                    "DELETE FROM cases WHERE group_openid=? AND user_openid=?",
                    (group, user),
                )
                self._db.commit()
                return None
            try:
                slots = json.loads(row[0] or "{}")
            except ValueError:
                slots = {}
            if not isinstance(slots, dict):
                slots = {}
            return {
                "slots": {str(k): str(v) for k, v in slots.items() if str(v or "").strip()},
                "summary": row[1] or "",
                "updated_ts": float(row[2]),
            }

    def update(
        self,
        group: str,
        user: str,
        fields: dict | None = None,
        summary: str = "",
    ) -> dict:
        """合并写入病历字段；空字段不覆盖旧值。返回写入后的记录。"""
        now = time.time()
        fields = {
            str(k): str(v).strip()
            for k, v in (fields or {}).items()
            if str(k).strip() and str(v or "").strip()
        }
        with self._lock:
            row = self._db.execute(
                "SELECT slots,summary,updated_ts FROM cases"
                " WHERE group_openid=? AND user_openid=?",
                (group, user),
            ).fetchone()
            slots: dict = {}
            old_summary = ""
            if row:
                try:
                    parsed = json.loads(row[0] or "{}")
                    if isinstance(parsed, dict):
                        slots = {str(k): str(v) for k, v in parsed.items()}
                except ValueError:
                    slots = {}
                old_summary = row[1] or ""
            slots.update(fields)
            # 只保留常用的几个字段 + 小段备注，避免模型写进无限膨胀的内容。
            cleaned = {}
            for k, v in slots.items():
                v = str(v or "").strip()
                if v:
                    cleaned[k] = v[:600]
            new_summary = (str(summary or "").strip() or old_summary)[:1200]
            self._db.execute(
                "INSERT INTO cases(group_openid,user_openid,slots,summary,updated_ts)"
                " VALUES(?,?,?,?,?)"
                " ON CONFLICT(group_openid,user_openid) DO UPDATE SET"
                " slots=excluded.slots, summary=excluded.summary, updated_ts=excluded.updated_ts",
                (group, user, json.dumps(cleaned, ensure_ascii=False), new_summary, now),
            )
            self._db.commit()
        return {"slots": cleaned, "summary": new_summary, "updated_ts": now}

    @staticmethod
    def extract_short_fields(question: str) -> dict:
        """从“1.5.13”这类极短补充里提取可确定的字段。"""
        m = SHORT_VERSION_RE.fullmatch(" ".join(str(question or "").split()).strip())
        return {"version": m.group(1)} if m else {}

    def note_exchange(self, group: str, user: str, question: str, answer: str) -> None:
        """自动记下最近一轮问答，不覆盖模型已经写入的档案字段。"""
        q = " ".join(str(question or "").split())[:300]
        a = " ".join(str(answer or "").split())[:400]
        fields = {}
        if q:
            fields["last_question"] = q
            fields.update(self.extract_short_fields(q))
        if a:
            fields["last_answer"] = a
        if fields:
            self.update(group, user, fields)

    def clear(self, group: str, user: str) -> None:
        with self._lock:
            self._db.execute(
                "DELETE FROM cases WHERE group_openid=? AND user_openid=?",
                (group, user),
            )
            self._db.commit()

    def prune(self) -> int:
        cutoff = time.time() - self.ttl
        with self._lock:
            cur = self._db.execute("DELETE FROM cases WHERE updated_ts < ?", (cutoff,))
            self._db.commit()
            return cur.rowcount or 0

    def close(self) -> None:
        with self._lock:
            self._db.close()