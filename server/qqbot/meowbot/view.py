"""控制台 HTTP 服务：概览 / 问答 / 自动答 / 群发 / 未命中 / 反馈 / 日志 / 设置 / 系统。

安全取舍：
  * 只读为主，只有「设置」和「群发」两个写面；
  * 不挂 Docker socket；
  * 默认绑 127.0.0.1；要给局域网看，设 QQBOT_VIEW_TOKEN；
  * token 走登录页 + HttpOnly Cookie，不放在 URL 里；
  * 所有输出做 HTML 转义；问答原文只存在 state/console.sqlite3，登录后才可见。

页面渲染在 `console.py`（HTML/CSS/JS 内联，零构建）。
"""

from __future__ import annotations

import base64
import csv
import html
import hmac
import io
import json
import logging
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, unquote, urlparse

from . import intents
from . import llm
from . import coderelease
from . import operations
from . import proactive
from .analytics import build_dashboard
from .console import (  # noqa: F401  (对外保留旧名字)
    AUTO_ACTION_LABEL,
    AUTO_REASON_LABEL,
    DELIVERY_LABEL,
    GROUP_NAMES,
    MODE_LABEL,
    STATUS_LABEL,
    _delivery,
    _group_name,
    _page,
    _ts,
    _user_tag,
    render_page,
)

log = logging.getLogger("meowbot.view")


def _model_snapshot(config, settings, engine=None) -> dict:
    out = {"configured": False, "healthy": False, "cooldown_sec": 0, "chain": [], "active": None,
           "routes": _model_routes_safe(settings)}
    try:
        chain = [
            {"provider": d.get("provider", ""), "model": d.get("model", "")}
            for d in llm.deployments(config, settings)
        ]
        out["chain"] = chain[:8]
        out["active"] = chain[0] if chain else None
        out["configured"] = bool(chain)
        if engine is not None:
            out["healthy"] = bool(engine._model_healthy())
            out["cooldown_sec"] = max(0, int(engine._model_down_until - time.monotonic()))
    except Exception:
        pass
    return out


def _model_routes_safe(settings) -> dict:
    if settings is None:
        return {}
    try:
        raw = str(settings.value("model_routes") or "").strip()
        data = json.loads(raw) if raw else {}
        if isinstance(data, dict):
            return {str(k): str(v) for k, v in data.items() if str(v).strip()}
    except Exception:
        pass
    return {}


class Status:
    def __init__(self, config, docs: int, chunks: int):
        self.started = time.time()
        self.appid = config.appid
        self.version = config.version
        self.docs = docs
        self.chunks = chunks
        self.groups = len(config.group_allowlist)
        self.notify_enabled = config.notify_enabled
        self.gateway_ready = False
        self.gateway_paused = False
        self.last_event_at: float | None = None
        self.last_event = ""
        self.last_poll_at: float | None = None
        self.last_release = ""
        self.last_notified = ""
        self.last_error = ""
        self.log_path = config.log_path
        self.config = config
        self.quote = {"hit": 0, "miss": 0, "id": 0, "idx": 0, "element": 0}
        self.miss_store = None
        self.feedback_store = None
        self.interactions = None
        self.settings = None
        self.auto = None
        self.announce = None
        self.members = None
        self.metrics = None
        self.memory = None
        self.outbox = None
        self.engine = None
        self.audit = None
        self._task_seq = 0
        self.active_tasks: dict[int, dict] = {}
        self.recent_tasks: list[dict] = []
        self._lock = threading.Lock()

    def task_start(self, kind: str, group: str = "", question: str = "") -> int:
        with self._lock:
            self._task_seq += 1
            tid = self._task_seq
            self.active_tasks[tid] = {
                "id": tid, "kind": kind, "group": group,
                "question": (question or "")[:160], "started": time.time(),
                "state": "running",
            }
            return tid

    def task_end(self, tid: int, state: str = "done", detail: str = "") -> None:
        with self._lock:
            item = self.active_tasks.pop(tid, None)
            if not item:
                return
            item["state"] = state
            item["detail"] = detail[:200]
            item["finished"] = time.time()
            item["elapsed_ms"] = int((item["finished"] - item["started"]) * 1000)
            self.recent_tasks.append(item)
            self.recent_tasks = self.recent_tasks[-30:]

    def gateway(self, ready: bool) -> None:
        with self._lock:
            self.gateway_ready = ready

    def gateway_pause(self, paused: bool) -> None:
        with self._lock:
            self.gateway_paused = bool(paused)
            if paused:
                self.gateway_ready = False

    def event(self, name: str) -> None:
        with self._lock:
            self.last_event = name
            self.last_event_at = time.time()
            if name == "ready":
                self.gateway_ready = True

    def notify_poll(self, release: str = "", error: str = "") -> None:
        with self._lock:
            self.last_poll_at = time.time()
            if release:
                self.last_release = release
            if error:
                self.last_error = error

    def notified(self, version: str) -> None:
        with self._lock:
            self.last_notified = version

    def error(self, message: str) -> None:
        with self._lock:
            self.last_error = message

    def quote_event(self, hit: bool, via: str = "") -> None:
        with self._lock:
            if hit:
                self.quote["hit"] += 1
                if via in ("id", "idx", "element"):
                    self.quote[via] += 1
            else:
                self.quote["miss"] += 1

    def snapshot(self) -> dict:
        with self._lock:
            now = time.time()
            notify_enabled = self.notify_enabled
            if self.settings is not None:
                try:
                    notify_enabled = bool(self.settings.value("notify_enabled"))
                except Exception:
                    pass
            snap = {
                "appid": self.appid,
                "version": self.version,
                "uptime_sec": int(now - self.started),
                "gateway_ready": self.gateway_ready,
                "gateway_paused": self.gateway_paused,
                "last_event": self.last_event,
                "last_event_age_sec": int(now - self.last_event_at) if self.last_event_at else None,
                "docs": self.docs,
                "chunks": self.chunks,
                "allowlist_groups": self.groups,
                "notify_enabled": notify_enabled,
                "last_release": self.last_release,
                "last_notified": self.last_notified,
                "last_poll_age_sec": int(now - self.last_poll_at) if self.last_poll_at else None,
                "last_error": self.last_error,
                "quote": dict(self.quote),
            }
        if self.interactions is not None:
            snap["today"] = self.interactions.today_stats()
        if self.miss_store is not None:
            snap["unanswered"] = self.miss_store.stats()
        if self.feedback_store is not None:
            snap["feedback"] = self.feedback_store.stats()
        if self.auto is not None:
            snap["auto"] = self.auto.stats()
        if self.announce is not None:
            snap["announce"] = self.announce.stats()
        if self.outbox is not None:
            try:
                snap["outbox"] = self.outbox.stats()
            except Exception:
                pass
        if self.memory is not None:
            try:
                snap["memory_stats"] = self.memory.stats()
            except Exception:
                pass
        engine = self.engine
        if engine is not None:
            try:
                cooldown = max(0, int((engine._model_down_until - time.monotonic())))
                chain = []
                try:
                    chain = [
                        {"provider": d.get("provider", ""), "model": d.get("model", "")}
                        for d in llm.deployments(self.config, self.settings)
                    ]
                except Exception:
                    chain = []
                snap["model"] = {
                    "configured": bool(engine._model_configured()),
                    "healthy": bool(engine._model_healthy()),
                    "cooldown_sec": cooldown,
                    "active": chain[0] if chain else None,
                    "chain": chain[:8],
                    "routes": _model_routes_safe(self.settings),
                }
            except Exception:
                pass
        with self._lock:
            snap["tasks"] = {
                "active": list(self.active_tasks.values()),
                "recent": list(self.recent_tasks[-20:]),
            }
        return snap


def make_handler(config, status: Status):
    class Handler(BaseHTTPRequestHandler):
        server_version = "MeowView/3"

        def log_message(self, fmt, *args):
            log.debug(fmt, *args)

        def _cookie_token(self) -> str:
            for part in self.headers.get("Cookie", "").split(";"):
                if "=" not in part:
                    continue
                key, value = part.strip().split("=", 1)
                if key == "meow_view":
                    return unquote(value)
            return ""

        def _authorized(self) -> bool:
            if not config.view_token:
                return True
            supplied = self.headers.get("X-Meow-Token", "").strip() or self._cookie_token()
            return hmac.compare_digest(str(supplied), str(config.view_token))

        def _login_page(self, error: str = "") -> str:
            err = f'<p class="err">{html.escape(error)}</p>' if error else ""
            return f"""<!doctype html><meta charset="utf-8"><title>MeowBot 登录</title>
<style>
body{{font:14px/1.6 -apple-system,Segoe UI,Roboto,sans-serif;background:#0b0f14;color:#e6edf3;display:flex;min-height:100vh;align-items:center;justify-content:center;margin:0}}
form{{background:#131a22;border:1px solid #212b37;border-radius:14px;padding:26px;width:330px;box-shadow:0 20px 60px rgba(0,0,0,.4)}}
h1{{font-size:18px;margin:0 0 6px}} p{{color:#7d8fa3;margin:0 0 16px;font-size:13px}}
input{{width:100%;box-sizing:border-box;background:#0a1017;border:1px solid #2c3846;border-radius:9px;color:#e6edf3;padding:10px}}
input:focus{{outline:none;border-color:#2dd4bf;box-shadow:0 0 0 3px rgba(45,212,191,.12)}}
button{{margin-top:12px;width:100%;padding:10px;border:0;border-radius:9px;background:#2dd4bf;color:#04211d;font-weight:700;cursor:pointer}}
.err{{color:#ff9f9f}}
details{{margin-top:14px;color:#7d8fa3;font-size:12px}}
code{{background:#0a1017;border:1px solid #212b37;border-radius:4px;padding:1px 4px;color:#aebbc9}}
</style>
<form method="post" action="/login">
<h1>MeowBot 控制台</h1><p>输入 QQBOT_VIEW_TOKEN 后进入</p>{err}
<input type="password" name="token" autofocus autocomplete="current-password" placeholder="View Token">
<button type="submit">进入</button>
<details><summary>token 在哪？</summary><p>服务器部署目录 <code>.env</code> 的 <code>QQBOT_VIEW_TOKEN</code>；任意目录执行 <code>docker exec meow-qqbot printenv QQBOT_VIEW_TOKEN</code> 即可查看。</p></details>
</form>"""

        def _redirect(self, location: str, cookie: str = ""):
            self.send_response(303)
            self.send_header("Location", location)
            if cookie:
                self.send_header("Set-Cookie", cookie)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def _send(self, code: int, body: str, ctype: str = "text/html; charset=utf-8"):
            data = body.encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)

        def _send_bytes(self, code: int, data: bytes, ctype: str):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "private, max-age=3600")
            self.end_headers()
            self.wfile.write(data)

        def _json(self, code: int, data):
            self._send(code, json.dumps(data, ensure_ascii=False), "application/json; charset=utf-8")

        def do_GET(self):
            parsed = urlparse(self.path)
            query = parse_qs(parsed.query)
            if parsed.path == "/healthz":
                self._send(200, "ok", "text/plain; charset=utf-8")
                return
            if parsed.path == "/login":
                if self._authorized():
                    self._redirect("/")
                else:
                    self._send(200, self._login_page())
                return
            if not self._authorized():
                self._send(401, self._login_page("需要先登录"))
                return
            if parsed.path == "/api/status":
                self._json(200, status.snapshot())
            elif parsed.path == "/api/export/interactions":
                if status.interactions is None:
                    self._json(503, {"error": "问答流水未启用"})
                    return
                try:
                    days = int(query.get("days", ["0"])[0] or 0)
                except ValueError:
                    days = 0
                since = time.time() - days * 86400 if days else 0.0
                has_image = query.get("has_image", [""])[0] == "1"
                reply_ids = None
                if query.get("has_feedback", [""])[0] == "1":
                    reply_ids = (
                        status.feedback_store.voted_reply_ids() if status.feedback_store else []
                    )
                rows = status.interactions.export_rows(
                    limit=5000,
                    q=(query.get("q", [""])[0] or "").strip(),
                    group=(query.get("group", [""])[0] or "").strip(),
                    status=(query.get("status", [""])[0] or "").strip(),
                    since=since,
                    has_image=has_image,
                    reply_ids=reply_ids,
                )
                buf = io.StringIO()
                writer = csv.writer(buf)
                writer.writerow(["时间", "群", "问题", "状态", "回答", "命中文档", "检索分", "耗时ms", "投递", "reply_id"])
                for row in rows:
                    writer.writerow([
                        _ts(row.get("ts") or 0),
                        _group_name(row.get("group") or ""),
                        (row.get("question") or "").replace("\n", " "),
                        row.get("status") or "",
                        (row.get("answer") or "").replace("\r", ""),
                        row.get("top") or "",
                        row.get("top_score") or "",
                        row.get("total_ms") or 0,
                        row.get("delivery") or "",
                        row.get("reply_id") or "",
                    ])
                body = ("\ufeff" + buf.getvalue()).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/csv; charset=utf-8")
                self.send_header(
                    "Content-Disposition",
                    f"attachment; filename=meowbot-qa-{time.strftime('%Y%m%d-%H%M')}.csv",
                )
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif parsed.path == "/api/interactions":
                if status.interactions is None:
                    self._json(200, [] if not query.get("with_total") else {"items": [], "total": 0})
                    return
                try:
                    limit = int(query.get("limit", ["100"])[0] or 100)
                    offset = int(query.get("offset", ["0"])[0] or 0)
                    days = int(query.get("days", ["0"])[0] or 0)
                except ValueError:
                    limit, offset, days = 100, 0, 0
                since = time.time() - days * 86400 if days else 0.0
                try:
                    if query.get("since", [""])[0]:
                        since = float(query["since"][0])
                    until = float(query.get("until", ["0"])[0] or 0)
                except ValueError:
                    until = 0.0
                common = dict(
                    q=(query.get("q", [""])[0] or "").strip(),
                    group=(query.get("group", [""])[0] or "").strip(),
                    status=(query.get("status", [""])[0] or "").strip(),
                    since=since,
                    until=until,
                    has_image=query.get("has_image", [""])[0] == "1",
                )
                reply_ids = None
                if query.get("has_feedback", [""])[0] == "1":
                    reply_ids = (
                        status.feedback_store.voted_reply_ids() if status.feedback_store else []
                    )
                sort = (query.get("sort", ["time"])[0] or "time").strip()
                items = status.interactions.query(
                    limit=limit, offset=offset, sort=sort, reply_ids=reply_ids, **common
                )
                if query.get("with_total", [""])[0] == "1":
                    total = status.interactions.count(reply_ids=reply_ids, **common)
                    self._json(200, {"items": items, "total": total})
                else:
                    self._json(200, items)
            elif parsed.path == "/api/overview":
                data = {"status": status.snapshot()}
                if status.interactions is not None:
                    day = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
                    today = status.interactions.today_stats()
                    data.update(
                        {
                            "today": today,
                            "p95_ms": status.interactions.percentile(day, 95),
                            "trend": status.interactions.trend(24),
                            "trend_days": status.interactions.trend_days(7),
                            "groups": status.interactions.groups(time.time() - 30 * 86400),
                        }
                    )
                self._json(200, data)
            elif parsed.path == "/api/analytics":
                try:
                    days = int(query.get("days", ["7"])[0] or 7)
                except ValueError:
                    days = 7
                group = (query.get("group", [""])[0] or "").strip()
                metrics = getattr(status, "metrics", None)
                memory = getattr(status, "memory", None)
                data = (
                    build_dashboard(
                        metrics,
                        status.feedback_store,
                        status.interactions,
                        days=max(1, min(90, days)),
                        group=group,
                    )
                    if metrics is not None
                    else {}
                )
                data["health"] = operations.health_snapshot(
                    status, outbox=getattr(status, "outbox", None), metrics=metrics, memory=memory
                )
                data["memory"] = (
                    memory.list_memories(group, limit=80, include_expired=True)
                    if memory is not None
                    else []
                )
                data["memory_stats"] = memory.stats(group) if memory is not None else {}
                data["shared_memories"] = (
                    memory.list_shared_memories(limit=100) if memory is not None else []
                )
                data["user_stats"] = (
                    memory.list_user_stats(group, limit=50) if memory is not None else []
                )
                data["memory_candidates"] = (
                    memory.list_candidates(group, "pending", limit=50)
                    if memory is not None
                    else []
                )
                faq_health_path = Path(getattr(status.config, "state_dir", ".")) / "faq_health.json"
                try:
                    data["faq_health"] = (
                        json.loads(faq_health_path.read_text(encoding="utf-8"))
                        if faq_health_path.exists()
                        else {}
                    )
                except Exception:
                    data["faq_health"] = {}
                data["faq_drafts"] = (
                    metrics.list_faq_drafts("", limit=80)
                    if metrics is not None
                    else []
                )
                data["evals"] = (
                    metrics.recent_evals(
                        limit=50, group=group, days=max(1, min(90, days))
                    )
                    if metrics is not None
                    else []
                )
                data["outbox"] = (
                    status.outbox.recent(limit=50) if getattr(status, "outbox", None) else []
                )
                audit = getattr(status, "audit", None)
                data["audit"] = audit.recent(limit=50) if audit is not None else []
                self._json(200, data)
            elif parsed.path == "/api/memory":
                memory = getattr(status, "memory", None)
                if memory is None:
                    self._json(200, {"items": [], "stats": {}})
                    return
                group = (query.get("group", [""])[0] or "").strip()
                self._json(
                    200,
                    {
                        "items": memory.list_memories(
                            group, limit=200, include_expired=True, include_superseded=True
                        ),
                        "stats": memory.stats(group),
                        "shared": memory.list_shared_memories(limit=100),
                        "users": memory.list_user_stats(group, limit=50),
                        "candidates": memory.list_candidates(group, "pending", limit=50),
                    },
                )
            elif parsed.path == "/api/faq-drafts":
                metrics = getattr(status, "metrics", None)
                if metrics is None:
                    self._json(200, {"items": []})
                    return
                state = (query.get("status", ["draft"])[0] or "draft").strip()
                items = metrics.list_faq_drafts(state, limit=100)
                if query.get("with_docs", [""])[0] == "1":
                    for item in items:
                        item["suggested_docs"] = operations.suggest_docs(
                            getattr(status, "engine", None), item.get("question") or ""
                        )
                self._json(200, {"items": items})
            elif parsed.path == "/api/faq-draft":
                metrics = getattr(status, "metrics", None)
                try:
                    draft_id = int(query.get("id", ["0"])[0] or 0)
                except ValueError:
                    draft_id = 0
                item = metrics.get_faq_draft(draft_id) if metrics is not None else None
                if item is None:
                    self._json(404, {"error": "not found"})
                else:
                    item["suggested_docs"] = operations.suggest_docs(
                        getattr(status, "engine", None), item.get("question") or ""
                    )
                    self._json(200, item)
            elif parsed.path == "/api/memory-item":
                memory = getattr(status, "memory", None)
                try:
                    mem_id = int(query.get("id", ["0"])[0] or 0)
                except ValueError:
                    mem_id = 0
                item = memory.get_memory(mem_id) if memory is not None else None
                if item is None:
                    self._json(404, {"error": "not found"})
                else:
                    self._json(200, item)
            elif parsed.path == "/api/eval":
                metrics = getattr(status, "metrics", None)
                try:
                    eval_id = int(query.get("id", ["0"])[0] or 0)
                except ValueError:
                    eval_id = 0
                item = metrics.get_eval(eval_id) if metrics is not None else None
                if item is None:
                    self._json(404, {"error": "not found"})
                else:
                    self._json(200, item)
            elif parsed.path == "/api/outbox":
                outbox = getattr(status, "outbox", None)
                if outbox is None:
                    self._json(200, {"items": [], "stats": {}})
                    return
                self._json(
                    200,
                    {
                        "items": outbox.recent(limit=100),
                        "stats": outbox.stats(),
                    },
                )
            elif parsed.path == "/api/audit":
                audit = getattr(status, "audit", None)
                self._json(200, {"items": audit.recent(limit=100) if audit else []})
            elif parsed.path == "/api/search":
                q = (query.get("q", [""])[0] or "").strip()
                out = {"q": q, "interactions": [], "misses": [], "faq": [], "logs": []}
                if len(q) >= 1:
                    if status.interactions is not None:
                        out["interactions"] = [
                            {
                                "id": row["id"],
                                "ts": row["ts"],
                                "group": row["group_openid"],
                                "question": row["question"],
                                "status": row["status"],
                            }
                            for row in status.interactions.query(q=q, limit=5)
                        ]
                    if status.miss_store is not None:
                        out["misses"] = status.miss_store.search(q, limit=5)
                    faq_obj = getattr(status, "faq", None)
                    if faq_obj is not None:
                        out["faq"] = faq_obj.search(q, limit=5)
                    try:
                        rows = _tail(status.log_path.with_suffix(".log"), 800)
                        needle = q.lower()
                        out["logs"] = [
                            {"line": row[:300]} for row in rows if needle in row.lower()
                        ][-5:]
                    except OSError:
                        pass
                self._json(200, out)
            elif parsed.path == "/api/misses":
                if status.miss_store is None:
                    self._json(200, [])
                    return
                try:
                    limit = int(query.get("limit", ["50"])[0] or 50)
                except ValueError:
                    limit = 50
                items = status.miss_store.recent(
                    limit,
                    order=(query.get("order", ["recent"])[0] or "recent"),
                    include_ignored=query.get("ignored", [""])[0] == "1",
                )
                self._json(200, {"items": items, "stats": status.miss_store.stats()})
            elif parsed.path.startswith("/api/miss/"):
                # 未命中草稿详情：先看现场，再决定是否提到 GitHub
                if status.miss_store is None:
                    self._json(404, {"error": "未命中库未启用"})
                    return
                norm = unquote(parsed.path.rsplit("/", 1)[1])
                status.miss_store.ensure_draft(norm)
                item = status.miss_store.get(norm)
                if not item:
                    self._json(404, {"error": "not found"})
                    return
                item["group_name"] = _group_name(item.get("group") or "")
                item["ts_text"] = _ts(item.get("last_ts") or 0)
                member = (
                    status.members.get(item["group"], item["user"])
                    if status.members is not None and item.get("user")
                    else None
                )
                item["user_tail"] = (
                    f'{member["alias"]}（{item["user"][-6:]}）'
                    if member and member.get("alias")
                    else (item.get("user") or "")[-6:]
                )
                self._json(200, item)
            elif parsed.path == "/api/feedback":
                if status.feedback_store is None:
                    self._json(200, {"items": [], "stats": {}, "reasons": []})
                    return
                self._json(
                    200,
                    {
                        "items": status.feedback_store.recent(
                            int(query.get("limit", ["100"])[0] or 100)
                        ),
                        "stats": status.feedback_store.stats(),
                        "reasons": status.feedback_store.reasons(10),
                        "worst": status.feedback_store.worst(8),
                    },
                )
            elif parsed.path == "/api/auto":
                if status.auto is None:
                    self._json(200, {"items": [], "total": 0, "funnel": {}})
                    return
                try:
                    limit = int(query.get("limit", ["80"])[0] or 80)
                    offset = int(query.get("offset", ["0"])[0] or 0)
                    days = int(query.get("days", ["0"])[0] or 0)
                except ValueError:
                    limit, offset, days = 80, 0, 0
                since = time.time() - days * 86400 if days else time.time() - 7 * 86400
                group = (query.get("group", [""])[0] or "").strip()
                action = (query.get("action", [""])[0] or "").strip()
                q = (query.get("q", [""])[0] or "").strip()
                items = status.auto.decisions.query(
                    limit=limit, offset=offset, group=group, action=action, q=q
                )
                self._json(
                    200,
                    {
                        "items": items,
                        "total": status.auto.decisions.count(group=group, action=action, q=q),
                        "funnel": status.auto.decisions.funnel(group=group, since=since),
                        "stats": status.auto.stats(),
                    },
                )
            elif parsed.path.startswith("/api/auto/"):
                try:
                    aid = int(parsed.path.rsplit("/", 1)[1])
                except ValueError:
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                item = (
                    status.auto.decisions.get(aid) if status.auto is not None else None
                )
                if not item:
                    self._json(404, {"error": "not found"})
                    return
                label, tone = AUTO_ACTION_LABEL.get(item["action"], (item["action"], "muted"))
                item["action_label"] = label
                item["tone"] = tone
                item["reason_label"] = AUTO_REASON_LABEL.get(
                    item["reason"], item["reason"] or "-"
                )
                item["group_name"] = _group_name(item["group"])
                item["ts_text"] = _ts(item["ts"])
                item["user_tail"] = _user_tag(item["user"])
                member = (
                    status.members.get(item["group"], item["user"])
                    if status.members is not None
                    else None
                )
                item["alias"] = (member or {}).get("alias") or ""
                if item["alias"]:
                    item["user_tail"] = f'{item["alias"]}（{item["user_tail"]}）'
                item["delivery_label"] = _delivery(item.get("delivery") or "")
                card = item.get("card_path") or ""
                item["card_url"] = (
                    "/card/" + quote(Path(card).name) if card else ""
                )
                self._json(200, item)
            elif parsed.path == "/api/announce":
                data = {
                    "history": status.announce.recent(100) if status.announce else [],
                    "stats": status.announce.stats() if status.announce else {},
                }
                self._json(200, data)
            elif parsed.path == "/api/members":
                group = (query.get("group", [""])[0] or "").strip()
                items = status.members.list(group, limit=2000) if status.members else []
                self._json(
                    200,
                    {
                        "group": group,
                        "members": [
                            {**item, "tail": (item["member"] or "")[-6:]}
                            for item in items
                        ],
                        "count": len(items),
                    },
                )
            elif parsed.path == "/api/settings":
                group = (query.get("group", [""])[0] or "").strip()
                data = {
                    "schema": status.settings.schema_json() if status.settings else [],
                    "global": status.settings.effective() if status.settings else {},
                    "groups": [],
                }
                if status.auto is not None:
                    data["groups"] = [
                        {**item, "name": _group_name(item["group"])}
                        for item in status.auto.group_modes()
                    ]
                elif status.settings is not None:
                    data["groups"] = [
                        {**item, "name": _group_name(item["group"])}
                        for item in status.settings.groups()
                    ]
                # 只在问答里出现过的群也要能选，避免手填 openid
                seen = {row["group"] for row in data["groups"]}
                if status.interactions is not None:
                    for row in status.interactions.groups(limit=200):
                        if row["group"] in seen:
                            continue
                        seen.add(row["group"])
                        data["groups"].append(
                            {
                                "group": row["group"],
                                "name": _group_name(row["group"]),
                                "owner": "",
                                "mode": "-",
                                "overrides": 0,
                                "whitelisted": None,
                                "effective": "off",
                                "today_sent": 0,
                                "messages": row["count"],
                            }
                        )
                if status.settings is not None and group:
                    data["group"] = status.settings.effective(group)
                    data["override"] = status.settings.overrides(group)
                    data["owner"] = status.settings.owner(group)
                    raw_wl = str(status.settings.value("auto_groups") or "")
                    allowed = {
                        item.strip()
                        for item in raw_wl.replace("，", ",").split(",")
                        if item.strip()
                    }
                    data["whitelisted"] = (not allowed) or group in allowed
                    members = (
                        status.interactions.users(group, 30)
                        if status.interactions is not None
                        else []
                    )
                    for item in members:
                        member = (
                            status.members.get(group, item["user"])
                            if status.members is not None
                            else None
                        )
                        item["alias"] = (member or {}).get("alias") or ""
                    data["members"] = members
                self._json(200, data)
            elif parsed.path == "/api/settings/history":
                limit = int(query.get("limit", ["50"])[0] or 50)
                items = (
                    status.settings.history(limit, group=(query.get("group", [""])[0] or ""))
                    if status.settings is not None
                    else []
                )
                for item in items:
                    item["ts_text"] = _ts(item["ts"])
                self._json(200, items)
            elif parsed.path == "/api/settings/export":
                data = status.settings.export_config() if status.settings else {}
                body = json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8")
                self._send_bytes(200, body, "application/json")
            elif parsed.path == "/api/faq":
                faq = getattr(status, "faq", None)
                self._json(200, faq.list(200) if faq else [])
            elif parsed.path == "/api/faq/export":
                faq = getattr(status, "faq", None)
                body = (faq.export_bundle() if faq else "").encode("utf-8")
                self._send_bytes(200, body, "text/markdown; charset=utf-8")
            elif parsed.path.startswith("/api/faq/"):
                faq = getattr(status, "faq", None)
                fid = unquote(parsed.path[len("/api/faq/") :])
                text = faq.get(fid) if faq else ""
                self._json(200 if text else 404, {"id": fid, "content": text})
            elif parsed.path == "/metrics":
                snap = status.snapshot()
                today = snap.get("today") or {}
                lines = [
                    "# HELP meowbot_gateway_ready QQ 网关是否就绪",
                    "# TYPE meowbot_gateway_ready gauge",
                    f"meowbot_gateway_ready {1 if snap.get('gateway_ready') else 0}",
                    "# HELP meowbot_docs 索引文档数",
                    "# TYPE meowbot_docs gauge",
                    f"meowbot_docs {int(snap.get('docs') or 0)}",
                    "# HELP meowbot_chunks 索引分块数",
                    "# TYPE meowbot_chunks gauge",
                    f"meowbot_chunks {int(snap.get('chunks') or 0)}",
                    "# HELP meowbot_uptime_seconds 进程运行秒数",
                    "# TYPE meowbot_uptime_seconds gauge",
                    f"meowbot_uptime_seconds {int(snap.get('uptime_sec') or 0)}",
                ]
                for key in ("total", "candidates", "sent", "shadow", "cancelled", "filtered"):
                    if key in today:
                        lines += [
                            f"# HELP meowbot_today_{key} 今日{key}计数",
                            f"# TYPE meowbot_today_{key} gauge",
                            f"meowbot_today_{key} {int(today.get(key) or 0)}",
                        ]
                miss = snap.get("unanswered") or {}
                for key in ("queued", "total"):
                    if key in miss:
                        lines += [
                            f"# HELP meowbot_miss_{key} 未命中{key}",
                            f"# TYPE meowbot_miss_{key} gauge",
                            f"meowbot_miss_{key} {int(miss.get(key) or 0)}",
                        ]
                self._send(200, "\n".join(lines) + "\n", "text/plain; version=0.0.4; charset=utf-8")
            elif parsed.path == "/api/system":
                data = {
                    "uptime_sec": int(time.time() - status.started),
                    "docs": status.docs,
                    "chunks": status.chunks,
                    "docs_root": str(status.config.docs_root),
                    "faq_root": str(status.config.faq_root),
                    "faq_count": len(getattr(status, "faq", None).list(500))
                    if getattr(status, "faq", None)
                    else 0,
                    "sessions": (status.config.max_turns, status.config.session_ttl),
                    "context": {
                        "history_keep": status.settings.value("context_history_keep")
                        if status.settings is not None else getattr(status.config, "history_keep", 40),
                        "summary_msgs": status.settings.value("context_summary_msgs")
                        if status.settings is not None else getattr(status.config, "history_summary_msgs", 40),
                        "budget_chars": status.settings.value("context_budget_chars")
                        if status.settings is not None else getattr(status.config, "context_budget_chars", 120000),
                        "agent_max_steps": status.settings.value("agent_max_steps")
                        if status.settings is not None else getattr(status.config, "agent_max_steps", 12),
                        "agent_max_calls": status.settings.value("agent_max_calls")
                        if status.settings is not None else getattr(status.config, "agent_max_calls", 24),
                        "group_limit": status.settings.value("group_context_limit")
                        if status.settings is not None else getattr(status.config, "group_context_limit", 120),
                    },
                    "model": _model_snapshot(status.config, status.settings, status.engine),
                    "models": (
                        status.metrics.model_call_stats(hours=24)
                        if getattr(status, "metrics", None) is not None else {}
                    ),
                    "models_7d": (
                        status.metrics.model_call_stats(hours=24 * 7)
                        if getattr(status, "metrics", None) is not None else {}
                    ),
                    "maintenance": (
                        status.metrics.maintenance_status(limit=20)
                        if getattr(status, "metrics", None) is not None else []
                    ),
                    "maintenance_history": (
                        status.metrics.maintenance_history(days=7, limit=30)
                        if getattr(status, "metrics", None) is not None else []
                    ),
                    "state_dir": str(status.config.state_dir),
                    "code_release": coderelease.status(status.config),
                }
                store = getattr(status, "engine", None)
                if store is not None:
                    try:
                        data["index"] = store.store.stats()
                    except Exception:
                        pass
                sizes = []
                for path in sorted(status.config.state_dir.glob("*.sqlite3")):
                    try:
                        sizes.append({"name": path.name, "mb": round(path.stat().st_size / 1048576, 2)})
                    except OSError:
                        pass
                data["db_sizes"] = sizes
                from . import maintenance

                days = 90
                if status.settings is not None:
                    try:
                        days = int(status.settings.value("retention_days") or 90)
                    except Exception:
                        days = 90
                data["retention"] = {
                    "days": days,
                    "tables": maintenance.stats(status.config.state_dir, days),
                }
                self._json(200, data)
            elif parsed.path.startswith("/api/interaction/"):
                try:
                    iid = int(parsed.path.rsplit("/", 1)[1])
                except ValueError:
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                item = (
                    status.interactions.get(iid)
                    if status.interactions is not None
                    else None
                )
                if not item:
                    self._json(404, {"error": "not found"})
                    return
                item["group_name"] = _group_name(item["group"])
                item["status_label"] = STATUS_LABEL.get(
                    item["status"], (item["status"], "")
                )[0]
                item["delivery_label"] = _delivery(item["delivery"])
                item["ts_text"] = _ts(item["ts"])
                item["user_tail"] = _user_tag(item["user"])
                member = (
                    status.members.get(item["group"], item["user"])
                    if status.members is not None
                    else None
                )
                item["alias"] = (member or {}).get("alias") or ""
                if item["alias"]:
                    item["user_tail"] = f'{item["alias"]}（{item["user_tail"]}）'
                card = item.get("card_path") or ""
                item["card_url"] = "/card/" + quote(Path(card).name) if card else ""
                item["feedback"] = (
                    status.feedback_store.for_answer(item["group"], item["reply_id"])
                    if status.feedback_store is not None
                    else {"up": 0, "down": 0, "items": []}
                )
                item["neighbors"] = status.interactions.neighbors(iid)
                try:
                    item["meta"] = json.loads(item.get("meta") or "{}")
                except (TypeError, ValueError):
                    item["meta"] = {}
                if not isinstance(item["meta"], dict):
                    item["meta"] = {}
                item["raw"] = {
                    key: value
                    for key, value in item.items()
                    if key
                    not in (
                        "group_name",
                        "status_label",
                        "delivery_label",
                        "ts_text",
                        "user_tail",
                        "card_url",
                        "feedback",
                        "raw",
                    )
                }
                self._json(200, item)
            elif parsed.path.startswith("/announce-img/"):
                if status.announce is None:
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                name = Path(unquote(parsed.path[len("/announce-img/") :])).name
                if not name or name.startswith("."):
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                try:
                    data = (status.announce.image_dir / name).read_bytes()
                except OSError:
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                ctype = "image/png" if name.lower().endswith(".png") else "image/jpeg"
                self._send_bytes(200, data, ctype)
            elif parsed.path.startswith("/card/"):
                name = Path(unquote(parsed.path[len("/card/") :])).name
                if not name or name.startswith("."):
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                card_path = Path(status.config.state_dir) / "cards" / name
                try:
                    data = card_path.read_bytes()
                except OSError:
                    self._send(404, "not found", "text/plain; charset=utf-8")
                    return
                ctype = "image/png" if name.lower().endswith(".png") else "image/jpeg"
                self._send_bytes(200, data, ctype)
            elif parsed.path == "/logs":
                lines = max(1, min(5000, int(query.get("lines", ["200"])[0] or 200)))
                rows = _tail(status.log_path.with_suffix(".log"), lines)
                q = (query.get("q", [""])[0] or "").strip().lower()
                level = (query.get("level", [""])[0] or "").strip().upper()
                if q:
                    rows = [row for row in rows if q in row.lower()]
                if level:
                    rows = [row for row in rows if (" " + level + " ") in row or f"[{level}]" in row]
                text = "\n".join(rows) or "(暂无日志)"
                if query.get("download", [""])[0] == "1":
                    body = text.encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header(
                        "Content-Disposition",
                        f"attachment; filename=meowbot-{time.strftime('%Y%m%d-%H%M')}.log",
                    )
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                self._send(200, text)
            elif parsed.path == "/":
                tab = (query.get("tab", ["overview"])[0] or "overview").strip()
                if tab not in (
                    "overview", "qa", "auto", "announce", "members", "miss", "faq",
                    "feedback", "log", "insights", "settings", "system"
                ):
                    tab = "overview"
                params = {
                    "q": (query.get("q", [""])[0] or "").strip()[:100],
                    "group": (query.get("group", [""])[0] or "").strip(),
                    "status": (query.get("status", [""])[0] or "").strip(),
                    "action": (query.get("action", [""])[0] or "").strip(),
                    "days": (query.get("days", [""])[0] or "").strip(),
                    "since": (query.get("since", [""])[0] or "").strip(),
                    "until": (query.get("until", [""])[0] or "").strip(),
                    "offset": (query.get("offset", [""])[0] or "").strip(),
                    "sort": (query.get("sort", [""])[0] or "").strip(),
                    "has_image": (query.get("has_image", [""])[0] or "").strip(),
                    "has_feedback": (query.get("has_feedback", [""])[0] or "").strip(),
                    "order": (query.get("order", [""])[0] or "").strip(),
                    "ignored": (query.get("ignored", [""])[0] or "").strip(),
                    "level": (query.get("level", [""])[0] or "").strip(),
                }
                if tab not in (
                    "overview", "qa", "auto", "announce", "members", "miss", "faq",
                    "feedback", "log", "insights", "settings", "system"
                ):
                    tab = "overview"
                self._send(200, _page(status, tab, params))
            else:
                self._send(404, "not found", "text/plain; charset=utf-8")

        def do_POST(self):
            parsed = urlparse(self.path)
            if parsed.path == "/logout":
                self._redirect("/", "meow_view=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
                return
            if parsed.path.startswith("/api/announce/"):
                if not self._authorized():
                    self._json(401, {"error": "需要登录"})
                    return
                if self.headers.get("X-Requested-With") != "meow":
                    self._json(403, {"error": "missing X-Requested-With"})
                    return
                if status.announce is None:
                    self._json(503, {"error": "群发服务未启用"})
                    return
                length = int(self.headers.get("Content-Length", "0") or 0)
                raw = self.rfile.read(min(length, 8 * 1024 * 1024)).decode(
                    "utf-8", "ignore"
                )
                try:
                    body = json.loads(raw or "{}")
                    action = parsed.path.rsplit("/", 1)[1]
                    if action == "upload":
                        data_b64 = str(body.get("data") or "")
                        try:
                            blob = base64.b64decode(data_b64, validate=True)
                        except Exception as exc:
                            raise ValueError("图片 base64 无效") from exc
                        path = status.announce.save_upload(
                            blob, str(body.get("filename") or "")
                        )
                        self._json(
                            200,
                            {"path": str(path), "url": "/announce-img/" + path.name},
                        )
                    elif action == "preview":
                        text = str(body.get("text") or "").strip()
                        if not text:
                            raise ValueError("内容为空")
                        path = status.announce.render_card(text[:2000])
                        self._json(
                            200,
                            {"path": str(path), "url": "/announce-img/" + path.name},
                        )
                    elif action == "send":
                        groups = [
                            str(item).strip()
                            for item in (body.get("groups") or [])
                            if str(item).strip()
                        ]
                        known = (
                            set(status.settings.known_groups())
                            if status.settings is not None
                            else set(status.config.group_allowlist)
                        )
                        if not groups or any(group not in known for group in groups):
                            raise ValueError("群不在允许列表里")
                        # ★ 群发必须带群名校验：只传 openid 时很容易把测试群当主群。
                        #   控制台会带上所选群的显示名；API 直调也必须逐群匹配。
                        confirm_names = [
                            str(item).strip()
                            for item in (body.get("confirm_names") or [])
                        ]
                        if len(confirm_names) != len(groups):
                            raise ValueError("缺少群名校验（confirm_names）")
                        for group, name in zip(groups, confirm_names):
                            expected = _group_name(group)
                            if name != expected:
                                raise ValueError(
                                    f"群名校验失败：{name or '-'} ≠ {expected}"
                                )
                        text = str(body.get("text") or "").strip()[:2000]
                        image_path = str(body.get("image_path") or "").strip()
                        image_mode = str(body.get("image_mode") or "").strip()
                        if image_path:
                            path = Path(image_path).resolve()
                            if (
                                path.parent != status.announce.image_dir.resolve()
                                or not path.exists()
                            ):
                                raise ValueError("图片路径无效")
                        at_all = bool(body.get("at_all"))
                        if at_all and not text:
                            raise ValueError("@全体需要文字内容")
                        mentions_raw = body.get("mentions") or {}
                        mentions: dict[str, list[str]] = {}
                        if mentions_raw:
                            if not isinstance(mentions_raw, dict):
                                raise ValueError("mentions 格式错误")
                            if status.members is None:
                                raise ValueError("成员名册未启用")
                            for group, values in mentions_raw.items():
                                group = str(group or "").strip()
                                if group not in groups:
                                    raise ValueError("提及成员所属群不在发送列表里")
                                cleaned = []
                                for value in values or []:
                                    member = str(value or "").strip()
                                    if not member:
                                        continue
                                    if not status.members.get(group, member):
                                        raise ValueError("提及的成员不在本群名册里")
                                    cleaned.append(member)
                                if cleaned:
                                    mentions[group] = cleaned
                        if mentions and not text:
                            raise ValueError("@群成员需要文字内容")
                        if not text and not image_path:
                            raise ValueError("内容和图片至少填一个")
                        now = time.time()
                        try:
                            send_at = float(body.get("send_at") or 0)
                        except (TypeError, ValueError):
                            send_at = 0
                        if send_at <= now:
                            send_at = now + 1
                        if send_at > now + 30 * 86400:
                            raise ValueError("定时不能超过 30 天")
                        batch, ids = status.announce.enqueue(
                            groups=groups,
                            text=text,
                            image_path=image_path,
                            image_mode=image_mode,
                            at_all=at_all,
                            send_at=send_at,
                            operator="panel",
                            mentions=mentions,
                        )
                        self._json(200, {"batch": batch, "count": len(ids), "ids": ids})
                    elif action == "cancel":
                        ok = status.announce.cancel(int(body.get("id") or 0))
                        self._json(200, {"ok": ok})
                    elif action == "retry":
                        ok = status.announce.store.retry(int(body.get("id") or 0))
                        self._json(200, {"ok": ok})
                    else:
                        self._send(404, "not found", "text/plain; charset=utf-8")
                except (ValueError, TypeError, KeyError) as exc:
                    self._json(400, {"error": str(exc)})
                return
            if parsed.path == "/api/action":
                if not self._authorized():
                    self._json(401, {"error": "需要登录"})
                    return
                if self.headers.get("X-Requested-With") != "meow":
                    self._json(403, {"error": "missing X-Requested-With"})
                    return
                length = int(self.headers.get("Content-Length", "0") or 0)
                raw = self.rfile.read(min(length, 1024 * 1024)).decode("utf-8", "ignore")
                try:
                    body = json.loads(raw or "{}")
                    action = str(body.get("action") or "")
                    result: dict = {"ok": True}
                    if action in ("gateway.stop", "gateway.start"):
                        ctl = getattr(status, "gateway_ctl", None)
                        if ctl is None:
                            raise ValueError("网关控制器未启用")
                        result["ok"] = bool(
                            ctl.stop() if action == "gateway.stop" else ctl.start()
                        )
                    elif action == "member.alias":
                        if status.members is None:
                            raise ValueError("成员名册未启用")
                        group = str(body.get("group") or "").strip()
                        member = str(body.get("member") or "").strip()
                        known = (
                            set(status.settings.known_groups())
                            if status.settings is not None
                            else set(status.config.group_allowlist)
                        )
                        if group not in known:
                            raise ValueError("群不在允许列表里")
                        if not group or not member:
                            raise ValueError("缺少群或成员")
                        result["ok"] = status.members.rename(
                            group, member, str(body.get("alias") or "")
                        )
                    elif action == "member.delete":
                        if status.members is None:
                            raise ValueError("成员名册未启用")
                        group = str(body.get("group") or "").strip()
                        known = (
                            set(status.settings.known_groups())
                            if status.settings is not None
                            else set(status.config.group_allowlist)
                        )
                        if group not in known:
                            raise ValueError("群不在允许列表里")
                        result["ok"] = status.members.delete(
                            group, str(body.get("member") or "").strip()
                        )
                    elif action == "faq.add":
                        faq = getattr(status, "faq", None)
                        if faq is None:
                            raise ValueError("FAQ 未启用")
                        result.update(
                            faq.add(
                                str(body.get("question") or ""),
                                str(body.get("answer") or ""),
                                group=str(body.get("group") or ""),
                                by="panel",
                                source="panel",
                            )
                        )
                    elif action == "faq.delete":
                        faq = getattr(status, "faq", None)
                        result["ok"] = bool(faq and faq.delete(str(body.get("id") or "")))
                    elif action in ("miss.report", "miss.ignore"):
                        if status.miss_store is None:
                            raise ValueError("未命中库未启用")
                        norm = str(body.get("norm") or "")
                        if action == "miss.report":
                            item = status.miss_store.get(norm)
                            if not item:
                                raise ValueError("这条未命中不存在")
                            if not status.miss_store.token:
                                raise ValueError("未配置 GitHub token，无法提到 GitHub")
                            result["state"] = status.miss_store.report_norm(norm)
                            latest = status.miss_store.get(norm) or {}
                            result["issue_url"] = latest.get("issue_url") or ""
                            if result["state"] != "reported":
                                result["error"] = f"未提交（state={result['state']}，可能当日配额已满）"
                        else:
                            result["ok"] = status.miss_store.set_ignored(
                                norm, bool(body.get("ignored", True))
                            )
                    elif action == "miss.report_all":
                        if status.miss_store is None:
                            raise ValueError("未命中库未启用")
                        # 只补草稿，不自动提交 GitHub；由人逐条看详情后决定。
                        prepared = 0
                        for item in status.miss_store.recent(100, order="count"):
                            if item["state"] in ("draft", "queued", "failed"):
                                if status.miss_store.ensure_draft(item["norm"]):
                                    prepared += 1
                        result["prepared"] = prepared
                    elif action == "announce.retry":
                        if status.announce is None:
                            raise ValueError("群发服务未启用")
                        result["ok"] = status.announce.store.retry(int(body.get("id") or 0))
                    elif action == "llm.test":
                        result.update(
                            llm.test_provider(
                                str(body.get("base_url") or ""),
                                str(body.get("api_key") or ""),
                                str(body.get("model") or ""),
                                timeout=int(body.get("timeout") or 8),
                            )
                        )
                    elif action == "settings.import":
                        if status.settings is None:
                            raise ValueError("设置存储未启用")
                        data = body.get("data")
                        if isinstance(data, str):
                            data = json.loads(data)
                        result.update(
                            status.settings.import_config(
                                data, by="panel", dry_run=bool(body.get("dry_run"))
                            )
                        )
                    elif action == "settings.restore":
                        if status.settings is None:
                            raise ValueError("设置存储未启用")
                        result["ok"] = status.settings.restore(int(body.get("id") or 0), by="panel")
                    elif action == "feedback.review":
                        if status.feedback_store is None:
                            raise ValueError("反馈库未启用")
                        result["ok"] = status.feedback_store.mark_review(
                            str(body.get("group") or ""),
                            str(body.get("bot_msg_id") or ""),
                            str(body.get("voter") or ""),
                            str(body.get("state") or "done"),
                        )
                    elif action == "maintenance.prune":
                        from . import maintenance

                        if status.settings is None:
                            raise ValueError("设置存储未启用")
                        days = int(
                            body.get("days")
                            or status.settings.value("retention_days")
                            or 90
                        )
                        result.update(
                            maintenance.prune(
                                status.config.state_dir,
                                days,
                                dry_run=bool(body.get("dry_run")),
                            )
                        )
                        result["stats"] = maintenance.stats(
                            status.config.state_dir, days
                        )
                    elif action == "settings.reset":
                        if status.settings is None:
                            raise ValueError("设置存储未启用")
                        result["ok"] = status.settings.reset_key(
                            str(body.get("key") or ""),
                            str(body.get("group") or "") or None,
                            by="panel",
                        )
                    elif action == "brief.preview":
                        from . import brief as brief_mod

                        result["text"] = brief_mod.build(
                            status.interactions,
                            status.auto.decisions if status.auto else None,
                            status.feedback_store,
                            status.miss_store,
                        )
                    elif action == "brief.send":
                        from . import brief as brief_mod

                        if status.announce is None or status.settings is None:
                            raise ValueError("群发服务未启用")
                        groups = [
                            g.strip()
                            for g in str(status.settings.value("brief_groups") or "").split(",")
                            if g.strip()
                        ]
                        if not groups:
                            raise ValueError("先在设置里填简报群")
                        text = brief_mod.build(
                            status.interactions,
                            status.auto.decisions if status.auto else None,
                            status.feedback_store,
                            status.miss_store,
                        )
                        batch, ids = status.announce.enqueue(
                            groups=groups, text=text, operator="panel"
                        )
                        result.update({"batch": batch, "count": len(ids), "text": text})
                    elif action == "analytics.weekly":
                        if getattr(status, "metrics", None) is None:
                            raise ValueError("评测数据未启用")
                        text = operations.build_weekly_report(
                            status.metrics,
                            status.interactions,
                            getattr(status, "auto", None),
                            status.feedback_store,
                            status.miss_store,
                            days=int(body.get("days") or 7),
                        )
                        result["text"] = text
                    elif action == "analytics.maintenance":
                        res = operations.run_maintenance(
                            getattr(status, "memory", None),
                            getattr(status, "metrics", None),
                            status.miss_store,
                            status.feedback_store,
                        )
                        result.update(res)
                        result["message"] = (
                            f"维护完成：合并 {res.get('merged', 0)}，清理 {res.get('pruned', 0)}，"
                            f"新草稿 {res.get('drafts', 0)}"
                        )
                    elif action == "memory.add":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        group = str(body.get("group") or "").strip()
                        content = str(body.get("content") or "").strip()
                        if not group or len(content) < 2:
                            raise ValueError("缺少群或记忆内容")
                        mem_id = memory.add_memory(
                            group,
                            content,
                            kind=str(body.get("kind") or "fact"),
                            source=str(body.get("source") or "panel"),
                            pinned=bool(body.get("pinned", True)),
                            ttl_days=(
                                int(body["ttl_days"]) if body.get("ttl_days") else None
                            ),
                        )
                        result.update({"id": mem_id, "message": "已记住"})
                    elif action == "memory.update":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        mem_id = int(body.get("id") or 0)
                        item = memory.get_memory(mem_id)
                        if not item:
                            raise ValueError("记忆不存在或已删除")
                        group = str(body.get("group") or item["group"])
                        ok = memory.update_memory(
                            mem_id,
                            content=(
                                str(body.get("content"))
                                if body.get("content") is not None
                                else None
                            ),
                            pinned=(
                                bool(body.get("pinned"))
                                if "pinned" in body
                                else None
                            ),
                            ttl_days=(
                                int(body["ttl_days"]) if body.get("ttl_days") else None
                            ),
                            group=group,
                            kind=(
                                str(body.get("kind"))
                                if body.get("kind") is not None
                                else None
                            ),
                            source=(
                                str(body.get("source"))
                                if body.get("source") is not None
                                else None
                            ),
                        )
                        result.update({"ok": ok, "message": "已保存" if ok else "保存失败"})
                    elif action == "memory.delete":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result["ok"] = memory.delete_memory(
                            int(body.get("id") or 0), str(body.get("group") or "")
                        )
                        result["message"] = "已移入回收站，可恢复" if result["ok"] else "不存在"
                    elif action == "memory.restore":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result["ok"] = memory.restore_memory(
                            int(body.get("id") or 0), str(body.get("group") or "")
                        )
                        result["message"] = "已恢复" if result["ok"] else "恢复失败"
                    elif action == "memory.batch_delete":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        group = str(body.get("group") or "")
                        ids = body.get("ids") or []
                        if not isinstance(ids, list):
                            raise ValueError("ids 格式错误")
                        done = sum(
                            1 for mid in ids if memory.delete_memory(int(mid), group)
                        )
                        result.update({"ok": done > 0, "count": done, "message": f"已移入回收站 {done} 条"})
                    elif action == "memory.shared_add":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        content = str(body.get("content") or "").strip()
                        sanitized = memory.sanitize_shared(content)
                        if len(sanitized) < 4:
                            raise ValueError("共享知识内容太短")
                        mem_id = memory.add_shared_memory(
                            sanitized,
                            kind=str(body.get("kind") or "fact"),
                            source="panel",
                            pinned=bool(body.get("pinned", False)),
                        )
                        result.update(
                            {"id": mem_id, "sanitized": sanitized, "message": "已加入跨群脱敏知识"}
                        )
                    elif action == "memory.shared_delete":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result["ok"] = memory.delete_shared_memory(int(body.get("id") or 0))
                    elif action == "memory.pin":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result["ok"] = memory.update_memory(
                            int(body.get("id") or 0),
                            pinned=bool(body.get("pinned", True)),
                            group=str(body.get("group") or ""),
                        )
                    elif action == "memory.preview":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result.update(
                            memory.injection_preview(
                                str(body.get("group") or ""),
                                str(body.get("user") or ""),
                                str(body.get("question") or ""),
                                is_admin=bool(body.get("is_admin")),
                                current_version=getattr(
                                    getattr(status, "config", None), "version", ""
                                ),
                            )
                        )
                    elif action == "memory.forget_user":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        group = str(body.get("group") or "")
                        user = str(body.get("user") or "")
                        if not group or not user:
                            raise ValueError("缺少群或用户")
                        count = memory.delete_user_notes(group, user)
                        case_store = getattr(status, "case_memory", None)
                        if case_store is not None:
                            try:
                                case_store.clear(group, user)
                            except Exception:
                                pass
                        sessions = getattr(status, "sessions", None)
                        if sessions is not None:
                            try:
                                engine = getattr(status, "engine", None)
                                skey = (
                                    engine.session_key_for(group, user)
                                    if engine is not None and callable(getattr(engine, "session_key_for", None))
                                    else f"{group}:{user}"
                                )
                                if skey and not str(skey).endswith(":__group__"):
                                    sessions.clear(skey)
                            except Exception:
                                pass
                        result.update({
                            "ok": True, "count": count,
                            "message": f"已清除该用户个人记忆 {count} 条及排障档案",
                        })
                    elif action == "memory.candidate_approve":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        mem_id = memory.approve_candidate(
                            int(body.get("id") or 0), str(body.get("group") or "")
                        )
                        result.update(
                            {"ok": mem_id > 0, "memory_id": mem_id,
                             "message": "已转为群记忆" if mem_id else "候选不存在或已处理"}
                        )
                    elif action == "memory.candidate_reject":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        ok = memory.reject_candidate(
                            int(body.get("id") or 0), str(body.get("group") or "")
                        )
                        result.update({"ok": ok, "message": "已忽略候选" if ok else "候选不存在或已处理"})
                    elif action == "memory.conflicts":
                        memory = getattr(status, "memory", None)
                        if memory is None:
                            raise ValueError("群记忆未启用")
                        result["items"] = memory.find_conflicts(
                            str(body.get("group") or ""), str(body.get("content") or "")
                        )
                    elif action == "outbox.retry":
                        outbox = getattr(status, "outbox", None)
                        if outbox is None:
                            raise ValueError("补发队列未启用")
                        row_id = int(body["id"]) if body.get("id") else None
                        count = outbox.retry(row_id)
                        result.update({"ok": count > 0, "count": count, "message": f"已重置 {count} 条待补发"})
                    elif action == "outbox.discard":
                        outbox = getattr(status, "outbox", None)
                        if outbox is None:
                            raise ValueError("补发队列未启用")
                        result["ok"] = outbox.discard(int(body.get("id") or 0))
                    elif action == "analytics.review":
                        result.update(
                            operations.run_semantic_reviews(
                                status, limit=int(body.get("limit") or 2)
                            )
                        )
                        result["message"] = (
                            f"语义复核 {result.get('reviewed', 0)} 条，"
                            f"通过 {result.get('ok', 0)}，异常 {result.get('bad', 0)}，"
                            f"失败 {result.get('failed', 0)}"
                        )
                    elif action == "analytics.health":
                        result.update(
                            operations.health_snapshot(
                                status,
                                outbox=getattr(status, "outbox", None),
                                metrics=getattr(status, "metrics", None),
                                memory=getattr(status, "memory", None),
                            )
                        )
                    elif action == "system.backup":
                        result.update(
                            operations.backup_state(
                                status.config.state_dir,
                                keep=int(body.get("keep") or 5),
                            )
                        )
                        result["message"] = f"已备份 {result.get('files', 0)} 个文件"
                    elif action == "analytics.faq_health":
                        health = operations.check_faq_health(getattr(status, "faq", None))
                        try:
                            (Path(status.config.state_dir) / "faq_health.json").write_text(
                                json.dumps({"ts": time.time(), **health}, ensure_ascii=False),
                                encoding="utf-8",
                            )
                        except OSError:
                            pass
                        result.update(health)
                        lines = [f"FAQ 巡检：共 {health.get('total', 0)} 条，"
                                 + ("全部正常" if health.get("ok") else f"发现 {len(health.get('issues') or [])} 条待关注")]
                        for issue in (health.get("issues") or [])[:30]:
                            lines.append(
                                f"- {issue['title'][:50]}（{issue['age_days']} 天）："
                                + "、".join(issue["reasons"])
                            )
                        result["text"] = "\n".join(lines)
                    elif action == "analytics.proactive_check":
                        events = proactive.detect_events(
                            status, getattr(status, "settings", None)
                        )
                        result["events"] = events
                        if events:
                            result["text"] = "主动巡检预览（未发送）：\n\n" + "\n\n".join(
                                str(e.get("text") or "") for e in events
                            )
                        else:
                            result["text"] = "主动巡检暂无需要提醒的事件。"
                    elif action == "system.restore_drill":
                        root = Path(status.config.state_dir)
                        backup = str(body.get("backup") or "").strip()
                        if not backup:
                            raise ValueError("缺少备份目录")
                        src = Path(backup).resolve()
                        base = (root / "backups").resolve()
                        try:
                            src.relative_to(base)
                        except ValueError:
                            raise ValueError("只允许从 state/backups 下的备份恢复演练")
                        target = root / "restore-drill"
                        drill = operations.restore_backup(src, target, overwrite=True)
                        result.update(drill)
                        result["message"] = (
                            f"恢复演练：校验/恢复 {drill.get('restored', 0)} 个文件到 {target}"
                            if drill.get("ok")
                            else f"恢复演练失败：{drill.get('error') or drill.get('skipped')}"
                        )
                    elif action == "faqdraft.update":
                        metrics = getattr(status, "metrics", None)
                        if metrics is None:
                            raise ValueError("评测数据未启用")
                        ok = metrics.update_faq_draft(
                            int(body.get("id") or 0),
                            question=(
                                str(body.get("question"))
                                if body.get("question") is not None
                                else None
                            ),
                            answer=(
                                str(body.get("answer"))
                                if body.get("answer") is not None
                                else None
                            ),
                            note=(
                                str(body.get("note"))
                                if body.get("note") is not None
                                else None
                            ),
                            evidence=(
                                body.get("evidence")
                                if isinstance(body.get("evidence"), list)
                                else None
                            ),
                        )
                        result.update({"ok": ok, "message": "草稿已保存" if ok else "保存失败"})
                    elif action == "faqdraft.restore":
                        metrics = getattr(status, "metrics", None)
                        if metrics is None:
                            raise ValueError("评测数据未启用")
                        result["ok"] = metrics.update_faq_draft(
                            int(body.get("id") or 0), status="draft"
                        )
                        result["message"] = "已恢复为草稿"
                    elif action == "faqdraft.simulate":
                        metrics = getattr(status, "metrics", None)
                        question = str(body.get("question") or "").strip()
                        if not question and metrics is not None:
                            draft = metrics.get_faq_draft(int(body.get("id") or 0))
                            question = (draft or {}).get("question") or ""
                        if not question:
                            raise ValueError("缺少要试答的问题")
                        hit = intents.match(question)
                        faq_obj = getattr(status, "faq", None)
                        faq_hits = []
                        if faq_obj is not None:
                            try:
                                faq_hits = faq_obj.search(question, limit=3)
                            except Exception:
                                faq_hits = []
                        docs = operations.suggest_docs(
                            getattr(status, "engine", None), question, top_k=4
                        )
                        result.update(
                            {
                                "question": question,
                                "docs": docs,
                                "faq_hits": faq_hits,
                                "intent": getattr(hit, "name", "") if hit else "",
                                "direct": bool(getattr(hit, "direct", False)) if hit else False,
                                "warning": (
                                    "检索没有命中任何文档，建议换更贴近用户原话的问法"
                                    if not docs and not faq_hits
                                    else ""
                                ),
                            }
                        )
                    elif action == "faqdraft.send_test":
                        metrics = getattr(status, "metrics", None)
                        draft = (
                            metrics.get_faq_draft(int(body.get("id") or 0))
                            if metrics is not None
                            else None
                        )
                        text = str(body.get("text") or "").strip()
                        answer = str(
                            body.get("answer") or (draft or {}).get("answer") or ""
                        ).strip()
                        if len(answer) < 8:
                            raise ValueError("先填写完整答案再测试发送")
                        if not text:
                            question = (draft or {}).get("question") or ""
                            text = (question + "\n\n" + answer).strip()
                        if status.announce is None:
                            raise ValueError("群发服务未启用")
                        known = (
                            set(status.settings.known_groups())
                            if status.settings is not None
                            else set(status.config.group_allowlist)
                        )
                        group = str(body.get("group") or "6EC14988548B02EC15D9DE35E4854326")
                        if group not in known and known:
                            raise ValueError("测试群不在允许列表里")
                        batch, ids = status.announce.enqueue(
                            groups=[group], text=text, operator="panel-test"
                        )
                        result.update(
                            {"batch": batch, "count": len(ids), "group": group, "message": "已排入测试群发送队列"}
                        )
                    elif action == "faqdraft.from_eval":
                        metrics = getattr(status, "metrics", None)
                        if metrics is None:
                            raise ValueError("评测数据未启用")
                        ev = metrics.get_eval(int(body.get("id") or 0))
                        if not ev:
                            raise ValueError("评测记录不存在")
                        question = str(ev.get("question") or "").strip()
                        if not question:
                            raise ValueError("这条记录没有问题文本")
                        draft = metrics.add_faq_draft(
                            question,
                            "",
                            source="eval",
                            cluster_count=1,
                            note="从异常回答转入，请补全答案并核对文档",
                            group=str(ev.get("group") or ""),
                        )
                        result.update(
                            {
                                "id": (draft or {}).get("id", 0),
                                "message": "已生成 FAQ 草稿",
                            }
                        )
                    elif action == "faqdraft.generate":
                        if getattr(status, "metrics", None) is None:
                            raise ValueError("评测数据未启用")
                        created = status.metrics.generate_faq_drafts(
                            status.miss_store,
                            status.feedback_store,
                            5,
                        )
                        result["created"] = len(created)
                        result["message"] = f"新生成 {len(created)} 条 FAQ 草稿"
                    elif action == "faqdraft.approve":
                        metrics = getattr(status, "metrics", None)
                        faq = getattr(status, "faq", None)
                        if metrics is None or faq is None:
                            raise ValueError("FAQ 或评测数据未启用")
                        draft = metrics.get_faq_draft(int(body.get("id") or 0))
                        if not draft:
                            raise ValueError("草稿不存在")
                        answer = str(body.get("answer") or draft.get("answer") or "").strip()
                        if len(answer) < 8:
                            raise ValueError("请填写完整答案")
                        faq.add(
                            draft["question"],
                            answer,
                            group=str(body.get("group") or ""),
                            by="panel",
                            source="faq_draft",
                        )
                        metrics.update_faq_draft(draft["id"], answer=answer, status="approved")
                        result["message"] = "已收录 FAQ，下轮检索生效"
                    elif action == "faqdraft.reject":
                        metrics = getattr(status, "metrics", None)
                        if metrics is None:
                            raise ValueError("评测数据未启用")
                        result["ok"] = metrics.update_faq_draft(
                            int(body.get("id") or 0), status="rejected"
                        )
                        result["message"] = "已忽略草稿"
                    elif action == "faqdraft.delete":
                        metrics = getattr(status, "metrics", None)
                        if metrics is None:
                            raise ValueError("评测数据未启用")
                        result["ok"] = metrics.delete_faq_draft(int(body.get("id") or 0))
                    elif action == "code_release.sync":
                        synced = coderelease.sync(status.config)
                        result.update(synced)
                        engine = getattr(status, "engine", None)
                        rebuilt = False
                        if engine is not None:
                            try:
                                engine.store.rebuild(force=True)
                                status.docs = engine.store.docs
                                status.chunks = len(engine.store.chunks)
                                rebuilt = True
                            except Exception:
                                pass
                        result["index_rebuilt"] = rebuilt
                        result["message"] = (
                            f"已同步 {synced.get('tag')}（{synced.get('files', 0)} 个文件）"
                            + ("，索引已重建" if rebuilt else "")
                        )
                    elif action == "index.rebuild":
                        engine = getattr(status, "engine", None)
                        if engine is None:
                            raise ValueError("检索引擎未就绪")
                        changed = engine.store.rebuild(force=True)
                        status.docs = engine.store.docs
                        status.chunks = len(engine.store.chunks)
                        result.update(
                            {"changed": bool(changed), "docs": status.docs, "chunks": status.chunks}
                        )
                    else:
                        raise ValueError(f"未知操作：{action}")
                    audit = getattr(status, "audit", None)
                    if audit is not None:
                        target = str(
                            body.get("id") or body.get("group") or body.get("key") or ""
                        )
                        audit.record(
                            action,
                            target,
                            json.dumps(result, ensure_ascii=False)[:400],
                        )
                    self._json(200, result)
                except (ValueError, KeyError, TypeError) as exc:
                    self._json(400, {"error": str(exc)})
                return
            if parsed.path == "/api/settings":
                if not self._authorized():
                    self._json(401, {"error": "需要登录"})
                    return
                # 写接口：Cookie 已由 _authorized 校验；再加自定义头挡 CSRF
                if self.headers.get("X-Requested-With") != "meow":
                    self._json(403, {"error": "missing X-Requested-With"})
                    return
                length = int(self.headers.get("Content-Length", "0") or 0)
                raw = self.rfile.read(min(length, 65536)).decode("utf-8", "ignore")
                try:
                    body = json.loads(raw or "{}")
                    if status.settings is None:
                        raise ValueError("设置存储未启用")
                    scope = str(body.get("scope") or "global")
                    group = str(body.get("group") or "")
                    if scope == "owner":
                        if not group:
                            raise ValueError("缺少 group")
                        status.settings.set_owner(
                            group, str(body.get("owner") or ""), by="panel"
                        )
                    elif scope not in ("global", "group"):
                        raise ValueError("scope 只能是 global/group/owner")
                    elif scope == "group" and not group:
                        raise ValueError("缺少 group")
                    elif body.get("reset"):
                        status.settings.reset_group(group)
                    else:
                        values = body.get("set") or {}
                        unset = body.get("unset") or []
                        if not isinstance(values, dict) or not isinstance(unset, list):
                            raise ValueError("set/unset 格式不对")
                        for key, value in values.items():
                            status.settings.set(
                                str(key), value, group if scope == "group" else None, by="panel"
                            )
                        for key in unset:
                            status.settings.unset(
                                str(key), group if scope == "group" else None
                            )
                    self._json(200, {"ok": True})
                except (ValueError, KeyError, TypeError) as exc:
                    self._json(400, {"error": str(exc)})
                return
            if parsed.path != "/login":
                self._send(404, "not found", "text/plain; charset=utf-8")
                return
            length = int(self.headers.get("Content-Length", "0") or 0)
            body = self.rfile.read(min(length, 4096)).decode("utf-8", "ignore")
            supplied = (parse_qs(body).get("token", [""])[0] or "").strip()
            if config.view_token and hmac.compare_digest(supplied, str(config.view_token)):
                cookie = f"meow_view={quote(supplied)}; Path=/; HttpOnly; SameSite=Strict; Max-Age=86400"
                self._redirect("/", cookie)
            else:
                self._send(401, self._login_page("token 不正确"))

    return Handler


def _tail(path: Path, lines: int, max_bytes: int = 160 * 1024) -> list[str]:
    try:
        size = path.stat().st_size
        with path.open("rb") as fh:
            fh.seek(max(0, size - max_bytes))
            data = fh.read()
        return data.decode("utf-8", "ignore").splitlines()[-lines:]
    except OSError:
        return []


def start(config, status: Status):
    if config.view_port <= 0:
        return None
    host = str(config.view_host or "127.0.0.1")
    if host not in ("127.0.0.1", "localhost", "::1") and not str(config.view_token or "").strip():
        log.error("控制台绑定 %s 但未设置 QQBOT_VIEW_TOKEN，已拒绝启动（避免无鉴权暴露）", host)
        return None
    try:
        server = ThreadingHTTPServer((config.view_host, config.view_port), make_handler(config, status))
    except OSError as exc:
        log.warning("控制台启动失败 %s:%s：%s", config.view_host, config.view_port, exc)
        return None
    server.daemon_threads = True
    thread = threading.Thread(target=server.serve_forever, name="view-server", daemon=True)
    thread.start()
    log.info("控制台：http://%s:%s/", config.view_host, config.view_port)
    return server
