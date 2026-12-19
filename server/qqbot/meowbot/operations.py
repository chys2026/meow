"""运营与自维护：定期清理/合并记忆、自动 FAQ 草稿、周报、健康巡检摘要。"""

from __future__ import annotations

import json
import logging
import re
import shutil
import sqlite3
import time
from pathlib import Path

from . import llm
from .analytics import build_dashboard

log = logging.getLogger("meowbot.operations")

# 这些是纯时间/身份/闲聊类问题，不依赖文档事实，交给语义裁判只会被模型内部
# 过期日期或“资料未覆盖”误伤，直接跳过语义裁判。
_NON_DOC_QUESTION_RE = re.compile(
    r"^\s*(?:请问)?(?:现在几点|现在时间|当前时间|当前日期|今天几号|今天几月|"
    r"今天几[日号]|今天星期几|今天周几|现在星期几|现在周几|北京时间|"
    r"你是谁|你是什么模型|你是哪个模型|你叫什么|群里几个人|当前群里几个人|"
    r"现在群里几个人|最近谁发过言|今天好热|好热啊|在吗|你好|谢谢)"
)


def skip_semantic_judge(question: str) -> bool:
    return bool(_NON_DOC_QUESTION_RE.match(str(question or "")))


# 定时复核只把“刚产生的回答”计入实时质量口径；积压较久的回答按历史回填处理，
# 避免重启/夜间补跑把旧回答算进实时异常率并触发告警。
JUDGE_LIVE_MAX_AGE_SEC = 2 * 3600
# 实时复核是低样本趋势指标：至少 8 条、异常率 >= 50%，且近 6 小时仍有新复核才告警。
JUDGE_ALERT_MIN_SAMPLES = 8
JUDGE_ALERT_ISSUE_RATE = 0.5
JUDGE_ALERT_FRESH_SEC = 6 * 3600


def judge_bad_alert_text(dash: dict, now: float | None = None) -> str:
    """返回语义复核异常告警文案；不满足样本量/新鲜度阈值时返回空串。"""
    total = int((dash or {}).get("judge_live_total") or 0)
    rate = float((dash or {}).get("judge_live_issue_rate") or 0)
    last_ts = float((dash or {}).get("judge_live_last_ts") or 0)
    if total < JUDGE_ALERT_MIN_SAMPLES or rate < JUDGE_ALERT_ISSUE_RATE:
        return ""
    current = time.time() if now is None else now
    if not last_ts or current - last_ts > JUDGE_ALERT_FRESH_SEC:
        return ""
    pct = round(rate * 100)
    return (
        f"⚠️ MeowBot 语义复核异常率偏高（{pct}%，近 24h 实时复核 {total} 条），"
        "建议看「智能运营」自评异常。"
    )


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
                f"引用可验证 {pct(data.get('citation_accuracy'))}｜规则自检通过 {pct(data.get('selfcheck_pass_rate'))}"
                + (
                    f"｜语义复核通过 {pct(data.get('judge_pass_rate'))}（{data.get('judge_total')} 条）"
                    if data.get("judge_total")
                    else "｜语义复核暂无"
                )
                + f"｜平均 {data.get('avg_ms', 0)}ms"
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


def suggest_docs(engine, question: str, top_k: int = 3) -> list[dict]:
    """给 FAQ 草稿编辑器提供当前检索命中的文档依据。"""
    if engine is None or not hasattr(engine, "store") or not question.strip():
        return []
    try:
        chunks = engine.store.search(question, top_k=max(1, min(5, top_k)))
    except Exception:
        return []
    out: list[dict] = []
    for c in chunks:
        source = c.source
        try:
            url = engine.config.doc_url(source) if not source.startswith("faq/") else ""
        except Exception:
            url = ""
        out.append(
            {
                "source": source,
                "title": c.doc_title or c.title or source,
                "url": url,
                "score": round(float(c.score or 0), 2),
                "snippet": " ".join(str(c.body or "").split())[:260],
            }
        )
    return out


def run_semantic_reviews(status, limit: int = 3) -> dict:
    """抽样语义复核：让模型对照检索资料检查近期回答是否事实正确/答非所问。"""
    result = {"reviewed": 0, "ok": 0, "bad": 0, "failed": 0}
    metrics = getattr(status, "metrics", None)
    engine = getattr(status, "engine", None)
    if metrics is None or engine is None:
        return result
    try:
        rows = metrics.pending_judges(limit=max(1, min(10, int(limit))))
    except Exception:
        return result
    for row in rows:
        question = row.get("question") or ""
        age = time.time() - float(row.get("ts") or 0)
        backfill = age > JUDGE_LIVE_MAX_AGE_SEC
        if skip_semantic_judge(question):
            metrics.record_judge(
                row["id"], True, [], "非文档型问答，免语义裁判", status="done",
                backfill=backfill,
            )
            result["reviewed"] += 1
            result["ok"] += 1
            continue
        evidence = ""
        try:
            chunks = engine.store.search(question, top_k=5)
            evidence = "\n\n".join(
                f"【{c.doc_title or c.title}｜{c.source}】\n{str(c.body or '')[:650]}"
                for c in chunks
            )
        except Exception:
            evidence = ""
        try:
            verdict = llm.judge_answer(
                engine.config,
                row.get("question") or "",
                row.get("answer") or "",
                evidence,
                getattr(engine, "settings", None),
            )
        except Exception:
            verdict = None
        if verdict is None:
            metrics.record_judge(
                row["id"], None, [], "模型不可用或返回无法解析",
                status="failed", backfill=backfill,
            )
            result["failed"] += 1
            continue
        metrics.record_judge(
            row["id"],
            bool(verdict.get("ok")),
            verdict.get("issues") or [],
            verdict.get("reason") or "",
            status="done",
            backfill=backfill,
        )
        result["reviewed"] += 1
        if verdict.get("ok"):
            result["ok"] += 1
        else:
            result["bad"] += 1
    return result


def health_snapshot(status, *, outbox=None, metrics=None, memory=None) -> dict:
    """返回健康摘要 + 问题列表；用于管理面板和异常播报。"""
    issues: list[str] = []
    warnings: list[str] = []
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
    dead_outbox = 0
    if outbox is not None:
        try:
            pending_outbox = int(outbox.pending_count())
            if pending_outbox > 0:
                issues.append(f"待补发消息 {pending_outbox} 条")
            try:
                ostats = outbox.stats()
                dead_outbox = int(ostats.get("dead") or 0)
                if dead_outbox > 0:
                    issues.append(f"补发彻底失败 {dead_outbox} 条")
            except Exception:
                pass
        except Exception:
            pass
    dash = {}
    if metrics is not None:
        try:
            dash = build_dashboard(metrics, days=1)
            if dash.get("total", 0) >= 5 and (dash.get("degrade_rate") or 0) >= 0.8:
                issues.append(f"近 24h 降级率偏高 {round((dash.get('degrade_rate') or 0) * 100)}%")
            # 只对实时语义复核的异常率告警；历史回填的旧回答不计入，避免旧数据长期触发提醒。
            if judge_bad_alert_text(dash):
                issues.append("语义复核异常率偏高 50%+")
            guard_fb = int(dash.get("faq_guard_fallback") or 0)
            if dash.get("total", 0) >= 5 and guard_fb >= 3 and (dash.get("faq_guard_fallback_rate") or 0) >= 0.3:
                # 只在近 3 小时仍有少量新回答且回退率仍高时才报“需要处理”；
                # 否则 24h 窗口里的历史回退（例如部署修复前）只作为观察项，避免旧告警常驻。
                recent_rows = metrics.recent_evals(limit=100, days=1)
                cutoff = time.time() - 3 * 3600
                recent = [r for r in recent_rows if float(r.get("ts") or 0) >= cutoff]
                recent_fb = sum(
                    1 for r in recent if "faq_guard_fallback" in (r.get("issues") or [])
                )
                if recent and recent_fb >= 1 and recent_fb / len(recent) >= 0.3:
                    issues.append(
                        f"FAQ 守门回退偏多：近3小时 {recent_fb}/{len(recent)}，"
                        f"近24小时 {guard_fb}/{dash.get('total')}（模型答案被固定卡片替换）"
                    )
                else:
                    warnings.append(
                        f"近 24 小时有 {guard_fb}/{dash.get('total')} 次 FAQ 守门回退，"
                        "但近 3 小时无新回退（属历史记录，继续观察）"
                    )
        except Exception:
            pass
        try:
            calls = metrics.model_call_stats(hours=1)
            total_calls = int(calls.get("total") or 0)
            ok_calls = sum(int(t.get("ok") or 0) for t in calls.get("tasks") or [])
            if total_calls >= 5 and ok_calls / max(1, total_calls) < 0.5:
                warnings.append(
                    f"近 1 小时模型调用成功率偏低 {ok_calls}/{total_calls}，请检查模型链路"
                )
            maint = metrics.maintenance_status(limit=20)
            now = time.time()
            for row in maint:
                kind = str(row.get("kind") or "")
                if kind in ("consolidate", "topics", "hourly") and not row.get("ok"):
                    if now - float(row.get("ts") or 0) <= 24 * 3600:
                        warnings.append(f"后台任务 {kind} 最近一次运行失败")
                if kind == "hourly" and now - float(row.get("ts") or 0) > 2 * 3600:
                    warnings.append("后台维护任务超过 2 小时未运行")
        except Exception:
            pass
    engine = getattr(status, "engine", None)
    model = {}
    if engine is not None:
        try:
            configured = bool(engine._model_configured())
            healthy = bool(engine._model_healthy())
            cooldown = max(0, int((engine._model_down_until - time.monotonic())))
            model = {
                "configured": configured,
                "healthy": healthy,
                "cooldown_sec": cooldown,
            }
            if configured and not healthy:
                warnings.append(f"模型冷却中（约 {max(1, cooldown)} 秒后重试），当前走文档兜底")
            if not configured:
                warnings.append("模型未配置，当前只走文档/FAQ 兜底")
        except Exception:
            pass
    return {
        "ok": not issues,
        "issues": issues,
        "warnings": warnings,
        "gateway_ready": gateway_ready,
        "outbox_pending": pending_outbox,
        "outbox_dead": dead_outbox,
        "metrics_24h": dash,
        "memory": memory.stats() if memory is not None else {},
        "model": model,
    }


def backup_state(state_dir, keep: int = 5) -> dict:
    """用 SQLite 在线备份 API 把 state 下所有数据库备份到 backups/<时间>/。"""
    root = Path(state_dir)
    folder = root / "backups" / time.strftime("%Y%m%d-%H%M%S")
    folder.mkdir(parents=True, exist_ok=True)
    files = 0
    errors: list[str] = []
    for db_path in sorted(root.glob("*.sqlite3")):
        try:
            dst = sqlite3.connect(str(folder / db_path.name))
            src = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
            try:
                src.backup(dst)
            finally:
                dst.close()
                src.close()
            files += 1
        except Exception as exc:
            errors.append(f"{db_path.name}: {exc}")
    for extra in ("maintenance.json", "brief.json", "weekly.json", "eval_candidates.md"):
        src = root / extra
        if src.exists():
            try:
                shutil.copy2(src, folder / extra)
                files += 1
            except OSError:
                pass
    backups = sorted(
        [p for p in (root / "backups").iterdir() if p.is_dir()],
        key=lambda p: p.name,
        reverse=True,
    )
    for old in backups[max(1, int(keep)):]:
        shutil.rmtree(old, ignore_errors=True)
    return {"path": str(folder), "files": files, "errors": errors}


def propose_candidate_smart(
    memory, group: str, content: str, *, kind: str = "fact",
    reason: str = "", source: str = "auto", config=None, settings=None,
    judge: bool = True,
) -> int:
    """候选记忆统一入口：先混合找冲突，再用模型判断 duplicate/conflict/supersede。"""
    if memory is None or not group or len(str(content or "").strip()) < 4:
        return 0
    try:
        conflicts = memory.find_conflicts(group, content, limit=4)
    except Exception:
        conflicts = []
    try:
        semantic_conflicts = memory.find_conflicts(group, content, limit=4, semantic=True)
    except Exception:
        semantic_conflicts = []
    by_id = {int(c.get("id") or 0): dict(c) for c in conflicts if c.get("id")}
    for c in semantic_conflicts:
        cid = int(c.get("id") or 0)
        if not cid:
            continue
        if cid in by_id:
            by_id[cid].update({k: v for k, v in c.items() if k in ("semantic", "similarity")})
        else:
            by_id[cid] = dict(c)
    merged = list(by_id.values())[:4]
    judge_status = "heuristic" if merged else ""
    judge_reason = ""
    if judge and merged and config is not None:
        judged = 0
        for c in merged[:2]:
            try:
                verdict = llm.judge_memory_conflict(
                    config, str(c.get("content") or ""), content, settings
                )
            except Exception:
                verdict = None
            if not verdict:
                continue
            relation = str(verdict.get("relation") or "independent")
            c["relation"] = relation
            c["reason"] = str(verdict.get("reason") or "")
            if relation in ("conflict", "supersede"):
                c["opposite"] = True
            if relation != "independent":
                judged += 1
                judge_status = "model"
                judge_reason = f"{relation}: {c['reason']}"[:300]
        if merged and not judged and judge_status != "model":
            judge_status = "heuristic"
    cid = memory.propose_candidate(
        group, content, kind=kind, reason=reason, source=source,
        conflicts=merged, judge_status=judge_status, judge_reason=judge_reason,
    )
    return int(cid or 0)


def summarize_topics(memory, config, settings=None, limit: int = 3) -> dict:
    """把近期多人话题整理成结构化摘要（结论/未解决点），只更新话题表。"""
    result = {"topics": 0, "updated": 0, "failed": 0}
    if memory is None or config is None:
        return result
    try:
        items = memory.topics_needing_summary(limit=limit)
    except Exception:
        return result
    result["topics"] = len(items)
    for item in items:
        try:
            summary = llm.summarize_topic(
                config, str(item.get("group") or ""), item.get("messages") or [], settings
            )
        except Exception:
            summary = None
        if not summary:
            result["failed"] += 1
            continue
        try:
            ok = memory.update_topic_summary(
                int(item["id"]),
                title=summary.get("title") or "",
                summary=summary.get("summary") or "",
                conclusion=summary.get("conclusion") or "",
                unresolved=summary.get("unresolved") or "",
            )
        except Exception:
            ok = False
        if ok:
            result["updated"] += 1
        else:
            result["failed"] += 1
    return result


def consolidate_sessions(
    memory, sessions, case_store, config, settings=None, *,
    limit: int = 3, idle_min: float = 1800.0, days: int = 7,
) -> dict:
    """低频后台整理：把空闲会话总结成用户档案字段 + 待审核记忆候选。"""
    result = {"sessions": 0, "cases": 0, "candidates": 0, "failed": 0}
    if memory is None or sessions is None or config is None:
        return result
    if not llm.deployments(config, settings):
        return result
    try:
        convs = sessions.recent_conversations(limit=30, days=days)
    except Exception:
        return result
    now = time.time()
    tried = 0
    for conv in convs:
        if tried >= max(1, int(limit)):
            break
        key = str(conv.get("key") or "")
        if ":" not in key:
            continue
        updated_ts = float(conv.get("updated_ts") or 0)
        if now - updated_ts < idle_min:
            continue
        try:
            if updated_ts <= memory.consolidation_mark(key):
                continue
        except Exception:
            pass
        turns = conv.get("turns") or []
        if len(turns) < 4:
            continue
        group, user = key.split(":", 1)
        if not group or not user:
            continue
        tried += 1
        lines = []
        for msg in turns[-20:]:
            role = "群友" if msg.get("role") == "user" else "MeowBot"
            text = " ".join(str(msg.get("content") or "").split())[:400]
            if text:
                lines.append(f"{role}：{text}")
        transcript = "\n".join(lines)
        existing = ""
        if case_store is not None:
            try:
                rec = case_store.get(group, user)
                if rec:
                    existing = rec.get("summary") or json.dumps(rec.get("slots") or {}, ensure_ascii=False)
            except Exception:
                existing = ""
        try:
            out = llm.consolidate_session(config, transcript, existing, settings)
        except Exception:
            out = None
        if not out:
            result["failed"] += 1
            # 失败的也先标记，避免每小时反复烧模型；下个会话有更新会重新触发。
            try:
                memory.mark_consolidated(key, updated_ts)
            except Exception:
                pass
            continue
        result["sessions"] += 1
        fields = {
            k: v for k, v in out.items()
            if k in ("topic", "platform", "version", "symptom", "tried", "missing", "notes")
            and str(v or "").strip()
        }
        summary = str(out.get("summary") or "").strip()
        if case_store is not None and (fields or summary):
            try:
                case_store.update(group, user, fields, summary=summary[:1200])
                result["cases"] += 1
            except Exception:
                pass
        for cand in (out.get("memory_candidates") or [])[:2]:
            try:
                cid = propose_candidate_smart(
                    memory, group, cand, kind="fact",
                    reason=f"后台整理会话（{len(turns) // 2} 轮）",
                    source="auto_consolidate", config=config, settings=settings,
                )
            except Exception:
                cid = 0
            if cid:
                result["candidates"] += 1
        try:
            memory.mark_consolidated(key, updated_ts)
        except Exception:
            pass
    return result


def generate_memory_candidates(
    memory, metrics, limit: int = 3, group: str = "",
    *, config=None, settings=None,
) -> dict:
    """从近期已审核 FAQ / 高频问题沉淀候选记忆，交给管理员确认后再生效。"""
    result = {"created": 0, "candidates": []}
    if memory is None or metrics is None:
        return result
    try:
        drafts = metrics.list_faq_drafts("approved", limit=50)
    except Exception:
        drafts = []
    for item in drafts:
        if len(result["candidates"]) >= max(1, int(limit)):
            break
        q = " ".join(str(item.get("question") or "").split()).strip()
        a = " ".join(str(item.get("answer") or "").split()).strip()
        if len(q) < 4 or len(a) < 8:
            continue
        content = f"FAQ：{q} —— {a[:260]}"
        item_group = str(item.get("group") or "").strip()
        if not item_group:
            m = re.search(r"群\s*([0-9A-Fa-f]{16,32})", str(item.get("note") or ""))
            item_group = m.group(1) if m else str(group or "").strip()
        if not item_group:
            continue
        cid = propose_candidate_smart(
            memory, item_group, content, kind="faq",
            reason=f"来自已审核 FAQ 草稿 #{item.get('id')}（出现 {item.get('cluster_count', 1)} 次）",
            source="auto_faq", config=config, settings=settings,
        )
        if cid:
            result["created"] += 1
            result["candidates"].append(cid)
    return result


FAQ_BAD_MARKERS = ("TODO", "待补", "待确认", "{doc:", "示例答案")


def check_faq_health(faq_obj, max_age_days: int = 365) -> dict:
    """检查本地 FAQ 沉淀：空答案、占位符、未闭合代码块、过期条目等。"""
    issues: list[dict] = []
    if faq_obj is None:
        return {"ok": True, "total": 0, "issues": []}
    try:
        items = faq_obj.list(500)
    except Exception:
        items = []
    now = time.time()
    for item in items:
        fid = str(item.get("id") or "")
        title = str(item.get("title") or fid)
        try:
            text = faq_obj.get(fid)
        except Exception:
            text = ""
        body = ""
        if text:
            lines = text.splitlines()
            body = "\n".join(
                line for line in lines if not line.startswith(("# ", "---", "来源：", "<!--"))
            ).strip()
        reasons = []
        if len(body) < 8:
            reasons.append("答案为空或过短")
        if any(marker in text for marker in FAQ_BAD_MARKERS):
            reasons.append("包含未完成占位符")
        if text.count("```") % 2 == 1:
            reasons.append("代码块未闭合")
        urls = re.findall(r"https?://[^\s)）]+", body)
        if any("localhost" in u or "127.0.0.1" in u for u in urls):
            reasons.append("包含本机地址链接")
        age_days = int((now - float(item.get("ts") or now)) / 86400)
        if max_age_days and age_days > max_age_days:
            reasons.append(f"已沉淀 {age_days} 天，建议复核")
        if reasons:
            issues.append(
                {"id": fid, "title": title, "age_days": age_days, "reasons": reasons}
            )
    return {"ok": not issues, "total": len(items), "issues": issues}


def restore_backup(backup_dir, target_dir, *, overwrite: bool = False) -> dict:
    """把备份目录里的 sqlite/json 恢复到目标目录（先校验路径，默认不覆盖）。"""
    src = Path(backup_dir)
    dst = Path(target_dir)
    if not src.is_dir():
        return {"ok": False, "restored": 0, "error": "备份目录不存在"}
    allowed = (".sqlite3", ".json", ".md")
    files = [p for p in src.iterdir() if p.is_file() and p.suffix in allowed]
    if not files:
        return {"ok": False, "restored": 0, "error": "备份目录里没有可恢复文件"}
    dst.mkdir(parents=True, exist_ok=True)
    restored = 0
    skipped: list[str] = []
    for item in files:
        target = dst / item.name
        if target.exists() and not overwrite:
            skipped.append(item.name)
            continue
        try:
            if item.suffix == ".sqlite3":
                source = sqlite3.connect(f"file:{item}?mode=ro", uri=True)
                out = sqlite3.connect(str(target))
                try:
                    source.backup(out)
                finally:
                    out.close()
                    source.close()
            else:
                shutil.copy2(item, target)
            restored += 1
        except Exception as exc:
            skipped.append(f"{item.name}:{type(exc).__name__}")
    return {
        "ok": restored > 0,
        "restored": restored,
        "skipped": skipped,
        "path": str(dst),
    }


def regression_candidates(metrics=None, limit: int = 20, feedback=None) -> list[str]:
    """从自评失败/降级记录与差评复核队列生成回归题候选（去重，供补进 tests/questions.md）。"""
    out: list[str] = []
    seen: set[str] = set()
    if feedback is not None:
        try:
            for item in feedback.review_queue(limit=max(20, limit * 2)):
                q = " ".join(str(item.get("question") or "").split()).strip()
                if q and q not in seen:
                    seen.add(q)
                    out.append(q)
        except Exception:
            pass
    if metrics is not None:
        try:
            rows = metrics.recent_evals(limit=max(50, limit * 4), failed_only=True)
        except Exception:
            rows = []
        for row in rows:
            q = " ".join(str(row.get("question") or "").split()).strip()
            if q and q not in seen:
                seen.add(q)
                out.append(q)
    return out[: max(1, int(limit))]


def write_regression_candidates(metrics, path, feedback=None) -> int:
    """把候选写进 state 里的 markdown，不自动改测试集（避免噪声进仓库）。"""
    items = regression_candidates(metrics, feedback=feedback)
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