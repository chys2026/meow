from __future__ import annotations

import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.app import _is_generic, _refs_text  # noqa: E402


class GenericTest(unittest.TestCase):
    def test_generic(self):
        for text in ("这是什么内容", "这个什么意思", "在吗", "你好", "赞", "踩", "？", "👍"):
            self.assertTrue(_is_generic(text), text)

    def test_not_generic(self):
        for text in ("转码失败怎么办", "片库怎么添加", "播不了"):
            self.assertFalse(_is_generic(text), text)


class RefsTextTest(unittest.TestCase):
    def test_extracts_block(self):
        answer = "步骤……\n\n参考：\n1. 快速开始\nhttps://a.test/1\n2. 常见问题\nhttps://a.test/2"
        refs = _refs_text(answer)
        self.assertIn("参考：", refs)
        self.assertIn("https://a.test/1", refs)

    def test_no_refs(self):
        self.assertEqual(_refs_text("没有参考的回答"), "")

    def test_extracts_links_when_no_ref_block(self):
        # 意图直答没有「参考：」块，正文里的文档链接也要补发成可点击文本
        answer = (
            "按你的设备选一条路装：\n"
            "各端安装步骤：https://upchr.github.io/meow/guide/quick-start.html\n"
            "下载页：https://upchr.github.io/meow/reference/downloads.html\n"
            "说明：https://upchr.github.io/meow/guide/quick-start.html"
        )
        refs = _refs_text(answer)
        self.assertIn("参考链接：", refs)
        self.assertIn("各端安装步骤：https://upchr.github.io/meow/guide/quick-start.html", refs)
        self.assertIn("下载页：https://upchr.github.io/meow/reference/downloads.html", refs)
        self.assertEqual(refs.count("quick-start.html"), 1)

    def test_link_only_body(self):
        refs = _refs_text("详情：https://upchr.github.io/meow/guide/playback.html。")
        self.assertIn("https://upchr.github.io/meow/guide/playback.html", refs)
        self.assertNotIn("。", refs)


if __name__ == "__main__":
    unittest.main()
