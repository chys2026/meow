from __future__ import annotations

import json
import sqlite3
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from meowbot import (
    alerts, analytics, audit, engine as engine_mod, humanize, intents, llm, memory,
    operations, outbox as outbox_mod, persona, richmedia, webtool,
)


class HumanizeTest(unittest.TestCase):
    def test_polish_strips_service_tone_and_keeps_references(self):
        raw = (
            "作为AI助手，感谢您的提问，模型降级了，系统提示说先看文档。\n\n"
            "参考：\n1. 快速开始：https://example.com/a.html"
        )
        out = humanize.polish_reply(raw)
        self.assertNotIn("作为AI助手", out)
        self.assertNotIn("感谢您的提问", out)
        self.assertNotIn("系统提示", out)
        self.assertIn("参考：", out)
        self.assertIn("https://example.com/a.html", out)

    def test_delay_bounds_and_ack(self):
        self.assertEqual(humanize.human_delay_seconds(0), 0.0)
        val = humanize.human_delay_seconds(1.5)
        self.assertGreaterEqual(val, 0.2)
        self.assertLessEqual(val, 1.5)
        self.assertTrue(humanize.ack_text())

    def test_natural_miss_note(self):
        one = humanize.natural_miss_note(1)
        two = humanize.natural_miss_note(2)
        self.assertIn("没查到", one)
        self.assertIn("问到好几次", two)


class PersonaTest(unittest.TestCase):
    def test_default_persona_prompt(self):
        p = persona.load_persona(None, "g1", relationship="老熟人", label="阿明")
        text = p.prompt(group_name="测试群")
        self.assertIn("MeowBot", text)
        self.assertIn("测试群", text)
        self.assertIn("老熟人", text)
        self.assertIn("不编造链接", text)

    def test_group_override(self):
        class S:
            def value(self, key, group):
                if key == "persona_name":
                    return "猫猫"
                if key == "persona_tone":
                    return "lively"
                return ""

        p = persona.load_persona(S(), "g1")
        self.assertEqual(p.name, "猫猫")
        self.assertIn("活泼", p.prompt())


class MemoryStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = memory.GroupMemoryStore(Path(self.tmp.name) / "m.sqlite3")
        self.addCleanup(self.store.close)

    def test_add_update_delete_and_export(self):
        mid = self.store.add_memory("g1", "群主喜欢用 TV 版", kind="fact", pinned=True)
        self.assertGreater(mid, 0)
        # same content updates not duplicates
        again = self.store.add_memory("g1", "群主喜欢用 TV 版")
        self.assertEqual(again, mid)
        items = self.store.list_memories("g1")
        self.assertEqual(len(items), 1)
        self.assertTrue(items[0]["pinned"])
        self.assertIn("群主喜欢用 TV 版", self.store.format_for_prompt("g1", "u1", "TV 版"))
        exported = json.loads(self.store.export("g1"))
        self.assertEqual(len(exported["memories"]), 1)
        self.assertTrue(self.store.delete_memory(mid, "g1"))
        self.assertEqual(self.store.list_memories("g1"), [])

    def test_relationship_and_topics(self):
        rel1 = self.store.observe_user("g1", "u1")
        self.assertIn("新", self.store.observe_user("g1", "u1"))
        self.store.observe_user("g1", "u1")
        rel2 = self.store.observe_user("g1", "u1")
        self.assertIn("常客", self.store.observe_user("g1", "u1"))
        self.store.observe_topic("g1", "u1", "iOS 加密源解密失败怎么办")
        self.store.observe_topic("g1", "u2", "iOS 加密源还是解密失败")
        topics = self.store.active_topics("g1")
        self.assertTrue(topics)
        self.assertIn("iOS", json.dumps(topics, ensure_ascii=False))
        ctx = self.store.topic_context("g1", "iOS")
        self.assertTrue(ctx)

    def test_merge_and_prune(self):
        self.store.add_memory("g1", "群主喜欢用 TV 版")
        self.store.add_memory("g1", "群主喜欢用 TV 版。")
        merged = self.store.merge_duplicates("g1")
        self.assertEqual(merged, 1)
        self.assertEqual(len(self.store.list_memories("g1")), 1)
        self.assertGreaterEqual(self.store.prune(), 0)


class AnalyticsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.metrics = analytics.MetricsStore(Path(self.tmp.name) / "a.sqlite3")
        self.addCleanup(self.metrics.close)

    def test_reflect_ignores_short_chitchat_off_topic(self):
        res = analytics.heuristic_reflect(
            "现在几点了",
            "现在是 2026年12月18日 10:00，星期五（UTC+8）。",
            {"status": "agent"},
        )
        self.assertNotIn("off_topic", res["issues"])
        self.assertTrue(res["passed"])

    def test_reflect_and_dashboard(self):
        res = analytics.heuristic_reflect(
            "怎么安装应用",
            "去下载页安装。\n\n参考：\n1. https://x/a.html",
            {"status": "llm", "evidence": [{"url": "x"}]},
        )
        self.assertTrue(res["passed"])
        self.assertEqual(res["citation_state"], "verified")
        self.metrics.record_eval(
            group="g1", user="u1", question="怎么安装应用",
            answer="去下载页安装。\n\n参考：\n1. https://x/a.html",
            meta={"status": "llm", "evidence": ["x"], "total_ms": 120},
        )
        self.metrics.record_eval(
            group="g1", user="u1", question="怎么安装应用",
            answer="按文档操作",
            meta={"status": "intent", "total_ms": 5},
        )
        self.metrics.record_eval(
            group="g1", user="u1", question="播放失败怎么办",
            answer="模型暂时不可用",
            meta={"status": "fallback", "total_ms": 80},
        )
        dash = analytics.build_dashboard(self.metrics, days=7, group="g1")
        self.assertEqual(dash["total"], 3)
        self.assertAlmostEqual(dash["model_rate"], 1 / 3, places=2)
        self.assertAlmostEqual(dash["degrade_rate"], 1 / 3, places=2)
        # 直答 intent 不算降级，也不应拖累自评通过率
        self.assertAlmostEqual(dash["selfcheck_pass_rate"], 2 / 3, places=2)
        self.assertIn("daily", dash)

    def test_cluster_and_faq_draft(self):
        items = [
            {"question": "怎么安装 TV 版", "count": 3, "source": "miss"},
            {"question": "怎么安装TV版", "count": 2, "source": "miss"},
            {"question": "字幕不显示", "count": 1, "source": "miss"},
        ]
        clusters = analytics.cluster_questions(items)
        self.assertLessEqual(len(clusters), 2)
        class FakeMisses:
            def recent(self, limit=200, order="count"):
                return [{"question": "怎么安装 TV 版", "count": 5, "ignored": False}]

        created = self.metrics.generate_faq_drafts(FakeMisses(), None, limit=3)
        self.assertEqual(len(created), 1)
        draft = self.metrics.get_faq_draft(created[0]["id"])
        self.assertIn("TV", draft["question"])
        self.assertTrue(self.metrics.update_faq_draft(draft["id"], answer="去下载页安装", status="approved"))
        self.assertEqual(self.metrics.list_faq_drafts("approved")[0]["answer"], "去下载页安装")


class OperationsTest(unittest.TestCase):
    def test_health_and_report(self):
        status = SimpleNamespace(
            gateway_ready=False, gateway_paused=False, last_event_at=time.time(), faq=None,
        )
        snap = operations.health_snapshot(status)
        self.assertFalse(snap["ok"])
        self.assertIn("网关未就绪", snap["issues"])
        text = operations.quarantine_health_text(snap)
        self.assertIn("网关未就绪", text)
        self.assertIn("运行简报", operations.build_weekly_report())
        # 回归题候选写入
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        m = analytics.MetricsStore(Path(tmp.name) / "m.sqlite3")
        self.addCleanup(m.close)
        m.record_eval(group="g", user="u", question="怎么安装应用", answer="", meta={"status": "fallback"})
        path = Path(tmp.name) / "eval_candidates.md"
        self.assertEqual(operations.write_regression_candidates(m, path), 1)
        self.assertIn("怎么安装应用", path.read_text(encoding="utf-8"))


class WebToolTest(unittest.TestCase):
    def test_validation(self):
        with self.assertRaises(webtool.WebFetchError):
            webtool.fetch_page("")
        with self.assertRaises(webtool.WebFetchError):
            webtool.fetch_page("file:///etc/passwd")
        with self.assertRaises(webtool.WebFetchError):
            webtool.fetch_page("http:///nohost")

    def test_extract_html(self):
        fake = SimpleNamespace(
            url="https://example.com/a", content_type="text/html; charset=utf-8",
            data=b"<html><head><title>Meow</title><style>.x{}</style></head>"
                 b"<body><h1>Hello</h1><p>World &amp; more</p><script>x()</script>"
                 b"<nav>GitHub navigation noise</nav><footer>footer noise</footer></body></html>",
        )
        with patch.object(webtool.SafeFetcher, "fetch", return_value=fake):
            page = webtool.fetch_page("https://example.com/a")
        self.assertEqual(page.title, "Meow")
        self.assertIn("Hello", page.text)
        self.assertIn("World & more", page.text)
        self.assertNotIn("x()", page.text)
        self.assertNotIn("navigation noise", page.text)
        self.assertNotIn("footer noise", page.text)

    def test_github_repo_list_extracted(self):
        html = (
            b'<html><body><a href="/upchr/meow" itemprop="name codeRepository">meow</a>'
            b'<p itemprop="description">\xe7\x8c\xab\xe7\xaa\x9d Meow TV</p>'
            b'<a href="/upchr/meow-sources-hub" itemprop="name codeRepository">meow-sources-hub</a>'
            b'<p itemprop="description">\xe8\x81\x9a\xe5\x90\x88\xe6\xba\x90</p></body></html>'
        )
        fake = SimpleNamespace(
            url="https://github.com/upchr?tab=repositories",
            content_type="text/html; charset=utf-8", data=html,
        )
        with patch.object(webtool.SafeFetcher, "fetch", return_value=fake):
            page = webtool.fetch_page("https://github.com/upchr?tab=repositories")
        self.assertIn("GitHub 仓库列表（2 个）", page.text)
        self.assertIn("- meow：猫窝 Meow TV", page.text)
        self.assertIn("- meow-sources-hub：聚合源", page.text)


class RichmediaDocumentTest(unittest.IsolatedAsyncioTestCase):
    async def test_upload_document_returns_file_info(self):
        class Http:
            async def request(self, route, json=None):
                self.payload = json
                return {"file_info": "INFO"}

        class Api:
            def __init__(self):
                self._http = Http()

        api = Api()
        info = await richmedia.upload_document(api, "g1", "log.txt", b"hello")
        self.assertEqual(info, "INFO")
        self.assertEqual(api._http.payload["file_type"], 4)
        self.assertEqual(api._http.payload["file_name"], "log.txt")

    async def test_upload_document_too_large(self):
        info = await richmedia.upload_document(object(), "g1", "a.bin", b"x" * (richmedia.MAX_BYTES + 1))
        self.assertIsNone(info)


class NewIntentTest(unittest.TestCase):
    def test_new_direct_and_anchor(self):
        self.assertTrue(intents.match("字幕不显示怎么办").direct)
        self.assertTrue(intents.match("TV 遥控器返回键怎么用").direct)
        hit = intents.match("导入源包后没有站点")
        self.assertFalse(hit.direct)
        self.assertEqual(hit.name, "source_issue")
        # 诊断类“转码很卡怎么办”交给模型 + 文档，不应被直答抢走
        hit = intents.match("转码很卡怎么办")
        self.assertFalse(bool(hit and hit.direct))


class GuardAndJudgeTest(unittest.TestCase):
    def test_quick_guard(self):
        canonical = "打开设置 → 应用管理 → 安装，然后访问 https://meow.example/guide/install.html 查看步骤。"
        ok, reason = engine_mod.Engine._quick_guard(
            canonical,
            "先打开设置里的应用管理点安装，详细图文看 https://meow.example/guide/install.html 。",
        )
        self.assertTrue(ok, reason)
        # 链接由参考区统一追加：正文缺链接但步骤覆盖到位，不应把答案整段替换掉
        ok_no_link, reason = engine_mod.Engine._quick_guard(
            canonical, "先打开设置，进应用管理点安装，然后查看步骤就行。"
        )
        self.assertTrue(ok_no_link, reason)
        bad, reason = engine_mod.Engine._quick_guard(canonical, "你可以试试重启设备。")
        self.assertFalse(bad)
        self.assertEqual(reason, "coverage_low")
        bad_link, reason = engine_mod.Engine._quick_guard(canonical, "完全无关的答案，什么都不提。")
        self.assertFalse(bad_link)

    def test_judge_answer_parses_json(self):
        cfg = SimpleNamespace()
        with patch.object(llm, "deployments", return_value=[object()]), patch.object(
            llm, "chat", return_value={"content": '```json\n{"ok": false, "issues": "答非所问", "reason": "没回答安装步骤"}\n```'}
        ):
            verdict = llm.judge_answer(cfg, "怎么安装", "去重启", "安装文档")
        self.assertIsNotNone(verdict)
        self.assertFalse(verdict["ok"])
        self.assertEqual(verdict["issues"], ["答非所问"])
        with patch.object(llm, "deployments", return_value=[object()]), patch.object(
            llm, "chat", return_value={"content": "不是 JSON"}
        ):
            self.assertIsNone(llm.judge_answer(cfg, "q", "a"))


class GovernanceExtendedTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def test_memory_soft_delete_preview_and_shared(self):
        store = memory.GroupMemoryStore(self.root / "m.sqlite3")
        self.addCleanup(store.close)
        mid = store.add_memory("g1", "安装应用要去设置里的应用管理", kind="fact", pinned=True)
        self.assertTrue(store.delete_memory(mid, "g1"))
        self.assertEqual(store.list_memories("g1"), [])
        deleted = store.list_memories("g1", deleted_only=True)
        self.assertEqual(len(deleted), 1)
        self.assertTrue(deleted[0]["deleted"])
        self.assertTrue(store.restore_memory(mid, "g1"))
        self.assertEqual(len(store.list_memories("g1")), 1)
        store.observe_user("g1", "u1")
        preview = store.injection_preview("g1", "u1", "怎么安装应用")
        self.assertIn("安装应用", preview["text"])
        self.assertIn(mid, preview["memory_ids"])
        self.assertIn("relationship", preview)
        self.assertTrue(store.list_user_stats("g1"))

        sid = store.add_shared_memory("安装通用步骤，联系 QQ 123456789 或 @张三 看 openid ABCD1234ABCD1234EF")
        self.assertGreater(sid, 0)
        content = store.list_shared_memories()[0]["content"]
        self.assertNotIn("123456789", content)
        self.assertNotIn("@张三", content)
        self.assertNotIn("ABCD1234ABCD1234EF", content)
        self.assertIn("[已脱敏]", content)
        self.assertTrue(store.delete_shared_memory(sid))

    def test_skip_semantic_judge_for_non_doc_questions(self):
        self.assertTrue(operations.skip_semantic_judge("现在几点了"))
        self.assertTrue(operations.skip_semantic_judge("现在几点了？"))
        self.assertTrue(operations.skip_semantic_judge("你是谁"))
        self.assertFalse(operations.skip_semantic_judge("怎么安装应用"))
        self.assertFalse(operations.skip_semantic_judge("上次发版什么时间"))

    def test_analytics_judge_and_faq_draft_extended(self):
        metrics = analytics.MetricsStore(self.root / "a.sqlite3")
        self.addCleanup(metrics.close)
        metrics.record_eval(
            group="g1", user="u1", question="怎么安装应用",
            answer="完整回答内容示例",
            meta={"status": "agent", "faq_guard": "passed", "total_ms": 100},
        )
        pending = metrics.pending_judges(5)
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0]["answer"], "完整回答内容示例")
        self.assertTrue(metrics.record_judge(pending[0]["id"], False, ["off_topic"], "答歪了", "done"))
        ev = metrics.get_eval(pending[0]["id"])
        self.assertFalse(ev["judge_ok"])
        self.assertEqual(ev["faq_guard"], "passed")
        dash = metrics.dashboard(days=7, group="g1")
        self.assertEqual(dash["judge_total"], 1)
        self.assertEqual(dash["judge_live_total"], 1)
        self.assertEqual(dash["judge_pass_rate"], 0.0)
        self.assertEqual(dash["judge_issue_rate"], 1.0)
        self.assertEqual(dash["judge_live_issue_rate"], 1.0)
        self.assertGreater(dash["judge_live_last_ts"], 0)

        # 历史回填的评测只进总览，不计入实时告警口径。
        metrics.record_eval(
            group="g1", user="u1", question="怎么导入源",
            answer="旧回答示例", meta={"status": "agent", "total_ms": 80},
        )
        pending2 = metrics.pending_judges(5)
        self.assertEqual(len(pending2), 1)
        self.assertTrue(metrics.record_judge(
            pending2[0]["id"], True, [], "回填通过", "done", backfill=True
        ))
        dash = metrics.dashboard(days=7, group="g1")
        self.assertEqual(dash["judge_total"], 2)
        self.assertEqual(dash["judge_live_total"], 1)
        self.assertEqual(dash["judge_live_issue_rate"], 1.0)

        draft = metrics.add_faq_draft(
            "怎么导入源", "打开设置 → 源管理 → 导入", source="miss",
            samples=["源怎么导入", "如何导入源"],
            evidence=[{"source": "guide/source.md", "score": 9.2}],
        )
        item = metrics.get_faq_draft(draft["id"])
        self.assertEqual(item["samples"], ["源怎么导入", "如何导入源"])
        self.assertEqual(item["evidence"][0]["source"], "guide/source.md")
        self.assertTrue(metrics.delete_faq_draft(draft["id"]))
        self.assertEqual(metrics.list_faq_drafts("draft"), [])
        self.assertTrue(metrics.list_faq_drafts("deleted"))

    def test_semantic_review_marks_stale_rows_backfill(self):
        metrics = analytics.MetricsStore(self.root / "stale.sqlite3")
        self.addCleanup(metrics.close)
        metrics.record_eval(
            group="g1", user="u1", question="怎么安装应用",
            answer="旧回答", meta={"status": "auto", "total_ms": 50},
        )
        metrics.record_eval(
            group="g1", user="u1", question="怎么导入源",
            answer="新回答", meta={"status": "auto", "total_ms": 50},
        )
        rows = metrics._db.execute("SELECT id, ts FROM evals ORDER BY id").fetchall()
        old_id, new_id = rows[0][0], rows[1][0]
        metrics._db.execute(
            "UPDATE evals SET ts=? WHERE id=?",
            (time.time() - operations.JUDGE_LIVE_MAX_AGE_SEC - 60, old_id),
        )
        metrics._db.commit()
        engine = SimpleNamespace(
            store=SimpleNamespace(search=lambda q, top_k=5: []),
            config=SimpleNamespace(),
            settings=None,
        )
        status = SimpleNamespace(metrics=metrics, engine=engine)
        verdict = {"ok": False, "issues": ["事实错误"], "reason": "测试"}
        with patch.object(llm, "judge_answer", return_value=verdict):
            res = operations.run_semantic_reviews(status, limit=5)
        self.assertEqual(res["reviewed"], 2)
        backfill = dict(metrics._db.execute(
            "SELECT id, judge_backfill FROM evals WHERE id IN (?,?)", (old_id, new_id)
        ).fetchall())
        self.assertEqual(backfill[old_id], 1)
        self.assertEqual(backfill[new_id], 0)

    def test_judge_alert_requires_sample_and_freshness(self):
        now = time.time()
        low = {
            "judge_live_total": 4,
            "judge_live_issue_rate": 0.75,
            "judge_live_last_ts": now,
        }
        self.assertEqual(operations.judge_bad_alert_text(low, now=now), "")
        enough = {
            "judge_live_total": 8,
            "judge_live_issue_rate": 0.5,
            "judge_live_last_ts": now,
        }
        text = operations.judge_bad_alert_text(enough, now=now)
        self.assertIn("语义复核异常率偏高", text)
        self.assertIn("8 条", text)
        stale = dict(enough, judge_live_last_ts=now - operations.JUDGE_ALERT_FRESH_SEC - 60)
        self.assertEqual(operations.judge_bad_alert_text(stale, now=now), "")

    def test_alert_quiet_and_judge_cooldown(self):
        import asyncio

        now = time.localtime()
        start = f"{now.tm_hour:02d}:00"
        end = f"{(now.tm_hour + 1) % 24:02d}:00"
        values = {"alert_quiet": f"{start}-{end}"}
        settings = SimpleNamespace(value=lambda key: values.get(key, ""))
        service = alerts.AlertService(SimpleNamespace(), settings, SimpleNamespace())
        sent: list[str] = []

        async def send(group, text):
            sent.append(text)

        async def scenario():
            await service._send(send, ["g1"], "judge_bad", "告警")
            self.assertEqual(sent, [])
            values["alert_quiet"] = ""
            await service._send(send, ["g1"], "judge_bad", "告警")
            await service._send(send, ["g1"], "judge_bad", "告警")
            self.assertEqual(len(sent), 1)

        asyncio.run(scenario())

    def test_outbox_admin_operations(self):
        box = outbox_mod.OutboxStore(self.root / "o.sqlite3", ttl=600, max_attempts=3)
        self.addCleanup(box.close)
        row_id = box.enqueue(group="g1", member="u1", msg_id="m1", text="回答", question="问题")
        self.assertEqual(box.pending_count(), 1)
        self.assertEqual(box.stats()["pending"], 1)
        recent = box.recent(10)
        self.assertEqual(recent[0]["id"], row_id)
        self.assertEqual(recent[0]["status"], "")
        self.assertEqual(box.retry(row_id), 1)
        self.assertTrue(box.discard(row_id))
        self.assertEqual(box.pending_count(), 0)

    def test_health_backup_alerts_and_audit(self):
        box = outbox_mod.OutboxStore(self.root / "o.sqlite3", ttl=600, max_attempts=1)
        self.addCleanup(box.close)
        box.enqueue(group="g1", member="u1", msg_id="m1", text="回答", question="问题")
        status = SimpleNamespace(
            gateway_ready=True, gateway_paused=False, last_event_at=time.time(),
            last_error="", faq=None, outbox=box, metrics=None, memory=None,
            snapshot=lambda: {"gateway_ready": True, "last_error": ""},
        )
        snap = operations.health_snapshot(status, outbox=box)
        self.assertEqual(snap["outbox_pending"], 1)
        self.assertIn("待补发消息 1 条", snap["issues"])
        self.assertTrue(snap["issues"])

        # backup_state 在线备份 sqlite 并保留有限份
        conn = sqlite3.connect(str(self.root / "state_demo.sqlite3"))
        conn.execute("CREATE TABLE t(x)")
        conn.execute("INSERT INTO t VALUES(1)")
        conn.commit()
        res = operations.backup_state(self.root, keep=2)
        self.assertGreaterEqual(res["files"], 1)
        self.assertTrue(Path(res["path"]).exists())
        self.assertTrue(list(Path(res["path"]).glob("state_demo.sqlite3")))
        conn.close()

        # audit 记录
        log = audit.AuditLog(self.root / "audit.sqlite3")
        self.addCleanup(log.close)
        self.assertGreater(log.record("memory.add", "g1", '{"ok":true}'), 0)
        self.assertEqual(log.recent(5)[0]["action"], "memory.add")

    def test_alerts_pending_and_recovery(self):
        box = outbox_mod.OutboxStore(self.root / "o.sqlite3", ttl=600, max_attempts=1)
        self.addCleanup(box.close)
        box.enqueue(group="g1", member="u1", msg_id="m1", text="回答")
        status = SimpleNamespace(
            gateway_ready=True, gateway_paused=False, last_event_at=time.time(),
            last_error="", faq=None, outbox=box, metrics=None, memory=None,
            snapshot=lambda: {"gateway_ready": True, "last_error": ""},
        )
        settings = SimpleNamespace(
            value=lambda key: {"alert_enabled": True, "alert_groups": "g1"}.get(key, "")
        )
        service = alerts.AlertService(SimpleNamespace(), settings, status)
        sent: list[tuple[str, str]] = []

        async def send(group, text):
            sent.append((group, text))

        import asyncio

        async def scenario():
            await service.check(send)
            self.assertTrue(any("待补发" in text for _, text in sent))
            for row in box.recent(5):
                box.discard(row["id"])
            service._last_sent.clear()
            await service.check(send)
            self.assertTrue(any("已恢复" in text for _, text in sent))

        asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main()