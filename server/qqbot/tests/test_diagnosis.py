from __future__ import annotations

import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.diagnosis import DiagnosisStore  # noqa: E402


class DiagnosisTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = DiagnosisStore(Path(self.tmp.name) / "diagnosis.sqlite3", ttl=60)

    def tearDown(self):
        self.store.close()

    def test_set_get_clear(self):
        self.store.set("g", "u", "source", "这个源能否兼容", "url")
        row = self.store.get("g", "u")
        self.assertEqual(row["topic"], "source")
        self.assertEqual(row["missing"], "url")
        self.store.clear("g", "u")
        self.assertIsNone(self.store.get("g", "u"))

    def test_ttl(self):
        self.store.set("g", "u", "source", "q", "url")
        with self.store._lock:
            self.store._db.execute("UPDATE pending SET updated_ts=? WHERE group_openid='g'",
                                   (time.time() - 120,))
            self.store._db.commit()
        self.assertIsNone(self.store.get("g", "u"))

    def test_prune(self):
        self.store.set("g", "u", "source", "q", "url")
        with self.store._lock:
            self.store._db.execute("UPDATE pending SET updated_ts=? WHERE group_openid='g'",
                                   (time.time() - 120,))
            self.store._db.commit()
        self.assertEqual(self.store.prune(), 1)


if __name__ == "__main__":
    unittest.main()