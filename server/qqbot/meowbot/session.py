"""按 (群, 人) 隔离的短期会话。

默认进程内存；`SessionStore` 是同一接口的 SQLite 实现，重启后追问上下文不丢。
"""

from __future__ import annotations

import json
import sqlite3
import threading
import time
from collections import defaultdict, deque
from pathlib import Path


class Sessions:
    def __init__(self, max_turns: int = 4, ttl: float = 1800):
        self.max_turns = max(1, int(max_turns))
        self.ttl = ttl
        self._data: dict[str, deque] = defaultdict(lambda: deque(maxlen=self.max_turns * 2))
        self._hits: dict[str, list[str]] = {}
        self._ts: dict[str, float] = {}
        self._lock = threading.Lock()

    @staticmethod
    def key(group_openid: str, member_openid: str) -> str:
        return f"{group_openid}:{member_openid}"

    def get(self, key: str) -> list[dict]:
        with self._lock:
            if time.time() - self._ts.get(key, 0) > self.ttl:
                self._data[key].clear()
                return []
            return list(self._data[key])

    def set_hits(self, key: str, hits: list[str]) -> None:
        """记住上一轮命中的文档片段，供追问检索用。"""
        with self._lock:
            self._hits[key] = [h[:200] for h in (hits or [])[:3]]

    def get_hits(self, key: str) -> list[str]:
        with self._lock:
            if time.time() - self._ts.get(key, 0) > self.ttl:
                return []
            return list(self._hits.get(key, []))

    def add(self, key: str, question: str, answer: str) -> None:
        with self._lock:
            self._data[key].extend(
                [
                    {"role": "user", "content": question},
                    {"role": "assistant", "content": answer},
                ]
            )
            self._ts[key] = time.time()


class SessionStore:
    """SQLite 版会话：同 key 覆盖，读写都带 ttl 判断；表很小（按 key 主键）。"""

    def __init__(self, path: Path | str, max_turns: int = 4, ttl: float = 1800):
        self.max_turns = max(1, int(max_turns))
        self.ttl = ttl
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS sessions (
                key        TEXT PRIMARY KEY,
                turns      TEXT NOT NULL DEFAULT '[]',
                hits       TEXT NOT NULL DEFAULT '[]',
                updated_ts REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_sessions_ts ON sessions(updated_ts);
            """
        )
        self._db.commit()

    @staticmethod
    def key(group_openid: str, member_openid: str) -> str:
        return f"{group_openid}:{member_openid}"

    def _load(self, key: str) -> tuple[list, list, float]:
        row = self._db.execute(
            "SELECT turns, hits, updated_ts FROM sessions WHERE key=?", (key,)
        ).fetchone()
        if not row:
            return [], [], 0.0
        try:
            turns = json.loads(row[0] or "[]")
            hits = json.loads(row[1] or "[]")
        except ValueError:
            turns, hits = [], []
        return turns, hits, float(row[2])

    def get(self, key: str) -> list[dict]:
        if not key:
            return []
        with self._lock:
            turns, _, ts = self._load(key)
        if time.time() - ts > self.ttl:
            return []
        return list(turns[-(self.max_turns * 2):])

    def set_hits(self, key: str, hits: list[str]) -> None:
        if not key:
            return
        payload = [h[:200] for h in (hits or [])[:3]]
        with self._lock:
            turns, _, _ = self._load(key)
            self._db.execute(
                "INSERT INTO sessions(key, turns, hits, updated_ts) VALUES(?,?,?,?)"
                " ON CONFLICT(key) DO UPDATE SET hits=excluded.hits, updated_ts=excluded.updated_ts",
                (key, json.dumps(turns[-self.max_turns * 2:], ensure_ascii=False),
                 json.dumps(payload, ensure_ascii=False), time.time()),
            )
            self._db.commit()

    def get_hits(self, key: str) -> list[str]:
        if not key:
            return []
        with self._lock:
            _, hits, ts = self._load(key)
        if time.time() - ts > self.ttl:
            return []
        return list(hits)

    def add(self, key: str, question: str, answer: str) -> None:
        if not key:
            return
        with self._lock:
            turns, hits, _ = self._load(key)
            turns.extend(
                [
                    {"role": "user", "content": question},
                    {"role": "assistant", "content": answer},
                ]
            )
            turns = turns[-(self.max_turns * 2):]
            self._db.execute(
                "INSERT INTO sessions(key, turns, hits, updated_ts) VALUES(?,?,?,?)"
                " ON CONFLICT(key) DO UPDATE SET turns=excluded.turns,"
                " updated_ts=excluded.updated_ts",
                (key, json.dumps(turns, ensure_ascii=False),
                 json.dumps(hits, ensure_ascii=False), time.time()),
            )
            self._db.commit()

    def clear(self, key: str) -> int:
        """清除某个 (群, 人) 的短期会话历史。"""
        if not key:
            return 0
        with self._lock:
            cur = self._db.execute("DELETE FROM sessions WHERE key=?", (key,))
            self._db.commit()
            return int(cur.rowcount or 0)

    def recent_conversations(self, limit: int = 30, days: int = 7) -> list[dict]:
        """供后台记忆整理读取最近会话（含完整 turns）。"""
        cutoff = time.time() - max(1, int(days)) * 86400
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT key,turns,updated_ts FROM sessions WHERE updated_ts>=?"
                    " ORDER BY updated_ts DESC LIMIT ?",
                    (cutoff, max(1, min(100, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for key, raw, ts in rows:
            try:
                turns = json.loads(raw or "[]")
            except ValueError:
                turns = []
            if isinstance(turns, list) and turns:
                out.append({"key": str(key), "turns": turns, "updated_ts": float(ts or 0)})
        return out

    def prune(self) -> int:
        cutoff = time.time() - max(86400, self.ttl * 4)
        with self._lock:
            cur = self._db.execute("DELETE FROM sessions WHERE updated_ts<?", (cutoff,))
            self._db.commit()
        return cur.rowcount or 0

    def close(self) -> None:
        with self._lock:
            self._db.close()
