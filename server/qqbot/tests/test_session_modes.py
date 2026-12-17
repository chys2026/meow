"""按群会话模式、群上下文工具开关与后台预算观测测试。"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.engine import Engine  # noqa: E402
from meowbot.tools import Toolbox  # noqa: E402


class _Settings:
    def __init__(self, values):
        self.values = values

    def value(self, key, group=None):
        return self.values.get(key, "")


class SessionModeTest(unittest.TestCase):
    def _engine(self, mode):
        eng = Engine.__new__(Engine)
        eng.settings = _Settings({"session_mode": mode})
        eng.config = SimpleNamespace()
        return eng

    def test_session_keys_by_mode(self):
        self.assertEqual(self._engine("member_context").session_key_for("g1", "u1"), "g1:u1")
        self.assertEqual(self._engine("member").session_key_for("g1", "u1"), "g1:u1")
        self.assertEqual(self._engine("group").session_key_for("g1", "u1"), "g1:__group__")
        self.assertEqual(self._engine("group").session_key_for("g1", "u2"), "g1:__group__")

    def test_toolbox_schema_can_hide_group_context_tool(self):
        box = Toolbox(SimpleNamespace(admin_openids=frozenset(), code_search_public=True), None, None)
        names = [t["function"]["name"] for t in box.schemas(True, True, include_group_context=True)]
        self.assertIn("read_group_context", names)
        names2 = [t["function"]["name"] for t in box.schemas(True, True, include_group_context=False)]
        self.assertNotIn("read_group_context", names2)
        self.assertIn("search_docs", names2)


if __name__ == "__main__":
    unittest.main()