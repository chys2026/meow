"""运营与自维护：定期清理/合并记忆、自动 FAQ 草稿、周报、健康巡检摘要。"""

from __future__ import annotations

import logging
import time
from pathlib import Path

from .analytics import build_dashboard

log = logging.getLogger("meowbot.operations")


def run_maintenance(memory=None, metrics=None, misses=None, feedback=None) -> dict:
    """轻量维护：清理过期记忆/话题、合并重复记忆、从缺口聚类补 FAQ 草稿。"""
    result = {"pruned": 0, "merged": 0, "drafts": 0}
    if memory is not None:
        try:
            result["merged"] = int(memory.merge_duplicates())
            result["pruned"] = int(memory.prune())
        except Exception as exc:
            log.debug("memory maintenance 失败：%s", type(exc).__name__)
    if metrics is not None and misses is not None:
        try:
            created = metrics.generate_faq_drafts(misses, feedback, limit=3)
            result["drafts"] = len(created)
        except Exception as exc:
            log.debug("FAQ 草稿生成失败：%s", type(exc).__name__)
    return result


def build_weekly_report(
    metrics=None,
    interactions=None,
    auto=None,
    feedback=None,
    misses=None,
    *,
    days: int = 7,
) -> str:
    now = time.time()
    since = now - days * 86400
    lines = [f"MeowBot 最近 {days} 天运行简报", ""]
    if metrics is not None:
        data = build_dashboard(metrics, feedback, interactions, days=days)
        total = data.get("total") or 0
        if total:
            def pct(v):
                return "-" if v is None else f"{round(v * 100)}%"

            lines.append(
                f"问答 {total} 次｜模型回答 {pct(data.get('model_rate'))}｜降级 {pct(data.get('degrade_rate'))}"
            )
            lines.append(
                f"引用可验证 {pct(data.get('citation_accuracy'))}｜自评通过 {pct(data.get('selfcheck_pass_rate'))}"
                f"｜平均 {data.get('avg_ms', 0)}ms"
            )
            issues = data.get("issues") or {}
            if issues:
                top_issues = "、".join(f"{k}×{v}" for k, v in list(issues.items())[:4])
                lines.append(f"主要问题：{top_issues}")
        else:
            lines.append("这段时间没有问答记录。")
    if feedback is not None:
        try:
            stats = feedback.stats()
            up = int(stats.get("up") or 0)
            down = int(stats.get("down") or 0)
            if up or down:
                lines.append(f"群友反馈：👍 {up} / 👎 {down}")
        except Exception:
            pass
    if misses is not None:
        try:
            pending = int(misses.count_pending())
            if pending:
                lines.append(f"未命中待补：{pending} 条")
        except Exception:
            pass
    if auto is not None:
        try:
            stats = auto.stats(days=days)
            actions = stats.get("actions") or {}
            sent = int(actions.get("sent") or 0)
            shadow = int(actions.get("shadow") or 0)
            blocked = int(actions.get("blocked") or 0)
            if sent or shadow or blocked:
                lines.append(f"自动答：发出 {sent}｜影子 {shadow}｜拦截 {blocked}")
            reasons = stats.get("reasons") or []
            if reasons:
                top = "、".join(f"{r['reason']}×{r['count']}" for r in reasons[:3])
                lines.append(f"未触发主因：{top}")
        except Exception:
            pass
    if metrics is not None:
        try:
            drafts = metrics.list_faq_drafts("draft", limit=20)
            if drafts:
                lines.append(f"待审核 FAQ 草稿：{len(drafts)} 条（控制台/管理员命令「FAQ草稿」查看）")
        except Exception:
            pass
    return "\n".join(lines).strip()


def health_snapshot(status, *, outbox=None, metrics=None, memory=None) -> dict:
    """返回健康摘要 + 问题列表；用于管理面板和异常播报。"""
    issues: list[str] = []
    gateway_ready = bool(getattr(status, "gateway_ready", False))
    paused = bool(getattr(status, "gateway_paused", False))
    if paused:
        issues.append("网关已暂停")
    elif not gateway_ready:
        issues.append("网关未就绪")
    last_event = getattr(status, "last_event_at", None)
    if last_event and time.time() - float(last_event) > 3600:
        issues.append("1 小时无新事件")
    pending_outbox = 0
    if outbox is not None:
        try:
            pending_outbox = int(outbox.pending_count())
            if pending_outbox > 0:
                issues.append(f"待补发消息 {pending_outbox} 条")
        except Exception:
            pass
    dash = {}
    if metrics is not None:
        try:
            dash = build_dashboard(metrics, days=1)
            if dash.get("total", 0) >= 5 and (dash.get("degrade_rate") or 0) >= 0.8:
                issues.append(f"近 24h 降级率偏高 {round((dash.get('degrade_rate') or 0) * 100)}%")
        except Exception:
            pass
    return {
        "ok": not issues,
        "issues": issues,
        "gateway_ready": gateway_ready,
        "outbox_pending": pending_outbox,
        "metrics_24h": dash,
        "memory": memory.stats() if memory is not None else {},
    }


def regression_candidates(metrics=None, limit: int = 20) -> list[str]:
    """从自评失败/降级记录里生成回归题候选（去重，供人工补进 tests/questions.md）。"""
    if metrics is None:
        return []
    try:
        rows = metrics.recent_evals(limit=max(50, limit * 4), failed_only=True)
    except Exception:
        return []
    out: list[str] = []
    seen: set[str] = set()
    for row in rows:
        q = " ".join(str(row.get("question") or "").split()).strip()
        if not q or q in seen:
            continue
        seen.add(q)
        out.append(q)
        if len(out) >= max(1, int(limit)):
            break
    return out


def write_regression_candidates(metrics, path) -> int:
    """把候选写进 state 里的 markdown，不自动改测试集（避免噪声进仓库）。"""
    items = regression_candidates(metrics)
    try:
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        lines = [
            "# 回归题候选（自动整理，人工确认后再补进 tests/questions.md）",
            "",
            "| 问题 | 期望命中文档 |",
            "|---|---|",
        ]
        for q in items:
            lines.append(f"| {q.replace('|', '｜')} |  |")
        Path(path).write_text("\n".join(lines) + "\n", encoding="utf-8")
    except Exception as exc:
        log.debug("回归候选写入失败：%s", type(exc).__name__)
        return 0
    return len(items)


def quarantine_health_text(snapshot: dict) -> str:
    lines = ["MeowBot 巡检发现异常："]
    lines.extend(f"- {item}" for item in snapshot.get("issues") or [])
    lines.append("可回复「评测看板」或到控制台查看。")
    return "\n".join(lines)