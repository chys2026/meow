from __future__ import annotations

import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import richmedia  # noqa: E402


class FakeHTTP:
    def __init__(self, response):
        self.response = response
        self.calls = []

    async def request(self, route, **kwargs):
        self.calls.append((route, kwargs))
        return self.response


class SeqHTTP:
    """按 sequence 依次返回 / 抛异常；用来模拟 botpy 超时返回 None 后再成功。"""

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
    def __init__(self, response):
        self._http = FakeHTTP(response)
        self.sent = []

    async def post_group_message(self, **kwargs):
        self.sent.append(kwargs)
        return {"id": "bot-msg-1"}


class UploadTest(unittest.IsolatedAsyncioTestCase):
    async def test_upload_returns_file_info(self):
        api = FakeAPI({"file_info": "INFO", "file_uuid": "u"})
        info = await richmedia.upload_image(api, "g1", b"\x89PNG" + b"x" * 100)
        self.assertEqual(info, "INFO")
        route, kwargs = api._http.calls[0]
        self.assertEqual(route.method, "POST")
        self.assertIn("/v2/groups/{group_openid}/files", route.path)
        self.assertEqual(kwargs["json"]["file_type"], 1)
        self.assertFalse(kwargs["json"]["srv_send_msg"])
        self.assertTrue(kwargs["json"]["file_data"])

    async def test_upload_rejects_oversize(self):
        api = FakeAPI({"file_info": "INFO"})
        info = await richmedia.upload_image(api, "g1", b"x" * (richmedia.MAX_BYTES + 1))
        self.assertIsNone(info)
        self.assertEqual(api._http.calls, [])

    async def test_upload_without_file_info(self):
        api = FakeAPI({"code": 1})
        self.assertIsNone(await richmedia.upload_image(api, "g1", b"x" * 10))
        # 业务错误码重试没用：只打一次
        self.assertEqual(len(api._http.calls), 1)

    async def test_upload_retries_once_after_timeout_none(self):
        api = FakeAPI(None)
        api._http = SeqHTTP([None, {"file_info": "INFO"}])
        with patch("meowbot.richmedia.asyncio.sleep", new=AsyncMock()) as sleep:
            info = await richmedia.upload_image(api, "g1", b"\x89PNG" + b"x" * 100)
        self.assertEqual(info, "INFO")
        self.assertEqual(len(api._http.calls), 2)
        sleep.assert_awaited_once_with(richmedia.UPLOAD_RETRY_DELAY)

    async def test_upload_gives_up_after_two_timeouts(self):
        api = FakeAPI(None)
        api._http = SeqHTTP([None, None])
        with patch("meowbot.richmedia.asyncio.sleep", new=AsyncMock()) as sleep:
            info = await richmedia.upload_image(api, "g1", b"x" * 10)
        self.assertIsNone(info)
        self.assertEqual(len(api._http.calls), 2)
        self.assertEqual(sleep.await_count, 1)

    async def test_send_image_payload(self):
        api = FakeAPI({})
        sent = await richmedia.send_image(api, "g1", "INFO", "msg-1", 2)
        self.assertEqual(sent["id"], "bot-msg-1")
        payload = api.sent[0]
        self.assertEqual(payload["msg_type"], 7)
        self.assertEqual(payload["media"], {"file_info": "INFO"})
        self.assertEqual(payload["msg_id"], "msg-1")
        self.assertEqual(payload["msg_seq"], 2)

    async def test_send_markdown_payload_and_mention_tag(self):
        api = FakeAPI({"id": "bot-md-1"})
        sent = await richmedia.send_markdown(
            api, "g1", "<qqbot-at-user id=\"u1\" /> 你好", "msg-1", 3,
            reference_id="msg-1",
        )
        self.assertEqual(sent["id"], "bot-md-1")
        route, kwargs = api._http.calls[0]
        self.assertEqual(route.method, "POST")
        self.assertEqual(kwargs["json"]["msg_type"], 2)
        self.assertEqual(kwargs["json"]["msg_id"], "msg-1")
        self.assertEqual(kwargs["json"]["msg_seq"], 3)
        self.assertEqual(
            kwargs["json"]["message_reference"],
            {"message_id": "msg-1", "ignore_get_message_error": True},
        )
        self.assertIn("qqbot-at-user", kwargs["json"]["markdown"]["content"])
        self.assertEqual(richmedia.mention_tag("u1"), '<qqbot-at-user id="u1" />')
        self.assertEqual(richmedia.mention_tag(""), "")

    async def test_send_image_payload_with_reference_and_caption(self):
        api = FakeAPI({"id": "bot-img-1"})
        await richmedia.send_image(
            api, "g1", "INFO", "msg-1", 1, reference_id="msg-1", content="参考：https://a.test/x"
        )
        payload = api.sent[0]
        self.assertEqual(payload["content"], "参考：https://a.test/x")
        self.assertEqual(
            payload["message_reference"],
            {"message_id": "msg-1", "ignore_get_message_error": True},
        )

    async def test_send_text_payload_with_reference(self):
        api = FakeAPI({"id": "bot-txt-1"})
        sent = await richmedia.send_text(
            api, "g1", "纯文本", "msg-1", 2, reference_id="msg-1"
        )
        self.assertEqual(sent["id"], "bot-txt-1")
        route, kwargs = api._http.calls[0]
        payload = kwargs["json"]
        self.assertEqual(payload["msg_type"], 0)
        self.assertEqual(payload["content"], "纯文本")
        self.assertEqual(payload["msg_id"], "msg-1")
        self.assertEqual(payload["msg_seq"], 2)
        self.assertEqual(
            payload["message_reference"],
            {"message_id": "msg-1", "ignore_get_message_error": True},
        )

    async def test_upload_material_prepare_put_complete(self):
        png = b"\x89PNG" + b"x" * 100
        api = FakeAPI(None)
        api._http = SeqHTTP(
            [
                {
                    "upload_id": "up-1",
                    "presigned_url": "https://cos.example/put",
                    "expires_in": 3600,
                },
                {
                    "image_id": "img-1",
                    "url": "qqbot-media://image/v1/token",
                },
            ]
        )
        with patch(
            "meowbot.richmedia.put_bytes", new=AsyncMock(return_value="etag123")
        ) as put:
            result = await richmedia.upload_material(api, png)
        self.assertEqual(result, ("img-1", "qqbot-media://image/v1/token"))
        put.assert_awaited_once()
        self.assertEqual(len(api._http.calls), 2)
        first_route, first_kwargs = api._http.calls[0]
        self.assertIn("/v2/media-images/prepare", first_route.path)
        self.assertEqual(first_kwargs["json"]["file_name"], "meow-answer.png")
        self.assertEqual(len(first_kwargs["json"]["md5"]), 32)
        self.assertEqual(len(first_kwargs["json"]["sha1"]), 40)
        second_route, second_kwargs = api._http.calls[1]
        self.assertIn("/v2/media-images/complete", second_route.path)
        self.assertEqual(second_kwargs["json"]["upload_id"], "up-1")

    async def test_delete_material_route(self):
        api = FakeAPI({})
        ok = await richmedia.delete_material(api, "img-1")
        self.assertTrue(ok)
        route, _ = api._http.calls[0]
        self.assertEqual(route.method, "DELETE")
        self.assertIn("/v2/media-images/{image_id}/delete", route.path)


if __name__ == "__main__":
    unittest.main()
