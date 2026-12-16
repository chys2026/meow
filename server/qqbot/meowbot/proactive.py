"""群内主动服务：不是等用户 @ 才回答，而是从真实群聊信号里主动发现待办。

当前覆盖：
  · 连续未命中 / 降级同一问题达到阈值 -> 提醒管理员补 FAQ / 文档
  · 升级/更新后报错在短时间内突增 -> 提醒可能是版本回归
  · 新的 FAQ 草稿生成 -> 提醒管理员审核

严格限流：同一类信号在 proactive_cooldown 内只发一次，且只发到管理员配置的
proactive_groups（留空沿用 alert_groups）。默认关闭，管理员在面板/群命令开启。
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import time
from collections import Counter
from pathlib import Path

log = logging.getLogger("meowbot.proactive")

UPGRADE_WORDS = ("升级", "更新后", "更新了", "新版", "新版本", "最新版", "更新完")
FAULT_WORDS = (
    "报错", "错误", "失败", "打不开", "播不了", "黑屏", "闪退", "崩溃",
    "连不上", "不能用", "用不了", "不行", "导入不了", "源没了", "不见了",
)


def _norm(text: str) -> str:
    return re.sub(r"\s+", "", str(text or "").lower())[:80]


def _csv(value) -> list[str]:
    return [x.strip() for x in str(value or "").replace("，", ",").split(",") if x.strip()]


def receiver_groups(settings) -> list[str]:
    if settings is None:
        return []
    groups = _csv(settings.value("proactive_groups"))
    if not groups:
        groups = _csv(settings.value("alert_groups"))
    return groups


def detect_events(status, settings, *, now: float | None = None, seen_drafts: set[int] | None = None) -> list[dict]:
    """扫描近期状态，返回需要主动提醒的事件列表（纯函数，便于测试）。"""
    if settings is None:
        return []
    try:
        if not bool(settings.value("proactive_enabled")):
            return []
    except Exception:
        return []
    ts = time.time() if now is None else float(now)
    try:
        threshold = max(2, int(settings.value("proactive_repeat") or 3))
    except Exception:
        threshold = 3
    window = max(600, int(settings.value("proactive_interval") or 300) * 6)
    events: list[dict] = []
    rows: list[dict] = []
    interactions = getattr(status, "interactions", None)
    if interactions is not None:
        try:
            rows = interactions.query(limit=500, since=ts - window) or []
        except Exception:
            rows = []
    by_group_unresolved: dict[str, Counter] = {}
    upgrade_counts: Counter = Counter()
    upgrade_example: dict[str, str] = {}
    for row in rows:
        question = str(row.get("question") or "").strip()
        if not question:
            continue
        group = str(row.get("group") or row.get("group_openid") or "")
        status_name = str(row.get("status") or "")
        if status_name in ("no_hit", "fallback", "agent_ask") or not status_name:
            key = _norm(question)
            if key:
                by_group_unresolved.setdefault(group, Counter())[key] += 1
        if any(w in question for w in UPGRADE_WORDS) and any(w in question for w in FAULT_WORDS):
            upgrade_counts[group] += 1
            upgrade_example.setdefault(group, question[:60])
    for group, counter in by_group_unresolved.items():
        for norm_q, count in counter.most_common(3):
            if count < threshold:
                continue
            # 找到原始问题文本（保留可读的问法）
            sample = next(
                (
                    str(r.get("question") or "")
                    for r in rows
                    if _norm(str(r.get("question") or "")) == norm_q
                ),
                norm_q,
            )
            events.append(
                {
                    "kind": "repeat_unanswered",
                    "key": f"repeat:{group}:{norm_q}",
                    "group": group,
                    "count": count,
                    "question": sample[:100],
                    "text": (
                        f"⚠️ MeowBot 主动巡检：近期「{sample[:60]}」连续 {count} 次没拿到可靠答案，"
                        "建议补 FAQ/文档（控制台 → 智能运营 → FAQ 草稿审核）。"
                    ),
                }
            )
    for group, count in upgrade_counts.items():
        if count < max(2, threshold):
            continue
        sample = upgrade_example.get(group, "升级后报错")
        events.append(
            {
                "kind": "upgrade_regression",
                "key": f"upgrade:{group}",
                "group": group,
                "count": count,
                "question": sample,
                "text": (
                    f"⚠️ MeowBot 主动巡检：升级/更新相关报错近期出现 {count} 次"
                    f"（例如：{sample}），可能是版本回归，建议查看。"
                ),
            }
        )
    metrics = getattr(status, "metrics", None)
    if metrics is not None:
        try:
            drafts = metrics.list_faq_drafts("draft", limit=30)
        except Exception:
            drafts = []
        for item in drafts:
            did = int(item.get("id") or 0)
            if not did:
                continue
            if seen_drafts is not None:
                if did in seen_drafts:
                    continue
                seen_drafts.add(did)
            events.append(
                {
                    "kind": "new_faq_draft",
                    "key": f"draft:{did}",
                    "group": "",
                    "draft_id": did,
                    "question": str(item.get("question") or "")[:100],
                    "text": (
                        f"📝 MeowBot 有新的 FAQ 草稿待审核：#{did} "
                        f"{str(item.get('question') or '')[:80]}（控制台 → 智能运营 → FAQ 草稿审核）。"
                    ),
                }
            )
    return events


class ProactiveService:
    def __init__(self, config, settings, status):
        self.config = config
        self.settings = settings
        self.status = status
        self._sent: dict[str, float] = {}
        self._seen_drafts: set[int] = set()
        self._drafts_ready = False
        self._path = Path(getattr(config, "state_dir", ".")) / "proactive.json"

    def _load_seen(self) -> None:
        if self._drafts_ready:
            return
        self._drafts_ready = True
        try:
            data = json.loads(self._path.read_text(encoding="utf-8"))
            self._seen_drafts = {int(x) for x in data.get("seen_drafts") or []}
        except Exception:
            self._seen_drafts = set()

    def _save_seen(self) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            self._path.write_text(
                json.dumps({"seen_drafts": sorted(self._seen_drafts)[-500:]}, ensure_ascii=False),
                encoding="utf-8",
            )
        except OSError:
            pass

    async def run(self, send) -> None:
        while True:
            try:
                interval = max(60, int(self.settings.value("proactive_interval") or 300))
            except Exception:
                interval = 300
            await asyncio.sleep(interval)
            try:
                await self.check(send)
            except Exception:
                log.exception("主动服务巡检失败")

    async def check(self, send) -> int:
        self._load_seen()
        groups = receiver_groups(self.settings)
        if not groups:
            return 0
        events = detect_events(
            self.status, self.settings, seen_drafts=self._seen_drafts
        )
        if events:
            self._save_seen()
        cooldown = 1800
        try:
            cooldown = max(60, int(self.settings.value("proactive_cooldown") or 1800))
        except Exception:
            cooldown = 1800
        now = time.time()
        sent_any = 0
        for event in events:
            key = str(event.get("key") or event.get("kind") or "")
            if now - self._sent.get(key, 0) < cooldown:
                continue
            self._sent[key] = now
            for group in groups:
                try:
                    await send(group, str(event.get("text") or "")[:500])
                    sent_any += 1
                except Exception:
                    log.warning("主动提醒发送失败 group=%s kind=%s", group, event.get("kind"))
        return sent_any