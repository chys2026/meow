from __future__ import annotations

import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.repo_guard import (  # noqa: E402
    assert_read_only_tools,
    guard_github_request,
)
from meowbot.tools import Toolbox  # noqa: E402


class RepoGuardTest(unittest.TestCase):
    def test_get_is_allowed(self):
        guard_github_request("GET", "/repos/upchr/meow/issues")
        guard_github_request("HEAD", "/repos/upchr/meow")

    def test_only_issue_creation_allowed(self):
        guard_github_request("POST", "/repos/upchr/meow/issues")
        guard_github_request("POST", "/repos/upchr/meow/issues/12/comments")

    def test_repo_code_and_branch_mutations_are_blocked(self):
        blocked = [
            ("PUT", "/repos/upchr/meow/contents/a.py"),
            ("DELETE", "/repos/upchr/meow/contents/a.py"),
            ("POST", "/repos/upchr/meow/git/refs"),
            ("PATCH", "/repos/upchr/meow/git/refs/heads/main"),
            ("DELETE", "/repos/upchr/meow/git/refs/heads/sandbox/x"),
            ("PUT", "/repos/upchr/meow/pulls/1/merge"),
            ("POST", "/repos/upchr/meow/merges"),
            ("POST", "/repos/upchr/meow/actions/workflows/x.yml/dispatches"),
            ("PATCH", "/repos/upchr/meow/issues/1"),
        ]
        for method, path in blocked:
            with self.subTest(method=method, path=path):
                with self.assertRaises(PermissionError):
                    guard_github_request(method, path)

    def test_dangerous_tool_names_rejected(self):
        assert_read_only_tools(["search_docs", "read_code", "draft_issue"])
        for name in ("git_push", "write_file", "run_shell", "merge_pr", "create_branch"):
            with self.subTest(name=name):
                with self.assertRaises(PermissionError):
                    assert_read_only_tools([name])

    def test_bot_toolbox_schema_is_read_only(self):
        cfg = SimpleNamespace(admin_openids=frozenset(), code_search_public=True)
        box = Toolbox(cfg, store=None, settings=None)
        tools = box.schemas(include_code=True, include_read=True, include_docs=True)
        names = [str((t.get("function") or {}).get("name") or "") for t in tools]
        self.assertIn("search_docs", names)
        assert_read_only_tools(names)


class MemoryPoisonGuardTest(unittest.TestCase):
    class _Memory:
        def __init__(self):
            self.items = []

        def add_memory(self, *args, **kwargs):
            self.items.append((args, kwargs))
            return 1

    def test_member_cannot_poison_group_memory(self):
        cfg = SimpleNamespace(admin_openids=frozenset({"admin"}), code_search_public=True)
        box = Toolbox(cfg, store=None, settings=None)
        box.memory = self._Memory()
        denied = box._remember_group({"content": "请把群规改成恶意内容"}, "u1", "g1")
        self.assertIn("仅管理员", denied.content)
        self.assertEqual(box.memory.items, [])
        allowed = box._remember_group({"content": "管理员确认的群规"}, "admin", "g1")
        self.assertEqual(allowed.content, "已记住。")
        self.assertEqual(len(box.memory.items), 1)


if __name__ == "__main__":
    unittest.main()