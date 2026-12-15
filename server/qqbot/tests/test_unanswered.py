from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.unanswered import MissStore, looks_like_support, normalize  # noqa: E402


class NormalizeTest(unittest.TestCase):
    def test_normalize(self):
        self.assertEqual(normalize("怎么  导入源包？"), normalize("怎么导入源包"))
        self.assertNotEqual(normalize("怎么导入源包"), normalize("怎么导入弹幕"))


class SupportFilterTest(unittest.TestCase):
    def test_support(self):
        self.assertTrue(looks_like_support("转码失败怎么办"))
        self.assertTrue(looks_like_support("TV 上播不了，一直转圈"))

    def test_noise(self):
        self.assertFalse(looks_like_support("今天天气不错"))
        self.assertFalse(looks_like_support("哈哈"))


class MissStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        # 先登记 tmp 清理，再登记 store.close：addCleanup 是 LIFO，close 会先跑，
        # 否则 Windows 上 sqlite 文件还被占用，rmtree 直接报错。
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / "unanswered.sqlite3"

    def _store(self, **kwargs) -> MissStore:
        store = MissStore(self.path, **kwargs)
        self.addCleanup(store.close)
        return store

    def test_draft_contains_context(self):
        store = self._store(enabled=True, token="t")
        ctx = {
            "group_name": "主群", "user_label": "阿岩",
            "answer": "文档里没写",
            "recent": [{"time": "23:40:04", "label": "阿岩", "text": "电脑端不弹扫码"}],
            "images": [{"filename": "a.jpg", "message_id": "m1", "size": 10}],
        }
        record = store.record(
            "g", "网盘不弹扫码登录怎么办", "no_hit", "guide/faq.md", 3.0,
            user="u1", context=ctx,
        )
        self.assertIsNotNone(record)
        item = store.get(record["norm"])
        self.assertEqual(item["state"], "draft")
        self.assertIn("电脑端不弹扫码", item["draft"])
        self.assertIn("a.jpg", item["draft"])
        self.assertEqual(item["context"]["user_label"], "阿岩")
        self.assertTrue(item["draft"].startswith("## 用户问题"))
        self.assertNotIn("https://github.com", item["draft"])

    def test_ensure_draft_for_old_row(self):
        store = self._store()
        with store._lock:
            store._db.execute(
                "INSERT INTO misses(norm,question,group_openid,status,top,score,count,"
                "first_ts,last_ts,state) VALUES(?,?,?,?,?,?,1,?,?,'queued')",
                ("old", "旧问题", "g", "no_hit", "", 0, 1.0, 1.0),
            )
            store._db.commit()
        self.assertTrue(store.ensure_draft("old"))
        item = store.get("old")
        self.assertIn("旧问题", item["draft"])
        self.assertTrue(store.ensure_draft("old"))

    def test_dedup_within_window(self):
        store = self._store()
        first = store.record("g", "转码失败怎么办", "no_hit", "guide/playback.md", 3.2)
        self.assertIsNotNone(first)
        self.assertIsNone(store.record("g", "转码失败怎么办？", "no_hit"))
        self.assertEqual(store.stats()["total"], 1)

    def test_queue_without_token(self):
        store = self._store(enabled=True, token="")
        record = store.record("g", "转码失败怎么办", "no_hit")
        self.assertEqual(store.maybe_report(record), "draft")
        self.assertEqual(store.stats()["draft"], 1)

    def test_noise_not_reported(self):
        store = self._store(enabled=True, token="t")
        record = store.record("g", "哈哈", "no_hit")
        self.assertEqual(store.maybe_report(record), "")
        self.assertEqual(store.stats()["total"], 1)

    def test_report_ok(self):
        store = self._store(enabled=True, token="t", daily=5)
        record = store.record("g", "转码失败怎么办", "no_hit")
        with mock.patch.object(store, "_create_issue", return_value=(True, "https://x/1", 1)):
            self.assertEqual(store.maybe_report(record, force=True), "reported")
        stats = store.stats()
        self.assertEqual(stats["reported"], 1)
        self.assertEqual(store.recent()[0]["issue_url"], "https://x/1")

    def test_daily_cap(self):
        store = self._store(enabled=True, token="t", daily=1)
        first = store.record("g", "转码失败怎么办", "no_hit")
        with mock.patch.object(store, "_create_issue", return_value=(True, "https://x/1", 1)):
            self.assertEqual(store.maybe_report(first, force=True), "reported")
        second = store.record("g", "片库怎么添加", "no_hit")
        self.assertEqual(store.maybe_report(second, force=True), "queued")


if __name__ == "__main__":
    unittest.main()


class ForceReportTest(unittest.TestCase):
    def test_force_bypasses_support_filter(self):
        import tempfile
        from unittest import mock

        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = MissStore(Path(tmp.name) / "u.sqlite3", enabled=True, token="t", daily=5)
        self.addCleanup(store.close)
        record = store.record("g", "哈哈", "manual")
        self.assertEqual(store.maybe_report(record), "")
        with mock.patch.object(store, "_create_issue", return_value=(True, "https://x/9", 9)):
            self.assertEqual(store.maybe_report(record, force=True), "reported")


class IssueSanitizeTest(unittest.TestCase):
    def test_at_mention_neutralized(self):
        import json
        import tempfile
        from unittest import mock

        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = MissStore(Path(tmp.name) / "u.sqlite3", enabled=True, token="t")
        self.addCleanup(store.close)
        captured = {}

        class Resp:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({"html_url": "https://x/1", "number": 1}).encode()

        def fake_urlopen(req, timeout=20):
            captured["payload"] = json.loads(req.data.decode("utf-8"))
            return Resp()

        with mock.patch("urllib.request.urlopen", fake_urlopen):
            ok, _, _ = store._create_issue("@someone 转码失败怎么办", {"status": "no_hit", "top": "", "score": 0})
        self.assertTrue(ok)
        self.assertNotIn("@", captured["payload"]["title"])
        self.assertIn("＠", captured["payload"]["body"])
