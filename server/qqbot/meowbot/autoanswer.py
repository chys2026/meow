"""非 @ 自动答疑：判定 → 延迟观察 → 置信度闸门 → 被动回复。

为什么是这套顺序（而不是看到问号就答）：
  · 群里大量消息是在互相说话，误触发一次比漏答十次更伤；
  · QQ 不提供“按 id 取历史消息”，只能靠延迟窗口观察“有没有人接话”；
  · 非 @ 消息的 msg_id 实测可以被动回复（2026-12-09，返回 200），
    所以自动答不消耗主动消息额度，也不需要群主开“允许主动发言”。

模式：
  off    关闭（默认）
  shadow 全跑判定，只记录“会答/不答 + 原因”，不发消息（灰度用）
  on     真发，受冷却/日限/全局每分钟/夜间静默约束
"""

from __future__ import annotations

import asyncio
import logging
import random
import re
import sqlite3
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path

from . import intents, llm, media

log = logging.getLogger("meowbot.autoanswer")

QUESTION_WORDS = (
    "怎么", "如何", "为什么", "为啥", "哪", "能不能", "可以吗", "有没有", "是不是",
    "求助", "请问", "大佬", "有人知道", "求问", "咋办", "咋整", "怎么办",
)
FAULT_WORDS = (
    "报错", "错误", "失败", "打不开", "播不了", "不能播", "播放不了", "黑屏", "闪退",
    "崩溃", "卡住", "卡死", "没声音", "连不上", "连不了", "登录不上", "导入失败",
    "安装失败", "不显示", "搜不到", "加载不出", "没反应", "花屏", "缓冲",
)
# 陈述式故障：没有问号/疑问词，但确实是报故障（“手机端可以用，电脑端不行”）。
SYMPTOM_WORDS = FAULT_WORDS + (
    "不行", "不能用", "用不了", "不可用", "不生效", "没生效", "不正常", "有问题",
    # 源/配置读取类故障（群友常写成陈述句：“只有备用2能读取”“源站也不能读取”）
    "不能读取", "读取不了", "读不了", "读不到", "读取失败", "无法读取", "不能获取",
    "获取不了", "拿不到", "无法打开", "打不开", "解析失败", "不是JSON", "不是json",
    "不是 JSON", "返回HTML", "返回html", "返回 HTML", "不兼容", "兼容不了", "跳转",
)
PLATFORM_WORDS = (
    "手机", "手机端", "电脑", "电脑端", "pc", "nas", "tv", "电视", "电视端",
    "docker", "容器", "安卓", "ios", "mac", "windows",
)
PRODUCT_WORDS = (
    "猫窝", "meow", "tv", "片库", "转码", "源包", "弹幕", "遥控器", "导入", "安装",
    "配置", "设置", "更新", "升级", "备份", "webdav", "docker", "飞牛", "nas",
    "ios", "安卓", "mac", "windows", "播放器", "直播", "缓存", "字幕", "画质",
    "登录", "连接", "搜索", "接口", "插件", "python", "node",
    "源", "软件", "版本", "线路", "片源", "资源", "报错", "app", "客户端",
    "源站", "源地址", "源仓", "聚合源", "配置地址", "肥猫", "主地址", "备用",
    "多仓", "单仓", "壳", "脚本",
)
CHAT_WORDS = (
    "哈哈", "hhh", "草", "666", "牛", "收到", "谢谢", "感谢", "辛苦了", "晚安",
    "早安", "在吗", "好的", "可以", "行", "对", "是的", "确实", "+1", "支持", "顶",
)
SOLVED_WORDS = (
    "解决了", "好了", "可以了", "已解决", "搞定", "弄好了", "没事了", "ok了",
    "OK了", "谢谢", "找到了", "恢复了",
)
HEDGE_WORDS = (
    "没找到", "没有找到", "不确定", "无法确定", "不太清楚", "建议咨询",
    "文档没写", "文档里没", "无法回答", "模型暂时不可用", "稍后再试",
)
INSTRUCTION_TAIL = re.compile(r"(一下|看看|试试|试试看)$")
# 语义门卫不确定时的兜底：仅当消息像追问且上下文里有机器人刚发的消息，才补一句引导。
_FOLLOWUP_HINT_RE = re.compile(
    r"(怎么|咋|如何|为什么|为啥|什么|啥|哪|谁|能不能|可不可以|可以吗|"
    r"行不行|是不是|有没有|吗|呢|？|\?)"
)
_BOT_CONTEXT_RE = re.compile(r"(?:^|\n)- \d{1,2}:\d{2} MeowBot：")
CLARIFY_TEXT = (
    "你是在问刚才 Meow 相关的内容吗？可以说下具体想了解哪一步"
    "（比如更新、安装或某个功能），或者直接 @我，我按你的端帮你查。"
)

def _clean(text) -> str:
    # @ 提及在正文里是 <@openid>，不进问题文本，避免 32 位 id 进检索/日志。
    raw = re.sub(r"<@[^>]+>", " ", str(text or ""))
    return " ".join(raw.replace("\u3000", " ").split())


_ONLY_WORKS_RE = re.compile(r"只有.{1,40}(?:能|可以|可用|正常)")
_NEGATIVE_RE = re.compile(
    r"(不能|无法|没法|用不了|打不开|读不了|读取不了|读不到|获取不了|拿不到|"
    r"不行|失败|报错|异常|有问题|没反应|不显示|不兼容)"
)


def _symptom_report(text: str) -> bool:
    """陈述式故障：有故障/否定信号 + 平台/产品词，即使没有问号也当提问。

    群友报障常是陈述句，例如“只有肥猫备用2能读取”“源站也不能读取配置地址了”。
    """
    t = _clean(text)
    lowered = t.lower()
    has_topic = (
        any(word in lowered for word in PLATFORM_WORDS)
        or any(word in lowered for word in PRODUCT_WORDS)
    )
    if len(t) < 6 or not has_topic:
        return False
    if any(word in t for word in SYMPTOM_WORDS):
        return True
    if _ONLY_WORKS_RE.search(t):
        return True
    return bool(_NEGATIVE_RE.search(t) and len(t) >= 8)


def _norm(text: str) -> str:
    out = re.sub(r"\s+", "", (text or "").lower())
    out = re.sub(r"[^\w\u4e00-\u9fff]+", "", out)
    return out[:120]


def _day_start() -> float:
    return time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))


def is_question(text: str, allow_generic: bool = False) -> tuple[bool, str]:
    """返回 (是否像在问问题, 原因)。原因用于 shadow 期调阈值。"""
    t = _clean(text)
    if not t or not re.search(r"[\u4e00-\u9fffA-Za-z0-9]", t):
        return False, "no_text"
    has_mark = "?" in t or "？" in t
    has_q = has_mark or any(word in t for word in QUESTION_WORDS)
    if allow_generic:
        # @管理员的问题不要求产品词，也不卡长度（“这个怎么弄”也算），交给检索置信度兜底
        if has_q:
            return True, "ok"
        if _symptom_report(t):
            return True, "symptom_report"
        return False, "no_question"
    if len(t) < 6:
        return False, "too_short"
    if not has_q:
        # “手机端可以用，电脑端不行”没有问号，但确实是故障描述。
        if _symptom_report(t):
            return True, "symptom_report"
        return False, "no_question"
    lowered = t.lower()
    has_topic = any(word in lowered for word in PRODUCT_WORDS) or any(
        word in t for word in FAULT_WORDS
    )
    if not has_topic:
        return False, "no_topic"
    if not has_mark and (
        INSTRUCTION_TAIL.search(t) or "看看有没有" in t or "看一下有没有" in t
    ) and not any(word in t for word in ("怎么", "如何", "为什么", "请问", "能不能")):
        return False, "instruction"
    if any(word in t for word in CHAT_WORDS) and len(t) < 12 and not has_mark:
        return False, "chat"
    return True, "ok"


def mentioned_members(data) -> set[str]:
    """消息里 @ 了谁（排除 @bot 与 @全体）。"""
    out: set[str] = set()
    for item in (data or {}).get("mentions") or []:
        if not isinstance(item, dict) or item.get("is_you"):
            continue
        if str(item.get("scope") or "") == "all":
            continue
        for key in ("member_openid", "id"):
            value = str(item.get(key) or "")
            if value:
                out.add(value)
    for value in re.findall(r"<@([^>]+)>", str((data or {}).get("content") or "")):
        if value and value != "all":
            out.add(value)
    return out


def in_quiet(spec: str, now: time.struct_time | None = None) -> bool:
    match = re.match(r"^(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})$", str(spec or "").strip())
    if not match:
        return False
    current = now or time.localtime()
    cur = current.tm_hour * 60 + current.tm_min
    start = int(match.group(1)) * 60 + int(match.group(2))
    end = int(match.group(3)) * 60 + int(match.group(4))
    if start == end:
        return False
    return start <= cur < end if start < end else (cur >= start or cur < end)


def _limit(text: str, limit: int) -> str:
    text = text or ""
    if len(text) <= limit:
        return text
    idx = text.rfind("参考：")
    if idx > 0:
        ref = text[idx:].strip()
        body = text[:idx].rstrip()
        if len(ref) + 40 < limit:
            return body[: max(0, limit - len(ref) - 20)].rstrip() + "…\n\n" + ref
    return text[:limit].rstrip() + "…"


@dataclass
class Candidate:
    group: str
    mid: str
    user: str
    content: str
    raw: dict
    admin: bool = False
    delay: int = 90
    attachments: list = field(default_factory=list)
    created: float = field(default_factory=time.time)
    task: asyncio.Task | None = None


class AutoDecisionStore:
    """自动答决策流水：候选/取消/影子/实答/跳过，全部落 SQLite。"""

    KEEP_DAYS = 7
    MAX_ROWS = 3000

    def __init__(self, path: Path | str):
        self._lock = threading.Lock()
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(str(path), check_same_thread=False, timeout=10)
        self._db.executescript(
            """
            CREATE TABLE IF NOT EXISTS auto_decisions (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                ts           REAL NOT NULL,
                group_openid TEXT NOT NULL DEFAULT '',
                user_openid  TEXT NOT NULL DEFAULT '',
                question     TEXT NOT NULL DEFAULT '',
                norm         TEXT NOT NULL DEFAULT '',
                action       TEXT NOT NULL DEFAULT '',
                reason       TEXT NOT NULL DEFAULT '',
                top          TEXT NOT NULL DEFAULT '',
                score        REAL NOT NULL DEFAULT 0,
                hits         INTEGER NOT NULL DEFAULT 0,
                docs         INTEGER NOT NULL DEFAULT 0,
                delay        INTEGER NOT NULL DEFAULT 0,
                admin        INTEGER NOT NULL DEFAULT 0,
                note         TEXT NOT NULL DEFAULT '',
                answer       TEXT NOT NULL DEFAULT '',
                reply_id     TEXT NOT NULL DEFAULT '',
                delivery     TEXT NOT NULL DEFAULT '',
                card_path    TEXT NOT NULL DEFAULT '',
                interaction_id INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_auto_ts ON auto_decisions(ts);
            CREATE INDEX IF NOT EXISTS idx_auto_norm ON auto_decisions(group_openid, norm, ts);
            CREATE INDEX IF NOT EXISTS idx_auto_group ON auto_decisions(group_openid, ts);
            """
        )
        self._db.commit()
        # 老库补列：详情抽屉需要回答全文与回复 id
        for ddl in (
            "ALTER TABLE auto_decisions ADD COLUMN answer TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE auto_decisions ADD COLUMN reply_id TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE auto_decisions ADD COLUMN delivery TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE auto_decisions ADD COLUMN card_path TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE auto_decisions ADD COLUMN interaction_id INTEGER NOT NULL DEFAULT 0",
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
        action: str,
        reason: str = "",
        top: str = "",
        score: float = 0.0,
        hits: int = 0,
        docs: int = 0,
        delay: int = 0,
        admin: bool = False,
        note: str = "",
        norm: str = "",
        answer: str = "",
        reply_id: str = "",
        delivery: str = "",
        card_path: str = "",
        interaction_id: int = 0,
    ) -> None:
        try:
            with self._lock:
                self._db.execute(
                    "INSERT INTO auto_decisions(ts, group_openid, user_openid, question, norm,"
                    " action, reason, top, score, hits, docs, delay, admin, note,"
                    " answer, reply_id, delivery, card_path, interaction_id)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        time.time(), group or "", user or "", (question or "")[:1000],
                        norm or _norm(question), action or "", reason or "", top or "",
                        float(score or 0), int(hits or 0), int(docs or 0),
                        int(delay or 0), 1 if admin else 0, (note or "")[:600],
                        (answer or "")[:2000], reply_id or "", delivery or "",
                        card_path or "", int(interaction_id or 0),
                    ),
                )
                self._db.commit()
                if self._db.total_changes % 64 == 0:
                    self._prune()
        except sqlite3.Error as exc:
            log.warning("自动答决策入库失败：%s", exc)

    def _prune(self) -> None:
        cutoff = time.time() - self.KEEP_DAYS * 86400
        self._db.execute("DELETE FROM auto_decisions WHERE ts < ?", (cutoff,))
        count = self._db.execute("SELECT COUNT(*) FROM auto_decisions").fetchone()[0]
        if count > self.MAX_ROWS:
            self._db.execute(
                "DELETE FROM auto_decisions WHERE id IN ("
                " SELECT id FROM auto_decisions ORDER BY ts ASC LIMIT ?)",
                (count - self.MAX_ROWS,),
            )
        self._db.commit()

    def has_recent(self, group: str, norm: str, since: float) -> bool:
        if not norm:
            return False
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT 1 FROM auto_decisions WHERE group_openid=? AND norm=?"
                    " AND action IN ('sent','shadow') AND ts>=? LIMIT 1",
                    (group, norm, since),
                ).fetchone()
            return bool(row)
        except sqlite3.Error:
            return False

    def has_norm(self, group: str, norm: str, since: float) -> bool:
        if not norm:
            return False
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT 1 FROM auto_decisions WHERE group_openid=? AND norm=? AND ts>=?"
                    " LIMIT 1",
                    (group, norm, since),
                ).fetchone()
            return bool(row)
        except sqlite3.Error:
            return False

    def count_action(self, action: str, group: str = "", since: float = 0.0) -> int:
        sql = "SELECT COUNT(*) FROM auto_decisions WHERE action=? AND ts>=?"
        args: list = [action, since]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                row = self._db.execute(sql, args).fetchone()
            return int(row[0]) if row else 0
        except sqlite3.Error:
            return 0

    def last_action(self, action: str, group: str = "") -> float:
        sql = "SELECT MAX(ts) FROM auto_decisions WHERE action=?"
        args: list = [action]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        try:
            with self._lock:
                row = self._db.execute(sql, args).fetchone()
            return float(row[0]) if row and row[0] else 0.0
        except sqlite3.Error:
            return 0.0

    def count_sent(self, group: str = "", user: str = "", since: float = 0.0) -> int:
        sql = "SELECT COUNT(*) FROM auto_decisions WHERE action='sent' AND ts>=?"
        args: list = [since]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        if user:
            sql += " AND user_openid=?"
            args.append(user)
        try:
            with self._lock:
                row = self._db.execute(sql, args).fetchone()
            return int(row[0]) if row else 0
        except sqlite3.Error:
            return 0

    def last_sent(self, group: str = "", user: str = "") -> float:
        sql = "SELECT MAX(ts) FROM auto_decisions WHERE action='sent'"
        args: list = []
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        if user:
            sql += " AND user_openid=?"
            args.append(user)
        try:
            with self._lock:
                row = self._db.execute(sql, args).fetchone()
            return float(row[0]) if row and row[0] else 0.0
        except sqlite3.Error:
            return 0.0

    def today_stats(self, group: str = "") -> dict:
        start = _day_start()
        sql = "SELECT action, COUNT(*) FROM auto_decisions WHERE ts>=?"
        args: list = [start]
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        sql += " GROUP BY action"
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            rows = []
        counts = dict(rows)
        return {
            "candidates": counts.get("candidate", 0),
            "total": sum(int(v or 0) for v in counts.values()),
            "sent": counts.get("sent", 0),
            "shadow": counts.get("shadow", 0),
            "cancelled": counts.get("cancelled", 0),
            "skipped": counts.get("skipped", 0),
            "blocked": counts.get("blocked", 0),
            "filtered": counts.get("filtered", 0),
            "welcome_sent": counts.get("welcome_sent", 0),
            "welcome_shadow": counts.get("welcome_shadow", 0),
        }

    def funnel(self, group: str = "", since: float = 0.0, until: float = 0.0) -> dict:
        """面板漏斗：候选 → 实答/影子/取消/拦截/跳过，以及跳过原因分布。"""
        sql = "SELECT action, COUNT(*) FROM auto_decisions WHERE ts>=?"
        args: list = [since]
        if until:
            sql += " AND ts<?"
            args.append(until)
        if group:
            sql += " AND group_openid=?"
            args.append(group)
        sql += " GROUP BY action"
        try:
            with self._lock:
                actions = dict(self._db.execute(sql, args).fetchall())
                rsql = (
                    "SELECT reason, COUNT(*) FROM auto_decisions"
                    " WHERE ts>=? AND action IN ('skipped','cancelled','blocked','filtered')"
                )
                rargs: list = [since]
                if until:
                    rsql += " AND ts<?"
                    rargs.append(until)
                if group:
                    rsql += " AND group_openid=?"
                    rargs.append(group)
                rsql += " GROUP BY reason ORDER BY COUNT(*) DESC"
                reasons = self._db.execute(rsql, rargs).fetchall()
        except sqlite3.Error:
            actions, reasons = {}, []
        return {
            "actions": {k: int(v) for k, v in actions.items()},
            "reasons": [{"reason": r[0], "count": int(r[1])} for r in reasons],
            "total": int(sum(actions.values())),
        }

    def recent(self, limit: int = 50, group: str = "", action: str = "", q: str = "") -> list[dict]:
        return self.query(limit=limit, group=group, action=action, q=q)

    def _where(self, group: str, action: str, q: str) -> tuple[str, list]:
        where: list[str] = []
        args: list = []
        if group:
            where.append("group_openid=?")
            args.append(group)
        if action:
            where.append("action=?")
            args.append(action)
        text = " ".join((q or "").split())
        if text:
            like = f"%{text}%"
            where.append("(question LIKE ? OR answer LIKE ? OR note LIKE ?)")
            args.extend([like, like, like])
        return (" WHERE " + " AND ".join(where)) if where else "", args

    def count(self, *, group: str = "", action: str = "", q: str = "") -> int:
        sql_where, args = self._where(group, action, q)
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT COUNT(*) FROM auto_decisions" + sql_where, args
                ).fetchone()
            return int(row[0]) if row else 0
        except sqlite3.Error:
            return 0

    def query(
        self,
        *,
        limit: int = 50,
        offset: int = 0,
        group: str = "",
        action: str = "",
        q: str = "",
    ) -> list[dict]:
        sql_where, args = self._where(group, action, q)
        sql = (
            "SELECT id, ts, group_openid, user_openid, question, action, reason, top,"
            " score, hits, docs, delay, admin, note, answer, reply_id, delivery,"
            " card_path, interaction_id FROM auto_decisions" + sql_where
        )
        sql += " ORDER BY ts DESC LIMIT ? OFFSET ?"
        args.extend([max(1, min(200, limit)), max(0, int(offset))])
        try:
            with self._lock:
                rows = self._db.execute(sql, args).fetchall()
        except sqlite3.Error:
            return []
        keys = (
            "id", "ts", "group", "user", "question", "action", "reason", "top",
            "score", "hits", "docs", "delay", "admin", "note", "answer", "reply_id",
            "delivery", "card_path", "interaction_id",
        )
        return [dict(zip(keys, row)) for row in rows]

    def get(self, decision_id: int) -> dict | None:
        try:
            with self._lock:
                row = self._db.execute(
                    "SELECT id, ts, group_openid, user_openid, question, action, reason, top,"
                    " score, hits, docs, delay, admin, note, answer, reply_id, delivery,"
                    " card_path, interaction_id FROM auto_decisions WHERE id=?",
                    (int(decision_id),),
                ).fetchone()
        except (sqlite3.Error, TypeError, ValueError):
            return None
        if not row:
            return None
        keys = (
            "id", "ts", "group", "user", "question", "action", "reason", "top",
            "score", "hits", "docs", "delay", "admin", "note", "answer", "reply_id",
            "delivery", "card_path", "interaction_id",
        )
        return dict(zip(keys, row))

    def close(self) -> None:
        with self._lock:
            self._db.close()


class AutoAnswerer:
    def __init__(
        self,
        config,
        settings,
        engine,
        decisions: AutoDecisionStore,
        *,
        interactions=None,
        feedback=None,
        status=None,
        images_store=None,
    ):
        self.config = config
        self.settings = settings
        self.engine = engine
        self.decisions = decisions
        self.interactions = interactions
        self.feedback = feedback
        self.status = status
        self.images_store = images_store
        # 由 MeowClient 注入：async (raw, text, question, status) -> delivery
        self.sender = None
        # 由 MeowClient 注入：读取最近群消息上下文，供语义门卫判断陈述式报障
        self.context_provider = None
        self._gate_times: dict[str, list[float]] = {}
        self._pending: dict[str, Candidate] = {}
        self._lock = threading.RLock()

    # -- 观察与取消 ---------------------------------------------------------

    def observe(self, group: str, data: dict) -> None:
        """每条群消息都过一遍：延迟窗口内有人接话就取消。"""
        with self._lock:
            candidate = self._pending.get(group)
        if not candidate:
            return
        mid = str((data or {}).get("id") or "")
        if mid and mid == candidate.mid:
            return
        author = str(((data or {}).get("author") or {}).get("member_openid") or "")
        if author == "bot":
            return
        text = _clean((data or {}).get("content"))
        if author and self.settings.is_privileged(group, author):
            self._cancel(group, "admin_replied")
            return
        if candidate.user in mentioned_members(data):
            self._cancel(group, "someone_replied")
            return
        if author == candidate.user and any(word in text for word in SOLVED_WORDS):
            self._cancel(group, "solved")
            return
        for item in (data or {}).get("mentions") or []:
            if isinstance(item, dict) and item.get("is_you") and author == candidate.user:
                self._cancel(group, "bot_mentioned")
                return
        if len(text) >= 15:
            self._cancel(group, "someone_replied")

    def _session_key(self, group: str, user: str) -> str:
        # 与 @ 问答共用同一会话策略：member/ member_context 按人，group 全群共享；auto 只读不写。
        fn = getattr(self.engine, "session_key_for", None)
        if callable(fn):
            try:
                return fn(group, user)
            except Exception:
                pass
        return f"{group}:{user}"

    def _cancel(self, group: str, reason: str) -> None:
        with self._lock:
            candidate = self._pending.pop(group, None)
        if not candidate:
            return
        if candidate.task:
            candidate.task.cancel()
        self.decisions.record(
            group=candidate.group,
            user=candidate.user,
            question=candidate.content,
            action="cancelled",
            reason=reason,
            delay=candidate.delay,
            admin=candidate.admin,
        )
        log.info("自动答取消 group=%s reason=%s", group, reason)

    # -- 候选判定 -----------------------------------------------------------

    def _group_enabled(self, group: str) -> bool:
        whitelist = str(self.settings.value("auto_groups") or "")
        if not whitelist:
            return True
        allowed = {
            item.strip()
            for item in whitelist.replace("，", ",").split(",")
            if item.strip()
        }
        return group in allowed

    def consider(self, group: str, data: dict) -> None:
        """非 @ 消息入口：通过全部闸门才排一个延迟任务。"""
        if not group:
            return
        mode = str(self.settings.value("auto_answer", group))
        if mode not in ("shadow", "on"):
            return
        if not self._group_enabled(group):
            return

        author = str(((data or {}).get("author") or {}).get("member_openid") or "")
        mid = str((data or {}).get("id") or "")
        text = _clean((data or {}).get("content"))
        attachments = list((data or {}).get("attachments") or [])
        has_image = any(
            str((item or {}).get("content_type") or "").startswith("image/")
            or str((item or {}).get("filename") or "").lower().endswith(
                (".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp")
            )
            for item in attachments
            if isinstance(item, dict)
        )
        if not author or author == "bot" or not mid:
            return
        if not text and not has_image:
            return
        if not text and has_image:
            # 图片单独到达：如果同一用户已有等待中的候选（先文字后补图），挂到候选上；
            # 否则字节已由 MeowClient 写入群级 ImageStore，等用户补文字或下一条 @ 提问。
            with self._lock:
                pending = self._pending.get(group)
            if pending and pending.user == author and time.time() - pending.created <= 180:
                pending.attachments = (list(pending.attachments) + attachments)[:4]
                self.decisions.record(
                    group=group, user=author, question="[图片]", action="candidate",
                    reason="image_attached", delay=pending.delay, admin=pending.admin,
                )
                return
            self.decisions.record(
                group=group, user=author, question="[图片]", action="filtered",
                reason="image_cached",
            )
            return
        if self.settings.is_privileged(group, author) and bool(
            self.settings.value("auto_skip_admins", group)
        ):
            return  # 管理员/群主自己在说话，别插嘴（测试时可关）

        members = mentioned_members(data)
        privileged = self.settings.privileged_openids(group)
        admin_mentioned = bool(members & privileged)
        if members and not admin_mentioned:
            return  # @ 了普通群友，是在跟人说话

        if admin_mentioned and not bool(self.settings.value("auto_admin_takeover", group)):
            return

        from .payload import reference

        ref_id, ref_idx = reference(data)
        if ref_id or ref_idx:
            return  # 引用别人的消息先不自动接（引用 bot 的走反馈）

        # 连续消息合并：同一个人短时间连发（“怎么安装”+“PC端”+截图），
        # 合并成一个问题重新计时，避免只看到半句就答偏；完整新问题则取消旧候选重排。
        merge_window = int(self.settings.value("auto_merge_window", group) or 0)
        with self._lock:
            pending_same = self._pending.get(group)
        if (
            pending_same is not None
            and pending_same.user == author
            and merge_window > 0
            and time.time() - pending_same.created <= merge_window
        ):
            follow_up_like = len(text) <= 40 and not intents.is_question_self_contained(text)
            if follow_up_like:
                merged = (pending_same.content + "\n" + text).strip()[:1200]
                pending_same.content = merged
                pending_same.raw = dict(data or {})
                pending_same.attachments = (
                    list(pending_same.attachments) + attachments
                )[:4]
                try:
                    loop = asyncio.get_running_loop()
                except RuntimeError:
                    return
                if pending_same.task:
                    pending_same.task.cancel()
                pending_same.task = loop.create_task(self._run(pending_same))
                self.decisions.record(
                    group=group, user=author, question=merged, action="candidate",
                    reason="merged", delay=pending_same.delay, admin=pending_same.admin,
                )
                log.info("自动答合并连续消息 group=%s len=%s", group, len(merged))
                return
            self._cancel(group, "new_question")

        # 不做关键词硬判“像不像问题”：仅保留纯符号/空的兜底；
        # 真正的意图判断在延迟结束后由模型结合群聊上下文完成（见 _gate_question）。
        if not re.search(r"[\u4e00-\u9fffA-Za-z0-9]", text):
            self.decisions.record(
                group=group, user=author, question=text, action="filtered", reason="no_text"
            )
            return

        norm = _norm(text)
        if self.decisions.has_recent(group, norm, time.time() - 86400):
            return
        with self._lock:
            if self._pending.get(group):
                return  # 一个群同时只排一个，避免连续插话

        delay = int(
            self.settings.value("auto_admin_delay" if admin_mentioned else "auto_delay", group)
        )
        images_raw = list(attachments)
        if not images_raw and self.images_store is not None:
            cached, ambiguous = self.images_store.context_images(
                group, current_author=author
            )
            if ambiguous:
                # 多张图无法判断时不猜，也不因此阻断普通文字问答。
                cached = []
            images_raw = [item["attachment"] for item in cached]
        candidate = Candidate(
            group=group,
            mid=mid,
            user=author,
            content=text,
            raw=dict(data or {}),
            admin=admin_mentioned,
            delay=max(0, delay),
            attachments=images_raw[:4],
        )
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            log.warning("自动答没有事件循环，跳过 group=%s", group)
            return
        with self._lock:
            self._pending[group] = candidate
        candidate.task = loop.create_task(self._run(candidate))
        # candidate 决策在延迟结束、语义门卫确认是问题后再落库，
        # 避免聊天消息被统计成“自动答候选”。

    # -- 语义门卫 -----------------------------------------------------------

    def _gate_question(self, candidate: Candidate) -> dict:
        """优先让模型结合上下文判断意图；模型不可用才回退规则。"""
        # 模型门卫限流：防止群友刷消息消耗模型额度。
        try:
            gate_limit = int(self.settings.value("auto_gate_per_minute", candidate.group) or 0)
        except (TypeError, ValueError):
            gate_limit = 6
        if gate_limit > 0:
            now = time.time()
            with self._lock:
                stamps = [t for t in self._gate_times.get(candidate.group, []) if now - t < 60]
                if len(stamps) >= gate_limit:
                    self._gate_times[candidate.group] = stamps
                    return {
                        "answer": False,
                        "reason": "gate_rate_limited",
                        "note": f"每群每分钟最多 {gate_limit} 次语义门卫",
                        "model": "",
                    }
                stamps.append(now)
                self._gate_times[candidate.group] = stamps
        context = ""
        provider = getattr(self, "context_provider", None)
        if callable(provider):
            try:
                snap = provider(
                    candidate.group,
                    candidate.user,
                    exclude_mid=candidate.mid,
                    since_minutes=10,
                    limit_messages=12,
                    include_images=False,
                )
                context = str((snap or {}).get("text") or "")
            except Exception:
                context = ""
        result = None
        model_healthy = getattr(self.engine, "_model_healthy", None)
        if not (callable(model_healthy) and not model_healthy()):
            try:
                result = llm.classify_auto_question(
                    self.config,
                    candidate.content,
                    context=context,
                    has_image=bool(candidate.attachments),
                    settings=self.settings,
                )
            except Exception as exc:
                log.warning("自动答语义门卫失败，回退规则：%s", type(exc).__name__)
        if isinstance(result, dict) and "answer" in result:
            note = result.get("reason") or ""
            model = result.get("model") or ""
            confidence = float(result.get("confidence") or 0.0)
            if not result.get("answer"):
                clarify = (
                    confidence < 0.65
                    and bool(_FOLLOWUP_HINT_RE.search(candidate.content or ""))
                    and bool(_BOT_CONTEXT_RE.search(context or ""))
                    and not self._personal_chitchat(candidate)
                )
                return {
                    "answer": False,
                    "clarify": clarify,
                    "confidence": confidence,
                    "reason": "semantic_non_question",
                    "note": note,
                    "model": model,
                }
            if self._personal_chitchat(candidate):
                return {
                    "answer": False,
                    "reason": "semantic_personal_chitchat",
                    "note": note or "向群友发问的日常闲聊，未涉及猫窝求助",
                    "model": model,
                }
            return {
                "answer": True,
                "reason": "semantic_question",
                "note": note,
                "model": model,
            }
        ok, why = is_question(candidate.content, allow_generic=candidate.admin)
        return {
            "answer": bool(ok),
            "reason": f"heuristic_{why}",
            "note": "模型不可用，规则兜底",
            "model": "",
        }

    async def _send_clarify(self, candidate: Candidate, mode: str, gate: dict) -> None:
        """门卫不确定但像在追问机器人上一条消息时，发一句引导而不是静默。"""
        group = candidate.group
        if mode == "on":
            reason = self._cap_reason(group, candidate.user)
            if reason:
                self.decisions.record(
                    group=group, user=candidate.user, question=candidate.content,
                    action="blocked", reason=reason, delay=candidate.delay,
                    admin=candidate.admin,
                )
                return
        text = CLARIFY_TEXT
        if mode == "shadow":
            self.decisions.record(
                group=group, user=candidate.user, question=candidate.content,
                action="shadow", reason="would_clarify", delay=candidate.delay,
                admin=candidate.admin, answer=text,
            )
            return
        delivery, sent_meta = await self._deliver(
            candidate.raw, text, candidate.content, "auto"
        )
        ok = delivery not in ("failed", "")
        reply_id = str(sent_meta.get("reply_id") or "")
        card_path = str(sent_meta.get("card_path") or "")
        interaction_id = 0
        if ok and self.interactions:
            interaction_id = self.interactions.record(
                group=group, user=candidate.user, question=candidate.content,
                status="auto", tools="", hits=0, top="", llm_ms=0, total_ms=0,
                reply_len=len(text), delivery=delivery, note="clarify", answer=text,
                reply_id=reply_id, card_path=card_path, top_score=0, docs=0,
                reason="clarify",
            )
        self.decisions.record(
            group=group, user=candidate.user, question=candidate.content,
            action="sent" if ok else "skipped",
            reason="clarify" if ok else "send_failed",
            delay=candidate.delay, admin=candidate.admin,
            note=(str(gate.get("note") or ""))[:200], answer=text,
            reply_id=reply_id, delivery=delivery, card_path=card_path,
            interaction_id=interaction_id or 0,
        )
        log.info(
            "自动答门卫不确定，已引导 group=%s delivery=%s",
            group, delivery,
        )

    @staticmethod
    def _personal_chitchat(candidate: Candidate) -> bool:
        """拦住“你电视下载APP吗？”这类向群友发问、不含猫窝求助的日常闲聊。"""
        if candidate.admin or candidate.attachments:
            return False
        text = (candidate.content or "").strip()
        if not re.match(r"^(你|您|你们)", text):
            return False
        if not re.search(r"[吗么呢][？?]?$", text):
            return False
        strong = re.search(
            r"(猫窝|meow|源|播放|导入|报错|插件|片库|转码|后端|弹幕|客户端|安装包|"
            r"apk|ios|安卓|电视端|tv端|pc端|web端|更新|版本|配置|接口|收藏|备份|"
            r"恢复|遥控|片单|聚合|直播|影视|剧集|解码|硬解|代理|投屏|字幕)",
            text,
            re.I,
        )
        return strong is None

    # -- 执行 ---------------------------------------------------------------

    async def _run(self, candidate: Candidate) -> None:
        try:
            await asyncio.sleep(max(0, candidate.delay))
        except asyncio.CancelledError:
            return
        with self._lock:
            if self._pending.get(candidate.group) is not candidate:
                return
            self._pending.pop(candidate.group, None)

        group = candidate.group
        mode = str(self.settings.value("auto_answer", group))
        if mode not in ("shadow", "on"):
            return
        if not self._group_enabled(group):
            return
        if in_quiet(str(self.settings.value("auto_quiet", group) or "")):
            self._skip(candidate, "quiet_hours")
            return
        gate = await asyncio.to_thread(self._gate_question, candidate)
        if not gate.get("answer"):
            if gate.get("clarify"):
                await self._send_clarify(candidate, mode, gate)
                return
            self.decisions.record(
                group=group,
                user=candidate.user,
                question=candidate.content,
                action="filtered",
                reason=str(gate.get("reason") or "semantic_non_question"),
                delay=candidate.delay,
                admin=candidate.admin,
                note=(str(gate.get("note") or ""))[:600],
                top=str(gate.get("model") or ""),
            )
            log.info(
                "自动答门卫过滤 group=%s reason=%s note=%s",
                group,
                gate.get("reason"),
                (gate.get("note") or "")[:60],
            )
            return
        self.decisions.record(
            group=group,
            user=candidate.user,
            question=candidate.content,
            action="candidate",
            reason=str(gate.get("reason") or "semantic_question"),
            delay=candidate.delay,
            admin=candidate.admin,
            note=(str(gate.get("note") or ""))[:600],
            top=str(gate.get("model") or ""),
        )
        if mode == "on":
            reason = self._cap_reason(group, candidate.user)
            if reason:
                self.decisions.record(
                    group=group, user=candidate.user, question=candidate.content,
                    action="blocked", reason=reason, delay=candidate.delay,
                    admin=candidate.admin,
                )
                return

        min_score = float(self.settings.value("auto_min_score", group))
        images: list[str] = []
        if candidate.attachments:
            try:
                images = await asyncio.to_thread(
                    media.fetch_image_data_urls,
                    candidate.attachments,
                    getattr(self.config, "max_images", 1),
                )
            except Exception:
                log.warning("自动答图片下载失败 group=%s", group, exc_info=True)
        try:
            answer = await asyncio.to_thread(
                self.engine.answer,
                group,
                candidate.user,
                candidate.content or ("请看一下这张图，告诉我报错或需要处理的问题。" if images else ""),
                images or None,
                count_quota=False,
                allow_agent=bool(getattr(self.config, "agent_enabled", True)),
                allow_source_check=False,
                session_key=self._session_key(group, candidate.user),
                remember=False,
                min_score=min_score,
                message_id=candidate.mid or "",
            )
        except Exception:
            log.exception("自动答生成失败 group=%s", group)
            self._skip(candidate, "error")
            return

        meta = getattr(answer, "meta", {}) or {}
        status = str(meta.get("status") or "")
        score = float(meta.get("top_score") or 0)
        docs = int(meta.get("docs") or 0)
        hits = int(meta.get("hits") or 0)
        top = str(meta.get("top") or "")
        min_docs = int(self.settings.value("auto_min_docs", group))
        if status in ("no_hit", "blocked", "agent_ask") or (
            not images
            and status not in ("fixed", "intent", "agent")
            and (score < min_score or docs < min_docs)
        ):
            self.decisions.record(
                group=group, user=candidate.user, question=candidate.content,
                action="skipped", reason="low_confidence", top=top, score=score,
                hits=hits, docs=docs, delay=candidate.delay, admin=candidate.admin,
            )
            return

        body = getattr(answer, "text", "") or ""
        if any(word in body[:400] for word in HEDGE_WORDS):
            self.decisions.record(
                group=group, user=candidate.user, question=candidate.content,
                action="skipped", reason="hedged", top=top, score=score,
                hits=hits, docs=docs, delay=candidate.delay, admin=candidate.admin,
                note=body[:200],
            )
            return

        if not any(word in body[:400] for word in HEDGE_WORDS):
            try:
                from .humanize import polish_reply

                body = polish_reply(body)
            except Exception:
                pass
        text = _limit(body, int(self.settings.value("auto_max_chars", group)))
        if mode == "shadow":
            self.decisions.record(
                group=group, user=candidate.user, question=candidate.content,
                action="shadow", reason="would_answer", top=top, score=score,
                hits=hits, docs=docs, delay=candidate.delay, admin=candidate.admin,
                answer=text,
            )
            return

        delivery, sent_meta = await self._deliver(
            candidate.raw, text, candidate.content, "auto"
        )
        ok = delivery not in ("failed", "")
        if ok:
            # 实际发出去的自动答才写入共享会话；shadow/被跳过的不污染后续 @ 上下文。
            self.engine.remember_exchange(
                group, candidate.user, candidate.content, text,
                [top] if top else None,
            )
        reply_id = str(sent_meta.get("reply_id") or "")
        card_path = str(sent_meta.get("card_path") or "")
        interaction_id = 0
        if ok and self.interactions:
            interaction_id = self.interactions.record(
                group=group, user=candidate.user, question=candidate.content,
                status="auto", tools="", hits=hits, top=top,
                llm_ms=int(meta.get("llm_ms") or 0),
                total_ms=int(meta.get("total_ms") or 0),
                reply_len=len(text), delivery=delivery, note="auto", answer=text,
                reply_id=reply_id, card_path=card_path, top_score=score, docs=docs,
                reason="auto",
            )
        self.decisions.record(
            group=group, user=candidate.user, question=candidate.content,
            action="sent" if ok else "skipped", reason="sent" if ok else "send_failed",
            top=top, score=score, hits=hits, docs=docs, delay=candidate.delay,
            admin=candidate.admin, note=f"delivery={delivery}", answer=text,
            reply_id=reply_id, delivery=delivery, card_path=card_path,
            interaction_id=interaction_id or 0,
        )
        log.info(
            "自动答已发 group=%s admin=%s score=%.1f docs=%s delivery=%s",
            group, candidate.admin, score, docs, delivery,
        )

    async def _deliver(self, raw, text: str, question: str, status: str) -> tuple[str, dict]:
        """调发送器，兼容两种返回：纯 delivery 字符串 / (delivery, meta)。"""
        if self.sender is None:
            return "failed", {}
        try:
            result = await self.sender(raw, text, question, status)
        except Exception:
            log.exception("自动答发送失败")
            return "failed", {}
        if isinstance(result, tuple):
            delivery = str(result[0] or "failed") if result else "failed"
            meta = dict(result[1] or {}) if len(result) > 1 else {}
            return delivery, meta
        return str(result or "failed"), {}

    def _skip(self, candidate: Candidate, reason: str) -> None:
        self.decisions.record(
            group=candidate.group, user=candidate.user, question=candidate.content,
            action="skipped", reason=reason, delay=candidate.delay, admin=candidate.admin,
        )

    def _cap_reason(self, group: str, user: str) -> str:
        now = time.time()
        start = _day_start()
        limit_group = int(self.settings.value("auto_daily_group", group))
        if limit_group and self.decisions.count_sent(group=group, since=start) >= limit_group:
            return "daily_group"
        limit_user = int(self.settings.value("auto_daily_user", group))
        if limit_user and self.decisions.count_sent(
            group=group, user=user, since=start
        ) >= limit_user:
            return "daily_user"
        cooldown = int(self.settings.value("auto_user_cooldown", group))
        last = self.decisions.last_sent(group=group, user=user)
        if cooldown and last and now - last < cooldown:
            return "user_cooldown"
        gap = int(self.settings.value("auto_group_gap", group))
        last_group = self.decisions.last_sent(group=group)
        if gap and last_group and now - last_group < gap:
            return "group_gap"
        per_minute = int(self.settings.value("auto_per_minute", group))
        if per_minute and self.decisions.count_sent(since=now - 60) >= per_minute:
            return "global_rate"
        return ""

    # -- 入群欢迎（蹭 Q群管家） ---------------------------------------------

    async def welcome(self, group: str, data: dict) -> bool:
        """识别 Q群管家 的欢迎消息，被动回一句；返回 True 表示已处理（含跳过）。

        为什么蹭而不是自己欢迎：官方没有成员入群事件（实测系统消息不投递给 bot），
        而 Q群管家 的欢迎消息是普通群消息，bot 能收到、能拿 msg_id 被动回复。
        """
        mode = str(self.settings.value("welcome_reply", group))
        if mode not in ("shadow", "on"):
            return False
        if not self._group_enabled(group):
            return False
        author = str(((data or {}).get("author") or {}).get("member_openid") or "")
        bot = str(self.settings.value("welcome_bot", group) or "").strip()
        mid = str((data or {}).get("id") or "")
        text = _clean((data or {}).get("content"))
        if not bot or author != bot or not mid:
            return False
        # 只认“欢迎 + 入群”的欢迎消息；Q群管家 的其他提醒不接。
        # 新版模板可能只是「欢迎同学入群🎉」，不再带 <@新人>，所以不能强制要求 <@。
        if "欢迎" not in text or "入群" not in text:
            return False

        norm = "welcome:" + mid
        if self.decisions.has_norm(group, norm, time.time() - 86400):
            return True
        daily = int(self.settings.value("welcome_daily_group", group))
        if daily and self.decisions.count_action(
            "welcome_sent", group, _day_start()
        ) >= daily:
            return True
        gap = int(self.settings.value("welcome_gap", group))
        last = self.decisions.last_action("welcome_sent", group)
        if gap and last and time.time() - last < gap:
            return True

        body = str(self.settings.value("welcome_text", group) or "").strip()
        if not body:
            return True
        if mode == "shadow":
            self.decisions.record(
                group=group, user=author, question=text, action="welcome_shadow",
                reason="would_send", note=body[:200], norm=norm, answer=body,
            )
            return True

        delivery, sent_meta = await self._deliver(dict(data or {}), body, "", "welcome")
        ok = delivery not in ("failed", "")
        reply_id = str(sent_meta.get("reply_id") or "")
        card_path = str(sent_meta.get("card_path") or "")
        interaction_id = 0
        if ok and self.interactions:
            interaction_id = self.interactions.record(
                group=group, user=author, question="[入群欢迎]", status="welcome",
                delivery=delivery, note="welcome", answer=body,
                reply_id=reply_id, card_path=card_path, reason="welcome",
            )
        self.decisions.record(
            group=group, user=author, question=text,
            action="welcome_sent" if ok else "welcome_failed",
            reason="sent" if ok else "send_failed", note=f"delivery={delivery}", norm=norm,
            answer=body, reply_id=reply_id, delivery=delivery, card_path=card_path,
            interaction_id=interaction_id or 0,
        )
        log.info("入群欢迎回复 group=%s delivery=%s", group, delivery)
        return True

    # -- 群内配置命令 -------------------------------------------------------

    def command(self, group: str, member: str, text: str) -> str | None:
        raw = re.sub(r"<@[^>]+>", "", text or "").strip()
        if not raw:
            return None
        head = raw.split()[0]
        if head not in ("自动答", "设置", "帮助", "help", "命令"):
            return None
        if head in ("帮助", "help", "命令"):
            return (
                "可用命令（管理员/群主）：\n"
                "自动答 状态 / 开 / 关 / 影子\n"
                "自动答 延迟 90 / 上限 10 / 分数 12 / 冷却 600 / 间隔 30 / 字数 900\n"
                "自动答 接管 开|关 / 重置\n"
                "设置 图片 开|关 / 阈值 12 / 分段 700 / 检索 4 / 字数 1200\n"
                "例：@MeowBot 自动答 延迟 60"
            )
        if not self.settings.is_privileged(group, member):
            return "只有管理员/群主能改自动答疑配置。"

        args = raw.split()[1:]
        if not args or args[0] in ("状态", "status"):
            return self._status_text(group)

        action = args[0]
        if action in ("开", "开启", "on"):
            self.settings.set("auto_answer", "on", group, by=member)
            return "已开启本群自动答疑。\n" + self._status_text(group)
        if action in ("关", "关闭", "off"):
            self.settings.set("auto_answer", "off", group, by=member)
            return "已关闭本群自动答疑。"
        if action in ("影子", "shadow"):
            self.settings.set("auto_answer", "shadow", group, by=member)
            return "已切到影子模式（只记录不发送）。\n" + self._status_text(group)
        if action in ("重置", "reset"):
            count = self.settings.reset_group(group, prefix="auto_")
            return f"已清除本群 {count} 项自动答覆盖，恢复全局默认。"
        if action in ("延迟", "上限", "分数", "冷却", "间隔", "字数") and len(args) >= 2:
            key = {
                "延迟": "auto_delay",
                "上限": "auto_daily_group",
                "分数": "auto_min_score",
                "冷却": "auto_user_cooldown",
                "间隔": "auto_group_gap",
                "字数": "auto_max_chars",
            }[action]
            try:
                self.settings.set(key, args[1], group, by=member)
            except (ValueError, KeyError) as exc:
                return f"没改成：{exc}"
            return "已更新。\n" + self._status_text(group)
        if action in ("接管", "群主接管") and len(args) >= 2:
            value = args[1] in ("开", "开启", "on", "1")
            self.settings.set("auto_admin_takeover", value, group, by=member)
            return f"已{'开启' if value else '关闭'} @群主 接管。\n" + self._status_text(group)

        if head == "设置" and len(args) >= 2:
            alias = {
                "图片": ("image_reply", lambda v: "always" if v in ("开", "on", "always") else "off"),
                "阈值": ("min_score", float),
                "分段": ("segment_len", int),
                "检索": ("top_k", int),
                "字数": ("max_chars", int),
            }.get(action)
            if alias:
                key, convert = alias
                try:
                    self.settings.set(key, convert(args[1]), group, by=member)
                except (ValueError, KeyError) as exc:
                    return f"没改成：{exc}"
                return f"已设置 {key} = {self.settings.value(key, group)}。"

        return (
            "用法：\n"
            "自动答 状态 / 开 / 关 / 影子\n"
            "自动答 延迟 90 / 上限 10 / 分数 12 / 冷却 600 / 接管 开\n"
            "自动答 重置\n"
            "设置 图片 开|关 / 阈值 12 / 分段 700"
        )

    def _status_text(self, group: str) -> str:
        mode = str(self.settings.value("auto_answer", group))
        label = {"off": "关闭", "shadow": "影子（只记录不发送）", "on": "开启"}.get(mode, mode)
        today = self.decisions.today_stats(group)
        return "\n".join(
            [
                "自动答疑（本群）",
                f"模式：{label}",
                f"延迟：{self.settings.value('auto_delay', group)}s"
                f"（@群主 {self.settings.value('auto_admin_delay', group)}s）",
                f"置信度：≥{self.settings.value('auto_min_score', group)} 分、"
                f"≥{self.settings.value('auto_min_docs', group)} 篇文档",
                f"限额：本群 {self.settings.value('auto_daily_group', group)}/天，"
                f"每人 {self.settings.value('auto_daily_user', group)}/天，"
                f"全局 {self.settings.value('auto_per_minute', group)}/分钟",
                f"@群主接管：{'开' if self.settings.value('auto_admin_takeover', group) else '关'}",
                f"今日：候选 {today['candidates']} / 实答 {today['sent']} / "
                f"影子 {today['shadow']} / 取消 {today['cancelled']}",
            ]
        )

    # -- 面板 ---------------------------------------------------------------

    def stats(self) -> dict:
        data = self.decisions.today_stats()
        with self._lock:
            data["pending"] = len(self._pending)
        return data

    def group_modes(self) -> list[dict]:
        start = _day_start()
        whitelist = str(self.settings.value("auto_groups") or "")
        allowed = {
            item.strip()
            for item in whitelist.replace("，", ",").split(",")
            if item.strip()
        }
        out = []
        for item in self.settings.groups():
            group = item["group"]
            in_whitelist = not allowed or group in allowed
            out.append(
                {
                    **item,
                    "whitelisted": in_whitelist,
                    # 面板显示“实际会不会跑”，而不是“如果进白名单会是什么模式”
                    "effective": item["mode"] if in_whitelist else "off",
                    "today_sent": self.decisions.count_sent(group=group, since=start),
                }
            )
        return out

