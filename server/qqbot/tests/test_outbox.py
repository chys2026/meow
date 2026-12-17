from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.app import MeowClient  # noqa: E402
from meowbot.outbox import OutboxStore  # noqa: E402


class FakeRecent:
    def __init__(self):
        self.items = []

    def put(self, *args):
        self.items.append(args)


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
    card_font = ""
    card_mono = ""
    card_icon = ""


class FakeHTTP:
    def __init__(self, outcome):
        self.outcome = outcome
        self.calls = []

    async def request(self, route, **kwargs):
        self.calls.append((route, kwargs))
        if isinstance(self.outcome, Exception):
            raise self.outcome
        return self.outcome


class SeqHTTP:
    def __init__(self, outcomes):
        self.outcomes = list(outcomes)
        self.calls = []

    async def request(self, route, **kwargs):
        self.calls.append((route, kwargs))
        outcome = self.outcomes.pop(0)
        if isinstance(outcome, Exception):
            raise outcome
        return outcome


class FakeAPI:
    def __init__(self, outcome):
        self._http = FakeHTTP(outcome)


class FakeMessage:
    def __init__(self, member="u1", reply_outcome=None):
        self.group_openid = "g1"
        self.id = "m1"
        self.author = SimpleNamespace(member_openid=member)
        self.reply_outcome = reply_outcome
        self.replies = []

    async def reply(self, **kwargs):
        self.replies.append(kwargs)
        return self.reply_outcome


class OutboxStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = OutboxStore(Path(self.tmp.name) / "outbox.sqlite3", ttl=100)
        self.addCleanup(self.store.close)

    def test_enqueue_pending_fail_retry_deliver(self):
        row_id = self.store.enqueue(
            group="g1",
            member="u1",
            msg_id="m1",
            text="回答",
            question="问题",
            status="agent",
            now=1000,
        )
        self.assertGreater(row_id, 0)
        pending = self.store.pending(now=1001)
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0]["text"], "回答")
        self.store.mark_failed(row_id, "timeout", now=1001)
        self.assertEqual(self.store.pending(now=1002), [])
        pending = self.store.pending(now=1010)
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0]["attempts"], 1)
        self.store.mark_delivered(row_id, "text", now=1011)
        self.assertEqual(self.store.pending(now=1012), [])

    def test_expired_rows_pruned(self):
        self.store.enqueue(group="g1", member="u1", msg_id="m1", text="x", now=1000)
        self.assertEqual(len(self.store.pending(now=1001)), 1)
        # 超过 ttl 的待发记录在查询时清掉，不再无限积压
        self.assertEqual(self.store.pending(now=1200), [])
        row = self.store._db.execute("SELECT COUNT(*) FROM outbox").fetchone()
        self.assertEqual(row[0], 0)


class SendMentionTest(unittest.IsolatedAsyncioTestCase):
    def make_client(self, api_outcome):
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        client.api = FakeAPI(api_outcome)
        client.recent = FakeRecent()
        client.feedback = None
        client.settings = None
        client._mention_markdown_ok = True
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        client.outbox = OutboxStore(Path(tmp.name) / "outbox.sqlite3")
        self.addCleanup(client.outbox.close)
        return client

    async def test_text_reply_uses_markdown_mention(self):
        client = self.make_client({"id": "bot-1", "ext_info": {}})
        message = FakeMessage("u-asker")
        delivery = await client._send(message, "回答正文", question="怎么安装", status="llm")
        self.assertEqual(delivery, "text")
        self.assertEqual(message.replies, [])
        _, kwargs = client.api._http.calls[0]
        payload = kwargs["json"]
        self.assertEqual(payload["msg_type"], 2)
        self.assertEqual(payload["msg_id"], "m1")
        self.assertEqual(payload["msg_seq"], 1)
        self.assertIn('<qqbot-at-user id="u-asker" />', payload["markdown"]["content"])
        self.assertIn("回答正文", payload["markdown"]["content"])

    async def test_markdown_permission_error_falls_back_plain_text(self):
        client = self.make_client(RuntimeError("11253 no markdown permission"))
        message = FakeMessage("u-asker", reply_outcome={"id": "plain-1"})
        delivery = await client._send(message, "回答正文", question="问题", status="llm")
        self.assertEqual(delivery, "text")
        self.assertFalse(client._mention_markdown_ok)
        self.assertEqual(len(message.replies), 1)
        self.assertEqual(message.replies[0]["content"], "回答正文\n（引用本条回复发「赞」或「踩」可评价）")

    async def test_markdown_timeout_enqueues_outbox_without_double_wait(self):
        client = self.make_client(None)
        message = FakeMessage("u-asker")
        delivery = await client._send(message, "回答正文", question="怎么安装", status="llm")
        self.assertEqual(delivery, "failed")
        self.assertTrue(client._mention_markdown_ok)
        self.assertEqual(message.replies, [])
        row = client.outbox._db.execute(
            "SELECT text, member_openid, msg_id, attempts, delivered_ts FROM outbox WHERE msg_id='m1'"
        ).fetchone()
        self.assertEqual(row[0], "回答正文")
        self.assertEqual(row[1], "u-asker")
        self.assertEqual(row[2], "m1")
        self.assertEqual(row[3], 1)
        self.assertEqual(row[4], 0)


class OutboxDeliveryTest(unittest.IsolatedAsyncioTestCase):
    async def test_deliver_pending_marks_done(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = OutboxStore(Path(tmp.name) / "outbox.sqlite3")
        self.addCleanup(store.close)
        store.enqueue(
            group="g1",
            member="u1",
            msg_id="m1",
            text="回答",
            question="问",
            status="agent",
            prefer_image=True,
        )
        client = MeowClient.__new__(MeowClient)
        client.api = object()
        client.outbox = store
        calls = []

        async def fake_send(message, text, question="", status="", prefer_image=True, meta=None, allow_outbox=True):
            calls.append((message.id, message.group_openid, text, question, status, prefer_image, allow_outbox))
            return "image"

        client._send = fake_send
        delivered = await client._deliver_outbox_once()
        self.assertEqual(delivered, 1)
        self.assertEqual(calls[0][0], "m1")
        self.assertEqual(calls[0][1], "g1")
        self.assertEqual(calls[0][2], "回答")
        self.assertFalse(calls[0][6])
        self.assertEqual(store.pending(), [])

    async def test_deliver_failure_keeps_pending_with_backoff(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = OutboxStore(Path(tmp.name) / "outbox.sqlite3")
        self.addCleanup(store.close)
        store.enqueue(group="g1", member="u1", msg_id="m1", text="回答")
        client = MeowClient.__new__(MeowClient)
        client.api = object()
        client.outbox = store

        async def fake_send(message, text, question="", status="", prefer_image=True, meta=None, allow_outbox=True):
            return "failed"

        client._send = fake_send
        self.assertEqual(await client._deliver_outbox_once(), 0)
        # 刚失败后进入退避，不会立刻死循环重试
        self.assertEqual(store.pending(), [])
        row = store._db.execute("SELECT attempts, last_error FROM outbox").fetchone()
        self.assertEqual(row[0], 1)
        self.assertEqual(row[1], "send failed")


class ImageSingleMessageTest(unittest.IsolatedAsyncioTestCase):
    async def test_image_and_caption_in_same_media_message_with_reference(self):
        client = MeowClient.__new__(MeowClient)
        client.config = FakeConfig()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        client.config.state_dir = Path(tmp.name)
        client._markdown_image_ok = True
        client._mention_markdown_ok = True
        client.recent = FakeRecent()
        client.feedback = None
        client.settings = None
        client.api = FakeAPI(None)
        client.api.post_group_message = AsyncMock(
            return_value={"id": "bot-img-1", "ext_info": {}}
        )
        client.api._http = SeqHTTP(
            [
                {"file_info": "FILE-INFO"},
            ]
        )
        message = FakeMessage("u-asker")
        text = "回答正文。\n\n参考：\n1. 安装说明：https://docs.example/install"
        with patch(
            "meowbot.render.render_png", return_value=b"\x89PNG" + b"x" * 20
        ):
            ok = await client._send_image(message, text, "怎么安装", "llm")
        self.assertTrue(ok)
        paths = [route.path for route, _ in client.api._http.calls]
        self.assertEqual(paths, ["/v2/groups/{group_openid}/files"])
        self.assertFalse(any("media-images" in p for p in paths))
        client.api.post_group_message.assert_awaited_once()
        image_payload = client.api.post_group_message.await_args.kwargs
        self.assertEqual(image_payload["msg_type"], 7)
        self.assertEqual(image_payload["media"], {"file_info": "FILE-INFO"})
        self.assertEqual(image_payload["msg_seq"], 1)
        self.assertIn("https://docs.example/install", image_payload["content"])
        self.assertIn("参考：", image_payload["content"])
        self.assertEqual(
            image_payload["message_reference"],
            {"message_id": "m1", "ignore_get_message_error": True},
        )
        self.assertEqual(len(client.recent.items), 1)
        self.assertEqual(client.recent.items[0][1], "bot-img-1")


class ScriptFileSendTest(unittest.IsolatedAsyncioTestCase):
    async def test_script_uploaded_as_file_with_summary(self):
        client = MeowClient.__new__(MeowClient)
        client.api = FakeAPI(None)
        client.api.post_group_message = AsyncMock(
            return_value={"id": "bot-file-1", "ext_info": {}}
        )
        client.api._http = SeqHTTP([{"file_info": "FILE-INFO"}])
        client.recent = FakeRecent()
        client.feedback = None
        message = FakeMessage("u-asker")
        text = (
            "适用于 Windows，会先备份再删除数据目录。\n"
            "脚本文件名：uninstall-meow.ps1\n"
            "$ErrorActionPreference = \"Stop\"\n"
            "$p = Join-Path $env:APPDATA \"com.meow.player\"\n"
            "Remove-Item -Recurse -Force $p\n"
        )
        meta = {}
        ok = await client._send_script_file(
            message, text, "写我一键卸载清除脚本", "agent", meta=meta
        )
        self.assertTrue(ok)
        self.assertEqual(meta.get("script_file"), "uninstall-meow.ps1")
        self.assertEqual(meta.get("reply_id"), "bot-file-1")
        paths = [route.path for route, _ in client.api._http.calls]
        self.assertEqual(paths, ["/v2/groups/{group_openid}/files"])
        payload = client.api.post_group_message.await_args.kwargs
        self.assertEqual(payload["msg_type"], 7)
        self.assertEqual(payload["media"], {"file_info": "FILE-INFO"})
        self.assertIn("先备份", payload["content"])
        self.assertEqual(len(client.recent.items), 1)


if __name__ == "__main__":
    unittest.main()