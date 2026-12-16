from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.autoanswer import AutoDecisionStore  # noqa: E402
from meowbot.feedback import FeedbackStore  # noqa: E402
from meowbot.interactions import InteractionStore  # noqa: E402
from meowbot.members import MemberStore  # noqa: E402
from meowbot.unanswered import MissStore  # noqa: E402
from meowbot.view import Status, _page  # noqa: E402


class Cfg:
    appid = "1906650821"
    version = "1.5.6"
    notify_enabled = True
    notify_groups = frozenset({"g1"})
    notify_at_all = True
    notify_links = False
    notify_quiet = ""
    group_allowlist = frozenset({"g1"})
    image_reply = "always"
    card_font = "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc"
    embed_enabled = False
    issue_enabled = False
    asr_url = ""
    recent_ttl = 86400
    recent_max = 5000
    admin_openids = frozenset({"admin1"})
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
    image_min_chars = 350
    segment_len = 700
    max_segments = 3
    max_chars = 1200
    min_score = 8.0
    top_k = 4
    rewrite_enabled = True
    daily_group_limit = 300
    daily_user_limit = 30
    issue_daily = 5


class ViewPageTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.cfg = Cfg()
        self.cfg.log_path = root / "events.jsonl"
        self.status = Status(self.cfg, 61, 1106)
        self.status.interactions = InteractionStore(root / "console.sqlite3")
        self.status.feedback_store = FeedbackStore(root / "feedback.sqlite3")
        self.status.miss_store = MissStore(root / "unanswered.sqlite3")
        self.status.members = MemberStore(root / "members.sqlite3")
        self.addCleanup(self.status.members.close)
        self.addCleanup(self.status.interactions.close)
        self.addCleanup(self.status.feedback_store.close)
        self.addCleanup(self.status.miss_store.close)

        self.status.interactions.record(
            group="g1", user="u1", question="飞牛怎么安装应用", status="agent",
            tools="search_docs", hits=2, top="guide/fnos.md", total_ms=8200,
            reply_len=543, delivery="image", quote="idx",
            answer="这是回答全文", reply_id="m1",
            card_path="/app/state/cards/abc.png", top_score=18.4, docs=2,
            reason="ok",
        )
        self.status.interactions.record(
            group="g1", user="u2", question="转码为什么失败", status="no_hit",
            answer="", reply_id="m2",
        )
        self.status.interactions.record(
            group="g2", user="u3", question="播放器黑屏", status="llm",
            answer="试试硬解", reply_id="m3",
        )
        self.status.feedback_store.record_answer("g1", "m1", "飞牛怎么安装应用", "agent")
        self.status.feedback_store.vote("g1", "m1", "u1", "up")
        self.status.miss_store.record("g1", "转码失败怎么办", "no_hit", "guide/library.md", 3.0)
        self.status.quote_event(True, "idx")
        self.status.quote_event(False)
        self.status.members.note("g1", "u1")
        self.status.members.rename("g1", "u1", "阿岩")

    def test_tabs_render(self):
        for tab in ("overview", "qa", "auto", "announce", "members", "miss", "feedback", "log", "settings", "system", "insights"):
            page = _page(self.status, tab)
            self.assertIn("MeowBot 控制台", page)
            self.assertIn("问答", page)
        insights = _page(self.status, "insights")
        self.assertIn("智能运营", insights)
        qa = _page(self.status, "qa")
        self.assertIn("飞牛怎么安装应用", qa)
        self.assertIn("这是回答全文", qa)
        self.assertIn("openDetail(", qa)
        self.assertIn("/card/abc.png", qa)
        self.assertIn("查文档回答", qa)
        self.assertIn("图片", qa)
        miss = _page(self.status, "miss")
        self.assertIn("转码失败怎么办", miss)
        self.assertIn("搜问答", miss)
        self.assertIn("查看草稿", miss)
        self.assertNotIn("提 issue</button>", miss)
        feedback = _page(self.status, "feedback")
        self.assertIn("飞牛怎么安装应用", feedback)
        overview = _page(self.status, "overview")
        self.assertIn("引用解析", overview)
        members = _page(self.status, "members")
        self.assertIn("群成员名册", members)
        self.assertIn("阿岩", members)
        self.assertIn("memberAlias(", members)

    def test_unknown_tab_falls_back(self):
        self.assertIn("今日问答", _page(self.status, "nope"))

    # P0-3：问答筛选与搜索
    def test_qa_filters_and_search(self):
        page = _page(self.status, "qa", {"q": "黑屏"})
        self.assertIn("播放器黑屏", page)
        self.assertNotIn("飞牛怎么安装应用", page)
        self.assertIn('name="q"', page)
        self.assertIn("共 1 条", page)

        page = _page(self.status, "qa", {"status": "no_hit"})
        self.assertIn("转码为什么失败", page)
        self.assertNotIn("飞牛怎么安装应用", page)

        page = _page(self.status, "qa", {"group": "g2"})
        self.assertIn("播放器黑屏", page)
        self.assertNotIn("飞牛怎么安装应用", page)

        page = _page(self.status, "qa", {"q": "不存在的关键词"})
        self.assertIn("没有符合条件的问答记录", page)

    def test_qa_search_matches_answer(self):
        page = _page(self.status, "qa", {"q": "硬解"})
        self.assertIn("播放器黑屏", page)

    # P0-4：自动答详情（回答全文 + 回复 id）
    def test_auto_detail_has_answer_text(self):
        store = AutoDecisionStore(Path(self.tmp.name) / "auto.sqlite3")
        self.addCleanup(store.close)
        store.record(
            group="g1", user="u1", question="飞牛怎么装", action="sent", reason="question",
            top="guide/fnos.md", score=19.2, hits=3, docs=2, delay=90,
            answer="先装应用再挂载目录", reply_id="m1", delivery="image",
            card_path="/app/state/cards/abc.png", interaction_id=1,
        )
        item = store.get(1)
        self.assertIsNotNone(item)
        self.assertEqual(item["answer"], "先装应用再挂载目录")
        self.assertEqual(item["reply_id"], "m1")
        self.assertEqual(item["interaction_id"], 1)

        page = _page(self.status, "auto")
        self.assertIn("自动答疑", page)
        self.assertIn("最近决策", page)
        self.assertIn("openAuto(", page)

    def test_auto_search_and_filter(self):
        store = AutoDecisionStore(Path(self.tmp.name) / "auto.sqlite3")
        self.addCleanup(store.close)
        store.record(group="g1", user="u1", question="飞牛怎么装", action="sent", answer="装应用")
        store.record(group="g2", user="u2", question="播放黑屏", action="shadow", answer="开硬解")
        self.assertEqual(store.count(group="g1"), 1)
        self.assertEqual(store.count(q="硬解"), 1)
        self.assertEqual(store.count(action="shadow"), 1)
        self.assertEqual(len(store.recent(q="黑屏")), 1)

    # P0-5：反馈跳到原始问答
    def test_feedback_jumps_to_interaction(self):
        target = self.status.interactions.by_reply("g1", "m1")
        self.assertIsNotNone(target)
        page = _page(self.status, "feedback")
        self.assertIn(f"openDetail({target})", page)
        self.assertIn("查看对话", page)

    def test_settings_page_renders_form(self):
        from meowbot.settings import SettingsStore

        store = SettingsStore(Path(self.tmp.name) / "settings.sqlite3", self.cfg)
        self.addCleanup(store.close)
        self.status.settings = store
        page = _page(self.status, "settings")
        self.assertIn('id="global-form"', page)
        self.assertIn('id="glist"', page)
        self.assertIn('id="group-form"', page)
        self.assertIn("loadAll()", page)
        self.assertIn("保存全局", page)
        self.assertIn("继承", page)

    def test_insights_new_panels_and_group_filter(self):
        from meowbot.analytics import MetricsStore
        from meowbot.memory import GroupMemoryStore

        metrics = MetricsStore(Path(self.tmp.name) / "analytics.sqlite3")
        store = GroupMemoryStore(Path(self.tmp.name) / "memory.sqlite3")
        self.addCleanup(metrics.close)
        self.addCleanup(store.close)
        self.status.metrics = metrics
        self.status.memory = store
        metrics.record_eval(
            group="g1", user="u1", question="g1群友的奇怪失败问题", answer="",
            meta={"status": "fallback"},
        )
        metrics.record_eval(
            group="g2", user="u2", question="g2群友的正常问题",
            answer="按文档安装应用即可。",
            meta={"status": "agent", "faq_guard": "passed"},
        )
        store.add_memory("g2", "g2专属注入测试记忆内容", kind="fact", pinned=True)
        page = _page(self.status, "insights", {"group": "g2", "days": "30"})
        for text in (
            "规则自检通过率", "语义复核", "FAQ 草稿审核", "注入预览",
            "跨群共享知识", "补发队列（Outbox）", "任务中心", "操作审计",
            "openDraft(", "openEval(", "openMemoryAdd(", "memoryPreview(",
            "g2专属注入测试记忆内容", "近 30 天",
        ):
            self.assertIn(text, page)
        self.assertNotIn("g1群友的奇怪失败问题", page)

    def test_html_is_escaped(self):
        self.status.interactions.record(
            group="g1", user="u9", question="<script>alert(1)</script>", status="llm",
            answer="<b>x</b>",
        )
        page = _page(self.status, "qa", {"q": "alert"})
        self.assertNotIn("<script>alert(1)</script>", page)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", page)


if __name__ == "__main__":
    unittest.main()
