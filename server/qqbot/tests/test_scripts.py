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

    def test_marker_script_markers_skip_prose(self):
        text = (
            "只适用于 Windows。\n"
            "脚本文件名：uninstall-meow.ps1\n"
            "<<<SCRIPT\n"
            "$ErrorActionPreference = 'Stop'\n"
            "1. 找卸载项并执行\n"
            "Get-Process -Name meow-player -ErrorAction SilentlyContinue\n"
            "Write-Host 'Done'\n"
            "SCRIPT>>>\n"
            "右键管理员运行即可。\n"
            "\n参考：\n1. 升级\nhttps://upchr.github.io/meow/guide/upgrade.html"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertEqual(doc["filename"], "uninstall-meow.ps1")
        self.assertNotIn("找卸载项", doc["code"])
        self.assertNotIn("右键管理员", doc["code"])
        self.assertTrue(doc["code"].rstrip().endswith("Done'"))
        self.assertNotIn("右键管理员", doc["summary"])

    def test_marker_without_end_markers_cleans_prose(self):
        text = (
            "先备份。\n"
            "脚本文件名：a.ps1\n"
            "1. 查找卸载项\n"
            "$p = Join-Path $env:APPDATA 'com.meow.player'\n"
            "Remove-Item -Recurse -Force $p\n"
            "\n右键管理员运行即可。"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertTrue(doc["code"].startswith("$p ="))
        self.assertNotIn("右键管理员", doc["code"])

    def test_marked_block_keeps_blank_lines_and_plain_commands(self):
        text = (
            "说明。\n脚本文件名：a.ps1\n<<<SCRIPT\n"
            "猫窝 Windows 卸载\n\n"
            "$ErrorActionPreference = 'Stop'\n\n"
            "msiexec /x {123}\n"
            "Write-Host 'done'\n"
            "SCRIPT>>>\n"
        )
        doc = extract_script(text)
        self.assertIsNotNone(doc)
        self.assertNotIn("猫窝 Windows 卸载", doc["code"])
        self.assertIn("msiexec /x {123}", doc["code"])
        self.assertIn("Write-Host 'done'", doc["code"])

    def test_normal_answer_returns_none(self):
        self.assertIsNone(extract_script("卸载本身不会删数据，要清干净得手动删目录。"))

    def test_too_short_script_returns_none(self):
        self.assertIsNone(extract_script("脚本文件名：a.ps1\n$x = 1"))


if __name__ == "__main__":
    unittest.main()