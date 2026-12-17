from __future__ import annotations

import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import tools  # noqa: E402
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

        def list_memories(self, *args, **kwargs):
            return []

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
        args, kwargs = box.memory.items[0]
        self.assertEqual(args[0], "g1")
        self.assertEqual(kwargs["user"], "")
        self.assertEqual(kwargs["kind"], "fact")

    def test_member_can_write_only_own_user_note(self):
        cfg = SimpleNamespace(admin_openids=frozenset({"admin"}), code_search_public=True)
        box = Toolbox(cfg, store=None, settings=None)
        box.memory = self._Memory()
        result = box._remember_me(
            {"content": "我这边一直用 TV 1.5.13", "key": "platform"}, "u1", "g1"
        )
        self.assertIn("仅你本人可见", result.content)
        self.assertEqual(len(box.memory.items), 1)
        args, kwargs = box.memory.items[0]
        self.assertEqual(args[0], "g1")
        self.assertEqual(kwargs["user"], "u1")
        self.assertEqual(kwargs["kind"], "user_note")
        self.assertEqual(kwargs["source"], "model_user")
        self.assertEqual(kwargs["key"], "platform")
        # 旧调用方式也不能绕过个人 scope：user_note 永远只写当前提问者。
        legacy = box._remember_group({"content": "我喜欢直连播放", "kind": "user_note"}, "u2", "g1")
        self.assertIn("仅你本人可见", legacy.content)
        args2, kwargs2 = box.memory.items[-1]
        self.assertEqual(kwargs2["user"], "u2")
        self.assertEqual(kwargs2["kind"], "user_note")

    def test_user_note_limits_and_rate_limit(self):
        cfg = SimpleNamespace(admin_openids=frozenset({"admin"}), code_search_public=True)
        box = Toolbox(cfg, store=None, settings=None)
        box.memory = self._Memory()
        long_text = "我常用 TV " + "x" * 400
        box._remember_me({"content": long_text}, "u1", "g1")
        args, _ = box.memory.items[-1]
        self.assertLessEqual(len(args[1]), tools.USER_MEMORY_MAX_CHARS)
        # 触发每日写入上限
        box._user_mem_writes[("g1", "u1")] = [time.time() for _ in range(tools.USER_MEMORY_DAILY_WRITES)]
        blocked = box._remember_me({"content": "再记住一条新偏好"}, "u1", "g1")
        self.assertIn("每日最多", blocked.content)
        self.assertEqual(len(box.memory.items), 1)

    def test_user_note_is_injected_only_to_owner(self):
        from meowbot.memory import GroupMemoryStore
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = GroupMemoryStore(Path(tmp.name) / "memory.sqlite3")
        self.addCleanup(store.close)
        store.add_memory("g1", "我用 TV 1.5.13，偏好直连播放", user="u1", kind="user_note")
        store.add_memory("g1", "本群禁止剧透", kind="fact")
        mine = store.format_for_prompt("g1", "u1", "我这个版本播放不了")
        other = store.format_for_prompt("g1", "u2", "我这个版本播放不了")
        self.assertIn("TV 1.5.13", mine)
        self.assertNotIn("TV 1.5.13", other)
        self.assertIn("本群禁止剧透", mine)
        self.assertIn("本群禁止剧透", other)  # 群级记忆仍对全群可见
        other_group = store.format_for_prompt("g2", "u1", "我这个版本播放不了")
        self.assertNotIn("TV 1.5.13", other_group)


if __name__ == "__main__":
    unittest.main()