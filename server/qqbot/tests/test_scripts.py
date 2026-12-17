from __future__ import annotations

import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.scripts import extract_script  # noqa: E402


class ExtractScriptTest(unittest.TestCase):
    def test_marker_with_ps1(self):
        text = (
            "适用于 Windows，会结束进程并删除数据目录，先备份。\n"
            "脚本文件名：uninstall-meow.ps1\n"
            "$ErrorActionPreference = \"Stop\"\n"
            "$data = Join-Path $env:APPDATA \"com.meow.player\"\n"
            "Remove-Item -Recurse -Force $data\n"
            "\n参考：\n1. 升级与迁移\nhttps://upchr.github.io/meow/guide/upgrade.html"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertEqual(doc["filename"], "uninstall-meow.ps1")
        self.assertIn("ErrorActionPreference", doc["code"])
        self.assertNotIn("参考：", doc["code"])
        self.assertIn("先备份", doc["summary"])

    def test_fenced_bat(self):
        text = (
            "保存为清理脚本：\n```bat\n@echo off\nrmdir /s /q \"%APPDATA%\\com.meow.player\"\n```"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertTrue(doc["filename"].endswith(".bat"))
        self.assertIn("@echo off", doc["code"])

    def test_heuristic_without_marker(self):
        text = (
            "下面这版只清 Windows 数据目录：\n"
            "$p = \"$env:APPDATA\\com.meow.player\"\n"
            "if (Test-Path $p) { Remove-Item $p -Recurse -Force }\n"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertTrue(doc["filename"].endswith(".ps1"))
        self.assertIn("Remove-Item", doc["code"])

    def test_normal_answer_returns_none(self):
        self.assertIsNone(extract_script("卸载本身不会删数据，要清干净得手动删目录。"))

    def test_too_short_script_returns_none(self):
        self.assertIsNone(extract_script("脚本文件名：a.ps1\n$x = 1"))


if __name__ == "__main__":
    unittest.main()