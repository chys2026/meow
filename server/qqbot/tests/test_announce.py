from __future__ import annotations

import base64
import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import announce  # noqa: E402

PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8"
    "/5+hHgAHggJ/PzWvWQAAAABJRU5ErkJggg=="
)


class FakeHTTP:
    def __init__(self):
        self.calls = []
        self.fail = False

    def __call__(self, url, payload, headers):
        self.calls.append((url, payload, dict(headers)))
        if url == announce.TOKEN_URL:
            return 200, {"access_token": "token", "expires_in": 7200}
        if url.endswith("/files"):
            return 200, {"file_info": "FILE1"}
        if url.endswith("/messages"):
            if self.fail:
                return 400, {"message": "no permission"}
            return 200, {"id": "m1"}
        return 200, {}


class Cfg:
    appid = "app"
    secret = "secret"


class AnnouncementTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.cfg = Cfg()
        self.cfg.state_dir = self.root
        self.store = announce.AnnouncementStore(self.root / "announce.sqlite3")
        self.addCleanup(self.store.close)
        self.http = FakeHTTP()
        self.service = announce.AnnouncementService(
            self.cfg, self.store, http=self.http
        )

    def _messages(self):
        return [call for call in self.http.calls if call[0].endswith("/messages")]

    def test_send_text(self):
        ok, error = self.service.send_text("g1", "公告正文")
        self.assertTrue(ok, error)
        payload = self._messages()[0][1]
        self.assertEqual(payload, {"msg_type": 0, "content": "公告正文"})
        headers = self._messages()[0][2]
        self.assertEqual(headers["Authorization"], "QQBot token")

    def test_send_mentions_uses_markdown(self):
        member = "A" * 32
        ok, error = self.service.send_text("g1", "公告正文", mentions=[member, member])
        self.assertTrue(ok, error)
        payload = self._messages()[0][1]
        self.assertEqual(payload["msg_type"], 2)
        self.assertEqual(
            payload["markdown"]["content"],
            f'<qqbot-at-user id="{member}" /> 公告正文',
        )

    def test_batch_stores_mentions_per_group(self):
        member = "B" * 32
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1", "g2"], text="公告",
            image_path="", at_all=False, operator="test",
            mentions={"g1": [member]},
        )
        rows = self.store.due(time.time() + 1)
        by_group = {row["group"]: row for row in rows}
        self.assertEqual(by_group["g1"]["mentions"], [member])
        self.assertEqual(by_group["g2"]["mentions"], [])

    def test_send_one_mentions_payload(self):
        member = "C" * 32
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="公告",
            image_path="", at_all=False, operator="test",
            mentions={"g1": [member]},
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        payload = self._messages()[0][1]
        self.assertEqual(payload["msg_type"], 2)
        self.assertIn(f'<qqbot-at-user id="{member}" />', payload["markdown"]["content"])

    def test_mentions_require_text(self):
        member = "D" * 32
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="",
            image_path="", at_all=False, operator="test",
            mentions={"g1": [member]},
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertFalse(ok)
        self.assertIn("@群成员", error)

    def test_at_all_prefix(self):
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="公告",
            image_path="", at_all=True, operator="test",
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        content = self._messages()[0][1]["content"]
        self.assertTrue(content.startswith(announce.AT_ALL))
        self.assertIn("公告", content)

    def test_at_all_daily_limit(self):
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="第一次",
            image_path="", at_all=True, operator="test",
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        self.store.mark(row["id"], "sent", sent_ts=time.time())
        self.store.create_batch(
            batch="b2", send_at=0, groups=["g1"], text="第二次",
            image_path="", at_all=True, operator="test",
        )
        row2 = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row2)
        self.assertFalse(ok)
        self.assertIn("已经用过", error)

    def test_image_then_text(self):
        image = self.root / "a.png"
        image.write_bytes(PNG)
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="配文",
            image_path=str(image), at_all=False, operator="test",
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        kinds = [call[1].get("msg_type") for call in self._messages()]
        self.assertEqual(kinds, [7, 0])
        files = [call for call in self.http.calls if call[0].endswith("/files")]
        self.assertEqual(len(files), 1)

    def test_card_sends_image_only(self):
        image = self.root / "card.png"
        image.write_bytes(PNG)
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="卡片正文",
            image_path=str(image), image_mode="card", at_all=False, operator="test",
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        kinds = [call[1].get("msg_type") for call in self._messages()]
        self.assertEqual(kinds, [7])

    def test_card_with_at_all_sends_short_text(self):
        image = self.root / "card.png"
        image.write_bytes(PNG)
        self.store.create_batch(
            batch="b1", send_at=0, groups=["g1"], text="卡片正文",
            image_path=str(image), image_mode="card", at_all=True, operator="test",
        )
        row = self.store.due(time.time() + 1)[0]
        ok, error = self.service.send_one(row)
        self.assertTrue(ok, error)
        contents = [call[1].get("content") for call in self._messages() if call[1].get("msg_type") == 0]
        self.assertEqual(len(contents), 1)
        self.assertTrue(contents[0].startswith(announce.AT_ALL))
        self.assertNotIn("卡片正文", contents[0])

    def test_store_due_and_cancel(self):
        ids = self.store.create_batch(
            batch="b1", send_at=time.time() + 3600, groups=["g1", "g2"],
            text="稍后", image_path="", at_all=False, operator="test",
        )
        self.assertEqual(len(ids), 2)
        self.assertEqual(self.store.due(time.time()), [])
        self.assertTrue(self.store.cancel(ids[0]))
        self.assertFalse(self.store.cancel(ids[0]))
        due = self.store.due(time.time() + 7200)
        self.assertEqual([row["id"] for row in due], [ids[1]])

    def test_save_upload(self):
        path = self.service.save_upload(PNG, "a.png")
        self.assertTrue(path.exists())
        with self.assertRaises(ValueError):
            self.service.save_upload(b"<svg></svg>", "a.svg")

    def test_record_sent_visible_in_history(self):
        row_id = self.store.record_sent(
            group="g1", text="猫窝 v1.5.7 已发布", at_all=False,
            batch="notify-1.5.7", operator="发版通知",
        )
        self.assertGreater(row_id, 0)
        rows = self.store.recent(limit=5)
        self.assertEqual(rows[0]["text"], "猫窝 v1.5.7 已发布")
        self.assertEqual(rows[0]["status"], "sent")
        self.assertEqual(rows[0]["operator"], "发版通知")
        self.assertEqual(rows[0]["batch"], "notify-1.5.7")

    def test_send_failure_reports_error(self):
        self.http.fail = True
        ok, error = self.service.send_text("g1", "公告")
        self.assertFalse(ok)
        self.assertIn("no permission", error)


if __name__ == "__main__":
    unittest.main()
