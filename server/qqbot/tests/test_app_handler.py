from __future__ import annotations

import asyncio
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.app import MeowClient, SeenSet  # noqa: E402
from meowbot.cache import RecentMessages  # noqa: E402
from meowbot.images import ImageStore  # noqa: E402
from meowbot.diagnosis import DiagnosisStore  # noqa: E402
from meowbot.engine import Answer  # noqa: E402
import tempfile  # noqa: E402


class FakeToolbox:
    def is_admin(self, member_id: str) -> bool:
        return False


class FakeEngine:
    def __init__(self):
        self.toolbox = FakeToolbox()
        self.last_question = ""
        self.last_images = []

    def answer(self, group, user, question, images, **kwargs):
        self.last_question = question
        self.last_images = list(images)
        self.last_kwargs = kwargs
        return Answer("测试回答", {"status": "llm", "hits": 1, "top": "guide/faq.md", "total_ms": 10})


class FakeLimiter:
    def allow_group(self, group):
        return True

    def allow_user(self, key):
        return True


class FakeConfig:
    group_allowlist = frozenset()
    log_question = False
    max_images = 3
    attach_chars = 1000
    asr_url = ""
    image_reply = "off"
    image_min_chars = 350
    segment_len = 700
    max_segments = 3

    def group_allowed(self, group):
        return True


class HandlerTest(unittest.IsolatedAsyncioTestCase):
    async def test_seen_set_accepts_first_message_on_fresh_boot(self):
        # 新开机的机器 monotonic 可能小于 ttl；不能把默认值 0 当成“刚见过”。
        from unittest.mock import patch

        with patch("meowbot.app.time.monotonic", return_value=5.0):
            seen = SeenSet()
            self.assertTrue(seen.add("m_first"))
            self.assertFalse(seen.add("m_first"))

    async def test_short_question_gets_answer(self):
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.engine = FakeEngine()
        client.limiter = FakeLimiter()
        client.status = SimpleNamespace(quote_event=lambda *a: None)
        client.feedback = None
        client.misses = None
        client.interactions = None
        client.recent = RecentMessages()
        client.seen = SeenSet()
        client._unseen_groups = set()
        client._logged_groups = set()

        sent = []

        async def fake_send(message, text, question="", status="", prefer_image=True, meta=None):
            sent.append(text)
            return "text"

        client._send = fake_send
        message = SimpleNamespace(
            group_openid="g1",
            author=SimpleNamespace(member_openid="u1"),
            id="m1",
            content="当前版本号",
            attachments=[],
        )
        raw = {
            "id": "m1",
            "group_openid": "g1",
            "content": "当前版本号",
            "author": {"member_openid": "u1"},
            "attachments": [],
            "message_reference": {},
        }
        await client.on_group_at_message_create(message, raw)
        self.assertEqual(sent, ["测试回答"])

    async def test_pending_source_reply_is_merged(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.engine = FakeEngine()
        client.limiter = FakeLimiter()
        client.status = SimpleNamespace(quote_event=lambda *a: None)
        client.feedback = None
        client.misses = None
        client.interactions = None
        client.recent = RecentMessages()
        client.seen = SeenSet()
        client._unseen_groups = set()
        client._logged_groups = set()
        client.diagnosis = DiagnosisStore(Path(tmp.name) / "d.sqlite3", ttl=600)
        client.diagnosis.set("g1", "u1", "source", "这个源能否兼容", "url")
        sent = []

        async def fake_send(message, text, question="", status="", prefer_image=True, meta=None):
            sent.append(text)
            return "text"

        client._send = fake_send
        message = SimpleNamespace(
            group_openid="g1", author=SimpleNamespace(member_openid="u1"),
            id="m2", content="tv", attachments=[],
        )
        raw = {
            "id": "m2", "group_openid": "g1", "content": "tv",
            "author": {"member_openid": "u1"}, "attachments": [], "message_reference": {},
        }
        await client.on_group_at_message_create(message, raw)
        self.assertEqual(sent, ["测试回答"])
        self.assertIn("这个源能否兼容", client.engine.last_question)
        self.assertIn("用户补充：tv", client.engine.last_question)
        self.assertIsNone(client.diagnosis.get("g1", "u1"))

    async def test_above_question_is_left_to_model_tool(self):
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.engine = FakeEngine()
        client.limiter = FakeLimiter()
        client.status = SimpleNamespace(quote_event=lambda *a: None)
        client.feedback = None
        client.misses = None
        client.interactions = None
        client.recent = RecentMessages()
        client.seen = SeenSet()
        client._unseen_groups = set()
        client._logged_groups = set()
        client.recent.put("g1", "m_txt", "u2", "不管是你的源站还是肥猫，都不能读取配置地址了")
        sent = []

        async def fake_send(message, text, question="", status="", prefer_image=True, meta=None):
            sent.append(text)
            return "text"

        client._send = fake_send
        message = SimpleNamespace(
            group_openid="g1", author=SimpleNamespace(member_openid="u1"),
            id="m_cur", content="看一下上面问题", attachments=[],
        )
        raw = {
            "id": "m_cur", "group_openid": "g1", "content": "看一下上面问题",
            "author": {"member_openid": "u1"}, "attachments": [], "message_reference": {},
        }
        await client.on_group_at_message_create(message, raw)
        # 不再按关键词自动灌上下文；模型应自己调用 read_group_context。
        self.assertEqual(client.engine.last_question, "看一下上面问题")
        self.assertEqual(client.engine.last_images, [])

    async def test_send_active_records_bot_message_for_context(self):
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.recent = RecentMessages()
        client.images = None
        client.members = None
        calls = []

        class FakeApi:
            async def post_group_message(self, **kwargs):
                calls.append(kwargs)

        client.api = FakeApi()
        await client._send_active("g1", "猫窝 v1.6.1 已发布")
        self.assertEqual(len(calls), 1)
        timeline = client.recent.timeline("g1")
        self.assertEqual(timeline[0].author, "bot")
        self.assertIn("v1.6.1", timeline[0].content)
        snap = client.context_snapshot(
            "g1", "u1", exclude_mid="m_cur", since_minutes=10, limit_messages=12,
        )
        self.assertIn("MeowBot：", snap["text"])
        self.assertIn("v1.6.1", snap["text"])

    def test_context_snapshot_returns_messages_and_up_to_requested_images(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        images = ImageStore(root / "images.sqlite3", root / "files")
        self.addCleanup(images.close)
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.recent = RecentMessages()
        client.images = images
        client.members = None
        for i in range(5):
            png = root / f"err{i}.png"
            png.write_bytes(b"\x89PNG\r\n\x1a\nfake" + bytes([i]))
            images.capture(
                "g1", f"m_img{i}", "u2",
                [{
                    "content_type": "image/png", "url": "", "local_path": str(png),
                    "size": png.stat().st_size, "filename": f"err{i}.png",
                }],
            )
            client.recent.put("g1", f"m_img{i}", "u2", "", [{"content_type": "image/png"}])
        client.recent.put("g1", "m_txt", "u2", "不管是你的源站还是肥猫，都不能读取配置地址了")
        snap = client.context_snapshot(
            "g1", "u1", exclude_mid="m_cur", since_minutes=30,
            limit_messages=15, include_images=True, max_images=8,
        )
        self.assertIn("肥猫", snap["text"])
        self.assertIn("[图片×1]", snap["text"])
        self.assertEqual(len(snap["images"]), 5)
        self.assertIn("截图", snap["image_notes"][0])


if __name__ == "__main__":
    unittest.main()
