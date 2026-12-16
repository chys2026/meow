"""每日简报：把前一天的数据摘要成一条短消息，走公告队列发到配置的群。

只写事实（条数、未命中、差评原因），不写建议；建议放在面板里给人看。
"""

from __future__ import annotations

import logging
import time

log = logging.getLogger("meowbot.brief")

STATUS_LABELS = {
    "llm": "模型答",
    "agent": "工具答",
    "fixed": "固定答",
    "intent": "文档直答",
    "fallback": "原文兜底",
    "no_hit": "未命中",
    "auto": "自动答",
    "welcome": "入群欢迎",
}


def day_bounds(offset_days: int = 1) -> tuple[float, float, str]:
    """返回 (start, end, label)；offset=1 表示昨天。"""
    today = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
    start = today - offset_days * 86400
    end = start + 86400
    label = time.strftime("%m-%d", time.localtime(start + 3600))
    return start, end, label


def build(
    interactions,
    decisions,
    feedback,
    misses,
    *,
    days: int = 1,
    group: str = "",
) -> str:
    start, end, label = day_bounds(days)
    stats = interactions.stats_range(start, end) if interactions else {"total": 0, "statuses": {}}
    statuses = stats.get("statuses") or {}
    total = int(stats.get("total") or 0)
    hit = sum(int(statuses.get(k) or 0) for k in ("llm", "agent", "fixed", "intent", "auto"))
    miss = int(statuses.get("no_hit") or 0)
    fallback = int(statuses.get("fallback") or 0)

    funnel = decisions.funnel(group=group, since=start, until=end) if decisions else {"actions": {}}
    actions = funnel.get("actions") or {}
    cand = sum(int(v or 0) for v in actions.values())
    sent = int(actions.get("sent") or 0)
    shadow = int(actions.get("shadow") or 0)
    fb = feedback.stats() if feedback else {"up": 0, "down": 0}

    lines = [
        f"猫窝答疑日报 {label}",
        f"群内问答 {total} 条：命中 {hit} / 未命中 {miss} / 原文兜底 {fallback}",
        f"自动答：判定 {cand}，实答 {sent}，影子 {shadow}",
    ]
    top_misses = []
    if misses:
        for item in misses.recent(3, order="count")[:3]:
            if item.get("ignored"):
                continue
            top_misses.append(f"· {item['question'][:40]}（{item['count']} 次）")
    if top_misses:
        lines.append("高频未命中：")
        lines.extend(top_misses)
    reasons = feedback.reasons(3) if feedback else []
    if reasons:
        lines.append("差评原因：" + "；".join(f"{r['reason']}×{r['count']}" for r in reasons))
    lines.append(f"累计反馈：赞 {fb.get('up', 0)} / 踩 {fb.get('down', 0)}")
    if miss and not top_misses:
        lines.append("提示：后台「未命中」页可直接提 issue 或收录成 FAQ。")
    text = "\n".join(lines)
    return text[:900]


def should_send(settings, last_sent: str = "", now: time.struct_time | None = None) -> bool:
    """到点判断：enabled + 时间命中 + 今天还没发过。"""
    if not bool(settings.value("brief_enabled")):
        return False
    target = str(settings.value("brief_time") or "09:00")
    current = now or time.localtime()
    today = time.strftime("%Y-%m-%d", current)
    if last_sent == today:
        return False
    try:
        hour, minute = [int(x) for x in target.split(":")[:2]]
    except (ValueError, IndexError):
        hour, minute = 9, 0
    return (current.tm_hour, current.tm_min) >= (hour, minute)
