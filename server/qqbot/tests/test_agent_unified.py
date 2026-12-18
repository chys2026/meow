from __future__ import annotations

import dataclasses
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.case_memory import CaseStore  # noqa: E402
from meowbot.config import Config  # noqa: E402
from meowbot.engine import Engine  # noqa: E402
from meowbot.facts import Facts  # noqa: E402
from meowbot.retrieve import DocStore  # noqa: E402
from meowbot.tools import Toolbox, ToolResult  # noqa: E402

DOC = """# 片库

## 添加片库
打开片库，选择目录，扫描媒体文件。

## 转码很卡
优先直连播放；卡顿时切换直连或降低码率。
"""

FAQ = """# PC 端网盘不弹扫码登录
PC 端网盘资源不弹扫码登录时，先检查系统默认浏览器和代理设置。
"""


class UnifiedAgentTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        (root / "guide").mkdir()
        (root / "guide" / "library.md").write_text(DOC, encoding="utf-8")
        self.config = dataclasses.replace(
            Config.from_env(require_credentials=False),
            llm_api_key="test-key",
            rewrite_enabled=False,
            agent_max_steps=4,
        )
        self.store = DocStore(root)
        self.facts = Facts("1", "https://example.com/", "1.0")
        self.engine = Engine(self.config, self.store, self.facts)

    def tearDown(self):
        self.tmp.cleanup()

    @staticmethod
    def _call(name, args: str, cid: str = "c1"):
        return {
            "id": cid,
            "type": "function",
            "function": {"name": name, "arguments": args},
        }

    def test_no_hit_enters_agent_and_can_search_docs(self):
        first = {"content": "", "tool_calls": [self._call("search_docs", '{"query":"转码"}')]}
        second = {"content": "优先直连播放。\n依据：guide/library.md", "tool_calls": []}
        with patch("meowbot.engine.llm.chat", side_effect=[first, second]) as chat:
            answer = self.engine.answer("g", "u", "量子纠缠")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertEqual(answer.meta["evidence"], ["guide/library.md"])
        self.assertIn("search_docs", answer.meta["tools"])
        self.assertTrue(answer.meta["tool_trace"])
        self.assertEqual(chat.call_args_list[0].kwargs.get("tool_choice"), "required")
        self.assertIn("guide/library.html", answer.text)
        self.assertNotIn("依据：", answer.text)

    def test_high_confidence_uses_preloaded_contexts_and_one_call(self):
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["messages"] = messages
            captured["tool_choice"] = kwargs.get("tool_choice")
            return {"content": "优先直连播放。\n依据：guide/library.md", "tool_calls": []}

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat) as chat:
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertEqual(chat.call_count, 1)
        self.assertEqual(captured["tool_choice"], "auto")
        system = captured["messages"][0]["content"]
        self.assertIn("guide/library.md", system)
        self.assertIn("官方文档片段", system)
        self.assertIn("依据：", system)
        self.assertIn("guide/library.html", answer.text)

    def test_agent_ask_user_returns_followup(self):
        ask = {
            "content": "",
            "tool_calls": [
                self._call(
                    "ask_user",
                    '{"question":"请发一下你的平台（TV/PC/手机）和完整报错原文","missing":"platform"}',
                )
            ],
        }
        with patch("meowbot.engine.llm.chat", return_value=ask) as chat:
            answer = self.engine.answer("g", "u", "这个报错怎么处理")
        self.assertEqual(answer.meta["status"], "agent_ask")
        self.assertEqual(answer.meta["followup"]["topic"], "agent")
        self.assertEqual(answer.meta["followup"]["missing"], "platform")
        self.assertEqual(answer.meta["followup"]["question"], "这个报错怎么处理")
        self.assertIn("平台", answer.text)
        self.assertEqual(chat.call_count, 1)

    def test_invalid_citation_retries_once_and_fixes(self):
        bad = {"content": "优先直连播放。\n依据：guide/ghost.md", "tool_calls": []}
        fixed = {"content": "优先直连播放。\n依据：guide/library.md", "tool_calls": []}
        with patch("meowbot.engine.llm.chat", side_effect=[bad, fixed]) as chat:
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(chat.call_count, 2)
        self.assertEqual(answer.meta.get("citation_retry"), 1)
        self.assertEqual(answer.meta.get("evidence"), ["guide/library.md"])
        self.assertNotIn("ghost", answer.text)
        self.assertIn("guide/library.html", answer.text)
        retry_messages = chat.call_args_list[1].args[1]
        self.assertIn("不在本轮资料里", retry_messages[-1]["content"])

    def test_invalid_citation_after_retry_drops_bad_link(self):
        bad = {"content": "优先直连播放。\n依据：guide/ghost.md", "tool_calls": []}
        bad2 = {"content": "优先直连播放。\n依据：guide/ghost.md", "tool_calls": []}
        with patch("meowbot.engine.llm.chat", side_effect=[bad, bad2]):
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta.get("citation_unverified"), 1)
        self.assertNotIn("ghost", answer.text)
        self.assertIn("guide/library.html", answer.text)

    def test_model_failure_falls_back_to_docs_without_second_call(self):
        with patch("meowbot.engine.llm.chat", return_value=None) as chat:
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertEqual(chat.call_count, 1)
        self.assertIn("模型暂时不可用", answer.text)
        self.assertIn("guide/library.html", answer.text)

    def test_long_history_is_compacted(self):
        history = []
        for i in range(10):
            history.append({"role": "user", "content": f"问题{i}"})
            history.append({"role": "assistant", "content": f"回答{i}"})
        compact = Engine._compact_history(history, keep=6)
        self.assertLess(len(compact), len(history))
        self.assertIn("较早对话摘要", compact[0]["content"])
        self.assertEqual(compact[-1]["content"], "回答9")

    def test_compact_history_keeps_short_history_unchanged(self):
        history = [{"role": "user", "content": "a"}, {"role": "assistant", "content": "b"}]
        self.assertEqual(Engine._compact_history(history, keep=6), history)

    def test_compact_history_default_window_is_large_enough(self):
        history = []
        for i in range(60):
            history.append({"role": "user", "content": f"问题{i}"})
            history.append({"role": "assistant", "content": f"回答{i}"})
        compact = Engine._compact_history(history)
        # 默认保留最近 40 条，而不是旧的 12 条。
        self.assertGreaterEqual(len(compact), 41)
        self.assertEqual(compact[-1]["content"], "回答59")

    def test_fit_messages_respects_budget_and_keeps_system(self):
        messages = [{"role": "system", "content": "系统" * 200}]
        for i in range(20):
            messages.append({"role": "user", "content": f"用户{i}" + "x" * 1000})
        fitted = Engine._fit_messages(messages, 12000)
        self.assertEqual(fitted[0]["role"], "system")
        self.assertEqual(fitted[-1]["content"], messages[-1]["content"])
        self.assertLess(len(fitted), len(messages))
        self.assertLessEqual(
            sum(Engine._content_chars(m.get("content")) for m in fitted), 12000
        )

    

class ModelFirstTest(unittest.TestCase):
    """模型优先：固定手册/会话档案只是给模型参考，模型失败才降级。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        docs = root / "docs"
        (docs / "guide").mkdir(parents=True)
        (docs / "reference").mkdir(parents=True)
        (docs / "guide" / "library.md").write_text(DOC, encoding="utf-8")
        (docs / "guide" / "quick-start.md").write_text(
            "# 快速开始\n\n## 安装\n按设备选择客户端或 Docker 部署。", encoding="utf-8"
        )
        (docs / "reference" / "downloads.md").write_text(
            "# 下载\n\n各平台安装包下载。", encoding="utf-8"
        )
        (docs / "guide" / "faq.md").write_text("# 常见问题\n\n导入源后先点读取。", encoding="utf-8")
        (docs / "guide" / "source-pack.md").write_text(
            "# 源包\n\n## 导入\n设置 → 搜索与源，填地址后读取并确认导入。", encoding="utf-8"
        )
        self.config = dataclasses.replace(
            Config.from_env(require_credentials=False),
            llm_api_key="test-key",
            rewrite_enabled=False,
            agent_max_steps=4,
            docs_root=docs,
        )
        self.store = DocStore(docs)
        self.facts = Facts("1", "https://example.com/", "1.0")
        self.case_store = CaseStore(root / "cases.sqlite3")
        self.engine = Engine(
            self.config, self.store, self.facts, case_store=self.case_store
        )

    def tearDown(self):
        self.case_store.close()
        self.tmp.cleanup()

    @staticmethod
    def _call(name, args: str, cid: str = "c1"):
        return {
            "id": cid,
            "type": "function",
            "function": {"name": name, "arguments": args},
        }

    def test_simple_faq_goes_through_model_with_manual_card(self):
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["system"] = messages[0]["content"]
            captured["tool_choice"] = kwargs.get("tool_choice")
            return {"content": "看你的设备选：PC 装桌面端，手机装 TV 客户端。\n依据：guide/quick-start.md"}

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat) as chat:
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertEqual(answer.meta.get("intent"), "install_generic")
        self.assertEqual(chat.call_count, 1)
        self.assertEqual(captured["tool_choice"], "auto")
        self.assertIn("高频问题手册直答", captured["system"])
        self.assertIn("按你的设备选一条路装", captured["system"])
        self.assertIn("官方文档片段", captured["system"])
        # 模型改写时漏掉手册关键链接/步骤会被 FAQ 守门拉回手册原文
        self.assertEqual(answer.meta.get("faq_guard"), "fallback")
        self.assertIn("按你的设备选一条路装", answer.text)
        self.assertIn("https://upchr.github.io/meow/guide/quick-start.html", answer.text)
        self.assertIn("guide/quick-start", answer.text)

    def test_faq_guard_soft_passes_researched_manual_related_answer(self):
        def fake_chat(config, messages, **kwargs):
            if not any(m.get("tool_calls") for m in messages):
                return {
                    "content": "",
                    "tool_calls": [self._call("search_docs", '{"query":"TCL 电视 Node"}', "c1")],
                }
            return {
                "content": (
                    "TCL 电视的猫窝客户端运行在 Android 上，Node 是独立 APK/原生组件，不能直接内置进 APP；"
                    "系统限制导致普通安装包无法加载它。可以先在电脑或 NAS 跑后端，电视端只做播放。\n"
                    "依据：guide/quick-start.md"
                )
            }

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat), \
             patch.object(
                 self.engine.toolbox,
                 "run",
                 return_value=ToolResult("TCL 电视节点说明", sources=[("guide/quick-start.md", "快速开始")]),
             ):
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta.get("status"), "agent")
        self.assertEqual(answer.meta.get("faq_guard"), "soft_pass")
        self.assertIn("TCL 电视", answer.text)
        self.assertNotIn("按你的设备选一条路装", answer.text)

    def test_context_reference_prefetches_recent_group_messages(self):
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["all"] = "\n".join(str(m.get("content") or "") for m in messages)
            return {"content": "看到上面肥猫源站不能读取配置地址了，先检查源配置和网络。\n依据：guide/quick-start.md"}

        self.engine.toolbox.context_provider = lambda *a, **k: {
            "text": "群友A：肥猫源站不能读取配置地址\n管理员：我来看看",
            "images": [],
            "image_notes": [],
        }
        with patch("meowbot.engine.llm.chat", side_effect=fake_chat):
            answer = self.engine.answer("g", "u", "看一下上面问题")
        self.assertEqual(answer.meta.get("auto_group_context"), 1)
        self.assertIn("肥猫源站不能读取配置地址", captured["all"])

    def test_explicit_no_evidence_skips_unrelated_citations(self):
        with patch(
            "meowbot.engine.llm.chat",
            return_value={"content": "我是 MeowBot，群里帮大家看猫窝问题的助手。\n依据：无"},
        ):
            answer = self.engine.answer("g", "u", "你是谁")
        self.assertNotIn("参考：", answer.text)
        self.assertIsNone(answer.meta.get("citation_unverified"))
        self.assertEqual(answer.meta.get("citation_state"), "none")

    def test_time_question_gets_container_clock_note(self):
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["all"] = "\n".join(str(m.get("content") or "") for m in messages)
            return {"content": "现在是北京时间 2026年12月18日 10:00（星期五）。\n依据：无"}

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat):
            answer = self.engine.answer("g", "u", "当前时间")
        self.assertEqual(answer.meta.get("time_precheck"), 1)
        self.assertIn("容器时钟", captured["all"])
        self.assertIn("北京时间", captured["all"])

    def test_context_image_reference_attaches_recent_group_image(self):
        captured = []
        self.engine.toolbox.context_provider = lambda *a, **k: {
            "text": "群友A：[图片]\n管理员：你看这个报错",
            "images": ["https://example.com/shot.png"],
            "image_notes": ["报错截图"],
        }

        def fake_chat(config, messages, **kwargs):
            captured.append(messages)
            return {"content": "看到了，截图里是 AppDrama2 被熔断禁用。\n依据：guide/quick-start.md"}

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat):
            answer = self.engine.answer("g", "u", "看上面截图")
        self.assertEqual(answer.meta.get("auto_context_images"), 1)
        self.assertIn("https://example.com/shot.png", json.dumps(captured[-1], ensure_ascii=False))

    def test_duplicate_tool_call_reuses_cached_result(self):
        def fake_chat(config, messages, **kwargs):
            return {"content": "电视端播放黑屏先检查线路和日志。\n依据：guide/quick-start.md"}

        first = {
            "content": "",
            "tool_calls": [self._call("search_docs", '{"query":"播放黑屏"}', "c1")],
        }
        second = {
            "content": "",
            "tool_calls": [self._call("search_docs", '{"query":" 播放黑屏 "}', "c2")],
        }
        with patch("meowbot.engine.llm.chat", side_effect=[first, second, {"content": "电视端播放黑屏先检查线路和日志。\n依据：guide/quick-start.md"}]), \
             patch.object(
                 self.engine.toolbox,
                 "run",
                 return_value=ToolResult("播放黑屏排查", sources=[("guide/quick-start.md", "快速开始")]),
             ) as run:
            answer = self.engine.answer("g", "u", "为什么电视端播放黑屏")
        self.assertEqual(run.call_count, 1)
        trace = answer.meta.get("tool_trace") or []
        self.assertTrue(any(x.get("note") == "duplicate_cached" for x in trace))

    def test_quick_answer_without_links_not_replaced_when_steps_present(self):
        paraphrase = (
            "按你的设备选一条路装就行，不用重复装多个客户端。\n\n"
            "有 NAS 或服务器：Web / Docker 部署，浏览器开 30010。\n"
            "飞牛 fnOS 在应用中心装套件。\n"
            "只有 Windows 装 Windows 桌面端，Mac 装 macOS 桌面端。\n"
            "安卓手机、电视或投影装 TV 客户端，iPhone / iPad 装 iOS 客户端。\n"
            "装好后到设置里的搜索与源导入源包。\n依据：guide/quick-start.md"
        )
        with patch("meowbot.engine.llm.chat", return_value={"content": paraphrase}):
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertEqual(answer.meta.get("faq_guard"), "passed")
        self.assertIn("浏览器开 30010", answer.text)
        self.assertIn("https://upchr.github.io/meow/guide/quick-start.html", answer.text)

    def test_script_request_keeps_long_answer_untruncated(self):
        body = "先说明：这只清理 Windows 的猫窝。\n" + ("$line = Test-Path $env:APPDATA\n" * 60) + "END_MARKER"
        with patch(
            "meowbot.engine.llm.chat",
            return_value={"content": body + "\n依据：guide/upgrade.md"},
        ):
            answer = self.engine.answer("g", "u", "写我一键卸载清除脚本")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertIn("END_MARKER", answer.text)
        self.assertNotIn("…", answer.text.split("END_MARKER")[0][-20:])

    def test_quote_prefix_does_not_hijack_comparison_question(self):
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["user"] = messages[-1]["content"]
            return {"content": "安装版是带开始菜单和卸载入口的 setup.exe；免安装版是解压即用的 portable.zip，功能一样，普通用户选安装版就行。\n依据：reference/downloads.md"}

        quoted = (
            "（引用群友消息：参考：\n1. PC 桌面端 https://upchr.github.io/meow/guide/pc.html\n"
            "2. 快速开始 · Windows 桌面端 安装版 exe 或免安装便携版 zip）\n"
        )
        with patch("meowbot.engine.llm.chat", side_effect=fake_chat):
            answer = self.engine.answer(
                "g", "u", quoted + "免安装版是什么意思。选哪个好用",
                current_question="免安装版是什么意思。选哪个好用",
            )
        self.assertNotIn(answer.meta.get("intent") or "", ("install_windows", "install_generic"))
        self.assertEqual(answer.meta.get("faq_guard"), None)
        self.assertIn("免安装版是解压即用的 portable.zip", answer.text)
        self.assertIn("引用群友消息", captured["user"])

    def test_citation_line_keeps_absolute_url(self):
        line = self.engine._citation_line(
            1, "https://github.com/upchr?tab=repositories", "upchr / Repositories · GitHub"
        )
        self.assertIn("https://github.com/upchr?tab=repositories", line)
        self.assertNotIn("example.com", line)

    def test_web_fetch_tool_available_for_search(self):
        tools = {t["function"]["name"]: t["function"] for t in self.engine.toolbox.schemas(False)}
        self.assertIn("web_fetch", tools)
        self.assertNotIn("get_current_time", tools)
        self.assertIn("fresh", tools["web_fetch"]["parameters"]["properties"])

    def test_guard_skipped_when_web_fetch_source_present(self):
        def fake_chat(config, messages, **kwargs):
            if not any(m.get("tool_calls") for m in messages):
                return {
                    "content": "",
                    "tool_calls": [
                        self._call(
                            "web_fetch",
                            '{"url":"https://github.com/upchr?tab=repositories"}',
                        )
                    ],
                }
            return {
                "content": "作者其他开源项目包括 meow-sources-hub、FnDepot 等。\n"
                "依据：https://github.com/upchr?tab=repositories"
            }

        web_fetch_result = ToolResult(
            "GitHub 仓库列表（30 个）：\n- meow：猫窝 Meow TV\n- meow-sources-hub：聚合源",
            sources=[("https://github.com/upchr?tab=repositories", "upchr / Repositories · GitHub")],
        )
        with patch("meowbot.engine.llm.chat", side_effect=fake_chat), \
             patch.object(self.engine.toolbox, "run", return_value=web_fetch_result):
            answer = self.engine.answer("g", "u", "怎么安装应用")

        self.assertEqual(answer.meta.get("faq_guard"), "skipped_external")
        self.assertIn("meow-sources-hub", answer.text)
        self.assertNotIn("按你的设备选一条路装", answer.text)
        self.assertIn("https://github.com/upchr?tab=repositories", answer.text)
        self.assertNotIn("example.com", answer.text)

    def test_direct_intent_blocks_unnecessary_ask_user(self):
        ask = {
            "content": "",
            "tool_calls": [
                self._call(
                    "ask_user",
                    '{"question":"你用的是哪种设备？","missing":"platform"}',
                )
            ],
        }
        final = {
            "content": "看你用什么设备：PC 装桌面端，手机装 TV 客户端，iPhone 装 iOS 客户端。\n依据：guide/quick-start.md"
        }
        with patch("meowbot.engine.llm.chat", side_effect=[ask, final]) as chat:
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertEqual(chat.call_count, 2)
        self.assertNotIn("你用的是哪种设备", answer.text)
        self.assertEqual(answer.meta.get("faq_guard"), "fallback")
        self.assertIn("按你的设备选一条路装", answer.text)
        self.assertIn("ask_user", answer.meta["tools"])
        second_messages = chat.call_args_list[1].args[1]
        self.assertIn("不需要追问设备", second_messages[-1]["content"])

    def test_direct_intent_model_failure_falls_back_to_manual_answer(self):
        with patch("meowbot.engine.llm.chat", return_value=None):
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertIn("模型暂时不可用", answer.text)
        self.assertIn("按你的设备选一条路装", answer.text)
        self.assertIn("guide/quick-start", answer.text)

    def test_model_exception_falls_back_instead_of_crashing(self):
        with patch("meowbot.engine.llm.chat", side_effect=RuntimeError("boom")):
            answer = self.engine.answer("g", "u", "怎么安装应用")
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertIn("模型暂时不可用", answer.text)
        self.assertIn("按你的设备选一条路装", answer.text)

    def test_model_failure_enters_cooldown_and_next_call_degrades_fast(self):
        with patch("meowbot.engine.llm.chat", return_value=None) as chat:
            first = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(first.meta["status"], "fallback")
        self.assertEqual(chat.call_count, 1)
        self.assertGreater(self.engine._model_down_until, time.monotonic())
        # 冷却期内直接走确定性文档降级，不再调用模型/llm.ask 等超时
        with patch("meowbot.engine.llm.chat", side_effect=AssertionError("should not call")), patch(
            "meowbot.engine.llm.ask", side_effect=AssertionError("should not call")
        ):
            second = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(second.meta["status"], "fallback")
        self.assertEqual(second.meta.get("reason"), "model_down")
        self.assertIn("模型暂时不可用", second.text)
        self.assertIn("guide/library.html", second.text)
        # 冷却窗口过后恢复模型优先
        self.engine._model_down_until = 0.0
        with patch(
            "meowbot.engine.llm.chat",
            return_value={"content": "优先直连播放。\n依据：guide/library.md"},
        ):
            third = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(third.meta["status"], "agent")
        self.assertEqual(self.engine._model_down_until, 0.0)

    def test_source_precheck_is_kept_when_model_fails(self):
        class FakeReport:
            text = "结论：这个源 TV 可用"
            meta = {}
            issue_url = ""

        class FakeSource:
            def enabled(self, group):
                return True

            def inspect(self, url, group, user):
                return FakeReport()

        self.engine.source = FakeSource()
        with patch("meowbot.engine.llm.chat", return_value=None):
            answer = self.engine.answer(
                "g", "u", "https://example.com/api.json 这个源能用吗"
            )
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertIn("先给你自动检查结果", answer.text)
        self.assertIn("这个源 TV 可用", answer.text)

    def test_model_failure_after_tool_keeps_tool_evidence(self):
        first = {"content": "", "tool_calls": [self._call("search_docs", '{"query":"转码"}')]}
        with patch("meowbot.engine.llm.chat", side_effect=[first, None, None]) as chat:
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertEqual(chat.call_count, 3)
        self.assertIn("模型暂时不可用，我先按刚才查到的资料给你", answer.text)
        self.assertIn("切换直连", answer.text)
        self.assertIn("guide/library", answer.text)

    def test_case_memory_is_injected_next_turn_and_survives(self):
        ask = {
            "content": "",
            "tool_calls": [
                self._call(
                    "ask_user",
                    '{"question":"请发一下你的平台和完整报错原文","missing":"platform"}',
                )
            ],
        }
        with patch("meowbot.engine.llm.chat", return_value=ask):
            first = self.engine.answer("g", "u", "这个报错怎么处理")
        self.assertEqual(first.meta["status"], "agent_ask")
        captured = {}

        def fake_chat(config, messages, **kwargs):
            captured["system"] = messages[0]["content"]
            return {"content": "优先直连播放。\n依据：guide/library.md"}

        with patch("meowbot.engine.llm.chat", side_effect=fake_chat):
            self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertIn("会话档案", captured["system"])
        self.assertIn("这个报错怎么处理", captured["system"])
        self.assertIn("待补充：platform", captured["system"])

    def test_ask_user_preserves_topic_and_extracts_short_version(self):
        self.case_store.update(
            "g", "u", {"topic": "飞牛端源读取没反应", "platform": "飞牛 fnOS"}
        )
        ask = {
            "content": "",
            "tool_calls": [
                self._call(
                    "ask_user",
                    '{"question":"把设置里填的源地址发我看看","missing":"url"}',
                )
            ],
        }
        with patch("meowbot.engine.llm.chat", return_value=ask):
            answer = self.engine.answer("g", "u", "1.5.13")
        self.assertEqual(answer.meta["status"], "agent_ask")
        record = self.case_store.get("g", "u")
        self.assertEqual(record["slots"]["topic"], "飞牛端源读取没反应")
        self.assertEqual(record["slots"]["version"], "1.5.13")
        self.assertEqual(record["slots"]["missing"], "url")

    def test_update_case_tool_writes_long_term_memory(self):
        tool_call = {
            "content": "",
            "tool_calls": [
                self._call(
                    "update_case",
                    '{"platform":"Windows","version":"1.5.13","symptom":"转码卡顿","tried":"切直连"}',
                )
            ],
        }
        final = {"content": "先降低码率试试。\n依据：guide/library.md"}
        with patch("meowbot.engine.llm.chat", side_effect=[tool_call, final]):
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta["status"], "agent")
        record = self.case_store.get("g", "u")
        self.assertEqual(record["slots"]["platform"], "Windows")
        self.assertEqual(record["slots"]["version"], "1.5.13")
        self.assertEqual(record["slots"]["symptom"], "转码卡顿")


class NewToolsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        docs = root / "docs"
        faq = root / "faq"
        (docs / "guide").mkdir(parents=True)
        faq.mkdir()
        (docs / "guide" / "library.md").write_text(DOC, encoding="utf-8")
        (faq / "20261215-pc-webdav.md").write_text(FAQ, encoding="utf-8")
        self.store = DocStore(docs, extra_roots=[faq])
        self.config = SimpleNamespace(
            docs_root=docs,
            faq_root=faq,
            code_roots=(),
            admin_openids=set(),
            top_k=4,
            issue_repo="upchr/meow",
            issue_label="qqbot",
            site_base="https://example.com/",
        )
        self.tools = Toolbox(self.config, self.store)
        self.tools.facts = Facts("1", "https://example.com/", "1.0")

    def tearDown(self):
        self.tmp.cleanup()

    def test_read_doc_section(self):
        result = self.tools.run(
            "read_doc", '{"path":"guide/library.md","section":"转码"}', "u"
        )
        self.assertIn("切换直连", result.content)
        self.assertNotIn("扫描媒体文件", result.content)
        self.assertEqual(result.sources[0][0], "guide/library.md")

    def test_read_doc_section_not_found(self):
        result = self.tools.run(
            "read_doc", '{"path":"guide/library.md","section":"不存在"}', "u"
        )
        self.assertIn("没有标题包含", result.content)

    def test_read_faq_path(self):
        result = self.tools.run(
            "read_doc", '{"path":"faq/20261215-pc-webdav.md"}', "u"
        )
        self.assertIn("默认浏览器", result.content)
        self.assertEqual(result.sources[0][0], "faq/20261215-pc-webdav.md")

    def test_outline_docs(self):
        result = self.tools.run("outline_docs", "{}", "u")
        self.assertIn("guide/library.md", result.content)
        self.assertIn("faq/20261215-pc-webdav.md", result.content)
        filtered = self.tools.run("outline_docs", '{"query":"PC 端网盘"}', "u")
        self.assertIn("faq/20261215-pc-webdav.md", filtered.content)
        self.assertNotIn("guide/library.md", filtered.content)

    def test_search_faq(self):
        result = self.tools.run("search_faq", '{"query":"网盘 扫码登录"}', "u")
        self.assertIn("faq/20261215-pc-webdav.md", result.content)
        miss = self.tools.run("search_faq", '{"query":"片库转码"}', "u")
        self.assertIn("FAQ", miss.content)

    def test_inspect_source_reuses_engine_inspector(self):
        class FakeReport:
            text = "结论：TV 可用"
            issue_url = ""

        class FakeSource:
            def inspect(self, url, group, user):
                self.seen = (url, group, user)
                return FakeReport()

        fake = FakeSource()
        self.tools.source = fake
        result = self.tools.run("inspect_source", '{"url":"https://a.test/api.json"}', "u", "g")
        self.assertIn("TV 可用", result.content)
        self.assertEqual(fake.seen, ("https://a.test/api.json", "g", "u"))
        bad = self.tools.run("inspect_source", '{"url":"file:///etc/passwd"}', "u")
        self.assertIn("只支持", bad.content)

    def test_get_version_info_and_draft_issue(self):
        info = self.tools.run("get_version_info", "{}", "u")
        self.assertIn("v1.0", info.content)
        self.assertIn("reference/downloads.html", info.content)
        issue = self.tools.run(
            "draft_issue", '{"title":"TV 播放失败","body":"1.5.13 TV 端报错"}', "u"
        )
        self.assertIn("github.com/upchr/meow/issues/new", issue.content)
        self.assertIn("labels=qqbot", issue.content)

    def test_parse_diagnostics_extracts_signals(self):
        result = self.tools.run(
            "parse_diagnostics",
            '{"text":"v1.5.13 Windows 端口 9979 报错 ECONNREFUSED 连接被拒绝"}',
            "u",
        )
        self.assertIn("1.5.13", result.content)
        self.assertIn("9979", result.content)
        self.assertIn("ECONNREFUSED", result.content)

    def test_search_known_issues_finds_faq_and_changelog(self):
        result = self.tools.run("search_known_issues", '{"query":"PC 端网盘 登录"}', "u")
        self.assertIn("faq/20261215-pc-webdav.md", result.content)

    def test_schemas_include_new_tools(self):
        names = [t["function"]["name"] for t in self.tools.schemas(True, True)]
        for name in (
            "search_docs", "search_faq", "read_doc", "outline_docs",
            "inspect_source", "ask_user", "get_version_info", "draft_issue",
            "search_code", "read_code", "search_known_issues",
            "parse_diagnostics", "update_case",
        ):
            self.assertIn(name, names)


if __name__ == "__main__":
    unittest.main()