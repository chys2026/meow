"""未命中问题的沉淀：本地去重入库，生成 issue 草稿，可选自动提交。

设计取舍：
  · 只收“像求助”的问题（含怎么/报错/失败等词，长度达标），避免“今天天气”也开 issue；
  · 同一问题 7 天内只记一条（规范化文本做主键），重复只加计数；
  · 每条未命中都生成**本地草稿**（问题 + 现场 + 最近上下文 + 图片信息），
    默认不提交；管理员在控制台看详情后决定是否提到 GitHub；
  · 每天最多自动提交 QQBOT_ISSUE_DAILY 条；没配 token 或接口失败就留在本地队列。
"""

from __future__ import annotations

import json
import logging
import re
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

from .repo_guard import guard_github_request

log = logging.getLogger("meowbot.unanswered")

SUPPORT_HINTS = (
    "怎么", "如何", "为什么", "为何", "报错", "错误", "失败", "无法", "不能",
    "打不开", "播不了", "不能播", "播放", "闪退", "崩溃", "卡住", "黑屏", "没声音",
    "安装", "导入", "配置", "设置", "更新", "升级", "片库", "弹幕", "转码", "源包",
    "tv", "pc", "docker", "ios", "安卓", "飞书", "飞牛", "nas", "登录", "连接",
    "搜索", "缓存", "遥控器", "字幕", "画质",
)

DEDUP_WINDOW = 7 * 24 * 3600


def normalize(question: str) -> str:
    text = re.sub(r"\s+", "", (question or "").lower())
    text = re.sub(r"[^\w\u4e00-\u9fff]+", "", text)
    return text[:120]


def looks_like_support(question: str, min_chars: int = 4) -> bool:
    text = (question or "").strip()
    if len(text) < max(4, min_chars):
        return False
    lowered = text.lower()
    return any(hint in lowered for hint in SUPPORT_HINTS)


class MissStore:
    def __init__(
        self,
        path: Path | str,
        *,
        enabled: bool = False,
        repo: str = "upchr/meow",
        token: str = "",
        label: str = "qqbot",
        daily: int = 5,
        min_chars: int = 4,
    ):
        self.enabled = enabled
        self.repo = repo
        self.token = token
        self.label = label
        self.daily = max(0, daily)
        self.min_chars = min_chars
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS misses (
                norm         TEXT PRIMARY KEY,
                question     TEXT NOT NULL,
                group_openid TEXT NOT NULL DEFAULT '',
                status       TEXT NOT NULL DEFAULT '',
                top          TEXT NOT NULL DEFAULT '',
                score        REAL NOT NULL DEFAULT 0,
                count        INTEGER NOT NULL DEFAULT 1,
                first_ts     REAL NOT NULL,
                last_ts      REAL NOT NULL,
                state        TEXT NOT NULL DEFAULT 'draft',
                issue_no     INTEGER,
                issue_url    TEXT NOT NULL DEFAULT '',
                issue_ts     REAL,
                ignored      INTEGER NOT NULL DEFAULT 0,
                user_openid  TEXT NOT NULL DEFAULT '',
                draft        TEXT NOT NULL DEFAULT '',
                draft_json   TEXT NOT NULL DEFAULT '{}',
                draft_ts     REAL
            );
            CREATE INDEX IF NOT EXISTS idx_misses_last ON misses(last_ts);
            """
        )
        cols = {row[1] for row in self._db.execute("PRAGMA table_info(misses)")}
        for name, ddl in (
            ("ignored", "INTEGER NOT NULL DEFAULT 0"),
            ("user_openid", "TEXT NOT NULL DEFAULT ''"),
            ("draft", "TEXT NOT NULL DEFAULT ''"),
            ("draft_json", "TEXT NOT NULL DEFAULT '{}'"),
            ("draft_ts", "REAL"),
        ):
            if name not in cols:
                self._db.execute(f"ALTER TABLE misses ADD COLUMN {name} {ddl}")
        self._db.commit()

    # -- 草稿 ---------------------------------------------------------------

    @staticmethod
    def build_draft(question: str, context: dict) -> str:
        """生成**未提交**的 issue 草稿；只存本地，提交时才走 GitHub。"""
        nl = chr(10)
        recent = context.get("recent") or []
        lines = ["## 用户问题", "", (question or "").strip()[:1200], ""]
        lines += ["## 现场", ""]
        lines.append(f"- 群：{context.get('group_name') or context.get('group') or '-'}")
        lines.append(f"- 用户：{context.get('user_label') or context.get('user') or '-'}")
        lines.append(f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}")
        lines.append(
            f"- 检索状态：{context.get('status') or '-'}；"
            f"命中：{context.get('top') or '无'}；"
            f"score：{float(context.get('score') or 0):.1f}"
        )
        if context.get("answer"):
            lines += ["", "## 机器人当时的回答", "", str(context["answer"])[:2000]]
        if recent:
            lines += ["", "## 最近上下文（从旧到新）", ""]
            for item in recent[-8:]:
                who = item.get("label") or (str(item.get("user") or ""))[-6:] or "-"
                text = str(item.get("text") or "").strip()
                if not text:
                    continue
                lines.append(f"- [{item.get('time') or '-'}] {who}: {text[:300]}")
        images = context.get("images") or []
        if images:
            lines += ["", "## 图片", ""]
            for img in images[:5]:
                lines.append(
                    f"- {img.get('filename') or '图片'}（群消息 "
                    f"{img.get('message_id') or '-'}，{int(img.get('size') or 0)} bytes，已缓存）"
                )
        lines += [
            "",
            "## 判断",
            "",
            "- 这是机器人未命中时自动生成的草稿，尚未提交到 GitHub。",
            "- 确认是文档缺口或客户端问题后再提交；不是问题可直接忽略。",
        ]
        return nl.join(lines)

    # -- 记录 ---------------------------------------------------------------

    def record(
        self,
        group: str,
        question: str,
        status: str,
        top: str = "",
        score: float = 0.0,
        *,
        user: str = "",
        context: dict | None = None,
    ) -> dict | None:
        norm = normalize(question)
        if not norm:
            return None
        now = time.time()
        ctx = dict(context or {})
        ctx.setdefault("group", group)
        ctx.setdefault("user", user)
        ctx.setdefault("question", question)
        ctx.setdefault("status", status)
        ctx.setdefault("top", top)
        ctx.setdefault("score", score)
        ctx.setdefault("ts", now)
        draft = self.build_draft(question, ctx)
        draft_json = json.dumps(ctx, ensure_ascii=False)[:120000]
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT count, state FROM misses WHERE norm=?", (norm,)
                ).fetchone()
                if row and now - self._last_ts_locked(norm) <= DEDUP_WINDOW:
                    # 7 天内重复：只加计数，但刷新草稿上下文与用户
                    self._db.execute(
                        "UPDATE misses SET count=count+1, last_ts=?, user_openid=?,"
                        " draft=?, draft_json=?, draft_ts=? WHERE norm=?",
                        (now, user, draft, draft_json, now, norm),
                    )
                    self._db.commit()
                    return None
                self._db.execute(
                    "INSERT INTO misses(norm, question, group_openid, status, top, score,"
                    " count, first_ts, last_ts, state, user_openid, draft, draft_json,"
                    " draft_ts) VALUES(?,?,?,?,?,?,1,?,?,'draft',?,?,?,?)"
                    " ON CONFLICT(norm) DO UPDATE SET"
                    "   question=excluded.question, group_openid=excluded.group_openid,"
                    "   status=excluded.status, top=excluded.top, score=excluded.score,"
                    "   count=1, first_ts=excluded.first_ts, last_ts=excluded.last_ts,"
                    "   state=CASE WHEN misses.state='reported' THEN 'reported' ELSE 'draft' END,"
                    "   issue_no=CASE WHEN misses.state='reported' THEN misses.issue_no ELSE NULL END,"
                    "   issue_url=CASE WHEN misses.state='reported' THEN misses.issue_url ELSE '' END,"
                    "   issue_ts=CASE WHEN misses.state='reported' THEN misses.issue_ts ELSE NULL END,"
                    "   ignored=0, user_openid=excluded.user_openid, draft=excluded.draft,"
                    "   draft_json=excluded.draft_json, draft_ts=excluded.draft_ts",
                    (norm, (question or "")[:1200], group, status, top, score, now, now,
                     user, draft, draft_json, now),
                )
                self._db.commit()
        except sqlite3.Error as exc:
            log.warning("未命中入库失败：%s", exc)
            return None
        return {
            "norm": norm,
            "question": (question or "")[:1200],
            "group": group,
            "status": status,
            "top": top,
            "score": score,
            "ts": now,
            "user": user,
            "draft": draft,
            "context": ctx,
        }

    def _last_ts_locked(self, norm: str) -> float:
        row = self._db.execute("SELECT last_ts FROM misses WHERE norm=?", (norm,)).fetchone()
        return float(row[0]) if row else 0.0

    def _last_ts(self, norm: str) -> float:
        with self._lock:
            return self._last_ts_locked(norm)

    def ensure_draft(self, norm: str, context: dict | None = None) -> bool:
        """老记录补草稿；已有草稿不覆盖。"""
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT question, group_openid, status, top, score, user_openid,"
                    " draft FROM misses WHERE norm=?", (norm,)
                ).fetchone()
                if not row:
                    return False
                if row[6]:
                    return True
                ctx = dict(context or {})
                ctx.setdefault("group", row[1])
                ctx.setdefault("user", row[5])
                ctx.setdefault("status", row[2])
                ctx.setdefault("top", row[3])
                ctx.setdefault("score", row[4])
                draft = self.build_draft(row[0], ctx)
                self._db.execute(
                    "UPDATE misses SET draft=?, draft_json=?, draft_ts=?,"
                    " state=CASE WHEN state='queued' THEN 'draft' ELSE state END"
                    " WHERE norm=?",
                    (draft, json.dumps(ctx, ensure_ascii=False)[:120000], time.time(), norm),
                )
                self._db.commit()
            return True
        except sqlite3.Error:
            return False

    def get(self, norm: str) -> dict | None:
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT norm, question, group_openid, status, top, score, count,"
                    " first_ts, last_ts, state, issue_no, issue_url, issue_ts, ignored,"
                    " user_openid, draft, draft_json, draft_ts"
                    " FROM misses WHERE norm=?", (norm,)
                ).fetchone()
        except sqlite3.Error:
            return None
        if not row:
            return None
        keys = ("norm", "question", "group", "status", "top", "score", "count",
                "first_ts", "last_ts", "state", "issue_no", "issue_url", "issue_ts",
                "ignored", "user", "draft", "draft_json", "draft_ts")
        item = dict(zip(keys, row))
        try:
            item["context"] = json.loads(item.get("draft_json") or "{}")
        except ValueError:
            item["context"] = {}
        return item

    # -- 提 issue -----------------------------------------------------------

    def maybe_report(self, record: dict | None, force: bool = False) -> str:
        """返回 ''（未处理）/ 'draft' / 'queued' / 'reported' / 'failed'。

        默认不再自动提交：只生成草稿，等人在控制台确认。
        force=True 用于管理员面板「提到 GitHub」。
        """
        if not record:
            return ""
        question = record["question"]
        if not force and not looks_like_support(question, self.min_chars):
            return ""
        if not force:
            # 自动全量提交过于激进：默认只落草稿
            return "draft"
        if not force and not self.enabled:
            return "queued"
        if not self.token:
            log.info("未配置 QQBOT_ISSUE_TOKEN，未命中问题留在本地队列")
            return "queued"
        if self._today_count() >= self.daily:
            log.info("今日 issue 配额已用完（%d），留在本地队列", self.daily)
            return "queued"
        ok, url, no = self._create_issue(question, record)
        state = "reported" if ok else "failed"
        with self._lock:
            self._db.execute(
                "UPDATE misses SET state=?, issue_no=?, issue_url=?, issue_ts=? WHERE norm=?",
                (state, no, url, time.time() if ok else None, record["norm"]),
            )
            self._db.commit()
        return state

    def report_norm(self, norm: str) -> str:
        """面板「提到 GitHub」：按 norm 取草稿提交。"""
        item = self.get(norm)
        if not item:
            return "failed"
        record = {
            "norm": norm,
            "question": item["question"],
            "status": item["status"],
            "top": item["top"],
            "score": item["score"],
            "draft": item.get("draft") or "",
            "context": item.get("context") or {},
        }
        return self.maybe_report(record, force=True)

    def _today_count(self) -> int:
        start = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
        row = self._db.execute(
            "SELECT COUNT(*) FROM misses WHERE state='reported' AND issue_ts>=?", (start,)
        ).fetchone()
        return int(row[0]) if row else 0

    def _create_issue(self, question: str, record: dict) -> tuple[bool, str, int | None]:
        # 群友文本进公开 issue：把 @ 换成全角，避免有人借提问 @ 到无关的人
        safe = (question or "").replace("@", "＠")
        title = "[群答疑] " + " ".join(safe.split())[:60]
        draft = str(record.get("draft") or "").strip()
        if draft:
            body = draft.replace("@", "＠")
            body += (
                "\n\n---\n"
                "- 来源：QQ 群答疑机器人（不含用户身份）\n"
                "- 处理：补充文档后请关闭；不是文档缺口请直接关闭\n"
            )
        else:
            body = (
                f"**群友问题**\n\n{safe}\n\n"
                f"---\n"
                f"- 来源：QQ 群答疑机器人自动记录（不含用户身份）\n"
                f"- 时间：{time.strftime('%Y-%m-%d %H:%M')}\n"
                f"- 检索状态：`{record.get('status')}`，命中 `{record.get('top') or '无'}`"
                f"（score={record.get('score', 0):.1f}）\n"
            )
        payload = json.dumps(
            {"title": title, "body": body, "labels": [self.label]}, ensure_ascii=False
        ).encode("utf-8")
        guard_github_request("POST", f"/repos/{self.repo}/issues")
        req = urllib.request.Request(
            f"https://api.github.com/repos/{self.repo}/issues",
            data=payload,
            headers={
                "Authorization": f"Bearer {self.token}",
                "Accept": "application/vnd.github+json",
                "User-Agent": "meowbot",
                "Content-Type": "application/json",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=20) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            url = str(data.get("html_url") or "")
            no = data.get("number")
            log.info("已提 issue #%s %s", no, url)
            return True, url, int(no) if no else None
        except urllib.error.HTTPError as exc:
            log.warning("提 issue 失败 HTTP %s：%s", exc.code, exc.read().decode("utf-8", "ignore")[:200])
        except Exception as exc:
            log.warning("提 issue 失败：%s", exc)
        return False, "", None

    def stats(self) -> dict:
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT state, COUNT(*) FROM misses GROUP BY state"
                ).fetchall()
                total = self._db.execute("SELECT COUNT(*) FROM misses").fetchone()[0]
                ignored = self._db.execute(
                    "SELECT COUNT(*) FROM misses WHERE ignored=1"
                ).fetchone()[0]
        except sqlite3.Error:
            return {"total": 0, "draft": 0, "queued": 0, "reported": 0, "failed": 0, "ignored": 0}
        counts = dict(rows)
        return {
            "total": int(total),
            "draft": counts.get("draft", 0),
            "queued": counts.get("queued", 0),
            "reported": counts.get("reported", 0),
            "failed": counts.get("failed", 0),
            "ignored": int(ignored),
        }

    def recent(self, limit: int = 20, order: str = "recent", include_ignored: bool = False) -> list[dict]:
        where = "" if include_ignored else " WHERE ignored=0"
        order_by = "count DESC, last_ts DESC" if order == "count" else "last_ts DESC"
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT question, status, top, count, last_ts, state, issue_url, issue_no,"
                    " norm, ignored, COALESCE(draft, ''), group_openid"
                    " FROM misses" + where + " ORDER BY " + order_by + " LIMIT ?",
                    (max(1, min(200, limit)),),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "question": r[0],
                "status": r[1],
                "top": r[2],
                "count": r[3],
                "ts": r[4],
                "state": r[5],
                "issue_url": r[6],
                "issue_no": r[7],
                "norm": r[8],
                "ignored": bool(r[9]),
                "has_draft": bool(r[10]),
                "group": r[11],
            }
            for r in rows
        ]

    def clusters(self, limit: int = 8) -> list[dict]:
        """未命中按高频二字词粗聚类，用来判断“缺哪一类文档”。"""
        items = self.recent(60, order="count")
        import re as _re
        from collections import Counter

        stop = {"怎么", "如何", "什么", "为什么", "可以", "一个", "这个", "那个", "没有", "不能", "就是"}
        counts: Counter = Counter()
        for item in items:
            grams = {
                q[i : i + 2]
                for q in [item["question"]]
                for i in range(len(q) - 1)
                if _re.match(r"[\u4e00-\u9fff]{2}", q[i : i + 2])
            }
            for gram in grams:
                if gram not in stop:
                    counts[gram] += 1
        out = []
        for term, _ in counts.most_common(limit):
            matched = [i for i in items if term in i["question"]]
            if not matched:
                continue
            out.append(
                {
                    "term": term,
                    "count": sum(int(i.get("count") or 1) for i in matched),
                    "questions": [i["question"] for i in matched[:3]],
                }
            )
        return out

    def search(self, text: str, limit: int = 5) -> list[dict]:
        """控制台全局搜索：按原文模糊找未命中，按次数排序。"""
        needle = (text or "").strip()
        if not needle:
            return []
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT question, status, count, last_ts, state, norm, ignored FROM misses"
                    " WHERE question LIKE ? ORDER BY count DESC, last_ts DESC LIMIT ?",
                    (f"%{needle}%", max(1, min(50, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [
            {
                "question": r[0],
                "status": r[1],
                "count": r[2],
                "ts": r[3],
                "state": r[4],
                "norm": r[5],
                "ignored": bool(r[6]),
            }
            for r in rows
        ]

    def count_for(self, question: str) -> int:
        """同一规范化问题的累计次数（跨 7 天窗口），用于分级话术。"""
        norm = normalize(question)
        if not norm:
            return 0
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT count FROM misses WHERE norm=?", (norm,)
                ).fetchone()
        except sqlite3.Error:
            return 0
        return int(row[0]) if row else 0

    def issue_url_for(self, question: str) -> str:
        norm = normalize(question)
        if not norm:
            return ""
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT issue_url FROM misses WHERE norm=?", (norm,)
                ).fetchone()
        except sqlite3.Error:
            return ""
        return str(row[0]) if row else ""

    def set_ignored(self, norm: str, ignored: bool = True) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE misses SET ignored=? WHERE norm=?", (1 if ignored else 0, norm)
                )
                self._db.commit()
            return cur.rowcount > 0
        except sqlite3.Error:
            return False

    def retry_queued(self) -> int:
        """补上 token 后把队列里的问题补提；返回成功条数。"""
        if not (self.enabled and self.token):
            return 0
        sent = 0
        for item in reversed(self.recent(50)):
            if item["state"] not in ("queued", "failed"):
                continue
            if self._today_count() >= self.daily:
                break
            record = {
                "norm": normalize(item["question"]),
                "question": item["question"],
                "status": item["status"],
                "top": item["top"],
                "score": 0.0,
            }
            if self.maybe_report(record) == "reported":
                sent += 1
        return sent

    def close(self) -> None:
        with self._lock:
            self._db.close()
