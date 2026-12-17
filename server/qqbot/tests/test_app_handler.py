from __future__ import annotations

import asyncio
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.app import MeowClient, SeenSet  # noqa: E402
from meowbot.app import _needs_prev_context  # noqa: E402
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

    def test_needs_prev_context_for_above_question(self):
        self.assertTrue(_needs_prev_context("看一下上面问题"))
        self.assertTrue(_needs_prev_context("楼上那个报错怎么回事"))
        self.assertFalse(_needs_prev_context("怎么安装应用"))

    async def test_above_question_pulls_recent_messages_and_images(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        png = root / "err.png"
        png.write_bytes(b"\x89PNG\r\n\x1a\nfake")
        images = ImageStore(root / "images.sqlite3", root / "files")
        images.capture(
            "g1", "m_img", "u2",
            [{
                "content_type": "image/png", "url": "", "local_path": str(png),
                "size": png.stat().st_size, "filename": "err.png",
            }],
        )
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.engine = FakeEngine()
        client.limiter = FakeLimiter()
        client.status = SimpleNamespace(quote_event=lambda *a: None)
        client.feedback = None
        client.misses = None
        client.interactions = None
        client.recent = RecentMessages()
        client.images = images
        client.members = None
        client.seen = SeenSet()
        client._unseen_groups = set()
        client._logged_groups = set()
        client.recent.put("g1", "m_img", "u2", "", [{"content_type": "image/png"}])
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
        self.assertEqual(sent, ["测试回答"])
        self.assertIn("群里最近消息", client.engine.last_question)
        self.assertIn("肥猫", client.engine.last_question)
        self.assertIn("[图片×1]", client.engine.last_question)
        self.assertEqual(len(client.engine.last_images), 1)
        self.assertTrue(client.engine.last_images[0].startswith("data:image/png;base64,"))


if __name__ == "__main__":
    unittest.main()
