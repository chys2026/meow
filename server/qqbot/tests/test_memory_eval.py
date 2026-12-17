"""把记忆质量评测集纳入常规 unittest 门禁。"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))


class MemoryEvalGateTest(unittest.TestCase):
    def test_memory_quality_suite_all_pass(self):
        import eval_memory

        results = eval_memory.run_all()
        failed = [f"{r['name']}: {r['error']}" for r in results if not r["ok"]]
        self.assertGreaterEqual(len(results), 20)
        self.assertEqual(failed, [], "\n".join(failed))


if __name__ == "__main__":
    unittest.main()