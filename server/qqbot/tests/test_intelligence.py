from __future__ import annotations

import json
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from meowbot import analytics, humanize, intents, memory, operations, persona, richmedia, webtool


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
            webtool.fetch_page("https://evil.example/a", allowed_domains=("example.com",))

    def test_extract_html(self):
        fake = SimpleNamespace(
            url="https://example.com/a", content_type="text/html; charset=utf-8",
            body=b"<html><head><title>Meow</title><style>.x{}</style></head>"
                 b"<body><h1>Hello</h1><p>World &amp; more</p><script>x()</script></body></html>",
        )
        with patch.object(webtool.SafeFetcher, "fetch", return_value=fake):
            page = webtool.fetch_page("https://example.com/a", allowed_domains=("example.com",))
        self.assertEqual(page.title, "Meow")
        self.assertIn("Hello", page.text)
        self.assertIn("World & more", page.text)
        self.assertNotIn("x()", page.text)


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


if __name__ == "__main__":
    unittest.main()