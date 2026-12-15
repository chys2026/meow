from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.members import MemberStore, clean_alias  # noqa: E402


class MemberStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = MemberStore(Path(self.tmp.name) / "members.sqlite3")
        self.addCleanup(self.store.close)

    def test_note_and_list(self):
        self.store.note("g1", "A" * 32)
        self.store.note("g1", "A" * 32)
        self.store.note("g1", "B" * 32, message=False)
        items = self.store.list("g1")
        self.assertEqual(len(items), 2)
        first = next(item for item in items if item["member"].startswith("A"))
        self.assertEqual(first["msg_count"], 2)
        second = next(item for item in items if item["member"].startswith("B"))
        self.assertEqual(second["msg_count"], 0)
        self.assertEqual(second["mention_count"], 1)

    def test_alias_and_delete(self):
        member = "C" * 32
        self.store.note("g1", member)
        self.assertTrue(self.store.rename("g1", member, "  阿岩\x00  "))
        self.assertEqual(self.store.get("g1", member)["alias"], "阿岩")
        self.assertEqual(self.store.list("g1")[0]["alias"], "阿岩")
        self.assertTrue(self.store.delete("g1", member))
        self.assertIsNone(self.store.get("g1", member))

    def test_rename_unknown_false(self):
        self.assertFalse(self.store.rename("g1", "D" * 32, "名字"))

    def test_backfill_keeps_alias_and_max_count(self):
        member = "E" * 32
        self.store.note("g1", member)
        self.store.rename("g1", member, "老备注")
        self.store.backfill([("g1", member, 10.0, 20.0, 9)])
        item = self.store.get("g1", member)
        self.assertEqual(item["alias"], "老备注")
        self.assertEqual(item["first_ts"], 10.0)
        self.assertEqual(item["msg_count"], 9)

    def test_groups_and_count(self):
        self.store.note("g1", "F" * 32)
        self.store.note("g2", "G" * 32)
        self.assertEqual(self.store.groups(), ["g1", "g2"])
        self.assertEqual(self.store.count("g1"), 1)
        self.assertEqual(self.store.count(), 2)

    def test_clean_alias(self):
        self.assertEqual(clean_alias("  a\nb  "), "ab")
        self.assertEqual(len(clean_alias("x" * 50)), 32)


if __name__ == "__main__":
    unittest.main()
