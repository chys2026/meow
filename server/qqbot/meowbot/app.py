"""botpy 适配层：只做事件收发、去重、限流和日志，业务逻辑在 engine。"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import re
import threading
import time
from pathlib import Path

import botpy
from botpy.connection import ConnectionState
from botpy.gateway import BotWebSocket
from botpy.message import GroupMessage

from . import log as event_log
from . import attachments as attach
from . import render, richmedia, scripts as script_delivery, view, watchdog
from . import brief as brief_mod
from . import humanize
from . import media
from . import safety
from .alerts import AlertService
from .proactive import ProactiveService
from . import operations
from . import llm
from . import coderelease
from .analytics import MetricsStore, build_dashboard
from .audit import AuditLog
from .memory import GroupMemoryStore
from .announce import AnnouncementService, AnnouncementStore
from .autoanswer import AutoAnswerer, AutoDecisionStore
from .cache import CachedMessage, RecentMessages
from .case_memory import CaseStore
from .console import _group_name
from .config import Config
from .diagnosis import DiagnosisStore
from .embed import Embedder
from .engine import Engine
from .facts import Facts
from .gateway import GatewayController
from .images import ImageStore
from .faq import FaqStore
from .feedback import FeedbackStore, detect_vote
from .interactions import InteractionStore
from .members import MemberStore
from .session import SessionStore
from .notify import Notifier
from .outbox import OutboxStore
from .payload import msg_idx as payload_msg_idx
from .payload import normalize_attachments, quoted_from_elements, reference
from .ratelimit import Limiters
from .retrieve import DocStore
from .settings import SettingsStore, parse_nl_config
from .text import split_reply
from .unanswered import MissStore

log = logging.getLogger("meowbot.app")

# 排障开关：容器里 `touch /tmp/meowbot-dump-payload` 后逐条打印原始载荷（含用户文本，
# 只在定位“引用/图片读不到”这类问题时临时打开，查完删掉）。
DUMP_FLAG = Path("/tmp/meowbot-dump-payload")


def _dump_payload(event: str, data) -> None:
    if not DUMP_FLAG.exists():
        return
    try:
        log.info("原始载荷[%s] %s", event, json.dumps(data, ensure_ascii=False)[:3000])
    except Exception:
        keys = sorted(data.keys()) if isinstance(data, dict) else type(data).__name__
        log.info("原始载荷[%s] keys=%s", event, keys)


def _raw_from_message(message: GroupMessage) -> dict:
    """botpy 的 GROUP_AT_MESSAGE_CREATE 分支只有对象、没有原始载荷，重建最小字段。"""
    ref = getattr(message, "message_reference", None)
    return {
        "id": message.id,
        "group_openid": message.group_openid,
        "content": message.content,
        "author": {"member_openid": getattr(message.author, "member_openid", "")},
        "attachments": [
            {
                "content_type": getattr(a, "content_type", ""),
                "url": getattr(a, "url", ""),
                "size": getattr(a, "size", 0),
                "filename": getattr(a, "filename", ""),
            }
            for a in (getattr(message, "attachments", None) or [])
        ],
        "message_reference": (
            {"message_id": getattr(ref, "message_id", "")} if ref else {}
        ),
    }

HELP_TEXT = (
    "我在。直接 @ 我问就行，例如：\n"
    "· 怎么导入源包 / 播不了怎么办\n"
    "· 片库怎么添加 / 怎么转码\n"
    "· TV 遥控器怎么用 / 怎么备份数据\n"
    "评价：引用我的回复，只发「赞」或「踩」就行"
)

HELP_TEMPLATE = (
    "我在。这样用：\n"
    "1. 从 @ 列表里选中 MeowBot，再写问题（手打 @ 不会触发）\n"
    "2. 可以问：导入源包、播不了、片库、转码、TV 遥控器、备份\n"
    "3. 引用我的回复、只发「赞」或「踩」，就能评价这次回答\n"
    "4. 文档没覆盖的问题我会记下来，后续补文档"
)

QUOTE_UNSEEN_TEMPLATE = (
    "你引用的那条消息我看不到内容（QQ 不提供按 id 取历史消息）。\n"
    "把那条消息的文字或截图重发一次就行；也可以直接 @ 我描述问题。\n\n"
    "用法：从 @ 列表选中 MeowBot 再提问；引用我的回复发「赞/踩」可评价。"
)

_GENERIC_RE = re.compile(
    r"^(这是什么(内容|意思)?|这个是什么|这个什么意思|什么意思|在吗|你好|有人吗|"
    r"help|帮助|赞|踩|👍|👎|[?？!！。.]+)$"
)


def _is_generic(text: str) -> bool:
    return bool(_GENERIC_RE.match("".join((text or "").split())))
_NEW_QUESTION_RE = re.compile(
    r"(怎么|如何|为什么|为啥|能不能|可不可以|是否|有没有|在哪|哪个|报错|失败|打不开|播不了)"
)


def _pending_is_new_question(text: str) -> bool:
    """短回复（tv/docker/URL/报错片段）算补充；够长且像完整问句才算新问题。

    宁可把一句短的新问题当补充，也不要把“tv”“地址是这个”丢掉——后者才是
    bot 追问后最常见的回复形态。
    """
    t = (text or "").strip()
    if len(t) < 60:
        return False
    return bool(_NEW_QUESTION_RE.search(t))


def _quote_context_text(text: str, limit: int = 300) -> str:
    """引用上下文去噪：去掉旧「参考：」块和 URL，只留正文摘要，避免诱导模型复读旧链接。"""
    t = str(text or "")
    idx = t.rfind("参考：")
    if idx >= 0:
        t = t[:idx]
    t = re.sub(r"https?://[^\s<>\"'（）()【】]+", "", t)
    t = re.sub(r"[ \t]{2,}", " ", t)
    t = re.sub(r"\n{2,}", "\n", t).strip()
    return t[:limit]


_FAULT_WORDS_RE = re.compile(
    r"(播不了|播放失败|黑屏|转圈|卡顿|报错|错误|失败|闪退|打不开|连不上|没反应|"
    r"不显示|不可用|无法|崩溃|异常|缺失|空白)",
    re.I,
)
_DIAG_MENTION_RE = re.compile(r"(诊断中心|运行日志|诊断包|截图|报错原文|日志)")


def _diagnostic_hint(question: str, answer: str, has_images: bool = False) -> str:
    """故障类回答若没提到取证路径，自动补一句最省事的截图/诊断包引导。"""
    if has_images:
        return ""
    if not _FAULT_WORDS_RE.search(question or ""):
        return ""
    if _DIAG_MENTION_RE.search(answer or ""):
        return ""
    return (
        "\n\n如果还没解决，直接发一张整屏截图（播放类带上「播放错误」「换线错误」两行），"
        "或到 设置 → 运行日志 → 诊断中心：首屏顶部可截屏或复制「本机环境」，诊断包页签可导出诊断包发我。"
    )


def _wants_script_reply(text: str) -> bool:
    """要求写脚本/命令的提问用可复制的纯文本回，不要渲染成卡片图。"""
    return humanize.wants_script_reply(text)


def _looks_like_followup(answer: str) -> bool:
    """模型没走 ask_user 工具、但自然地在句尾追问关键信息时，也记入待补充。"""
    text = (answer or "").strip()
    if not text or len(text) > 240:
        return False
    tail = text[-140:]
    has_platform_q = bool(re.search(r"[?？]\s*$", text)) and bool(
        re.search(
            r"(哪个端|哪一端|什么平台|什么设备|什么版本|版本号|什么系统|"
            r"发我|发一下|贴一下|贴出来|告诉我|把.{0,8}(地址|报错|日志|截图|配置).{0,8}(发|贴|给))",
            tail,
        )
    )
    has_request = bool(
        re.search(
            r"(把.{0,10}(地址|报错|日志|截图|配置).{0,8}(发我|发一下|贴出来|贴一下|给我)|"
            r"(地址|报错|日志|截图|配置).{0,6}(发我|发一下|贴出来|贴一下))",
            tail,
        )
    )
    return has_platform_q or has_request


_URL_RE = re.compile(r"https?://[^\s<>\"'（）()【】]+")
_REF_LABEL_STRIP = " ：:，,-—·"


def _refs_text(text: str) -> str:
    """从回答里抽出「参考：」块，给图片消息补一条可点击的链接文本。

    意图直答 / 固定答案没有「参考：」块，正文里带文档链接时也要补一条，
    否则卡片图里的链接点不了、群友只能手打。
    """
    body = text or ""
    idx = body.rfind("参考：")
    if idx >= 0:
        block = body[idx:].strip()
        lines = [line.strip() for line in block.splitlines() if line.strip()]
        return "\n".join(lines)[:500]
    lines = []
    seen: set[str] = set()
    for raw in body.splitlines():
        line = raw.strip()
        match = _URL_RE.search(line)
        if not match:
            continue
        url = match.group(0).rstrip("，。；、,.;:：）)")
        if not url or url in seen:
            continue
        seen.add(url)
        label = line[: match.start()].strip(_REF_LABEL_STRIP)
        if len(label) > 20:
            label = label[:20] + "…"
        lines.append(f"{label}：{url}" if label else url)
        if len(lines) >= 4:
            break
    if not lines:
        return ""
    return ("参考链接：\n" + "\n".join(lines))[:500]


class SeenSet:
    """消息去重：网关重投或多分片可能让同一 msg_id 到达两次。"""

    def __init__(self, ttl: float = 600, max_size: int = 2000):
        self.ttl = ttl
        self.max_size = max_size
        self._seen: dict[str, float] = {}
        self._lock = threading.Lock()

    def add(self, key: str) -> bool:
        if not key:
            return True
        now = time.monotonic()
        with self._lock:
            if key in self._seen and now - self._seen[key] < self.ttl:
                return False
            self._seen[key] = now
            if len(self._seen) > self.max_size:
                cutoff = now - self.ttl
                self._seen = {k: t for k, t in self._seen.items() if t >= cutoff}
            return True


class MeowClient(botpy.Client):
    def __init__(
        self,
        *,
        config: Config,
        engine: Engine,
        limiter: Limiters,
        status,
        notifier,
        feedback=None,
        misses=None,
        interactions=None,
        settings=None,
        auto=None,
        diagnosis=None,
        members=None,
        image_store=None,
        outbox=None,
        memory=None,
        metrics=None,
        **kwargs,
    ):
        super().__init__(**kwargs)
        self.config = config
        self.engine = engine
        self.limiter = limiter
        self.status = status
        self.notifier = notifier
        self.feedback = feedback
        self.misses = misses
        self.interactions = interactions
        self.settings = settings
        self.auto = auto
        self.diagnosis = diagnosis
        self.members = members
        self.images = image_store
        self.outbox = outbox
        self.memory = memory
        self.metrics = metrics
        if self.auto is not None:
            self.auto.sender = self._send_auto
            self.auto.context_provider = self.context_snapshot
        self._notify_task = None
        self._brief_task = None
        self._maint_task = None
        self._alert_task = None
        self._proactive_task = None
        self._pending_config: dict[tuple[str, str], dict] = {}
        self._outbox_task = None
        self._mention_markdown_ok = True
        self._markdown_image_ok = True
        self.seen = SeenSet()
        self.recent = RecentMessages(
            config.state_dir / "recent.sqlite3",
            ttl=config.recent_ttl,
            max_size=config.recent_max,
        )
        self._unseen_groups: set[str] = set()
        self._logged_groups: set[str] = set()
        try:
            if getattr(self.engine, "toolbox", None) is not None:
                self.engine.toolbox.context_provider = self.context_snapshot
        except Exception:
            pass

    def _note_members(self, data: dict, group: str) -> None:
        """把发言者/被 @ 的人记进本地名册；openid 是 QQ 群唯一能拿到的身份。

        名册只用于面板显示备注名和群发选人，不代表官方昵称；接口仍不返回昵称。
        """
        if getattr(self, "members", None) is None or not group:
            return
        author = (data or {}).get("author") or {}
        member = str(author.get("member_openid") or "").strip()
        if member:
            self.members.note(group, member, message=True)
        for item in (data or {}).get("mentions") or []:
            if not isinstance(item, dict) or item.get("is_you"):
                continue
            target = str(
                item.get("member_openid") or item.get("id") or item.get("openid") or ""
            ).strip()
            if target:
                self.members.note(group, target, message=False)

    async def on_ready(self):
        watchdog.mark()
        self.status.gateway(True)
        self.status.event("ready")
        log.info("已连接 QQ 网关，机器人 %s 就绪", self.config.appid)
        if self.notifier and not self._notify_task:
            self._notify_task = asyncio.create_task(self.notifier.run(self._send_active))
        if self.settings is not None and not self._brief_task:
            self._brief_task = asyncio.create_task(self._brief_loop())
        if self.settings is not None and not self._maint_task:
            self._maint_task = asyncio.create_task(self._maintenance_loop())
        if self.settings is not None and not self._alert_task:
            self._alert_task = asyncio.create_task(
                AlertService(self.config, self.settings, self.status).run(self._send_active)
            )
        if self.settings is not None and not self._proactive_task:
            self._proactive_task = asyncio.create_task(
                ProactiveService(self.config, self.settings, self.status).run(self._send_active)
            )
        if self.outbox is not None and (
            self._outbox_task is None or self._outbox_task.done()
        ):
            self._outbox_task = asyncio.create_task(self._outbox_loop())

    async def _outbox_loop(self) -> None:
        """网关就绪后立即尝试补发断网期间没发出去的回答，之后按退避轮询。"""
        while True:
            try:
                await self._deliver_outbox_once()
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("待补发队列处理异常")
            await asyncio.sleep(10)

    async def _deliver_outbox_once(self) -> int:
        if self.outbox is None:
            return 0
        pending = self.outbox.pending(limit=5)
        delivered = 0
        for row in pending:
            msg_id = row.get("msg_id") or ""
            group = row.get("group_openid") or ""
            if not msg_id or not group:
                self.outbox.mark_failed(row["id"], "missing msg_id/group")
                continue
            message = GroupMessage(
                self.api,
                msg_id,
                {
                    "id": msg_id,
                    "group_openid": group,
                    "author": {"member_openid": row.get("member_openid") or ""},
                    "content": "",
                    "attachments": [],
                },
            )
            try:
                meta: dict = {}
                send_kwargs: dict = {
                    "prefer_image": bool(row.get("prefer_image")),
                    "meta": meta,
                    "allow_outbox": False,
                }
                start_seq = int(row.get("start_seq") or 1)
                if start_seq > 1:
                    send_kwargs["start_seq"] = start_seq
                delivery = await self._send(
                    message,
                    row.get("text") or "",
                    row.get("question") or "",
                    row.get("status") or "",
                    **send_kwargs,
                )
            except Exception as exc:
                delivery = "failed"
                log.warning("补发异常 id=%s group=%s：%s", row["id"], group, exc)
            if delivery != "failed":
                self.outbox.mark_delivered(row["id"], delivery)
                delivered += 1
                log.info(
                    "已补发回答 id=%s group=%s delivery=%s attempts=%s",
                    row["id"],
                    group,
                    delivery,
                    int(row.get("attempts") or 0),
                )
                event_log.event(
                    event="outbox_delivered",
                    group=group,
                    delivery=delivery,
                    attempts=int(row.get("attempts") or 0),
                )
            else:
                self.outbox.mark_failed(row["id"], "send failed")
                log.warning("补发仍失败 id=%s group=%s", row["id"], group)
        return delivered

    def _record_maint(self, kind: str, ok: bool, started: float, detail: dict | None = None) -> None:
        metrics = getattr(self, "metrics", None)
        if metrics is None:
            return
        try:
            metrics.record_maintenance(
                kind, ok=ok, duration_ms=int((time.monotonic() - started) * 1000),
                detail=detail or {},
            )
        except Exception:
            pass

    async def _maintenance_loop(self) -> None:
        """定期维护：记忆清理/合并 + 未命中聚类成 FAQ 草稿（只生成草稿，不自动生效）。"""
        last_path = self.config.state_dir / "maintenance.json"
        while True:
            loop_started = time.monotonic()
            loop_detail: dict = {}
            try:
                bg_limit = int(self.settings.value("background_daily_model_limit") or 0)
                bg_used = self.metrics.background_calls_today() if self.metrics is not None else 0
                bg_ok = bg_limit <= 0 or bg_used < bg_limit
                loop_detail["background_budget"] = {
                    "limit": bg_limit, "used": bg_used, "ok": bg_ok,
                }
                today = time.strftime("%Y-%m-%d")
                last = ""
                if last_path.exists():
                    last = last_path.read_text(encoding="utf-8").strip()[:10]
                do_faq = (
                    last != today
                    and bool(self.settings.value("faq_draft_auto"))
                    and self.metrics is not None
                )
                result = await asyncio.to_thread(
                    operations.run_maintenance,
                    self.memory,
                    self.metrics if do_faq else None,
                    self.misses,
                    self.feedback,
                )
                loop_detail["maintenance"] = result
                if do_faq:
                    try:
                        last_path.write_text(today, encoding="utf-8")
                    except OSError:
                        pass
                    try:
                        await asyncio.to_thread(
                            operations.write_regression_candidates,
                            self.metrics,
                            self.config.state_dir / "eval_candidates.md",
                            self.feedback,
                        )
                    except Exception:
                        log.debug("回归题候选写入失败", exc_info=True)
                    if bg_ok and bool(self.settings.value("memory_candidate_auto")) and self.memory is not None:
                        try:
                            cand = await asyncio.to_thread(
                                operations.generate_memory_candidates,
                                self.memory, self.metrics, 3,
                                config=self.config, settings=self.settings,
                            )
                            if cand.get("created"):
                                log.info("记忆候选：新增 %s 条", cand["created"])
                            loop_detail["memory_candidates"] = cand
                        except Exception:
                            log.debug("记忆候选生成失败", exc_info=True)
                if bool(self.settings.value("faq_health_auto")) and getattr(self.status, "faq", None) is not None:
                    try:
                        health = await asyncio.to_thread(
                            operations.check_faq_health, self.status.faq
                        )
                        health_path = self.config.state_dir / "faq_health.json"
                        health_path.write_text(
                            json.dumps({"ts": time.time(), **health}, ensure_ascii=False),
                            encoding="utf-8",
                        )
                    except Exception:
                        log.debug("FAQ 健康巡检失败", exc_info=True)
                if any(result.values()):
                    log.info(
                        "定期维护：merged=%s pruned=%s drafts=%s",
                        result["merged"], result["pruned"], result["drafts"],
                    )
                if bg_ok and bool(self.settings.value("semantic_review_auto")) and self.metrics is not None:
                    try:
                        review = await asyncio.to_thread(
                            operations.run_semantic_reviews, self.status, 3
                        )
                        if review.get("reviewed") or review.get("failed"):
                            log.info(
                                "语义复核：reviewed=%s ok=%s bad=%s failed=%s",
                                review.get("reviewed"), review.get("ok"),
                                review.get("bad"), review.get("failed"),
                            )
                    except Exception:
                        log.debug("语义复核失败", exc_info=True)
                # 低频后台记忆整理：空闲会话 → 用户档案字段 + 待审核记忆候选；话题 → 模型总结。
                engine_obj = getattr(self.status, "engine", None) if self.status is not None else None
                model_healthy = bool(engine_obj._model_healthy()) if engine_obj is not None else False
                if bg_ok and model_healthy and self.memory is not None:
                    if (
                        bool(self.settings.value("memory_consolidate_auto"))
                        and getattr(self.status, "sessions", None) is not None
                    ):
                        t0 = time.monotonic()
                        try:
                            cons = await asyncio.to_thread(
                                operations.consolidate_sessions,
                                self.memory,
                                self.status.sessions,
                                getattr(self.status, "case_memory", None),
                                self.config,
                                self.settings,
                                limit=3,
                            )
                            loop_detail["consolidate"] = cons
                            self._record_maint("consolidate", True, t0, cons)
                            if any(cons.values()):
                                log.info(
                                    "会话记忆整理：sessions=%s cases=%s candidates=%s failed=%s",
                                    cons.get("sessions"), cons.get("cases"),
                                    cons.get("candidates"), cons.get("failed"),
                                )
                        except Exception as exc:
                            self._record_maint(
                                "consolidate", False, t0, {"error": type(exc).__name__}
                            )
                            log.debug("会话记忆整理失败", exc_info=True)
                    if bool(self.settings.value("topic_summary_auto")):
                        t0 = time.monotonic()
                        try:
                            tsum = await asyncio.to_thread(
                                operations.summarize_topics,
                                self.memory, self.config, self.settings, 3,
                            )
                            loop_detail["topics"] = tsum
                            self._record_maint(
                                "topics", bool(not tsum.get("failed")), t0, tsum
                            )
                            if tsum.get("updated") or tsum.get("failed"):
                                log.info(
                                    "话题总结：updated=%s failed=%s",
                                    tsum.get("updated"), tsum.get("failed"),
                                )
                        except Exception as exc:
                            self._record_maint(
                                "topics", False, t0, {"error": type(exc).__name__}
                            )
                            log.debug("话题总结失败", exc_info=True)
                if bool(self.settings.value("code_sync_auto")):
                    try:
                        st = await asyncio.to_thread(coderelease.status, self.config)
                        last_checked = float(st.get("checked_at") or 0)
                        if time.time() - last_checked >= 24 * 3600:
                            if st.get("writable"):
                                res = await asyncio.to_thread(coderelease.sync, self.config)
                                log.info(
                                    "release 代码同步：%s（changed=%s, files=%s）",
                                    res.get("tag"), res.get("changed"), res.get("files"),
                                )
                                engine = getattr(self.status, "engine", None)
                                if res.get("changed") and engine is not None:
                                    await asyncio.to_thread(engine.store.rebuild, force=True)
                            else:
                                log.debug("自动同步 release 代码跳过：同步目录不可写")
                    except Exception as exc:
                        log.warning("自动同步 release 代码失败", exc_info=True)
                self._record_maint("hourly", True, loop_started, loop_detail)
            except Exception as exc:
                self._record_maint(
                    "hourly", False, loop_started, {"error": str(exc)[:200]}
                )
                log.exception("定期维护失败")
            await asyncio.sleep(3600)

    async def _brief_loop(self) -> None:
        """每日简报/每周周报/健康巡检；时间/开关/群都在设置页改。"""
        last_path = self.config.state_dir / "brief.json"
        weekly_path = self.config.state_dir / "weekly.json"
        health_path = self.config.state_dir / "health.json"
        while True:
            try:
                today = time.strftime("%Y-%m-%d")
                last = ""
                if last_path.exists():
                    last = last_path.read_text(encoding="utf-8").strip()[:10]
                groups = [
                    g.strip()
                    for g in str(self.settings.value("brief_groups") or "").split(",")
                    if g.strip()
                ]
                announce = getattr(self.status, "announce", None)
                if groups and announce is not None and brief_mod.should_send(self.settings, last):
                    text = brief_mod.build(
                        self.interactions,
                        getattr(self.status, "auto", None).decisions
                        if getattr(self.status, "auto", None) else None,
                        self.feedback,
                        self.misses,
                    )
                    announce.enqueue(groups=groups, text=text, operator="brief")
                    last_path.write_text(today, encoding="utf-8")
                    log.info("日报已入队 groups=%s", len(groups))

                # 每周一生成上一轮周报
                if (
                    groups
                    and announce is not None
                    and bool(self.settings.value("weekly_enabled"))
                    and time.localtime().tm_wday == 0
                ):
                    last_week = weekly_path.read_text(encoding="utf-8").strip()[:10] if weekly_path.exists() else ""
                    if last_week != today:
                        text = await asyncio.to_thread(
                            operations.build_weekly_report,
                            self.metrics,
                            self.interactions,
                            getattr(self.status, "auto", None),
                            self.feedback,
                            self.misses,
                            days=7,
                        )
                        announce.enqueue(groups=groups, text=text, operator="weekly")
                        weekly_path.write_text(today, encoding="utf-8")
                        log.info("周报已入队 groups=%s", len(groups))

                # 健康巡检：仅在启用且发现异常时每天播报一次
                if (
                    groups
                    and announce is not None
                    and bool(self.settings.value("health_broadcast"))
                ):
                    last_health = health_path.read_text(encoding="utf-8").strip()[:10] if health_path.exists() else ""
                    if last_health != today:
                        snapshot = operations.health_snapshot(
                            self.status,
                            outbox=self.outbox,
                            metrics=self.metrics,
                            memory=self.memory,
                        )
                        if not snapshot["ok"]:
                            announce.enqueue(
                                groups=groups,
                                text=operations.quarantine_health_text(snapshot),
                                operator="health",
                            )
                            log.warning("健康巡检异常播报：%s", snapshot["issues"])
                        health_path.write_text(today, encoding="utf-8")
            except Exception:
                log.exception("日报/周报任务失败")
            await asyncio.sleep(300)

    async def on_error(self, event_method: str, *args, **kwargs):
        self.status.error(f"事件处理异常：{event_method}")
        log.exception("事件处理异常：%s", event_method)

    async def on_group_add_robot(self, event):
        group_id = getattr(event, "group_openid", "") or ""
        operator = getattr(event, "op_member_openid", "") or ""
        if group_id and operator and self.settings is not None:
            # 入群操作人大概率是群主/管理员，记下来当本群 owner（面板可改）
            self.settings.set_owner(group_id, operator)
        log.info("机器人入群 group=%s op=%s（可加入 QQBOT_GROUPS）", group_id, operator[-6:] if operator else "-")
        event_log.event(event="group_added", group=group_id)

    async def on_group_del_robot(self, event):
        group_id = getattr(event, "group_openid", "") or ""
        log.info("机器人退群 group=%s", group_id)
        event_log.event(event="group_removed", group=group_id)

    async def on_group_message_create(self, data):
        # 全量消息模式：@bot 的走问答；其余先给自动答疑观察/排队。
        _dump_payload("GROUP_MESSAGE_CREATE", data)
        group_id = str((data or {}).get("group_openid") or "")
        if group_id and self.config.group_allowed(group_id):
            self._note_members(data or {}, group_id)
            attachments = (data or {}).get("attachments") or []
            if getattr(self, "images", None) is not None and attachments:
                try:
                    await asyncio.to_thread(
                        self.images.capture, group_id,
                        str((data or {}).get("id") or ""),
                        str(((data or {}).get("author") or {}).get("member_openid") or ""),
                        attachments,
                    )
                except Exception as exc:
                    log.warning("群图缓存失败：%s", exc)
            author = (data or {}).get("author") or {}
            author_id = str(author.get("member_openid") or "")
            content = str((data or {}).get("content") or "")
            self.recent.put(
                group_id,
                str((data or {}).get("id") or ""),
                author_id,
                content,
                normalize_attachments((data or {}).get("attachments")),
                payload_msg_idx(data),
            )
            # 全量群消息也是上下文来源：记录群友关系和多主题线程（@ 消息稍后由 at 路径记，避免重复）。
            mentions_now = (data or {}).get("mentions") or []
            mentioned_bot = any(isinstance(m, dict) and m.get("is_you") for m in mentions_now)
            if not mentioned_bot and author_id and content.strip():
                self._observe_memory(group_id, author_id, content, topic=len(content) >= 6)
        if self.auto is not None:
            self.auto.observe(group_id, data or {})
        mentions = (data or {}).get("mentions") or []
        hit = next(
            (m for m in mentions if isinstance(m, dict) and m.get("is_you")),
            None,
        )
        if not hit:
            log.debug("群消息（未@bot）group=%s", group_id)
            if self.auto is not None and self.config.group_allowed(group_id):
                handled = await self.auto.welcome(group_id, data or {})
                if not handled:
                    self.auto.consider(group_id, data or {})
            return
        if hit.get("scope") == "all":
            log.info("群@全体成员（不触发答疑）group=%s", group_id)
            return
        message = GroupMessage(self.api, (data or {}).get("id"), data)
        # content 里 @ 会被替换成 <@member_openid>，去掉后再当问题。
        message.content = re.sub(r"<@[^>]+>", "", str(message.content or "")).strip()
        log.info("全量消息中检测到 @bot group=%s len=%s", group_id, len(message.content or ""))
        await self.on_group_at_message_create(message, data)

    async def _send_active(self, group_openid: str, content: str):
        await self.api.post_group_message(group_openid=group_openid, msg_type=0, content=content)
        if getattr(self, "recent", None) is not None and str(content or "").strip():
            try:
                self.recent.put(
                    group_openid,
                    f"bot-active-{time.time_ns()}",
                    "bot",
                    str(content or ""),
                    (),
                    "",
                )
            except Exception as exc:
                log.debug("记录主动消息失败：%s", type(exc).__name__)

    def context_snapshot(
        self,
        group_id: str,
        member_id: str,
        *,
        exclude_mid: str = "",
        since_minutes: int = 30,
        limit_messages: int = 15,
        keyword: str = "",
        include_images: bool = True,
        max_images: int = 8,
    ) -> dict:
        """read_group_context 工具的数据源：由模型按需读取最近群消息/截图，不做关键词猜测。"""
        if getattr(self, "recent", None) is None:
            return {"text": "", "images": [], "image_notes": [], "total_images": 0}
        window_cap = max(30, int(getattr(self.config, "group_context_window", 1440) or 1440))
        message_cap = max(20, int(getattr(self.config, "group_context_limit", 120) or 120))
        since_minutes = max(1, min(window_cap, int(since_minutes or 30)))
        limit_messages = max(1, min(message_cap, int(limit_messages or 15)))
        now = time.time()
        window = since_minutes * 60
        try:
            timeline = self.recent.timeline(group_id, before_ts=now, limit=300)
        except Exception:
            timeline = []
        picked = [
            m for m in timeline
            if m.mid != exclude_mid
            and now - m.ts <= window
            and ((m.content or "").strip() or m.attachments)
        ]
        kw = (keyword or "").strip().lower()
        if kw:
            picked = [m for m in picked if kw in (m.content or "").lower()]
        picked = picked[-limit_messages:]
        if not picked:
            scope = f"最近 {window // 60} 分钟"
            if kw:
                scope += f"包含「{keyword}」的"
            return {
                "text": f"{scope}没有找到群消息记录。",
                "images": [],
                "image_notes": [],
                "total_images": 0,
            }
        labels: dict[str, str] = {}

        def label(author: str) -> str:
            if author == "bot":
                return "MeowBot"
            if author == member_id:
                return "提问者"
            if author in labels:
                return labels[author]
            alias = ""
            try:
                item = (
                    self.members.get(group_id, author)
                    if getattr(self, "members", None) is not None else None
                )
                alias = str((item or {}).get("alias") or "").strip()
            except Exception:
                alias = ""
            if not alias:
                alias = f"群友{len(labels) + 1}"
            labels[author] = alias
            return alias

        lines: list[str] = []
        message_by_id: dict[str, CachedMessage] = {}
        for m in picked:
            message_by_id[m.mid] = m
            content = re.sub(r"<@[^>]+>", "@群友", (m.content or "").strip())
            n_img = sum(
                1 for a in (m.attachments or ())
                if str((a or {}).get("content_type") or "").startswith("image/")
            )
            if n_img:
                content = f"{content} [图片×{n_img}]".strip() if content else f"[图片×{n_img}]"
            elif not content:
                content = "[附件]" if m.attachments else "（空消息）"
            lines.append(
                f"- {time.strftime('%H:%M', time.localtime(m.ts))} {label(m.author)}：{content[:800]}"
            )
        note = (
            f"群里最近消息（最近 {window // 60} 分钟，按时间顺序，共 {len(picked)} 条）：\n"
            + "\n".join(lines)
        )
        images: list[str] = []
        image_notes: list[str] = []
        total_images = 0
        if include_images and getattr(self, "images", None) is not None:
            try:
                ids = set(message_by_id.keys())
                cached = self.images.recent(group_id, since=now - window, limit=160)
                selected = [item for item in reversed(cached) if item["message_id"] in ids]
                total_images = len(selected)
                if selected:
                    limit = max(1, min(12, int(max_images or 8)))
                    shown = selected[-limit:]
                    attachments = [item["attachment"] for item in shown]
                    images = media.fetch_image_data_urls(
                        attachments,
                        max_images=limit,
                        compress=True,
                        max_side=1600,
                    )
                    for idx, item in enumerate(shown[: len(images)]):
                        m = message_by_id.get(item["message_id"])
                        author = label(m.author) if m else "群友"
                        clock = time.strftime("%H:%M", time.localtime(item.get("ts") or (m.ts if m else now)))
                        image_notes.append(
                            f"{clock} {author} 的截图（消息 {item['message_id'][-6:]}）"
                        )
                    if total_images > len(images):
                        note += (
                            f"\n（这段时间共有 {total_images} 张图，本次附上最近 {len(images)} 张，"
                            "可缩小 since_minutes 或加 keyword 精确筛选）"
                        )
                    elif images:
                        note += f"\n（已附带最近 {len(images)} 张截图）"
            except Exception as exc:
                log.debug("群截图上下文失败：%s", type(exc).__name__)
        return {
            "text": note,
            "images": images,
            "image_notes": image_notes,
            "total_images": total_images,
        }

    def _miss_context(self, group: str, member: str, question: str, answer) -> dict:
        """未命中草稿的现场数据：最近消息、群底图片、机器人回答。"""
        ctx: dict = {
            "group": group,
            "group_name": _group_name(group),
            "user": member,
            "question": question,
            "status": (getattr(answer, "meta", {}) or {}).get("status") or "",
            "top": (getattr(answer, "meta", {}) or {}).get("top") or "",
            "score": float((getattr(answer, "meta", {}) or {}).get("top_score") or 0),
            "answer": getattr(answer, "text", "") or "",
        }
        try:
            item = self.members.get(group, member) if getattr(self, "members", None) is not None else None
            if item and item.get("alias"):
                ctx["user_label"] = item["alias"]
        except Exception:
            pass
        try:
            timeline = self.recent.timeline(group, limit=8) if self.recent else []
            ctx["recent"] = [
                {
                    "time": time.strftime("%H:%M:%S", time.localtime(m.ts)),
                    "user": "bot" if m.author == "bot" else m.author,
                    "label": "MeowBot" if m.author == "bot" else "",
                    "text": m.content,
                }
                for m in timeline
                if (m.content or "").strip()
            ]
        except Exception:
            ctx["recent"] = []
        # 对话最近两分钟内的消息优先；图片按群级缓存取（24h 内仍可引用）
        try:
            if getattr(self, "images", None) is not None:
                ctx["images"] = [
                    {
                        "message_id": img["message_id"],
                        "filename": img["filename"],
                        "size": img["size"],
                        "ts": img["ts"],
                    }
                    for img in self.images.recent(group, since=time.time() - 300, limit=5)
                ]
        except Exception:
            ctx["images"] = []
        return ctx

    def _setting(self, key: str, group: str, default):
        """运行期配置（面板/群内命令可改），异常时退回 .env 默认值。"""
        settings = getattr(self, "settings", None)
        if settings is None:
            return default
        try:
            return settings.value(key, group)
        except Exception:
            return default

    async def _send_auto(self, raw: dict, text: str, question: str, status: str):
        """自动答疑的发送入口：复用 _send，被动回复原消息（不占主动额度）。

        返回 (delivery, meta)：meta 带 reply_id / card_path，自动答详情抽屉要用。
        """
        data = raw or {}
        message = GroupMessage(self.api, data.get("id"), data)
        message.content = re.sub(r"<@[^>]+>", "", str(message.content or "")).strip()
        meta: dict = {}
        # 入群欢迎只发一条短文本，不渲染卡片图
        delivery = await self._send(
            message, text, question, status, prefer_image=status != "welcome", meta=meta
        )
        metrics = getattr(self, "metrics", None)
        if metrics is not None and status != "welcome":
            try:
                metrics.record_eval(
                    group=str(data.get("group_openid") or ""),
                    user=str((data.get("author") or {}).get("member_openid") or ""),
                    question=question,
                    answer=text,
                    meta={"status": status, "total_ms": 0},
                    source="auto",
                )
            except Exception:
                log.debug("自动答记录自评失败", exc_info=True)
        return delivery, meta

    def _observe_memory(self, group: str, member: str, text: str, *, topic: bool = True) -> None:
        if getattr(self, "memory", None) is None or not group or not member:
            return
        try:
            is_admin = self._is_privileged(group, member)
            self.memory.observe_user(group, member, is_admin=is_admin)
            if topic and len((text or "").strip()) >= 6:
                self.memory.observe_topic(group, member, text)
        except Exception as exc:
            log.debug("群记忆观察失败：%s", type(exc).__name__)

    def _is_privileged(self, group: str, member: str) -> bool:
        settings = getattr(self, "settings", None)
        if settings is not None:
            try:
                if settings.is_privileged(group, member):
                    return True
            except Exception:
                pass
        try:
            return bool(self.engine.toolbox.is_admin(member))
        except Exception:
            return False

    async def _admin_file_command(
        self, message: GroupMessage, group_id: str, member_id: str, text: str
    ) -> bool:
        """管理员群内导出文件：发日志 / 导出配置 / 导出记忆 / 导出FAQ。"""
        if not self._is_privileged(group_id, member_id):
            return False
        cmd = re.sub(r"\s+", "", text or "").lower()
        if cmd not in (
            "发日志", "导出日志", "日志文件",
            "导出配置", "发配置",
            "导出记忆", "发记忆",
            "导出faq", "发faq",
        ):
            return False
        stamp = time.strftime("%Y%m%d-%H%M")
        filename = "meow-export.txt"
        settings = getattr(self, "settings", None)
        memory = getattr(self, "memory", None)
        status = getattr(self, "status", None)
        config = getattr(self, "config", None)
        try:
            if cmd in ("发日志", "导出日志", "日志文件"):
                log_path = getattr(config, "log_path", None)
                payload = "(没有日志文件)"
                if log_path is not None:
                    path = Path(log_path).with_suffix(".log")
                    try:
                        size = path.stat().st_size
                        with path.open("rb") as fh:
                            fh.seek(max(0, size - 512 * 1024))
                            payload = fh.read().decode("utf-8", "ignore")
                    except OSError:
                        payload = "(没有日志文件)"
                filename, data = f"meowbot-{stamp}.txt", payload.encode("utf-8")
            elif cmd in ("导出配置", "发配置"):
                exported = (
                    settings.export_config(include_secrets=False)
                    if settings is not None else {}
                )
                filename = f"meow-config-{stamp}.json"
                data = json.dumps(exported, ensure_ascii=False, indent=2).encode("utf-8")
            elif cmd in ("导出记忆", "发记忆"):
                exported = (
                    memory.export(group_id) if memory is not None else "{}"
                )
                filename = f"meow-memory-{stamp}.json"
                data = str(exported).encode("utf-8")
            else:
                faq = getattr(status, "faq", None)
                exported = faq.export_bundle() if faq is not None else "{}"
                filename = f"meow-faq-{stamp}.json"
                data = str(exported).encode("utf-8")
            info = await richmedia.upload_document(
                self.api, group_id, filename, data
            )
            if info:
                sent = await richmedia.send_file(
                    self.api, group_id, info, message.id, 1, reference_id=message.id
                )
                if sent:
                    return True
            await self._send(
                message,
                "文件没发出去（上传接口返回失败或文件过大），可以到控制台日志页下载。",
                prefer_image=False,
            )
        except Exception:
            log.exception("管理员文件导出失败 cmd=%s", cmd)
            await self._send(message, "导出失败，请到控制台查看。", prefer_image=False)
        return True

    def _session_key(self, group_id: str, member_id: str) -> str:
        fn = getattr(getattr(self, "engine", None), "session_key_for", None)
        if callable(fn):
            try:
                return str(fn(group_id, member_id) or "")
            except Exception:
                pass
        return f"{group_id}:{member_id}"

    def _user_memory_command(self, group_id: str, member_id: str, text: str) -> str:
        """群友个人记忆命令：只作用于当前群+当前群友，不触碰群记忆/共享知识。"""
        q = re.sub(r"\s+", "", str(text or "")).lower()
        if not q:
            return ""
        if q in ("忘记我", "忘记我的记忆", "清空我的记忆", "删除我的记忆", "/忘记我", "/forgetme"):
            notes = 0
            memory = getattr(self, "memory", None)
            if memory is not None:
                try:
                    notes = memory.delete_user_notes(group_id, member_id)
                except Exception:
                    notes = 0
            case_cleared = 0
            status = getattr(self, "status", None)
            case_store = getattr(status, "case_memory", None) if status is not None else None
            if case_store is not None:
                try:
                    case_store.clear(group_id, member_id)
                    case_cleared = 1
                except Exception:
                    case_cleared = 0
            sessions = getattr(status, "sessions", None) if status is not None else None
            if sessions is not None:
                try:
                    skey = self._session_key(group_id, member_id)
                    if skey and not skey.endswith(":__group__"):
                        sessions.clear(skey)
                except Exception:
                    pass
            detail = f"个人记忆 {notes} 条" + ("和排障档案" if case_cleared else "和短期对话")
            return f"已清除你在本群的{detail}；群级记忆和共享知识不受影响。"
        if q in ("我的记忆", "查看我的记忆", "/我的记忆"):
            memory = getattr(self, "memory", None)
            if memory is None:
                return "个人记忆没开。"
            try:
                items = memory.list_memories(group_id, user=member_id, limit=100)
            except Exception:
                items = []
            count = len([m for m in items if m.get("kind") == "user_note"])
            return f"你在本群有 {count} 条个人记忆。发送「忘记我」可全部清除。"
        return ""

    async def _answer_with_ack(
        self,
        message: GroupMessage,
        group_id: str,
        member_id: str,
        question: str,
        images: list[str],
        current_question: str = "",
        message_id: str = "",
    ):
        """模型/工具慢时先回一句“稍等”，完成后从下一个 msg_seq 补最终答案。"""
        loop = asyncio.get_running_loop()
        task_start = getattr(self.status, "task_start", None) if self.status is not None else None
        task_end = getattr(self.status, "task_end", None) if self.status is not None else None
        task_id = task_start("answer", group_id, question) if callable(task_start) else 0
        if current_question and current_question.strip() != question.strip():
            fut = loop.run_in_executor(
                None,
                lambda: self.engine.answer(
                    group_id, member_id, question, images,
                    current_question=current_question,
                    message_id=message_id,
                ),
            )
        else:
            fut = loop.run_in_executor(
                None,
                lambda: self.engine.answer(
                    group_id, member_id, question, images,
                    message_id=message_id,
                ),
            )
        ack_enabled = bool(self._setting("ack_enabled", group_id, True))
        try:
            ack_delay = float(
                self._setting(
                    "ack_delay", group_id, getattr(self.config, "ack_delay_sec", 15.0)
                )
            )
        except (TypeError, ValueError):
            ack_delay = 15.0
        acked = False
        try:
            if ack_enabled and ack_delay > 0 and message.id:
                try:
                    answer = await asyncio.wait_for(asyncio.shield(fut), timeout=ack_delay)
                    if task_id and callable(task_end):
                        task_end(task_id, "done", getattr(answer, "meta", {}).get("status", ""))
                    return answer, 1
                except asyncio.TimeoutError:
                    # 刚好在阈值边界完成时不要再多此一举先发“马上”，否则两秒内连发两条。
                    if fut.done():
                        answer = await fut
                        if task_id and callable(task_end):
                            task_end(task_id, "done", getattr(answer, "meta", {}).get("status", ""))
                        return answer, 1
                    try:
                        await self._send(
                            message,
                            humanize.ack_text(),
                            prefer_image=False,
                            allow_outbox=False,
                        )
                        acked = True
                    except Exception:
                        log.debug("长任务回执发送失败", exc_info=True)
            answer = await fut
            if task_id and callable(task_end):
                task_end(task_id, "done", getattr(answer, "meta", {}).get("status", ""))
        except Exception as exc:
            if task_id and callable(task_end):
                task_end(task_id, "failed", str(exc))
            raise
        return answer, (2 if acked else 1)

    async def _admin_command(self, group_id: str, member_id: str, text: str) -> str:
        """管理员的记忆/FAQ/看板群内命令；普通群友返回空串走正常问答。"""
        if not self._is_privileged(group_id, member_id):
            return ""
        q = (text or "").strip()
        if not q:
            return ""
        # 管理员自然语言改配置：先给 diff 预览，回复「确认配置」后才写入并审计。
        pending_key = (group_id, member_id)
        pending_map = getattr(self, "_pending_config", None)
        if pending_map is None:
            pending_map = {}
            self._pending_config = pending_map
        if q in ("确认配置", "确认修改", "确认设置"):
            pending = pending_map.pop(pending_key, None)
            if not pending or self.settings is None:
                return "当前没有待确认的配置修改。"
            try:
                old = self.settings.value(pending["key"], pending.get("group"))
                new = self.settings.set(
                    pending["key"], pending["value"], pending.get("group"), by=member_id
                )
                label = self.settings.specs[pending["key"]].label
                return (
                    f"已生效：{'本群' if pending.get('group') else '全局'}「{label}」"
                    f"{old!r} → {new!r}（{pending.get('display') or ''}）"
                )
            except Exception as exc:
                return f"配置失败：{exc}"
        if q in ("取消配置", "取消修改", "取消设置"):
            removed = pending_map.pop(pending_key, None)
            return "已取消配置修改。" if removed else "当前没有待确认的配置修改。"
        if (
            self.settings is not None
            and bool(self.settings.value("nl_config_enabled", group_id))
        ):
            change = parse_nl_config(q)
            if change:
                key = str(change["key"])
                spec = self.settings.specs.get(key)
                if spec is None:
                    return ""
                scope_group = group_id if spec.per_group else None
                old = self.settings.value(key, scope_group)
                pending_map[pending_key] = {
                    **change,
                    "group": scope_group,
                }
                return (
                    f"准备把{'本群' if scope_group else '全局'}「{spec.label}」"
                    f"从 {old!r} 改为 {change.get('display') or change.get('value')!r}。\n"
                    "确认请回复「确认配置」，取消请回复「取消配置」。"
                )
        m = re.match(r"^记住\s+(.+)$", q, re.S)
        if m and self.memory is not None:
            content = m.group(1).strip()
            if len(content) < 2:
                return "要记什么？发「记住 内容」"
            self.memory.add_memory(group_id, content, kind="fact", source="admin", pinned=True)
            return f"记住了：{content[:120]}"
        if q in ("群记忆", "记忆"):
            if self.memory is None:
                return "群记忆没开。"
            items = self.memory.list_memories(group_id, limit=8)
            topics = self.memory.topic_context(group_id, "", limit=4)
            lines = []
            if items:
                lines.append("群记忆：")
                for item in items:
                    pin = "📌" if item["pinned"] else ""
                    lines.append(f"#{item['id']}{pin} {item['content'][:120]}")
            if topics:
                lines.append("最近话题：")
                lines.extend(f"- {t['title'][:50]}" for t in topics)
            return "\n".join(lines) if lines else "这个群还没有长期记忆。"
        m = re.match(r"^忘记\s*#?(\d+)$", q)
        if m and self.memory is not None:
            ok = self.memory.delete_memory(int(m.group(1)), group_id)
            return "已删除。" if ok else "没找到这条记忆（或不属于本群）。"
        if q in ("FAQ草稿", "faq草稿"):
            if self.metrics is None:
                return "FAQ 草稿没开。"
            created = self.metrics.generate_faq_drafts(self.misses, self.feedback, limit=5)
            drafts = self.metrics.list_faq_drafts("draft", limit=8)
            if not drafts:
                return "暂时没有新的 FAQ 草稿。"
            lines = ["待审核 FAQ 草稿："]
            for d in drafts[:8]:
                ans = "（待补答案）" if not d["answer"].strip() else d["answer"][:60]
                lines.append(f"#{d['id']} {d['question'][:80]}｜{ans}")
            if created:
                lines.append(f"本次新生成 {len(created)} 条；可用「通过FAQ 编号 答案」入库。")
            else:
                lines.append("用「通过FAQ 编号 答案」入库。")
            return "\n".join(lines)
        m = re.match(r"^通过\s*FAQ\s*#?(\d+)(?:\s+(.+))?$", q, re.I | re.S)
        if m and self.metrics is not None and self.status is not None:
            draft_id = int(m.group(1))
            extra = (m.group(2) or "").strip()
            draft = self.metrics.get_faq_draft(draft_id)
            if not draft:
                return "没找到这条 FAQ 草稿。"
            answer = extra or draft["answer"]
            if len(answer) < 8:
                return "这条草稿还没答案，发「通过FAQ 编号 答案内容」。"
            faq = getattr(self.status, "faq", None)
            if faq is not None:
                try:
                    faq.add(draft["question"], answer, group=group_id, by=member_id, source="qq_draft")
                except ValueError as exc:
                    return f"入库失败：{exc}"
            self.metrics.update_faq_draft(draft_id, answer=answer, status="approved")
            return f"已收录 FAQ：{draft['question'][:80]}"
        if q in ("评测看板", "看板", "数据看板", "周报", "运营周报"):
            if q in ("周报", "运营周报"):
                if self.metrics is None:
                    return "运营周报没开。"
                return operations.build_weekly_report(
                    self.metrics, self.interactions, getattr(self.status, "auto", None),
                    self.feedback, self.misses, days=7,
                )
            if self.metrics is None:
                return "评测看板没开。"
            data = build_dashboard(
                self.metrics, self.feedback, self.interactions, days=7, group=group_id
            )
            if not data.get("total"):
                return "最近 7 天还没有问答数据。"
            def pct(v):
                return "-" if v is None else f"{round(v * 100)}%"
            return (
                f"近 7 天问答 {data['total']} 次：\n"
                f"模型回答率 {pct(data.get('model_rate'))}，降级率 {pct(data.get('degrade_rate'))}，"
                f"引用可验证 {pct(data.get('citation_accuracy'))}，自评通过 {pct(data.get('selfcheck_pass_rate'))}\n"
                f"平均 {data.get('avg_ms', 0)}ms，P95 {data.get('p95_ms', 0)}ms"
            )
        return ""

    async def _send(
        self,
        message: GroupMessage,
        text: str,
        question: str = "",
        status: str = "",
        prefer_image: bool = True,
        meta: dict | None = None,
        allow_outbox: bool = True,
        start_seq: int = 1,
    ) -> str:
        tried_image = False
        start_seq = max(1, int(start_seq or 1))
        group = message.group_openid
        try:
            if self.settings is not None and bool(self._setting("output_redact", group, True)):
                text = safety.redact_output(text)
        except Exception:
            pass
        original_text = text
        outbox_row = 0
        if (
            allow_outbox
            and getattr(self, "outbox", None) is not None
            and message.id
            and original_text
        ):
            try:
                # 先落盘再发送：即使发送途中进程被 watchdog 重启，回答也能恢复后补发。
                outbox_row = self.outbox.enqueue(
                    group=group,
                    member=self._member_id(message),
                    msg_id=message.id,
                    text=original_text,
                    question=question,
                    status=status,
                    prefer_image=prefer_image,
                    start_seq=start_seq,
                    next_retry_ts=time.time() + 45.0,
                )
            except Exception:
                log.exception("写入待补发队列失败 group=%s", group)
        image_reply = self._setting("image_reply", group, self.config.image_reply)
        image_min = int(
            self._setting("image_min_chars", group, self.config.image_min_chars)
        )
        if prefer_image and render.want_image(text, image_reply, image_min):
            # 图片占当前 seq；失败也从下一个 seq 开始，避免“重复发送”
            tried_image = True
            if await self._send_image(
                message, text, question, status, meta=meta, start_seq=start_seq
            ):
                if outbox_row:
                    try:
                        self.outbox.mark_delivered(outbox_row, "image")
                    except Exception:
                        log.exception("标记待补发已送达失败 id=%s", outbox_row)
                return "image"
            start_seq += 1
        script_reply = _wants_script_reply(question)
        if script_reply:
            # 能提取出脚本正文时优先发 .ps1/.bat 文件附件，避免长脚本分段/截断；
            # 提取或上传失败再回退下面的纯文本分段。
            if await self._send_script_file(
                message, text, question, status, meta=meta, start_seq=start_seq
            ):
                if outbox_row:
                    try:
                        self.outbox.mark_delivered(outbox_row, "file")
                    except Exception:
                        log.exception("标记待补发已送达失败 id=%s", outbox_row)
                return "file"
            start_seq += 1
        # 文本兜底时补一句评价指引：群友不知道可以引用回复发「赞/踩」
        body = text
        if question and status not in ("quota", "blocked", "empty") and not _wants_script_reply(question):
            body = f"{text}\n\n（引用本条回复发「赞」或「踩」可评价）"
        segment_len = int(self._setting("segment_len", group, self.config.segment_len))
        max_segments = int(self._setting("max_segments", group, self.config.max_segments))
        if script_reply:
            # 脚本/命令是给人复制的，允许多发一段，避免末尾被截断。
            max_segments = max(max_segments, 4)
        segments = split_reply(body, segment_len, max_segments)
        sent_any = False
        for idx, segment in enumerate(segments):
            seq = start_seq + idx
            try:
                # msg_seq 必须随同一条被动回复递增，否则后续分段会被丢弃
                sent = await self._reply_text(
                    message,
                    segment,
                    seq,
                    with_mention=(idx == 0 and status != "welcome") and not script_reply,
                    plain=script_reply,
                )
                sent_id, ref_idx = self._sent_info(sent)
                if sent_id:
                    if meta is not None and not meta.get("reply_id"):
                        meta["reply_id"] = sent_id
                    self.recent.put(message.group_openid, sent_id, "bot", segment, (), ref_idx)
                    if self.feedback and question:
                        self.feedback.record_answer(message.group_openid, sent_id, question, status)
                    sent_any = True
                else:
                    log.warning("发送文本无返回 id group=%s seq=%s", message.group_openid, seq)
                    if sent is None:
                        break
            except Exception:
                log.exception("发送分段失败 group=%s seq=%s", message.group_openid, seq)
                break
        if not sent_any:
            if outbox_row:
                try:
                    self.outbox.mark_failed(outbox_row, "send failed")
                except Exception:
                    log.exception("标记待补发失败 id=%s", outbox_row)
            elif allow_outbox and getattr(self, "outbox", None) is not None:
                try:
                    row_id = self.outbox.enqueue(
                        group=group,
                        member=self._member_id(message),
                        msg_id=message.id or "",
                        text=original_text,
                        question=question,
                        status=status,
                        prefer_image=prefer_image,
                        start_seq=start_seq,
                    )
                    if row_id:
                        log.info(
                            "发送失败已入待补发队列 group=%s mid=%s id=%s",
                            group,
                            message.id,
                            row_id,
                        )
                        event_log.event(event="outbox_enqueued", group=group)
                except Exception:
                    log.exception("写入待补发队列失败 group=%s", group)
            return "failed"
        delivery = "text_fallback" if tried_image else "text"
        if outbox_row:
            try:
                self.outbox.mark_delivered(outbox_row, delivery)
            except Exception:
                log.exception("标记待补发已送达失败 id=%s", outbox_row)
        return delivery

    @staticmethod
    def _member_id(message) -> str:
        author = getattr(message, "author", None)
        return str(getattr(author, "member_openid", "") or "").strip()

    @staticmethod
    def _sent_info(sent) -> tuple[str, str]:
        if isinstance(sent, dict):
            sent_id = str(sent.get("id") or "")
            ref_idx = str(((sent.get("ext_info") or {}) if isinstance(sent.get("ext_info"), dict) else {}).get("ref_idx") or "")
            return sent_id, ref_idx
        return str(getattr(sent, "id", "") or ""), ""

    async def _reply_text(
        self,
        message: GroupMessage,
        content: str,
        seq: int,
        with_mention: bool = True,
        plain: bool = False,
    ):
        """发文本；有提问者 openid 时优先用 markdown 渲染 @，失败自动回退纯文本。"""
        member = self._member_id(message)
        tag = richmedia.mention_tag(member) if (with_mention and member and not plain) else ""
        if tag and getattr(self, "_mention_markdown_ok", True):
            try:
                sent = await richmedia.send_markdown(
                    self.api,
                    message.group_openid,
                    f"{tag} {content}",
                    message.id,
                    seq,
                    reference_id=message.id,
                )
                sent_id, _ = self._sent_info(sent)
                if sent_id:
                    return sent
                if sent is None:
                    # 请求超时：多半是出口网络抖动，别再用纯文本多等一轮，交给补发队列。
                    return None
                log.warning(
                    "markdown @ 回复无返回 id，回退纯文本 group=%s seq=%s",
                    message.group_openid,
                    seq,
                )
            except Exception as exc:
                name = type(exc).__name__
                low = str(exc).lower()
                if isinstance(exc, asyncio.TimeoutError) or "timeout" in low or "timed" in low:
                    log.warning("markdown @ 回复超时 group=%s：%s", message.group_openid, exc)
                    return None
                # 权限/能力类错误（例如当前机器人没开被动 markdown）：本进程后续直接走纯文本。
                self._mention_markdown_ok = False
                log.warning(
                    "markdown @ 回复失败（%s），后续回退纯文本 group=%s：%s",
                    name,
                    message.group_openid,
                    exc,
                )
        # 纯文本兜底：也带 message_reference 引用提问者；不支持时再退回 botpy 普通回复
        try:
            sent = await richmedia.send_text(
                self.api,
                message.group_openid,
                content,
                message.id,
                seq,
                reference_id=message.id,
            )
            sent_id, _ = self._sent_info(sent)
            if sent_id:
                return sent
            if sent is None:
                log.warning(
                    "纯文本引用回复超时 group=%s seq=%s", message.group_openid, seq
                )
                return None
            log.warning(
                "纯文本引用回复无返回 id，回退普通回复 group=%s seq=%s",
                message.group_openid,
                seq,
            )
        except Exception as exc:
            low = str(exc).lower()
            if isinstance(exc, asyncio.TimeoutError) or "timeout" in low or "timed" in low:
                log.warning("纯文本引用回复超时 group=%s：%s", message.group_openid, exc)
                return None
            log.warning(
                "纯文本引用回复失败（%s），回退普通回复 group=%s：%s",
                type(exc).__name__,
                message.group_openid,
                exc,
            )
        return await message.reply(content=content, msg_seq=seq)

    def _record_card_sent(
        self,
        message: GroupMessage,
        sent_id: str,
        png: bytes,
        ref_idx: str,
        text: str,
        question: str,
        status: str,
        meta: dict | None = None,
    ) -> None:
        # 卡片图落盘：群友引用这张图问“图片是什么内容”时，直接把原图再喂给模型
        local_path = self._save_card(sent_id, png)
        if meta is not None:
            meta["reply_id"] = sent_id
            meta["card_path"] = local_path
        attachments = (
            (
                {
                    "content_type": "image/png",
                    "url": "",
                    "local_path": local_path,
                    "size": len(png),
                },
            )
            if local_path
            else ()
        )
        self.recent.put(message.group_openid, sent_id, "bot", text[:300], attachments, ref_idx)
        if self.feedback and question:
            self.feedback.record_answer(message.group_openid, sent_id, question, status)

    async def _send_image(
        self,
        message: GroupMessage,
        text: str,
        question: str,
        status: str,
        meta: dict | None = None,
        start_seq: int = 1,
    ) -> bool:
        """渲染卡片图，以原生富媒体图片（msg_type=7）发送。

        QQ 手机端不渲染 Markdown 内嵌的 qqbot-media:// 图片（只显示 alt 文本），
        但原生富媒体消息支持 media 图片 + content 配文同条展示（手机/电脑实测均可）。
        因此把卡片图和「参考」链接文本合并进同一条消息；自动答状态只发图。
        任一步失败返回 False，由调用方回退文本。
        """
        try:
            png = await asyncio.to_thread(
                render.render_png,
                text,
                font_path=self.config.card_font,
                mono_path=self.config.card_mono,
                icon_path=self.config.card_icon,
            )
        except Exception:
            log.exception("卡片渲染失败，回退文本 group=%s", message.group_openid)
            return False
        member = self._member_id(message)
        refs = _refs_text(text)
        caption = refs if status != "auto" else ""
        # 原生富媒体消息：手机 QQ / 电脑 QQ 都能展示图片，content 配文可同条显示参考链接。
        info = await richmedia.upload_image(self.api, message.group_openid, png)
        if not info:
            return False
        try:
            sent = await richmedia.send_image(
                self.api,
                message.group_openid,
                info,
                message.id,
                start_seq,
                reference_id=message.id,
                content=caption,
            )
        except Exception:
            log.exception("发图失败，回退文本 group=%s", message.group_openid)
            return False
        sent_id, ref_idx = self._sent_info(sent)
        if not sent_id:
            # botpy 遇到超时直接返回 None，不抛异常；没拿到 id 说明图没发出去，回退文本
            log.warning("发图无返回 id，回退文本 group=%s", message.group_openid)
            return False
        self._record_card_sent(message, sent_id, png, ref_idx, text, question, status, meta)
        log.info(
            "已发图文卡片 group=%s bytes=%s caption=%s",
            message.group_openid, len(png), bool(caption),
        )
        return True

    async def _send_script_file(
        self,
        message: GroupMessage,
        text: str,
        question: str,
        status: str,
        meta: dict | None = None,
        start_seq: int = 1,
    ) -> bool:
        """把回答中的脚本提取为 .ps1/.bat 附件发送；失败返回 False 由调用方回退文本。"""
        doc = script_delivery.extract_script(text)
        if not doc:
            return False
        filename = doc["filename"]
        data = doc["code"].encode("utf-8")
        try:
            info = await richmedia.upload_document(
                self.api, message.group_openid, filename, data
            )
        except Exception:
            log.warning("脚本附件上传失败 group=%s", message.group_openid, exc_info=True)
            return False
        if not info:
            return False
        caption = doc.get("summary") or (
            f"已生成 {filename}；运行前请先看清脚本内容，重要数据先备份。"
        )
        if len(caption) > 800:
            caption = caption[:800].rstrip() + "…"
        try:
            sent = await richmedia.send_file(
                self.api,
                message.group_openid,
                info,
                message.id,
                start_seq,
                reference_id=message.id,
                content=caption,
            )
        except Exception:
            log.warning("脚本附件发送失败 group=%s", message.group_openid, exc_info=True)
            return False
        sent_id, ref_idx = self._sent_info(sent)
        if not sent_id:
            log.warning("脚本附件无返回 id，回退文本 group=%s", message.group_openid)
            return False
        if meta is not None:
            if not meta.get("reply_id"):
                meta["reply_id"] = sent_id
            meta["script_file"] = filename
        self.recent.put(
            message.group_openid, sent_id, "bot", f"[脚本] {filename}\n{caption}", (), ref_idx
        )
        if self.feedback and question:
            self.feedback.record_answer(
                message.group_openid, sent_id, question, status
            )
        log.info("已发脚本附件 group=%s file=%s bytes=%s", message.group_openid, filename, len(data))
        return True

    def _save_card(self, sent_id: str, png: bytes) -> str:
        cards = self.config.state_dir / "cards"
        try:
            cards.mkdir(parents=True, exist_ok=True)
            path = cards / (hashlib.sha1(sent_id.encode("utf-8")).hexdigest()[:16] + ".png")
            path.write_bytes(png)
            files = sorted(cards.glob("*.png"), key=lambda p: p.stat().st_mtime, reverse=True)
            for old in files[100:]:
                old.unlink(missing_ok=True)
            return str(path)
        except OSError as exc:
            log.warning("卡片图落盘失败：%s", exc)
            return ""

    def _resolve_quote(self, group_id: str, data: dict) -> tuple[CachedMessage | None, str]:
        """按“id → ref_msg_idx → msg_elements”顺序找被引用消息，返回 (消息, 命中方式)。"""
        ref_id, ref_idx = reference(data)
        if ref_id:
            item = self.recent.get(group_id, ref_id)
            if item:
                return item, "id"
        if ref_idx:
            item = self.recent.get_by_idx(group_id, ref_idx)
            if item:
                log.info("按 ref_msg_idx 命中引用 group=%s idx=%s", group_id, ref_idx)
                return item, "idx"
        quoted = quoted_from_elements(data)
        if quoted:
            return (
                CachedMessage(
                    group=group_id,
                    mid=quoted.mid,
                    author=quoted.author,
                    content=quoted.content,
                    attachments=quoted.attachments,
                    ts=time.time(),
                ),
                "element",
            )
        return None, ""

    async def on_group_at_message_create(self, message: GroupMessage, raw: dict | None = None):
        group_id = message.group_openid or ""
        member_id = getattr(message.author, "member_openid", "") or ""
        message_id = message.id or message.event_id or ""
        question = (message.content or "").strip()
        user_question = question
        data = raw if isinstance(raw, dict) and raw else _raw_from_message(message)
        if raw is None:
            _dump_payload("GROUP_AT_MESSAGE_CREATE", data)
            if group_id and self.config.group_allowed(group_id):
                self._note_members(data, group_id)
                if getattr(self, "images", None) is not None and data.get("attachments"):
                    try:
                        self.images.capture(
                            group_id, message_id, member_id, data.get("attachments") or []
                        )
                    except Exception as exc:
                        log.warning("群图缓存失败：%s", exc)
        self.recent.put(
            group_id,
            message_id,
            member_id,
            question,
            normalize_attachments(getattr(message, "attachments", None) or []),
            payload_msg_idx(data),
        )
        quoted, via = self._resolve_quote(group_id, data)
        if quoted:
            raw_text = quoted.content or ("[图片]" if quoted.has_image else "[非文本消息]")
            text = _quote_context_text(raw_text)
            label = "我之前的回复" if quoted.is_bot else "群友消息"
            question = f"（引用{label}：{text}）\n{question}"
            log.info("解析引用消息 group=%s via=%s mid=%s len=%s", group_id, via, quoted.mid, len(text))
            if self.status:
                self.status.quote_event(True, via)
        else:
            ref_id, ref_idx = reference(data)
            if ref_id or ref_idx:
                question = (
                    "（系统提示：用户引用了一条更早的消息，但机器人看不到那条消息的内容，"
                    "QQ 也不提供按 id 取历史消息的接口。如果当前问题依赖被引用的内容，"
                    "请让用户把那条消息的文字或截图重发一次。）\n" + question
                )
                log.info("引用消息无法解析 group=%s ref=%s idx=%s", group_id, ref_id, ref_idx)
                if self.status:
                    self.status.quote_event(False)
            else:
                log.info("引用消息未命中缓存 group=%s ref=%s", group_id, ref_id)
        preview = user_question[:40] if self.config.log_question else ""
        log.info("收到群@ group=%s user=%s mid=%s len=%s", group_id, member_id, message_id, len(question))

        try:
            if not self.config.group_allowed(group_id):
                if group_id not in self._unseen_groups:
                    self._unseen_groups.add(group_id)
                    log.warning("收到未授权群消息，已忽略 group_openid=%s", group_id)
                    event_log.event(event="group_blocked", group=group_id)
                return

            if not self.seen.add(message_id):
                event_log.event(event="duplicate", group=group_id, mid=message_id)
                return

            if not self.config.group_allowlist and group_id not in self._logged_groups:
                self._logged_groups.add(group_id)
                log.info("发现群 group_openid=%s（可加入 QQBOT_GROUPS）", group_id)

            if not self.limiter.allow_group(group_id):
                event_log.event(event="group_rate_limited", group=group_id)
                return

            if not self.limiter.allow_user(f"{group_id}:{member_id}"):
                event_log.event(event="user_rate_limited", group=group_id, user=member_id)
                return

            if member_id and user_question:
                is_cmd = bool(
                    re.match(
                        r"^(记住|群记忆|记忆|忘记|FAQ草稿|faq草稿|通过\s*FAQ|评测看板|看板|数据看板|周报|运营周报|发日志|导出日志|日志文件|导出配置|发配置|导出记忆|发记忆|导出\s*faq|发\s*faq|提\s*issue|收录|确认配置|取消配置|关闭|开启|打开|配置|设置)",
                        user_question, re.I,
                    )
                )
                self._observe_memory(group_id, member_id, user_question, topic=not is_cmd)

            # 差评追问：上一条 👎 之后，只回 1-4 归因；不调模型、不占配额。
            compact = "".join(user_question.split())
            if self.feedback and not quoted and compact in ("1", "2", "3", "4"):
                pending_mid = self.feedback.take_prompt(group_id, member_id)
                if pending_mid:
                    labels = {
                        "1": "答案不对/编造",
                        "2": "答非所问",
                        "3": "步骤不完整/看不懂",
                        "4": "文档过时",
                    }
                    self.feedback.set_reason(group_id, pending_mid, member_id, labels[compact])
                    if self.metrics is not None:
                        try:
                            await asyncio.to_thread(
                                operations.write_regression_candidates,
                                self.metrics,
                                self.config.state_dir / "eval_candidates.md",
                                self.feedback,
                            )
                        except Exception:
                            log.debug("差评同步回归题候选失败", exc_info=True)
                    await self._send(message, "已记录原因，谢谢。", prefer_image=False)
                    event_log.event(
                        event="feedback_reason", group=group_id, user=member_id, reason=compact
                    )
                    return

            # 反馈投票：引用机器人回复 + 只发一个 👍/👎，不调模型、不占配额。
            vote = detect_vote(user_question) if quoted else None
            if vote and quoted and quoted.is_bot and quoted.mid and self.feedback:
                recorded = self.feedback.vote(group_id, quoted.mid, member_id, vote)
                if recorded:
                    if vote == "down":
                        self.feedback.ask_reason(group_id, quoted.mid, member_id)
                        await self._send(
                            message,
                            "已记录 👎。方便的话回个数字，帮我们知道差在哪：\n"
                            "1 答案不对/编造\n2 答非所问\n3 步骤不完整/看不懂\n4 文档过时",
                            prefer_image=False,
                        )
                    else:
                        await self._send(message, "已记录反馈，谢谢。", prefer_image=False)
                event_log.event(
                    event="feedback", group=group_id, user=member_id, vote=vote, recorded=bool(recorded)
                )
                return

            # 管理员把某条回答收录成 FAQ（引用机器人回复 + 「收录」）
            if quoted and quoted.is_bot and quoted.mid and re.match(
                r"^收录(\s*faq)?\s*$", user_question, re.I
            ):
                if not (self.settings and self.settings.is_privileged(group_id, member_id)):
                    await self._send(message, "只有管理员/群主能收录 FAQ。", prefer_image=False)
                    return
                faq = getattr(self.status, "faq", None)
                idx = self.interactions.by_reply(group_id, quoted.mid) if self.interactions else None
                row = self.interactions.get(idx) if idx else None
                if not faq or not row or not row.get("answer"):
                    await self._send(
                        message, "没找到这条回答的完整内容，换一条再试。", prefer_image=False
                    )
                    return
                try:
                    result = faq.add(
                        row["question"], row["answer"], group=group_id, by=member_id, source="qq"
                    )
                except ValueError as exc:
                    await self._send(message, f"收录失败：{exc}", prefer_image=False)
                    return
                tip = "（已存在，跳过）" if result["duplicated"] else "，下轮检索生效"
                await self._send(message, "已收录 FAQ" + tip, prefer_image=False)
                event_log.event(event="faq_added", group=group_id, user=member_id)
                return

            # 群内配置命令：管理员/群主可用（自动答 开/关/延迟/上限…）
            auto = getattr(self, "auto", None)
            if auto is not None:
                reply = auto.command(group_id, member_id, user_question)
                if reply:
                    await self._send(message, reply, prefer_image=False)
                    event_log.event(event="auto_command", group=group_id, user=member_id)
                    if self.interactions:
                        self.interactions.record(
                            group=group_id,
                            user=member_id,
                            question=user_question,
                            status="command",
                            delivery="text",
                        )
                    return

            # 管理员文件导出：发日志 / 导出配置 / 导出记忆 / 导出FAQ
            if await self._admin_file_command(message, group_id, member_id, user_question):
                event_log.event(event="admin_file", group=group_id, user=member_id)
                return

            # 群友个人记忆命令（忘记我 / 我的记忆）：普通群友也能用，只作用于本人。
            user_memory_reply = self._user_memory_command(group_id, member_id, user_question)
            if user_memory_reply:
                await self._send(message, user_memory_reply, prefer_image=False)
                event_log.event(event="user_memory_command", group=group_id, user=member_id)
                if self.interactions:
                    self.interactions.record(
                        group=group_id,
                        user=member_id,
                        question=user_question,
                        status="command",
                        delivery="text",
                    )
                return

            # 管理员记忆/FAQ/看板命令
            admin_reply = await self._admin_command(group_id, member_id, user_question)
            if admin_reply:
                await self._send(message, admin_reply, prefer_image=False)
                event_log.event(event="admin_command", group=group_id, user=member_id)
                if self.interactions:
                    self.interactions.record(
                        group=group_id,
                        user=member_id,
                        question=user_question,
                        status="command",
                        delivery="text",
                    )
                return

            # 管理员手动提 issue：@MeowBot 提issue <问题>
            if self.engine.toolbox.is_admin(member_id):
                m = re.match(r"^提\s*issue\s+(.+)$", user_question, re.I)
                if m and self.misses:
                    q = m.group(1).strip()
                    record = self.misses.record(group_id, q, "manual")
                    state = self.misses.maybe_report(record, force=True) if record else ""
                    url = ""
                    for item in self.misses.recent(10):
                        if item.get("issue_url") and item["question"][:20].startswith(q[:20]):
                            url = item["issue_url"]
                            break
                    reply = f"已提 issue：{url}" if url else "没提成功：可能重复、当天配额满或未配 token"
                    await self._send(message, reply, prefer_image=False)
                    event_log.event(
                        event="issue_manual", group=group_id, user=member_id, state=state or "duplicate"
                    )
                    return

            # 上一轮 bot 让用户补地址/平台/报错时，这一条先当补充材料接上。
            # 只在同一群+同一人、且不像全新问题时启用；答完/超时即清。
            diagnosis = getattr(self, "diagnosis", None)
            if diagnosis and getattr(self, "settings", None) is not None:
                try:
                    diagnosis.ttl = int(
                        self.settings.value("followup_ttl", group_id)
                        or getattr(self.config, "followup_ttl", 600)
                    )
                except Exception:
                    pass
            pending = diagnosis.get(group_id, member_id) if diagnosis else None
            if pending:
                if _pending_is_new_question(user_question):
                    diagnosis.clear(group_id, member_id)
                    pending = None
                else:
                    base = str(pending.get("question") or "").strip()
                    if base and base not in question:
                        question = f"{base}\n用户补充：{user_question}".strip()
                    log.info(
                        "接上待补充 group=%s topic=%s missing=%s",
                        group_id, pending.get("topic"), pending.get("missing"),
                    )

            # 泛问/无效内容：走固定模板，别让模型自由发挥
            # （实测会回“收到，有具体问题再发我”+ 三条随机参考，反而更糊）
            if _is_generic(user_question) and not pending:
                ref_id, ref_idx = reference(data)
                text = QUOTE_UNSEEN_TEMPLATE if (quoted is None and (ref_id or ref_idx)) else HELP_TEMPLATE
                await self._send(message, text, prefer_image=False)
                event_log.event(event="help", group=group_id, user=member_id, reason="generic")
                if self.interactions:
                    self.interactions.record(
                        group=group_id,
                        user=member_id,
                        question=user_question,
                        status="help",
                        delivery="text",
                        quote=via,
                    )
                return

            bundle = await asyncio.to_thread(
                attach.collect, self.config, getattr(message, "attachments", []) or []
            )
            quoted_atts = list(quoted.attachments) if quoted else []
            if quoted and getattr(self, "images", None) is not None:
                # 群级缓存优先：引用 A 的图片时不受 QQ rkey 过期影响。
                cached_quoted = self.images.for_message(group_id, quoted.mid)
                if cached_quoted:
                    quoted_atts = [item["attachment"] for item in cached_quoted]
                    log.info("引用图片走群缓存 group=%s count=%s", group_id, len(cached_quoted))
            if quoted and quoted_atts:
                quoted_bundle = await asyncio.to_thread(
                    attach.collect, self.config, quoted_atts
                )
                bundle.images = (bundle.images + quoted_bundle.images)[: self.config.max_images]
                bundle.texts.extend(quoted_bundle.texts)
                bundle.notes.extend(quoted_bundle.notes)
                if quoted_bundle.images:
                    log.info("引用消息图片 group=%s count=%s", group_id, len(quoted_bundle.images))
            images = bundle.images
            context_note = ""
            # 不根据关键词自动注入群消息/截图：由模型在需要时调用 read_group_context 工具，
            # 自己判断要不要看最近消息、要不要带图、带几张（默认 8，上限 12）。
            if bundle.texts or bundle.notes:
                question = f"{question}\n\n{bundle.prompt_block()}".strip()
            if context_note:
                question = f"{context_note.strip()}\n{question}".strip()
            if images:
                log.info("收到图片附件 group=%s count=%s", group_id, len(images))
            if not question and images:
                question = "请看一下这张图，告诉我报错或需要处理的问题。"
            if not question:
                await self._send(message, HELP_TEXT, prefer_image=False)
                event_log.event(event="help", group=group_id, user=member_id)
                return

            answer, answer_start_seq = await self._answer_with_ack(
                message, group_id, member_id, question, images, user_question,
                message_id=message_id,
            )
            status = answer.meta.get("status") or ""
            followup = answer.meta.get("followup")
            if diagnosis:
                if isinstance(followup, dict):
                    diagnosis.set(
                        group_id,
                        member_id,
                        str(followup.get("topic") or ""),
                        str(followup.get("question") or question),
                        str(followup.get("missing") or ""),
                    )
                elif _looks_like_followup(answer.text):
                    diagnosis.set(group_id, member_id, "", question, "followup")
                elif pending:
                    diagnosis.clear(group_id, member_id)
            miss_text = ""
            if status == "no_hit" and self.misses:
                if self.settings is not None:
                    # 面板/群内命令可随时开关自动提 issue 与当天上限
                    self.misses.enabled = bool(
                        self.settings.value("issue_enabled", group_id)
                    )
                    self.misses.daily = int(self.settings.value("issue_daily", group_id))
                asked_before = self.misses.count_for(user_question or question)
                # 草稿带上现场：最近消息、群底图片、机器人当时的回答，方便人工判断。
                ctx = self._miss_context(
                    group_id, member_id, user_question or question, answer
                )
                record = self.misses.record(
                    group_id,
                    user_question or question,
                    status,
                    answer.meta.get("top") or "",
                    float(answer.meta.get("top_score") or 0),
                    user=member_id,
                    context=ctx,
                )
                # 只生成草稿，不自动提交 GitHub；管理员在控制台看详情后再决定。
                if record and self.misses.ensure_draft(record["norm"]):
                    event_log.event(event="unanswered", group=group_id, state="draft")
                times = asked_before + 1
                miss_text = humanize.natural_miss_note(times)

            delay_max = 0.0
            if status not in ("quota", "blocked", "empty", "help", "welcome"):
                try:
                    delay_max = float(
                        self._setting(
                            "human_delay", group_id, getattr(self.config, "human_delay_max", 1.5)
                        )
                    )
                except (TypeError, ValueError):
                    delay_max = 0.0
            if delay_max > 0:
                await asyncio.sleep(humanize.human_delay_seconds(delay_max))

            want_image = status not in ("quota", "blocked", "empty") and not _wants_script_reply(
                user_question
            )
            send_meta: dict = {}
            send_kwargs = {
                "prefer_image": want_image,
                "meta": send_meta,
            }
            if answer_start_seq and answer_start_seq > 1:
                send_kwargs["start_seq"] = answer_start_seq
            reply_text = answer.text + miss_text
            reply_text += _diagnostic_hint(
                user_question or question, reply_text, bool(images)
            )
            delivery = await self._send(
                message,
                reply_text,
                user_question or question,
                status,
                **send_kwargs,
            )

            if self.interactions:
                trace = answer.meta.get("tool_trace") or []
                obs_meta = {}
                for key in (
                    "memory_injection", "context_chars", "context_budget_chars",
                    "history_kept", "agent_steps", "agent_max_steps", "context_kept",
                ):
                    if answer.meta.get(key) not in (None, "", [], {}):
                        obs_meta[key] = answer.meta.get(key)
                self.interactions.record(
                    group=group_id,
                    user=member_id,
                    question=user_question or question,
                    status=status,
                    tools=str(answer.meta.get("tools") or ""),
                    hits=int(answer.meta.get("hits") or 0),
                    top=str(answer.meta.get("top") or ""),
                    llm_ms=int(answer.meta.get("llm_ms") or 0),
                    total_ms=int(answer.meta.get("total_ms") or 0),
                    reply_len=len(answer.text),
                    images=len(images),
                    delivery=delivery,
                    quote=via,
                    note=json.dumps(trace, ensure_ascii=False)[:4000] if trace else "",
                    answer=answer.text,
                    reply_id=str(send_meta.get("reply_id") or ""),
                    card_path=str(send_meta.get("card_path") or ""),
                    top_score=float(answer.meta.get("top_score") or 0),
                    docs=int(answer.meta.get("docs") or 0),
                    reason=str(answer.meta.get("reason") or ""),
                    meta=json.dumps(obs_meta, ensure_ascii=False) if obs_meta else "",
                )

            metrics = getattr(self, "metrics", None)
            if metrics is not None:
                try:
                    metrics.record_eval(
                        group=group_id,
                        user=member_id,
                        question=user_question or question,
                        answer=answer.text,
                        meta={**answer.meta, "status": status},
                        reply_id=str(send_meta.get("reply_id") or ""),
                        source=str(answer.meta.get("tools") or ""),
                    )
                except Exception:
                    log.debug("记录回答自评失败", exc_info=True)

            event_log.event(
                event="answer",
                group=group_id,
                user=member_id,
                q_len=len(question),
                q=preview,
                images=len(images),
                texts=len(bundle.texts),
                status=status,
                reason=answer.meta.get("reason"),
                hits=answer.meta.get("hits"),
                top=answer.meta.get("top"),
                top_score=answer.meta.get("top_score"),
                llm_ms=answer.meta.get("llm_ms"),
                total_ms=answer.meta.get("total_ms"),
                reply_len=len(answer.text),
            )
        except Exception:
            log.exception("处理群消息失败 group=%s mid=%s", group_id, message_id)
            event_log.event(event="error", group=group_id, mid=message_id)


def _setup_logging(config: Config):
    handlers: list[logging.Handler] = [logging.StreamHandler()]
    try:
        config.log_path.parent.mkdir(parents=True, exist_ok=True)
        handlers.append(logging.FileHandler(config.log_path.with_suffix(".log"), encoding="utf-8"))
    except OSError as exc:
        log.warning("无法写日志文件：%s，仅输出到控制台", exc)
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        handlers=handlers,
        force=True,
    )
    # INFO 会打印 ws 关闭/重连/鉴权，排查掉线必须看；默认不是 DEBUG，量不大。
    logging.getLogger("botpy").setLevel(logging.INFO)
    event_log.configure(config.log_path)


_group_message_parser_installed = False


def _install_group_message_parser():
    """botpy 1.2.1 没有 GROUP_MESSAGE_CREATE 解析器；补一个只用于发现 group_openid。"""
    global _group_message_parser_installed
    if _group_message_parser_installed:
        return
    _group_message_parser_installed = True

    def parse_group_message_create(self, payload):
        data = payload.get("d", {})
        _dump_payload("GROUP_MESSAGE_CREATE", data)
        self._dispatch("group_message_create", data)

    ConnectionState.parse_group_message_create = parse_group_message_create

    # GROUP_AT_MESSAGE_CREATE 的原始载荷也打一份（两种模式字段可能不同）。
    original_at = getattr(ConnectionState, "parse_group_at_message_create", None)
    if original_at and not getattr(original_at, "_meow_dumped", False):

        def parse_group_at_message_create(self, payload):
            _dump_payload("GROUP_AT_MESSAGE_CREATE", payload.get("d", {}))
            return original_at(self, payload)

        parse_group_at_message_create._meow_dumped = True
        ConnectionState.parse_group_at_message_create = parse_group_at_message_create


_gateway_hooked = False
_dispatch_hooked = False


def _install_dispatch_hook(status):
    """把网关分发的事件名打到 INFO：能区分“QQ 没投递”和“投递了没处理”。"""
    global _dispatch_hooked
    if _dispatch_hooked:
        return
    _dispatch_hooked = True
    original = botpy.Client.ws_dispatch

    def patched(self, event, *args, **kwargs):
        log.info("网关事件: %s", event)
        status.event(event)
        return original(self, event, *args, **kwargs)

    botpy.Client.ws_dispatch = patched


def _install_gateway_hook():
    """每一帧（含心跳 ACK）都 refresh 看门狗；botpy 内部不暴露这个时间点。"""
    global _gateway_hooked
    if _gateway_hooked:
        return
    _gateway_hooked = True
    original = BotWebSocket.on_message

    async def patched(self, ws, message):
        watchdog.mark()
        return await original(self, ws, message)

    BotWebSocket.on_message = patched


def main():
    config = Config.from_env(require_credentials=True)
    _setup_logging(config)

    docs_root = config.docs_root
    if not docs_root.exists():
        # 挂载目录没就绪时不能让 bot 起不来：回退到镜像内置文档。
        bundled = Path("/app/site/docs")
        if bundled.exists():
            log.warning("文档目录不存在：%s，回退到镜像内置 %s", docs_root, bundled)
            docs_root = bundled
        else:
            raise SystemExit(f"文档目录不存在：{docs_root}")
    # 人工沉淀的真实问答放 state/faq/*.md，以 faq/ 前缀并入索引（权重 1.9）
    try:
        config.faq_root.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        log.warning("FAQ 目录不可写：%s（%s）", config.faq_root, exc)
    store = DocStore(
        docs_root,
        embedder=Embedder(config, config.state_dir) if config.embed_enabled else None,
        weight=config.embed_weight,
        candidates=config.embed_top,
        extra_roots=[config.faq_root],
    )
    if not store.chunks:
        raise SystemExit(f"文档目录没有可索引的 .md：{docs_root}")

    facts = Facts(config.group_no, config.site_base, config.version)
    settings = SettingsStore(config.state_dir / "settings.sqlite3", config)
    sessions = SessionStore(
        config.state_dir / "sessions.sqlite3", max_turns=config.max_turns, ttl=config.session_ttl
    )
    case_memory = CaseStore(
        config.state_dir / "cases.sqlite3",
        ttl=max(1, getattr(config, "case_ttl_days", 30)) * 86400,
    )
    group_memory = GroupMemoryStore(
        config.state_dir / "memory.sqlite3",
        ttl_days=getattr(config, "group_memory_ttl_days", 30),
        topic_window=getattr(config, "topic_window", 1800),
    )
    metrics = MetricsStore(config.state_dir / "analytics.sqlite3")
    try:
        llm.set_call_observer(metrics.record_model_call)
    except Exception:
        pass
    outbox = OutboxStore(config.state_dir / "outbox.sqlite3")
    engine = Engine(
        config, store, facts, settings=settings, sessions=sessions, case_store=case_memory,
        memory=group_memory, analytics=metrics,
    )
    try:
        engine.toolbox.prewarm_symbols()
    except Exception:
        pass
    limiter = Limiters(
        group_rate=config.group_rate,
        group_burst=config.group_burst,
        user_rate=config.user_rate,
        user_burst=config.user_burst,
    )
    feedback = FeedbackStore(config.state_dir / "feedback.sqlite3")
    interactions = InteractionStore(config.state_dir / "console.sqlite3")
    decisions = AutoDecisionStore(config.state_dir / "auto.sqlite3")
    diagnosis = DiagnosisStore(config.state_dir / "diagnosis.sqlite3", ttl=config.followup_ttl)
    announce_store = AnnouncementStore(config.state_dir / "announce.sqlite3")
    announce = AnnouncementService(config, announce_store, settings)
    members = MemberStore(config.state_dir / "members.sqlite3")
    image_store = ImageStore(
        config.state_dir / "images.sqlite3", config.state_dir / "images"
    )
    misses = MissStore(
        config.state_dir / "unanswered.sqlite3",
        enabled=config.issue_enabled,
        repo=config.issue_repo,
        token=config.issue_token,
        label=config.issue_label,
        daily=config.issue_daily,
        min_chars=config.issue_min_chars,
    )
    faq = FaqStore(config.faq_root)

    if not config.group_allowlist:
        log.warning("未设置 QQBOT_GROUPS：允许所有群 @ 触发；首次上线建议先用沙箱群")
    if not config.llm_api_key:
        log.warning("未设置 MEOW_LLM_KEY：文档问答会走兜底，只回原文片段")

    log.info("文档目录：%s", config.docs_root)
    log.info("模型：%s @ %s", config.llm_model, config.llm_base_url)
    log.info("日志：%s", config.log_path)

    status = view.Status(config, store.docs, len(store.chunks))
    status.miss_store = misses
    status.feedback_store = feedback
    status.interactions = interactions
    status.settings = settings
    status.faq = faq
    status.sessions = sessions
    status.misses = misses
    status.decisions = decisions
    status.engine = engine
    status.memory = group_memory
    status.metrics = metrics
    status.case_memory = case_memory
    status.outbox = outbox
    status.audit = AuditLog(config.state_dir / "audit.sqlite3")
    auto = AutoAnswerer(
        config,
        settings,
        engine,
        decisions,
        interactions=interactions,
        feedback=feedback,
        status=status,
        images_store=image_store,
    )
    status.auto = auto
    status.announce = announce
    status.members = members
    announce.start()
    view.start(config, status)
    notifier = Notifier(config, status, settings=settings)
    if misses.enabled and misses.token:
        # 上次没提成功/没配 token 的问题，启动后补提一次（不阻塞网关连接）。
        threading.Thread(target=misses.retry_queued, name="issue-retry", daemon=True).start()

    watchdog.install(config.watchdog_stale, config.watchdog_grace)
    _install_gateway_hook()
    _install_dispatch_hook(status)
    _install_group_message_parser()

    def make_client() -> MeowClient:
        client = MeowClient(
            config=config,
            engine=engine,
            limiter=limiter,
            status=status,
            notifier=notifier,
            feedback=feedback,
            misses=misses,
            interactions=interactions,
            settings=settings,
            auto=auto,
            diagnosis=diagnosis,
            members=members,
            image_store=image_store,
            outbox=outbox,
            memory=group_memory,
            metrics=metrics,
            intents=botpy.Intents(public_messages=True),
            # botpy 默认 5s：上传卡片图（base64）偶发超过 5s 就被判超时，回退纯文本
            timeout=15,
        )
        try:
            # 近 24h 消息缓存里已经出现过的人先补进名册；之后靠 _note_members 增量记。
            filled = members.backfill(client.recent.members())
            if filled:
                log.info("成员名册回填：%s 人", filled)
        except Exception as exc:
            log.warning("成员名册回填失败：%s", exc)
        return client

    # 客户端放独立线程跑：面板线程才能在不重启容器的情况下停/启网关。
    controller = GatewayController(make_client, config.appid, config.secret, status)
    status.gateway_ctl = controller
    controller.start()
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        controller.stop()
