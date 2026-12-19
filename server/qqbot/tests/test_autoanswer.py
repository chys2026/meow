from __future__ import annotations

import asyncio
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.autoanswer import (  # noqa: E402
    AutoAnswerer,
    AutoDecisionStore,
    in_quiet,
    is_question,
)
from meowbot.engine import Answer  # noqa: E402
from meowbot.settings import SettingsStore  # noqa: E402


class Cfg:
    admin_openids = frozenset({"admin1"})
    group_allowlist = frozenset({"g1"})
    auto_answer = "off"
    auto_groups = frozenset()
    auto_delay = 90
    auto_admin_delay = 180
    auto_admin_takeover = True
    auto_skip_admins = True
    auto_min_score = 12.0
    auto_min_docs = 2
    auto_max_chars = 600
    auto_user_cooldown = 600
    auto_group_gap = 180
    auto_daily_group = 10
    auto_daily_user = 2
    auto_per_minute = 1
    auto_quiet = ""
    welcome_reply = "off"
    welcome_bot = "welcomebot"
    welcome_text = "新人可以直接问我"
    welcome_daily_group = 20
    welcome_gap = 30
    image_reply = "always"
    image_min_chars = 350
    segment_len = 700
    max_segments = 3
    max_chars = 1200
    min_score = 8.0
    top_k = 4
    rewrite_enabled = True
    daily_group_limit = 300
    daily_user_limit = 30
    issue_enabled = False
    issue_daily = 5
    notify_enabled = True
    notify_groups = frozenset({"g1"})
    notify_at_all = True
    notify_links = False
    notify_quiet = ""


class FakeEngine:
    def __init__(self, status="llm", text="按文档这样操作", score=20.0, docs=2):
        self.status = status
        self.text = text
        self.score = score
        self.docs = docs
        self.calls = []
        self.remembered = []

    def remember_exchange(self, *args, **kwargs):
        self.remembered.append((args, kwargs))

    def answer(self, group, user, question, images=None, **kwargs):
        self.calls.append(
            {"group": group, "user": user, "question": question, "images": images, **kwargs}
        )
        return Answer(
            self.text,
            {
                "status": self.status,
                "top": "guide/x.md",
                "top_score": self.score,
                "docs": self.docs,
                "hits": 3,
                "llm_ms": 5,
                "total_ms": 10,
            },
        )


def msg(mid, text, user="u1", mentions=None, reference=None):
    return {
        "id": mid,
        "group_openid": "g1",
        "content": text,
        "author": {"member_openid": user},
        "attachments": [],
        "mentions": mentions or [],
        "message_reference": reference or {},
    }


class QuestionFilterTest(unittest.TestCase):
    def test_positive(self):
        for text in (
            "怎么导入源包",
            "播不了怎么办",
            "片库怎么添加？",
            "转码失败怎么排查",
            "这是源的问题还是软件的问题？两个不同的源，下一集出现各一次",
            "手机端可以用，电脑端不行",
            "docker 里 py 源用不了",
            "导入源包后没反应",
            # 陈述式报障：没有问号/疑问词，但实际在反馈故障，自动答应识别
            "只有肥猫备用2能读取",
            "经过测试，肥猫主地址在壳上是可以用的 但是奇怪的是你自己的那个也不能读取",
            "不管是你的源站还是肥猫，都不能读取配置地址了",
        ):
            ok, why = is_question(text)
            self.assertTrue(ok, f"{text} -> {why}")

    def test_negative(self):
        cases = {
            "点开看看": "too_short",
            "有没有可能是宽带问题": "no_topic",
            "这个怎么弄": "too_short",
            "你现在点一下读取，然后看看有没有新的错误出现": "instruction",
            "哈哈": "too_short",
            "我也遇到过这个问题，重启一下就好了": "no_question",
        }
        for text, expected in cases.items():
            ok, why = is_question(text)
            self.assertFalse(ok, text)
            self.assertEqual(why, expected, text)

    def test_admin_generic_allowed(self):
        ok, why = is_question("这个怎么弄", allow_generic=True)
        self.assertTrue(ok)

    def test_quiet_hours(self):
        late = time.strptime("2026-12-09 23:30", "%Y-%m-%d %H:%M")
        noon = time.strptime("2026-12-09 12:00", "%Y-%m-%d %H:%M")
        early = time.strptime("2026-12-10 07:30", "%Y-%m-%d %H:%M")
        self.assertTrue(in_quiet("23:00-08:00", late))
        self.assertTrue(in_quiet("23:00-08:00", early))
        self.assertFalse(in_quiet("23:00-08:00", noon))
        self.assertFalse(in_quiet("", late))


class AutoAnswerTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.cfg = Cfg()
        self.settings = SettingsStore(root / "settings.sqlite3", self.cfg)
        self.decisions = AutoDecisionStore(root / "auto.sqlite3")
        self.addCleanup(self.settings.close)
        self.addCleanup(self.decisions.close)
        self.sent = []

    def make(self, engine=None, mode="on", images_store=None):
        self.settings.set("auto_answer", mode, "g1")
        self.settings.set("auto_delay", 0, "g1")
        self.settings.set("auto_admin_delay", 0, "g1")
        auto = AutoAnswerer(
            self.cfg, self.settings, engine or FakeEngine(), self.decisions,
            images_store=images_store,
        )

        async def sender(raw, text, question, status):
            self.sent.append({"raw": raw, "text": text, "status": status})
            return "image"

        auto.sender = sender
        return auto

    async def test_shadow_records_without_sending(self):
        auto = self.make(mode="shadow")
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        actions = [item["action"] for item in self.decisions.recent(10)]
        self.assertIn("shadow", actions)

    async def test_on_sends_passive(self):
        auto = self.make()
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)
        self.assertEqual(self.sent[0]["raw"]["id"], "m1")
        self.assertTrue(self.sent[0]["text"].strip())
        actions = [item["action"] for item in self.decisions.recent(10)]
        self.assertIn("sent", actions)

    async def test_shared_session_key_and_remember_after_send(self):
        engine = FakeEngine()
        auto = self.make(engine=engine)
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        await asyncio.sleep(0.05)
        call = engine.calls[-1]
        self.assertEqual(call["session_key"], "g1:u1")
        self.assertFalse(call["remember"])
        self.assertEqual(len(engine.remembered), 1)

    async def test_image_only_is_buffered(self):
        auto = self.make()
        image = msg("m1", "")
        image["attachments"] = [{"content_type": "image/png", "url": "https://x/a.png"}]
        auto.consider("g1", image)
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        items = self.decisions.recent(10)
        self.assertTrue(any(item["reason"] == "image_cached" for item in items))

    async def test_image_before_text_is_sent_to_model(self):
        engine = FakeEngine()

        class FakeImages:
            def context_images(self, group, current_author=""):
                return ([{"attachment": {
                    "content_type": "image/png", "url": "https://x/a.png",
                    "local_path": "", "filename": "a.png", "size": 1,
                }}], False)

        auto = self.make(engine=engine, images_store=FakeImages())
        auto.consider("g1", msg("m2", "这图里的报错怎么修"))
        with mock.patch(
            "meowbot.autoanswer.media.fetch_image_data_urls",
            return_value=["data:image/png;base64,AAA"],
        ):
            await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)
        self.assertEqual(engine.calls[-1]["images"], ["data:image/png;base64,AAA"])

    async def test_image_after_text_attaches_to_pending(self):
        engine = FakeEngine()
        auto = self.make(engine=engine)
        auto.settings.set("auto_delay", 0.2, "g1")
        auto.consider("g1", msg("m1", "这图里的报错怎么修"))
        image = msg("m2", "")
        image["attachments"] = [{"content_type": "image/png", "url": "https://x/a.png"}]
        auto.consider("g1", image)
        with mock.patch(
            "meowbot.autoanswer.media.fetch_image_data_urls",
            return_value=["data:image/png;base64,BBB"],
        ):
            await asyncio.sleep(0.3)
        self.assertEqual(len(self.sent), 1)
        self.assertEqual(engine.calls[-1]["images"], ["data:image/png;base64,BBB"])

    async def test_cancel_when_someone_replies(self):
        auto = self.make()
        auto.settings.set("auto_delay", 0.2, "g1")
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        auto.observe("g1", msg("m2", "我也遇到过这个问题，重启一下就好了", user="u2"))
        await asyncio.sleep(0.3)
        self.assertEqual(self.sent, [])
        items = self.decisions.recent(10)
        cancelled = [item for item in items if item["action"] == "cancelled"]
        self.assertEqual(cancelled[0]["reason"], "someone_replied")

    async def test_admin_mentioned_takeover(self):
        auto = self.make()
        auto.consider(
            "g1",
            msg(
                "m1",
                "@群主 这个怎么弄",
                mentions=[{"member_openid": "admin1", "is_you": False}],
            ),
        )
        await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)
        item = [x for x in self.decisions.recent(10) if x["action"] == "sent"][0]
        self.assertEqual(item["admin"], 1)

    async def test_admin_mention_skipped_when_takeover_off(self):
        auto = self.make()
        auto.settings.set("auto_admin_takeover", False, "g1")
        auto.consider(
            "g1",
            msg(
                "m1",
                "@群主 这个怎么弄",
                mentions=[{"member_openid": "admin1", "is_you": False}],
            ),
        )
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])

    async def test_admin_message_skipped_by_default(self):
        auto = self.make()
        auto.consider("g1", msg("m1", "导入源包失败怎么办", user="admin1"))
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        # 测试/特殊群可关掉“跳过管理员”
        auto.settings.set("auto_skip_admins", False, "g1")
        auto.consider("g1", msg("m2", "转码失败怎么办", user="admin1"))
        await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)

    async def test_welcome_replies_to_qbot(self):
        auto = self.make(mode="off")
        auto.settings.set("welcome_reply", "on", "g1")
        auto.settings.set("welcome_gap", 0, "g1")
        data = msg("w1", "<@new1> 欢迎同学入群", user="welcomebot")
        self.assertTrue(await auto.welcome("g1", data))
        self.assertEqual(len(self.sent), 1)
        self.assertEqual(self.sent[0]["status"], "welcome")
        self.assertIn("新人", self.sent[0]["text"])
        # 同一条欢迎消息只回一次
        self.assertTrue(await auto.welcome("g1", data))
        self.assertEqual(len(self.sent), 1)

    async def test_welcome_ignores_human(self):
        auto = self.make(mode="off")
        auto.settings.set("welcome_reply", "on", "g1")
        self.assertFalse(await auto.welcome("g1", msg("w1", "<@new1> 欢迎", user="u1")))
        self.assertEqual(self.sent, [])

    async def test_welcome_shadow(self):
        auto = self.make(mode="off")
        auto.settings.set("welcome_reply", "shadow", "g1")
        self.assertTrue(
            await auto.welcome("g1", msg("w1", "<@new1> 欢迎同学入群", user="welcomebot"))
        )
        self.assertEqual(self.sent, [])
        actions = [item["action"] for item in self.decisions.recent(10)]
        self.assertIn("welcome_shadow", actions)

    async def test_welcome_without_mention(self):
        # 新模板只有「欢迎同学入群🎉」，不再带 <@新人>
        auto = self.make(mode="off")
        auto.settings.set("welcome_reply", "on", "g1")
        auto.settings.set("welcome_gap", 0, "g1")
        self.assertTrue(
            await auto.welcome("g1", msg("w1", "欢迎同学入群🎉", user="welcomebot"))
        )
        self.assertEqual(len(self.sent), 1)

    async def test_welcome_text_matches_config(self):
        auto = self.make(mode="off")
        auto.settings.set("welcome_reply", "on", "g1")
        auto.settings.set("welcome_gap", 0, "g1")
        auto.settings.set("welcome_text", "欢迎加入测试群 🎉", "g1")
        self.assertTrue(
            await auto.welcome("g1", msg("w1", "欢迎同学入群🎉", user="welcomebot"))
        )
        self.assertEqual(self.sent[0]["text"], "欢迎加入测试群 🎉")
        self.assertEqual(self.sent[0]["status"], "welcome")

    async def test_low_confidence_skipped(self):
        auto = self.make(FakeEngine(score=3.0, docs=1))
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        item = [x for x in self.decisions.recent(10) if x["action"] == "skipped"][0]
        self.assertEqual(item["reason"], "low_confidence")

    async def test_daily_group_cap(self):
        auto = self.make()
        auto.settings.set("auto_daily_group", 1, "g1")
        auto.settings.set("auto_group_gap", 0, "g1")
        auto.settings.set("auto_user_cooldown", 0, "g1")
        auto.consider("g1", msg("m1", "导入源包失败怎么办"))
        await asyncio.sleep(0.05)
        auto.consider("g1", msg("m2", "转码失败怎么办"))
        await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)
        blocked = [x for x in self.decisions.recent(10) if x["action"] == "blocked"]
        self.assertEqual(blocked[0]["reason"], "daily_group")

    async def test_semantic_gate_accepts_statement_question(self):
        auto = self.make()
        result = {"answer": True, "confidence": 0.9, "reason": "源读取故障", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "只有肥猫备用2能读取"))
            await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)

    async def test_semantic_gate_filters_chat_without_keyword_rules(self):
        auto = self.make()
        result = {"answer": False, "confidence": 0.95, "reason": "闲聊", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "今天天气还不错"))
            await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        filtered = [x for x in self.decisions.recent(10) if x["action"] == "filtered"]
        self.assertTrue(any(x["reason"] == "semantic_non_question" for x in filtered))

    async def test_semantic_gate_filters_personal_chitchat(self):
        auto = self.make()
        result = {"answer": True, "confidence": 0.8, "reason": "问电视软件", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "你电视下载APP吗？"))
            await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        filtered = [x for x in self.decisions.recent(10) if x["action"] == "filtered"]
        self.assertTrue(any(x["reason"] == "semantic_personal_chitchat" for x in filtered))

    async def test_semantic_gate_keeps_personal_question_about_product(self):
        auto = self.make()
        result = {"answer": True, "confidence": 0.8, "reason": "问源", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "你用的什么源啊？"))
            await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)

    async def test_semantic_gate_passes_context_to_model(self):
        auto = self.make()
        calls = []

        def provider(group, user, **kwargs):
            return {"text": "群友：源站不能读取"}

        auto.context_provider = provider
        with mock.patch(
            "meowbot.autoanswer.llm.classify_auto_question",
            return_value={"answer": True, "confidence": 0.9, "reason": "报障", "model": "m"},
        ) as mocked:
            auto.consider("g1", msg("m1", "只有肥猫备用2能读取"))
            await asyncio.sleep(0.05)
        kwargs = mocked.call_args.kwargs
        self.assertIn("源站不能读取", kwargs.get("context") or "")

    async def test_semantic_gate_uncertain_followup_clarifies_with_bot_context(self):
        auto = self.make()
        auto.context_provider = lambda group, user, **kwargs: {
            "text": "- 10:06 MeowBot：猫窝 v1.6.1 已发布"
        }
        result = {"answer": False, "confidence": 0.4, "reason": "对象不明", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "怎么用呀"))
            await asyncio.sleep(0.05)
        self.assertEqual(len(self.sent), 1)
        self.assertIn("刚才", self.sent[0]["text"])
        sent = [x for x in self.decisions.recent(10) if x["action"] == "sent"]
        self.assertEqual(sent[0]["reason"], "clarify")

    async def test_semantic_gate_uncertain_without_bot_context_still_filters(self):
        auto = self.make()
        auto.context_provider = lambda group, user, **kwargs: {
            "text": "- 10:05 群友A：今天吃什么"
        }
        result = {"answer": False, "confidence": 0.4, "reason": "对象不明", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "怎么用呀"))
            await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        filtered = [x for x in self.decisions.recent(10) if x["action"] == "filtered"]
        self.assertTrue(any(x["reason"] == "semantic_non_question" for x in filtered))

    async def test_semantic_gate_confident_non_question_with_bot_context_filters(self):
        auto = self.make()
        auto.context_provider = lambda group, user, **kwargs: {
            "text": "- 10:06 MeowBot：猫窝 v1.6.1 已发布"
        }
        result = {"answer": False, "confidence": 0.95, "reason": "无关闲聊", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "怎么用呀"))
            await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])

    async def test_semantic_gate_uncertain_followup_shadow_only_records(self):
        auto = self.make(mode="shadow")
        auto.context_provider = lambda group, user, **kwargs: {
            "text": "- 10:06 MeowBot：猫窝 v1.6.1 已发布"
        }
        result = {"answer": False, "confidence": 0.4, "reason": "对象不明", "model": "m"}
        with mock.patch("meowbot.autoanswer.llm.classify_auto_question", return_value=result):
            auto.consider("g1", msg("m1", "怎么用呀"))
            await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        shadow = [x for x in self.decisions.recent(10) if x["action"] == "shadow"]
        self.assertTrue(any(x["reason"] == "would_clarify" for x in shadow))

    async def test_plain_chat_not_considered(self):
        auto = self.make()
        auto.consider("g1", msg("m1", "点开看看"))
        await asyncio.sleep(0.05)
        self.assertEqual(self.sent, [])
        self.assertEqual(auto.stats()["candidates"], 0)

    def test_command_requires_privilege(self):
        auto = self.make()
        denied = auto.command("g1", "u9", "自动答 开")
        self.assertIn("只有管理员", denied)
        self.assertEqual(self.settings.value("auto_answer", "g1"), "on")  # 未被 u9 改
        reply = auto.command("g1", "admin1", "自动答 关")
        self.assertIn("已关闭", reply)
        self.assertEqual(self.settings.value("auto_answer", "g1"), "off")
        reply = auto.command("g1", "admin1", "自动答 延迟 30")
        self.assertEqual(self.settings.value("auto_delay", "g1"), 30)
        self.assertIn("延迟：30s", reply)

    def test_command_reset(self):
        auto = self.make()
        self.settings.set("auto_daily_group", 3, "g1")
        reply = auto.command("g1", "admin1", "自动答 重置")
        self.assertIn("已清除", reply)
        self.assertEqual(self.settings.value("auto_daily_group", "g1"), 10)


if __name__ == "__main__":
    unittest.main()
