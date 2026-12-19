"""回答自评、评测看板与 FAQ 草稿闭环。

· 每次回答落一条轻量自评（是否降级、引用是否可验证、是否答非所问/过度犹豫、耗时）；
· 看板按天聚合：模型使用率、降级率、引用准确率、自评通过率、延迟、反馈；
· 未命中/差评聚类生成 FAQ 草稿，管理员审核后再写入 FaqStore 进入检索。
"""

from __future__ import annotations

import json
import logging
import re
import sqlite3
import threading
import time
from pathlib import Path

log = logging.getLogger("meowbot.analytics")

# 只有“本可以回答但没走成/答不出来”的路径算降级；直答(intent/fixed)和
# 缓存(cache)是预期内的高确定性回答，不计入降级与自评失败。
DEGRADED_STATUSES = {
    "fallback", "no_hit", "quota", "blocked", "empty",
    "source_check", "source_need_url", "source_rate", "source_off", "agent_ask",
}
_MODEL_STATUSES = {"agent", "llm", "auto"}
_HEDGE_WORDS = ("文档没写", "文档里没写", "没有查到", "没查到相关", "不确定", "不知道", "无法确定")
_WORD_RE = re.compile(r"[a-z][a-z0-9_.+-]{1,}|[0-9]+(?:\.[0-9]+)*|[\u4e00-\u9fff]{2,}", re.I)


def _norm(text: str) -> str:
    return re.sub(r"[\W_]+", "", (text or "").lower())[:180]


def _tokens(text: str) -> list[str]:
    raw = (text or "").lower()
    out: list[str] = []
    for item in _WORD_RE.findall(raw):
        if item.isascii():
            if len(item) >= 2:
                out.append(item)
        else:
            if len(item) <= 2:
                out.append(item)
            else:
                out.extend(item[i : i + 2] for i in range(len(item) - 1))
    return list(dict.fromkeys(out))[:30]


def _jaccard(a: list[str], b: list[str]) -> float:
    if not a or not b:
        return 0.0
    sa, sb = set(a), set(b)
    return len(sa & sb) / max(1, len(sa | sb))


def heuristic_reflect(question: str, answer: str, meta: dict | None = None) -> dict:
    """不额外调模型的回答自检：结果写入 metrics，供看板和复盘。"""
    meta = meta or {}
    status = str(meta.get("status") or "")
    text = str(answer or "").strip()
    issues: list[str] = []
    degraded = bool(status in DEGRADED_STATUSES or meta.get("reason") in ("model_unavailable", "model_down"))
    if not text:
        issues.append("empty")
    if degraded:
        issues.append("degraded")
    if any(word in text[:500] for word in _HEDGE_WORDS):
        issues.append("hedged")
    evidence = meta.get("evidence") or []
    invalid = meta.get("citation_dropped") or []
    unverified = bool(meta.get("citation_unverified"))
    has_ref = "参考：" in text
    if invalid:
        issues.append("invalid_citation")
    if unverified:
        issues.append("unverified_citation")
    guard = str(meta.get("faq_guard") or "")
    if guard == "fallback":
        issues.append("faq_guard_fallback")
    if meta.get("multimodal"):
        issues.append("image_answer")
    if evidence or (has_ref and not unverified):
        citation_state = "verified"
    elif unverified or invalid:
        citation_state = "invalid"
    else:
        citation_state = "none"
    q_text = str(question or "").strip()
    q_tokens = _tokens(q_text)
    a_tokens = set(_tokens(text))
    overlap = sum(1 for t in q_tokens if t in a_tokens)
    # 短问题/闲聊（“现在几点了”“推荐源”“你是谁”）天然很难与回答逐词重合，
    # 不作为答非所问的证据，避免启发式指标大量误报。
    if q_text and text and q_tokens and overlap == 0 and len(text) > 30 and len(q_text) >= 12:
        issues.append("off_topic")
    passed = (
        bool(text)
        and not degraded
        and "invalid_citation" not in issues
        and "empty" not in issues
        and "off_topic" not in issues
    )
    return {
        "passed": bool(passed),
        "degraded": bool(degraded),
        "citation_state": citation_state,
        "citation_ok": citation_state == "verified",
        "issues": issues,
        "overlap": int(overlap),
    }


class MetricsStore:
    def __init__(self, path: Path | str):
        self._lock = threading.RLock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS evals (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                ts           REAL NOT NULL,
                group_openid TEXT NOT NULL DEFAULT '',
                user_openid  TEXT NOT NULL DEFAULT '',
                question     TEXT NOT NULL DEFAULT '',
                status       TEXT NOT NULL DEFAULT '',
                degraded     INTEGER NOT NULL DEFAULT 0,
                passed       INTEGER NOT NULL DEFAULT 0,
                citation_ok  INTEGER NOT NULL DEFAULT 0,
                citation_state TEXT NOT NULL DEFAULT 'none',
                issues       TEXT NOT NULL DEFAULT '[]',
                total_ms     INTEGER NOT NULL DEFAULT 0,
                reply_len    INTEGER NOT NULL DEFAULT 0,
                reply_id     TEXT NOT NULL DEFAULT '',
                source       TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_evals_ts ON evals(ts DESC);
            CREATE INDEX IF NOT EXISTS idx_evals_group ON evals(group_openid, ts DESC);

            CREATE TABLE IF NOT EXISTS faq_drafts (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                question      TEXT NOT NULL,
                answer        TEXT NOT NULL DEFAULT '',
                norm          TEXT NOT NULL UNIQUE,
                status        TEXT NOT NULL DEFAULT 'draft',
                source        TEXT NOT NULL DEFAULT '',
                cluster_count INTEGER NOT NULL DEFAULT 1,
                note          TEXT NOT NULL DEFAULT '',
                created_ts    REAL NOT NULL,
                updated_ts    REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_faq_draft_status ON faq_drafts(status, updated_ts DESC);

            CREATE TABLE IF NOT EXISTS model_calls (
                id        INTEGER PRIMARY KEY AUTOINCREMENT,
                ts        REAL NOT NULL,
                task      TEXT NOT NULL DEFAULT '',
                provider  TEXT NOT NULL DEFAULT '',
                model     TEXT NOT NULL DEFAULT '',
                ok        INTEGER NOT NULL DEFAULT 0,
                fallback  INTEGER NOT NULL DEFAULT 0,
                ms        INTEGER NOT NULL DEFAULT 0,
                error     TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_model_calls_ts ON model_calls(ts DESC);
            CREATE INDEX IF NOT EXISTS idx_model_calls_task ON model_calls(task, ts DESC);

            CREATE TABLE IF NOT EXISTS maintenance_runs (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                ts          REAL NOT NULL,
                kind        TEXT NOT NULL DEFAULT 'hourly',
                ok          INTEGER NOT NULL DEFAULT 1,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                detail      TEXT NOT NULL DEFAULT '{}'
            );
            CREATE INDEX IF NOT EXISTS idx_maint_ts ON maintenance_runs(ts DESC);
            """
        )
        self._migrate()
        self._db.commit()
        self._call_writes = 0
        self._maint_writes = 0

    def _migrate(self) -> None:
        """旧库轻量迁移：保留历史自评，补齐回答原文/语义复核/FAQ 样例与依据列。"""
        try:
            eval_cols = {row[1] for row in self._db.execute("PRAGMA table_info(evals)")}
            for col, ddl in (
                ("reply_text", "ALTER TABLE evals ADD COLUMN reply_text TEXT NOT NULL DEFAULT ''"),
                ("faq_guard", "ALTER TABLE evals ADD COLUMN faq_guard TEXT NOT NULL DEFAULT ''"),
                ("judge_status", "ALTER TABLE evals ADD COLUMN judge_status TEXT NOT NULL DEFAULT 'pending'"),
                ("judge_ok", "ALTER TABLE evals ADD COLUMN judge_ok INTEGER"),
                ("judge_issue", "ALTER TABLE evals ADD COLUMN judge_issue TEXT NOT NULL DEFAULT ''"),
                ("judge_reason", "ALTER TABLE evals ADD COLUMN judge_reason TEXT NOT NULL DEFAULT ''"),
                ("judge_backfill", "ALTER TABLE evals ADD COLUMN judge_backfill INTEGER NOT NULL DEFAULT 0"),
                ("multimodal", "ALTER TABLE evals ADD COLUMN multimodal INTEGER NOT NULL DEFAULT 0"),
            ):
                if col not in eval_cols:
                    self._db.execute(ddl)
            draft_cols = {row[1] for row in self._db.execute("PRAGMA table_info(faq_drafts)")}
            if "samples" not in draft_cols:
                self._db.execute(
                    "ALTER TABLE faq_drafts ADD COLUMN samples TEXT NOT NULL DEFAULT '[]'"
                )
            if "evidence" not in draft_cols:
                self._db.execute(
                    "ALTER TABLE faq_drafts ADD COLUMN evidence TEXT NOT NULL DEFAULT '[]'"
                )
            if "group_openid" not in draft_cols:
                self._db.execute(
                    "ALTER TABLE faq_drafts ADD COLUMN group_openid TEXT NOT NULL DEFAULT ''"
                )
        except sqlite3.Error as exc:
            log.debug("analytics migrate 失败：%s", exc)

    # -- 自评记录 -----------------------------------------------------------

    def record_eval(
        self,
        *,
        group: str,
        user: str,
        question: str,
        answer: str,
        meta: dict | None = None,
        reply_id: str = "",
        source: str = "",
    ) -> dict:
        meta = meta or {}
        result = heuristic_reflect(question, answer, meta)
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO evals(ts,group_openid,user_openid,question,status,degraded,passed,"
                    "citation_ok,citation_state,issues,total_ms,reply_len,reply_id,source,"
                    "reply_text,faq_guard,judge_status,multimodal)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        time.time(), group or "", user or "", (question or "")[:500],
                        str(meta.get("status") or ""),
                        1 if result["degraded"] else 0,
                        1 if result["passed"] else 0,
                        1 if result["citation_ok"] else 0,
                        result["citation_state"],
                        json.dumps(result["issues"], ensure_ascii=False),
                        int(meta.get("total_ms") or 0),
                        len(answer or ""),
                        reply_id or "",
                        source or str(meta.get("tools") or "")[:120],
                        (answer or "")[:4000],
                        str(meta.get("faq_guard") or "")[:20],
                        "pending",
                        1 if (meta.get("multimodal") or meta.get("images")) else 0,
                    ),
                )
                self._db.commit()
        except sqlite3.Error as exc:
            log.debug("eval record 失败：%s", exc)
        return result

    # -- 模型调用观测 -----------------------------------------------------------

    def record_model_call(
        self, *, task: str = "chat", provider: str = "", model: str = "",
        ok: bool = False, ms: int = 0, fallback: bool = False, error: str = "",
    ) -> bool:
        """记录一次 llm.chat 最终结果（成功/降级/失败 + 耗时 + 任务名）。"""
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO model_calls(ts,task,provider,model,ok,fallback,ms,error)"
                    " VALUES(?,?,?,?,?,?,?,?)",
                    (
                        time.time(), str(task or "chat")[:32], str(provider or "")[:80],
                        str(model or "")[:120], 1 if ok else 0, 1 if fallback else 0,
                        max(0, int(ms or 0)) % 1000000000, str(error or "")[:200],
                    ),
                )
                self._call_writes += 1
                if self._call_writes % 64 == 0:
                    self._db.execute(
                        "DELETE FROM model_calls WHERE ts < ?", (time.time() - 30 * 86400,)
                    )
                    count = self._db.execute("SELECT COUNT(*) FROM model_calls").fetchone()[0]
                    if count > 20000:
                        self._db.execute(
                            "DELETE FROM model_calls WHERE id IN ("
                            " SELECT id FROM model_calls ORDER BY id ASC LIMIT ?)",
                            (count - 20000,),
                        )
                self._db.commit()
            return True
        except sqlite3.Error as exc:
            log.debug("model_calls 记录失败：%s", exc)
            return False

    def model_call_stats(self, hours: int = 24) -> dict:
        """按任务聚合最近 N 小时的模型调用：次数、成功率、降级率、失败数、平均耗时。"""
        hours = max(1, min(24 * 30, int(hours or 24)))
        since = time.time() - hours * 3600
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT task,COUNT(*),SUM(ok),SUM(fallback),AVG(ms),MAX(ts)"
                    " FROM model_calls WHERE ts>=? GROUP BY task ORDER BY COUNT(*) DESC",
                    (since,),
                ).fetchall()
        except sqlite3.Error:
            return {"hours": hours, "since": since, "tasks": [], "total": 0}
        tasks = []
        total = 0
        for task, count, ok_count, fallback_count, avg_ms, last_ts in rows:
            count = int(count or 0)
            ok_count = int(ok_count or 0)
            total += count
            tasks.append(
                {
                    "task": task or "chat",
                    "count": count,
                    "ok": ok_count,
                    "failed": count - ok_count,
                    "fallback": int(fallback_count or 0),
                    "ok_rate": round(ok_count / count, 3) if count else 0.0,
                    "avg_ms": int(avg_ms or 0),
                    "last_ts": float(last_ts or 0),
                }
            )
        return {"hours": hours, "since": since, "tasks": tasks, "total": total}

    def record_maintenance(
        self, kind: str, ok: bool = True, duration_ms: int = 0, detail: dict | None = None,
    ) -> bool:
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO maintenance_runs(ts,kind,ok,duration_ms,detail) VALUES(?,?,?,?,?)",
                    (
                        time.time(), str(kind or "hourly")[:32], 1 if ok else 0,
                        max(0, int(duration_ms or 0)) % 1000000000,
                        json.dumps(detail or {}, ensure_ascii=False)[:2000],
                    ),
                )
                self._maint_writes += 1
                if self._maint_writes % 16 == 0:
                    self._db.execute(
                        "DELETE FROM maintenance_runs WHERE ts < ?", (time.time() - 30 * 86400,)
                    )
                    count = self._db.execute("SELECT COUNT(*) FROM maintenance_runs").fetchone()[0]
                    if count > 1000:
                        self._db.execute(
                            "DELETE FROM maintenance_runs WHERE id IN ("
                            " SELECT id FROM maintenance_runs ORDER BY id ASC LIMIT ?)",
                            (count - 1000,),
                        )
                self._db.commit()
            return True
        except sqlite3.Error as exc:
            log.debug("maintenance_runs 记录失败：%s", exc)
            return False

    def background_calls_today(self) -> int:
        """今天后台任务已消耗的模型调用次数（会话整理/话题总结/冲突判断/语义复核）。"""
        start = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT COUNT(*) FROM model_calls WHERE ts>=? AND task IN ('summarize','consolidate','conflict','judge')",
                    (start,),
                ).fetchone()
            return int(row[0] or 0) if row else 0
        except sqlite3.Error:
            return 0

    def maintenance_history(self, days: int = 7, limit: int = 50) -> list[dict]:
        since = time.time() - max(1, int(days)) * 86400
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT ts,kind,ok,duration_ms,detail FROM maintenance_runs"
                    " WHERE ts>=? ORDER BY id DESC LIMIT ?",
                    (since, max(1, min(200, int(limit)))),
                ).fetchall()
        except sqlite3.Error:
            return []
        out = []
        for ts, kind, ok, duration_ms, detail in rows:
            try:
                parsed = json.loads(detail or "{}")
            except ValueError:
                parsed = {}
            out.append(
                {
                    "ts": float(ts or 0), "kind": kind or "hourly",
                    "ok": bool(ok), "duration_ms": int(duration_ms or 0),
                    "detail": parsed if isinstance(parsed, dict) else {},
                }
            )
        return out

    def maintenance_status(self, limit: int = 20) -> list[dict]:
        """每类后台任务返回最近一次运行状态（按最近运行时间倒序）。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT ts,kind,ok,duration_ms,detail FROM maintenance_runs"
                    " ORDER BY id DESC LIMIT 300"
                ).fetchall()
        except sqlite3.Error:
            return []
        seen = set()
        out = []
        for ts, kind, ok, duration_ms, detail in rows:
            kind = kind or "hourly"
            if kind in seen:
                continue
            seen.add(kind)
            try:
                parsed = json.loads(detail or "{}")
            except ValueError:
                parsed = {}
            out.append(
                {
                    "ts": float(ts or 0), "kind": kind, "ok": bool(ok),
                    "duration_ms": int(duration_ms or 0),
                    "detail": parsed if isinstance(parsed, dict) else {},
                }
            )
            if len(out) >= max(1, min(30, int(limit))):
                break
        return out

    @staticmethod
    def _eval_row(r) -> dict:
        return {
            "id": int(r[0]), "ts": float(r[1]), "group": r[2], "user": r[3],
            "question": r[4], "status": r[5], "degraded": bool(r[6]),
            "passed": bool(r[7]), "citation_ok": bool(r[8]),
            "citation_state": r[9], "issues": json.loads(r[10] or "[]"),
            "total_ms": int(r[11]), "reply_len": int(r[12]),
            "reply_id": r[13], "source": r[14], "answer": r[15] or "",
            "faq_guard": r[16] or "", "judge_status": r[17] or "",
            "judge_ok": None if r[18] is None else bool(r[18]),
            "judge_issue": r[19] or "", "judge_reason": r[20] or "",
            "multimodal": bool(r[21]) if len(r) > 21 else False,
        }

    def recent_evals(
        self, limit: int = 50, *, failed_only: bool = False,
        group: str = "", days: int = 0,
    ) -> list[dict]:
        sql = (
            "SELECT id,ts,group_openid,user_openid,question,status,degraded,passed,citation_ok,"
            "citation_state,issues,total_ms,reply_len,reply_id,source,reply_text,faq_guard,"
            "judge_status,judge_ok,judge_issue,judge_reason,multimodal FROM evals"
        )
        clauses, args = [], []
        if failed_only:
            clauses.append("passed=0")
        if group:
            clauses.append("group_openid=?")
            args.append(group)
        if days and int(days) > 0:
            clauses.append("ts>=?")
            args.append(time.time() - int(days) * 86400)
        if clauses:
            sql += " WHERE " + " AND ".join(clauses)
        sql += " ORDER BY ts DESC LIMIT ?"
        args.append(max(1, min(500, limit)))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [self._eval_row(r) for r in rows]

    def get_eval(self, eval_id: int) -> dict | None:
        try:
            with self._lock:
                r = self._db.execute(
                    "SELECT id,ts,group_openid,user_openid,question,status,degraded,passed,"
                    "citation_ok,citation_state,issues,total_ms,reply_len,reply_id,source,"
                    "reply_text,faq_guard,judge_status,judge_ok,judge_issue,judge_reason,multimodal"
                    " FROM evals WHERE id=?",
                    (int(eval_id),),
                ).fetchone()
        except sqlite3.Error:
            return None
        return self._eval_row(r) if r else None

    def pending_judges(self, limit: int = 3) -> list[dict]:
        """等待语义复核的近期回答（最新优先；只抽模型/直答类，不判空问题）。"""
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT id,ts,group_openid,user_openid,question,status,degraded,passed,"
                    "citation_ok,citation_state,issues,total_ms,reply_len,reply_id,source,"
                    "reply_text,faq_guard,judge_status,judge_ok,judge_issue,judge_reason,multimodal"
                    " FROM evals WHERE judge_status='pending' AND status NOT IN ('empty','blocked')"
                    " AND ts>=? ORDER BY CASE WHEN faq_guard='fallback' THEN 4"
                    " WHEN multimodal=1 THEN 3 WHEN degraded=1 THEN 2"
                    " WHEN reply_len<80 THEN 1 ELSE 0 END DESC, ts ASC LIMIT ?",
                    (time.time() - 86400, max(1, min(50, limit))),
                ).fetchall()
        except sqlite3.Error:
            return []
        return [self._eval_row(r) for r in rows]

    def record_judge(
        self, eval_id: int, ok: bool | None, issues: list[str] | None = None,
        reason: str = "", status: str = "done", backfill: bool = False,
    ) -> bool:
        try:
            with self._lock:
                cur = self._db.execute(
                    "UPDATE evals SET judge_status=?, judge_ok=?, judge_issue=?, judge_reason=?,"
                    " judge_backfill=? WHERE id=?",
                    (
                        status,
                        None if ok is None else (1 if ok else 0),
                        json.dumps(list(issues or []), ensure_ascii=False)[:600],
                        str(reason or "")[:300],
                        1 if backfill else 0,
                        int(eval_id),
                    ),
                )
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def dashboard(self, days: int = 7, group: str = "") -> dict:
        since = time.time() - max(1, int(days)) * 86400
        where = " WHERE ts >= ?"
        args: list = [since]
        if group:
            where += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                rows = self._db.execute(
                    "SELECT ts,status,degraded,passed,citation_ok,citation_state,total_ms,issues,"
                    "judge_status,judge_ok,judge_backfill FROM evals"
                    + where + " ORDER BY ts",
                    args,
                ).fetchall()
        except sqlite3.Error:
            rows = []
        total = len(rows)
        if not total:
            return {
                "days": days, "total": 0, "model_rate": None, "degrade_rate": None,
                "selfcheck_pass_rate": None, "rule_pass_rate": None,
                "judge_total": 0, "judge_rate": None, "judge_pass_rate": None,
                "judge_issue_rate": None, "judge_live_total": 0,
                "judge_live_pass_rate": None, "judge_live_issue_rate": None,
                "judge_live_last_ts": 0,
                "citation_accuracy": None, "hedge_rate": None,
                "faq_guard_fallback": 0, "faq_guard_fallback_rate": None,
                "avg_ms": 0, "p95_ms": 0, "statuses": {}, "issues": {}, "daily": [],
            }
        statuses: dict[str, int] = {}
        issues_count: dict[str, int] = {}
        daily: dict[str, dict] = {}
        degraded = passed = cited = hes = 0
        judged = judged_ok = judged_fail = 0
        live_judged = live_ok = live_fail = 0
        live_last_ts = 0.0
        latencies: list[int] = []
        for (ts, status, deg, ok, cok, cstate, total_ms, issues_raw,
             jstatus, jok, jbackfill) in rows:
            if jstatus == "done" and jok is not None:
                judged += 1
                if jok:
                    judged_ok += 1
                else:
                    judged_fail += 1
                if not int(jbackfill or 0):
                    live_judged += 1
                    live_last_ts = max(live_last_ts, float(ts or 0))
                    if jok:
                        live_ok += 1
                    else:
                        live_fail += 1
            statuses[status or "-"] = statuses.get(status or "-", 0) + 1
            degraded += int(deg or 0)
            passed += int(ok or 0)
            cited += 1 if cok else 0
            try:
                issues = json.loads(issues_raw or "[]")
            except ValueError:
                issues = []
            if "hedged" in issues:
                hes += 1
            for issue in issues:
                issues_count[issue] = issues_count.get(issue, 0) + 1
            latencies.append(int(total_ms or 0))
            day = time.strftime("%m-%d", time.localtime(ts))
            bucket = daily.setdefault(day, {"day": day, "total": 0, "degraded": 0, "passed": 0})
            bucket["total"] += 1
            bucket["degraded"] += int(deg or 0)
            bucket["passed"] += int(ok or 0)
        latencies.sort()
        p95 = latencies[min(len(latencies) - 1, int(len(latencies) * 0.95))] if latencies else 0
        model_count = sum(statuses.get(s, 0) for s in _MODEL_STATUSES)
        pass_rate = round(passed / total, 3)
        return {
            "days": days,
            "total": total,
            "model_rate": round(model_count / total, 3),
            "degrade_rate": round(degraded / total, 3),
            "selfcheck_pass_rate": pass_rate,
            "rule_pass_rate": pass_rate,
            "judge_total": judged,
            "judge_rate": round(judged / total, 3),
            "judge_pass_rate": round(judged_ok / judged, 3) if judged else None,
            "judge_issue_rate": round(judged_fail / judged, 3) if judged else None,
            "judge_live_total": live_judged,
            "judge_live_pass_rate": round(live_ok / live_judged, 3) if live_judged else None,
            "judge_live_issue_rate": round(live_fail / live_judged, 3) if live_judged else None,
            "judge_live_last_ts": live_last_ts,
            "citation_accuracy": round(cited / total, 3),
            "hedge_rate": round(hes / total, 3),
            "faq_guard_fallback": int(issues_count.get("faq_guard_fallback", 0)),
            "faq_guard_fallback_rate": round(
                issues_count.get("faq_guard_fallback", 0) / total, 3
            ),
            "avg_ms": int(sum(latencies) / total),
            "p95_ms": int(p95),
            "statuses": statuses,
            "issues": dict(sorted(issues_count.items(), key=lambda x: x[1], reverse=True)),
            "daily": [daily[k] for k in sorted(daily)],
        }

    # -- FAQ 草稿 -----------------------------------------------------------

    def add_faq_draft(
        self, question: str, answer: str = "", *, source: str = "miss",
        cluster_count: int = 1, note: str = "", samples: list[str] | None = None,
        evidence: list[dict] | None = None, group: str = "",
    ) -> dict | None:
        question = (question or "").strip()[:300]
        if not question:
            return None
        norm = _norm(question)
        now = time.time()
        samples_json = json.dumps(list(samples or [])[:12], ensure_ascii=False)
        evidence_json = json.dumps(list(evidence or [])[:8], ensure_ascii=False)
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT id,question,answer,status,source,cluster_count,note,created_ts,updated_ts"
                    " FROM faq_drafts WHERE norm=?",
                    (norm,),
                ).fetchone()
                if row:
                    draft_id = int(row[0])
                    if row[3] == "deleted" or answer.strip() and not row[2].strip():
                        self._db.execute(
                            "UPDATE faq_drafts SET answer=?, status=CASE WHEN status='deleted' THEN 'draft' ELSE status END,"
                            " samples=?, evidence=?, updated_ts=? WHERE id=?",
                            (
                                (answer.strip()[:4000] or row[2]),
                                samples_json or "[]", evidence_json or "[]", now, draft_id,
                            ),
                        )
                    else:
                        self._db.execute(
                            "UPDATE faq_drafts SET samples=?, evidence=?, updated_ts=? WHERE id=?",
                            (samples_json or "[]", evidence_json or "[]", now, draft_id),
                        )
                    self._db.commit()
                else:
                    cur = self._db.execute(
                        "INSERT INTO faq_drafts(question,answer,norm,status,source,cluster_count,"
                        "note,created_ts,updated_ts,samples,evidence,group_openid)"
                        " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        (
                            question, (answer or "").strip()[:4000], norm,
                            "draft", source[:40], max(1, int(cluster_count)),
                            note[:300], now, now, samples_json, evidence_json, group or "",
                        ),
                    )
                    draft_id = int(cur.lastrowid or 0)
                    self._db.commit()
            return self.get_faq_draft(draft_id)
        except sqlite3.Error as exc:
            log.warning("FAQ 草稿写入失败：%s", exc)
            return None

    @staticmethod
    def _draft_row(r) -> dict:
        return {
            "id": int(r[0]), "question": r[1], "answer": r[2], "status": r[3],
            "source": r[4], "cluster_count": int(r[5]), "note": r[6],
            "created_ts": float(r[7]), "updated_ts": float(r[8]),
            "samples": json.loads(r[9] or "[]"), "evidence": json.loads(r[10] or "[]"),
            "group": (r[11] or "") if len(r) > 11 else "",
        }

    def get_faq_draft(self, draft_id: int) -> dict | None:
        try:
            with self._lock:
                r = self._db.execute(
                    "SELECT id,question,answer,status,source,cluster_count,note,created_ts,"
                    "updated_ts,samples,evidence,group_openid FROM faq_drafts WHERE id=?",
                    (int(draft_id),),
                ).fetchone()
        except sqlite3.Error:
            return None
        return self._draft_row(r) if r else None

    def list_faq_drafts(self, status: str = "", limit: int = 100) -> list[dict]:
        sql = (
            "SELECT id,question,answer,status,source,cluster_count,note,created_ts,"
            "updated_ts,samples,evidence,group_openid FROM faq_drafts"
        )
        args: list = []
        if status:
            sql += " WHERE status=?"
            args.append(status)
        else:
            sql += " WHERE status != 'deleted'"
        sql += " ORDER BY updated_ts DESC LIMIT ?"
        args.append(max(1, min(500, limit)))
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        return [self._draft_row(r) for r in rows]

    def update_faq_draft(
        self, draft_id: int, *, question: str | None = None, answer: str | None = None,
        status: str | None = None, note: str | None = None,
        samples: list[str] | None = None, evidence: list[dict] | None = None,
    ) -> bool:
        sets, args = [], []
        now = time.time()
        if question is not None:
            q = question.strip()[:300]
            if not q:
                return False
            sets += ["question=?", "norm=?"]
            args += [q, _norm(q)]
        if answer is not None:
            sets.append("answer=?")
            args.append(answer.strip()[:4000])
        if status is not None:
            if status not in ("draft", "approved", "rejected", "deleted", "draft"):
                return False
            sets.append("status=?")
            args.append(status)
        if note is not None:
            sets.append("note=?")
            args.append(note[:300])
        if samples is not None:
            sets.append("samples=?")
            args.append(json.dumps(list(samples)[:12], ensure_ascii=False))
        if evidence is not None:
            sets.append("evidence=?")
            args.append(json.dumps(list(evidence)[:8], ensure_ascii=False))
        if not sets:
            return False
        sets.append("updated_ts=?")
        args.append(now)
        args.append(int(draft_id))
        try:
            with self._lock:
                cur = self._db.execute(
                    f"UPDATE faq_drafts SET {', '.join(sets)} WHERE id=?", args
                )
                self._db.commit()
                return bool(cur.rowcount)
        except sqlite3.Error:
            return False

    def delete_faq_draft(self, draft_id: int) -> bool:
        """软删除，保留审计与恢复入口（恢复时把 status 改回 draft 即可）。"""
        return self.update_faq_draft(draft_id, status="deleted")

    # -- 聚类生成草稿 -------------------------------------------------------

    def generate_faq_drafts(self, misses, feedback=None, limit: int = 5) -> list[dict]:
        """从未命中/差评问题里挑高频问题，生成待审核 FAQ 草稿。"""
        items: list[dict] = []
        try:
            for row in misses.recent(200, order="count") if misses else []:
                if row.get("ignored"):
                    continue
                items.append(
                    {
                        "question": str(row.get("question") or ""),
                        "count": max(1, int(row.get("count") or 1)),
                        "source": "miss",
                        "group": str(row.get("group") or ""),
                    }
                )
        except Exception:
            pass
        if feedback is not None:
            try:
                for row in feedback.worst(20):
                    items.append(
                        {
                            "question": str(row.get("question") or ""),
                            "count": max(1, int(row.get("down") or 1)),
                            "source": "feedback",
                            "group": str(row.get("group") or ""),
                        }
                    )
            except Exception:
                pass
        clusters = cluster_questions(items)
        created: list[dict] = []
        for cluster in clusters[: max(1, int(limit))]:
            if cluster["count"] < 2 and len(clusters) > 1:
                continue
            draft = self.add_faq_draft(
                cluster["question"],
                "",
                source=cluster["source"],
                cluster_count=cluster["count"],
                note="自动聚类生成，请补充答案并核对文档后通过",
                samples=cluster.get("samples") or [],
                group=str(cluster.get("group") or ""),
            )
            if draft:
                created.append(draft)
        return created

    def close(self) -> None:
        with self._lock:
            self._db.close()


def cluster_questions(items: list[dict], threshold: float = 0.42) -> list[dict]:
    """把相似问题聚在一起，按总次数倒序；用于未命中缺口与差评归因。"""
    groups: list[dict] = []
    for item in items:
        question = " ".join(str(item.get("question") or "").split()).strip()
        if not question:
            continue
        tokens = _tokens(question)
        count = max(1, int(item.get("count") or 1))
        source = str(item.get("source") or "miss")
        best = None
        best_score = 0.0
        for group in groups:
            score = _jaccard(tokens, group["_tokens"])
            if _norm(question) == group["_norm"]:
                score = 1.0
            elif len(question) >= 4 and (
                question in group["question"] or group["question"] in question
            ):
                score = max(score, 0.7)
            if score > best_score:
                best, best_score = group, score
        if best and best_score >= threshold:
            best["count"] += count
            best["samples"].append(question)
            best["_tokens"] = list(dict.fromkeys(best["_tokens"] + tokens))[:40]
            if source == "feedback":
                best["source"] = "feedback"
            if not best.get("group") and item.get("group"):
                best["group"] = str(item.get("group"))
            if len(question) < len(best["question"]):
                best["question"] = question  # 取更短的问法当标题
        else:
            groups.append(
                {
                    "question": question,
                    "norm": _norm(question),
                    "count": count,
                    "source": source,
                    "group": str(item.get("group") or ""),
                    "samples": [question],
                    "_tokens": tokens,
                    "_norm": _norm(question),
                }
            )
    for group in groups:
        group.pop("_tokens", None)
        group.pop("_norm", None)
    groups.sort(key=lambda g: (g["count"], len(g["samples"])), reverse=True)
    return groups


def build_dashboard(metrics: MetricsStore, feedback=None, interactions=None, *, days: int = 7, group: str = "") -> dict:
    """评测看板：自评指标 + 群友反馈 + 未命中数（有哪个用哪个）。"""
    data = metrics.dashboard(days=days, group=group)
    if feedback is not None:
        try:
            stats = feedback.stats(group=group, days=days)
            data["feedback"] = stats
        except Exception:
            pass
    if interactions is not None:
        try:
            rows = interactions.query(limit=500, group=group, days=days) if group else interactions.query(limit=500, days=days)
            data["interactions_recent"] = len(rows)
            statuses: dict[str, int] = {}
            for row in rows:
                key = str(row.get("status") or "-")
                statuses[key] = statuses.get(key, 0) + 1
            data["interaction_statuses"] = statuses
        except Exception:
            pass
    return data