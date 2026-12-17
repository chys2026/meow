from __future__ import annotations

import sys
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import intents, llm  # noqa: E402
from meowbot.config import Config  # noqa: E402
from meowbot.engine import Engine  # noqa: E402
from meowbot.facts import Facts  # noqa: E402
from meowbot.retrieve import DocStore  # noqa: E402
from meowbot.session import Sessions  # noqa: E402


class IntentMatchTest(unittest.TestCase):
    def test_install_and_import_are_direct(self):
        hit = intents.match("怎么安装应用")
        self.assertIsNotNone(hit)
        self.assertTrue(hit.direct)
        self.assertEqual(hit.name, "install_generic")
        hit = intents.match("怎么导入源")
        self.assertIsNotNone(hit)
        self.assertTrue(hit.direct)
        self.assertEqual(hit.name, "import_source")

    def test_platform_install_is_direct(self):
        self.assertEqual(intents.match("iOS 怎么安装").name, "install_ios")
        self.assertEqual(intents.match("飞牛怎么安装").name, "install_fnos")
        self.assertEqual(intents.match("飞牛 fnOS 怎么升级").name, "upgrade_fnos")
        self.assertEqual(intents.match("fnos 怎么更新").name, "upgrade_fnos")

    def test_451_is_direct(self):
        hit = intents.match("本机代理拦截了这个地址（安全策略），不是源站拒绝")
        self.assertIsNotNone(hit)
        self.assertTrue(hit.direct)
        self.assertEqual(hit.name, "play_blocked_451")

    def test_fault_questions_do_not_hit_direct_install(self):
        for q in (
            "导入源包后没有站点",
            "安装失败怎么办",
            "iPhone 装不上签名失败",
            "macOS 提示已损坏打不开",
        ):
            hit = intents.match(q)
            self.assertFalse(bool(hit and hit.direct), q)

    def test_version_compare_and_script_requests_do_not_hit_static_card(self):
        for q in (
            "免安装版是什么意思。选哪个好用",
            "我问的windows免安装版本什么意思",
            "我问的是这俩什么区别",
            "安装版和免安装版有什么区别",
            "写我一键卸载清除脚本",
            "给我一个卸载清理的 powershell 脚本",
        ):
            hit = intents.match(q)
            self.assertFalse(bool(hit and hit.direct), q)

    def test_faq_topics_are_direct(self):
        cases = {
            "投屏找不到设备": "cast_dlna",
            "弹幕太多太吵怎么调": "danmaku_style",
            "弹幕怎么加屏蔽词": "danmaku_style",
            "字幕不显示怎么办": "subtitle",
            "收藏和观看进度怎么多端同步": "sync_collect",
            "WebDAV 能当备份吗": "webdav_sync",
            "片库怎么添加 WebDAV": "library_add",
            "片库 WebDAV 怎么设置": "library_add",
            "怎么离线看剧": "offline_cache",
            "下载整季怎么用": "offline_cache",
            "TV 遥控器返回键怎么用": "tv_remote",
            "TV 遥控器移不到地址输入框": "tv_remote",
            "怎么卸载": "uninstall",
            "怎么在线更新": "upgrade_howto",
            "怎么提issue": "issue_report",
            "我要提bug": "issue_report",
            "电脑端播放网盘资源不弹扫码登录移动端可以": "pc_pan_login",
            "插件怎么安装": "install_plugin",
            "怎么配置本地后端": "backend_config",
            "怎么配置外部后端": "backend_config",
            "后端地址在哪填": "backend_config",
            "怎么切换源": "import_source",
            "js源怎么用": "source_runtime",
            "py源怎么用": "source_runtime",
            "怎么降级": "downgrade",
            "设置页各配置项是什么意思": "settings_overview",
        }
        config = Config.from_env(require_credentials=False)
        for q, name in cases.items():
            hit = intents.match(q)
            self.assertIsNotNone(hit, q)
            self.assertTrue(hit.direct, q)
            self.assertEqual(hit.name, name, q)
            answer = intents.render(hit, config)
            self.assertIn("https://", answer, q)

    def test_faq_faults_still_go_anchor(self):
        self.assertEqual(intents.match("遥控器按了没反应").name, "tv_issue")
        self.assertFalse(intents.match("遥控器按了没反应").direct)
        self.assertFalse(intents.match("更新后我的源地址都不见了").direct)

    def test_source_get_question_hits_hub_answer(self):
        config = Config.from_env(require_credentials=False)
        facts = Facts(config.group_no, config.site_base, config.version)
        answer = facts.answer("哪里获取源")
        self.assertIsNotNone(answer)
        self.assertIn("meow-sources-hub/vod", answer)

    def test_fault_cast_subtitle_danmaku_do_not_hit_direct(self):
        for q in ("投屏失败怎么办", "字幕报错", "弹幕卡住了"):
            hit = intents.match(q)
            self.assertFalse(bool(hit and hit.direct), q)

    def test_fault_questions_get_topic_anchor(self):
        self.assertEqual(intents.match("导入源包后没有站点").name, "source_issue")
        self.assertEqual(intents.match("播不了怎么办").name, "playback_issue")


class ImageExtractTest(unittest.TestCase):
    def test_no_model_returns_empty(self):
        config = Config.from_env(require_credentials=False)
        self.assertEqual(llm.extract_image_query(config, "看图", ["data:image/png;base64,x"]), "")

    def test_extract_reads_chat_content(self):
        config = Config.from_env(require_credentials=False)
        fake_cfg = replace(config, llm_api_key="k")
        with patch("meowbot.llm.chat", return_value={"content": "本机代理拦截 451 X-Meow-Block"}) as chat:
            out = llm.extract_image_query(fake_cfg, "这个报错怎么处理", ["data:image/png;base64,x"])
        self.assertIn("451", out)
        self.assertTrue(chat.called)
        self.assertFalse(chat.call_args.kwargs.get("retry", True))
        self.assertLessEqual(chat.call_args.kwargs.get("timeout", 99), 10)


class EngineIntentTest(unittest.TestCase):
    def setUp(self):
        self.config = Config.from_env(require_credentials=False)
        self.store = DocStore(self.config.docs_root)
        self.facts = Facts(self.config.group_no, self.config.site_base, self.config.version)
        self.engine = Engine(self.config, self.store, self.facts)

    def test_direct_intent_does_not_call_model(self):
        with patch("meowbot.engine.llm.ask", side_effect=AssertionError("不应调模型")), patch(
            "meowbot.engine.llm.chat", side_effect=AssertionError("不应调模型")
        ):
            install = self.engine.answer("g", "u", "怎么安装应用")
            source = self.engine.answer("g", "u", "怎么导入源")
        self.assertEqual(install.meta["status"], "intent")
        self.assertEqual(install.meta["intent"], "install_generic")
        self.assertIn("guide/quick-start.html", install.text)
        self.assertIn("reference/downloads.html", install.text)
        self.assertEqual(source.meta["status"], "intent")
        self.assertIn("meow-sources-hub/vod", source.text)
        self.assertIn("guide/source-pack.html", source.text)

    def test_new_faq_directs_do_not_call_model(self):
        with patch("meowbot.engine.llm.ask", side_effect=AssertionError("不应调模型")), patch(
            "meowbot.engine.llm.chat", side_effect=AssertionError("不应调模型")
        ):
            for q in ("投屏找不到设备", "字幕不显示怎么办", "怎么卸载", "怎么提issue"):
                answer = self.engine.answer("g", "u", q, allow_source_check=False)
                self.assertEqual(answer.meta["status"], "intent", q)
                self.assertIn("https://", answer.text, q)

    def test_simple_question_not_polluted_by_previous_hits(self):
        engine = Engine.__new__(Engine)
        engine.sessions = Sessions(max_turns=10, ttl=600)
        engine._rewrite_cache = {}
        engine.config = replace(self.config, rewrite_enabled=False)
        key = "g:u"
        engine.sessions.set_hits(key, ["伪装配置：图片包与 base64 伪装配置", "版本号怎么读：安装包名"])
        query = engine._build_query("怎么安装应用", [], key)
        self.assertIn("怎么安装应用", query)
        self.assertNotIn("伪装配置", query)
        self.assertNotIn("版本号", query)

    def test_follow_up_history_reaches_model(self):
        key = "g:u"
        self.engine.sessions.add(key, "弹幕不显示怎么办", "检查弹幕源和开关")
        captured: dict = {}

        def fake_ask(config, question, contexts, history=None, images=None, settings=None, model=None):
            captured["history"] = history
            captured["question"] = question
            return "按文档处理"

        with patch("meowbot.engine.llm.ask", side_effect=fake_ask):
            answer = self.engine.answer(
                "g", "u", "播不了怎么办", session_key=key, allow_source_check=False
            )
        self.assertEqual(answer.meta["status"], "llm")
        self.assertEqual(len(captured["history"]), 2)
        self.assertEqual(captured["history"][0]["content"], "弹幕不显示怎么办")
        self.assertEqual(captured["question"], "播不了怎么办")

    def test_quote_prefix_does_not_hijack_intent(self):
        quoted = (
            "（引用群友消息：参考：\n"
            "1. PC 桌面端 https://upchr.github.io/meow/guide/pc.html\n"
            "2. 升级与迁移 · 卸载与彻底清理 https://upchr.github.io/meow/guide/upgrade.html）\n"
        )
        with patch("meowbot.engine.llm.ask", return_value=None):
            answer = self.engine.answer(
                "g", "u", quoted + "免安装版是什么意思。选哪个好用",
                allow_agent=False, allow_source_check=False,
                current_question="免安装版是什么意思。选哪个好用",
            )
        self.assertNotEqual(answer.meta.get("status"), "intent")
        self.assertNotEqual(answer.meta.get("intent"), "uninstall")

    def test_quote_prefix_uninstall_script_not_summary(self):
        quoted = "（引用群友消息：升级与迁移 · 卸载与彻底清理）\n"
        with patch("meowbot.engine.llm.ask", return_value=None):
            answer = self.engine.answer(
                "g", "u", quoted + "写我一键卸载清除脚本",
                allow_agent=False, allow_source_check=False,
                current_question="写我一键卸载清除脚本",
            )
        self.assertNotEqual(answer.meta.get("status"), "intent")
        self.assertNotEqual(answer.meta.get("intent"), "uninstall")

    def test_elliptical_follow_up_still_uses_previous_hits(self):
        engine = Engine.__new__(Engine)
        engine.sessions = Sessions(max_turns=10, ttl=600)
        engine._rewrite_cache = {}
        engine.config = replace(self.config, rewrite_enabled=False)
        key = "g:u"
        engine.sessions.add(key, "弹幕不显示怎么办", "检查弹幕源和开关")
        engine.sessions.set_hits(key, ["弹幕不显示：检查弹幕源", "播放失败：换线"])
        query = engine._build_query("那这个呢", [], key)
        self.assertIn("弹幕源", query)

    def test_model_unavailable_falls_back_to_anchor_docs(self):
        with patch("meowbot.engine.llm.ask", return_value=None):
            answer = self.engine.answer("g", "u", "播不了怎么办", allow_source_check=False)
        self.assertEqual(answer.meta["status"], "fallback")
        self.assertIn("模型暂时不可用", answer.text)
        self.assertIn("guide/playback.html", answer.text)
        self.assertNotIn("伪装配置", answer.text)

    def test_fallback_does_not_dump_low_score_chunks(self):
        chunks = [replace(self.store.chunks[0], score=3.0)]
        text = self.engine._fallback(chunks, threshold=8.0)
        self.assertIn("模型暂时不可用", text)
        self.assertIn("guide/faq.html", text)
        self.assertNotIn(chunks[0].title, text)

    def test_image_extraction_hits_451_direct_answer(self):
        with patch(
            "meowbot.engine.llm.extract_image_query",
            return_value="本机代理拦截了这个地址 安全策略 451 X-Meow-Block",
        ), patch("meowbot.engine.llm.ask", side_effect=AssertionError("不应调模型")):
            answer = self.engine.answer(
                "g",
                "u",
                "请看一下这张图，告诉我报错或需要处理的问题。",
                images=["data:image/png;base64,abc"],
                allow_source_check=False,
            )
        self.assertEqual(answer.meta["status"], "intent")
        self.assertEqual(answer.meta["intent"], "play_blocked_451")
        self.assertIn("451", answer.text)

    def test_anchor_docs_are_injected_into_llm_context(self):
        captured = {}

        def fake_ask(config, question, contexts, history=None, images=None, settings=None, model=None):
            captured["contexts"] = contexts
            return "按播放文档处理。"

        with patch("meowbot.engine.llm.ask", side_effect=fake_ask):
            answer = self.engine.answer(
                "g", "u", "播不了怎么办", allow_agent=False, allow_source_check=False
            )
        self.assertEqual(answer.meta["status"], "llm")
        sources = [c.source for c in captured["contexts"]]
        self.assertIn("guide/playback.md", sources)
        self.assertIn("guide/playback.html", answer.text)
        self.assertIn("参考：", answer.text)


if __name__ == "__main__":
    unittest.main()