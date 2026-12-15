from __future__ import annotations

import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.cache import RecentMessages  # noqa: E402

IMAGE = ({"content_type": "image/png", "url": "https://example.test/a.png", "size": 123},)


class RecentMessagesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name) / "recent.sqlite3"

    def tearDown(self):
        self.tmp.cleanup()

    def test_put_get(self):
        cache = RecentMessages(self.path, ttl=60, max_size=10)
        cache.put("g", "m1", "u", "被引用的消息", IMAGE, "100")
        item = cache.get("g", "m1")
        self.assertIsNotNone(item)
        self.assertEqual(item.content, "被引用的消息")
        self.assertTrue(item.has_image)
        self.assertEqual(item.attachments[0]["url"], "https://example.test/a.png")
        self.assertIsNone(cache.get("g", "missing"))
        self.assertIsNone(cache.get("g2", "m1"))
        cache.close()

    def test_survives_restart(self):
        """实测用户引用的常是重启前几分钟的消息，进程重启后必须还能查到。"""
        cache = RecentMessages(self.path, ttl=600)
        cache.put("g", "m1", "u", "重启前发的", IMAGE)
        cache.close()

        reopened = RecentMessages(self.path, ttl=600)
        item = reopened.get("g", "m1")
        self.assertIsNotNone(item)
        self.assertEqual(item.content, "重启前发的")
        reopened.close()

    def test_lookup_by_msg_idx(self):
        cache = RecentMessages(self.path, ttl=600)
        cache.put("g", "m1", "u", "带序号的消息", (), "1730870000000")
        self.assertIsNotNone(cache.get_by_idx("g", "1730870000000"))
        self.assertIsNone(cache.get_by_idx("g", "999"))
        cache.close()

    def test_expired(self):
        cache = RecentMessages(self.path, ttl=0.01)
        cache.put("g", "m1", "u", "很快过期")
        time.sleep(0.05)
        self.assertIsNone(cache.get("g", "m1"))
        cache.close()

    def test_empty_content_with_image(self):
        cache = RecentMessages(self.path, ttl=60)
        cache.put("g", "m2", "u", "", IMAGE)
        item = cache.get("g", "m2")
        self.assertTrue(item.has_image)
        self.assertEqual(item.content, "")
        self.assertFalse(item.is_bot)
        cache.close()

    def test_bot_flag(self):
        cache = RecentMessages(self.path, ttl=60)
        cache.put("g", "m3", "bot", "我的回复")
        self.assertTrue(cache.get("g", "m3").is_bot)
        cache.close()

    def test_max_size_keeps_newest(self):
        cache = RecentMessages(self.path, ttl=600, max_size=3)
        for i in range(10):
            cache.put("g", f"m{i}", "u", f"第{i}条")
            cache._prune(now=time.time())  # 直接触发清理，避免依赖每 64 次的自检
        self.assertIsNone(cache.get("g", "m0"))
        self.assertIsNotNone(cache.get("g", "m9"))
        cache.close()

    def test_previous_same_user_text_only(self):
        cache = RecentMessages(self.path, ttl=60)
        cache.put("g", "m1", "u1", "电脑端网盘不弹扫码")
        cache.put("g", "m2", "u2", "另一个人的话")
        cache.put("g", "m3", "u1", "", IMAGE)
        item = cache.previous("g", "u1", window=180, exclude_mid="m3")
        self.assertIsNotNone(item)
        self.assertEqual(item.mid, "m1")
        self.assertEqual(item.content, "电脑端网盘不弹扫码")
        self.assertIsNone(cache.previous("g", "u3", window=180))
        cache.close()

    def test_memory_mode(self):
        cache = RecentMessages(ttl=60)
        cache.put("g", "m1", "u", "内存模式")
        self.assertIsNotNone(cache.get("g", "m1"))
        cache.close()


if __name__ == "__main__":
    unittest.main()
