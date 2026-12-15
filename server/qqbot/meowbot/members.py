"""群成员名册：openid ↔ 本地备注名。

为什么需要它：QQ 群机器人接口只给 `member_openid`，群成员列表接口还是内邀开放且
同样不返回昵称（实测 11253）。没有本地名册，控制台只能显示一串 openid 尾巴，
群发时也就没法按人选择。

名册只存「本群见过的 openid + 管理员/本人写的备注名」；openid 按群、按机器人隔离，
不能跨群复用，也不能反推 QQ 号或昵称。
"""

from __future__ import annotations

import logging
import re
import sqlite3
import threading
import time
from pathlib import Path

log = logging.getLogger("meowbot.members")

MAX_ALIAS = 32
_CONTROL = re.compile(r"[\x00-\x1f\x7f]")


def clean_alias(text: str) -> str:
    value = _CONTROL.sub("", str(text or "")).strip()
    return value[:MAX_ALIAS]


class MemberStore:
    def __init__(self, path: Path | str):
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.execute("PRAGMA journal_mode=WAL")
        self._db.execute("PRAGMA synchronous=NORMAL")
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS members (
                group_openid TEXT NOT NULL,
                member_openid TEXT NOT NULL,
                alias        TEXT NOT NULL DEFAULT '',
                first_ts     REAL NOT NULL,
                last_ts      REAL NOT NULL,
                msg_count    INTEGER NOT NULL DEFAULT 0,
                mention_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (group_openid, member_openid)
            );
            CREATE INDEX IF NOT EXISTS idx_members_group
                ON members(group_openid, last_ts DESC);
            """
        )
        self._db.commit()

    def note(self, group: str, member: str, *, message: bool = True) -> None:
        """见到一个群成员。message=True 表示本人发言；否则只是被 @/被提及。"""
        group = str(group or "").strip()
        member = str(member or "").strip()
        if not group or not member or member == "bot":
            return
        now = time.time()
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO members(group_openid, member_openid, first_ts, last_ts,"
                    " msg_count, mention_count) VALUES(?,?,?,?,?,?)"
                    " ON CONFLICT(group_openid, member_openid) DO UPDATE SET"
                    "   last_ts=excluded.last_ts,"
                    "   msg_count=members.msg_count+excluded.msg_count,"
                    "   mention_count=members.mention_count+excluded.mention_count",
                    (
                        group,
                        member,
                        now,
                        now,
                        1 if message else 0,
                        0 if message else 1,
                    ),
                )
                self._db.commit()
        except sqlite3.Error as exc:
            log.warning("成员名册写入失败：%s", exc)

    def backfill(self, rows) -> int:
        """用近期消息缓存补历史成员；只补不覆盖已有备注。"""
        count = 0
        for row in rows or ():
            try:
                group, member, first_ts, last_ts, messages = row
            except (TypeError, ValueError):
                continue
            group = str(group or "").strip()
            member = str(member or "").strip()
            if not group or not member or member == "bot":
                continue
            try:
                with self._lock:
                    self._db.execute(
                        "INSERT INTO members(group_openid, member_openid, first_ts,"
                        " last_ts, msg_count) VALUES(?,?,?,?,?)"
                        " ON CONFLICT(group_openid, member_openid) DO UPDATE SET"
                        "   first_ts=MIN(members.first_ts, excluded.first_ts),"
                        "   last_ts=MAX(members.last_ts, excluded.last_ts),"
                        "   msg_count=MAX(members.msg_count, excluded.msg_count)",
                        (group, member, float(first_ts or 0), float(last_ts or 0),
                         int(messages or 0)),
                    )
                    self._db.commit()
                count += 1
            except (sqlite3.Error, TypeError, ValueError) as exc:
                log.warning("成员名册回填失败：%s", exc)
        return count

    def rename(self, group: str, member: str, alias: str) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE members SET alias=? WHERE group_openid=? AND member_openid=?",
                    (clean_alias(alias), group, member),
                )
                self._db.commit()
            return cur.rowcount > 0
        except sqlite3.Error:
            return False

    def delete(self, group: str, member: str) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "DELETE FROM members WHERE group_openid=? AND member_openid=?",
                    (group, member),
                )
                self._db.commit()
            return cur.rowcount > 0
        except sqlite3.Error:
            return False

    def get(self, group: str, member: str) -> dict | None:
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT group_openid, member_openid, alias, first_ts, last_ts,"
                    " msg_count, mention_count FROM members"
                    " WHERE group_openid=? AND member_openid=?",
                    (group, member),
                ).fetchone()
        except sqlite3.Error:
            return None
        if not row:
            return None
        keys = ("group", "member", "alias", "first_ts", "last_ts",
                "msg_count", "mention_count")
        return dict(zip(keys, row))

    def list(self, group: str | None = None, limit: int = 500) -> list[dict]:
        sql = (
            "SELECT group_openid, member_openid, alias, first_ts, last_ts,"
            " msg_count, mention_count FROM members"
        )
        args: tuple = ()
        if group:
            sql += " WHERE group_openid=?"
            args = (group,)
        sql += " ORDER BY (alias<>'') DESC, last_ts DESC LIMIT ?"
        args += (max(1, min(2000, int(limit))),)
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        keys = ("group", "member", "alias", "first_ts", "last_ts",
                "msg_count", "mention_count")
        return [dict(zip(keys, row)) for row in rows]

    def groups(self) -> list[str]:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT DISTINCT group_openid FROM members ORDER BY group_openid"
                ).fetchall()
        except sqlite3.Error:
            return []
        return [str(row[0]) for row in rows]

    def count(self, group: str | None = None) -> int:
        try:
            with self._lock:
                if group:
                    row = self._db.execute(
                        "SELECT COUNT(*) FROM members WHERE group_openid=?", (group,)
                    ).fetchone()
                else:
                    row = self._db.execute("SELECT COUNT(*) FROM members").fetchone()
            return int(row[0] if row else 0)
        except sqlite3.Error:
            return 0

    def close(self) -> None:
        with self._lock:
            self._db.close()
