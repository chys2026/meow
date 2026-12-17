from __future__ import annotations

import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import render  # noqa: E402

FONT = next((p for p in render.FONT_CANDIDATES if Path(p).exists()), "")
MONO = next((p for p in render.MONO_CANDIDATES if Path(p).exists()), "")


class WantImageTest(unittest.TestCase):
    def test_modes(self):
        self.assertTrue(render.want_image("短", "always", 350))
        self.assertFalse(render.want_image("长" * 1000, "off", 350))
        self.assertFalse(render.want_image("短", "auto", 350))
        self.assertTrue(render.want_image("长" * 400, "auto", 350))

    def test_auto_floor(self):
        # min_chars 配得再小也不低于 80，避免每条一句话都渲图
        self.assertFalse(render.want_image("长" * 50, "auto", 1))
        self.assertTrue(render.want_image("长" * 90, "auto", 1))


class ParseTest(unittest.TestCase):
    def test_order_and_kinds(self):
        text = (
            "先看日志：\n"
            "docker logs app --tail 10\n"
            "然后重启：\n"
            "1. 第一步\n"
            "2. 第二步\n"
            "补充说明\n"
            "\n"
            "另一段\n"
            "参考：\n"
            "1. 文档\n"
            "https://a.test/x"
        )
        items = render.parse(text)
        kinds = [i.kind for i in items]
        # 冒号结尾的引导句按小标题渲染（加粗 + 段间距）
        self.assertEqual(kinds[:3], ["heading", "code", "heading"])
        self.assertIn("step", kinds)
        self.assertIn("refs", kinds)
        # 空行后的“另一段”不能并进上一条步骤
        refs = next(i for i in items if i.kind == "refs")
        self.assertEqual(refs.lines[0], "1. 文档")
        step2 = next(i for i in items if i.kind == "step" and i.number == "2")
        self.assertNotIn("另一段", step2.text)

    def test_blank_line_breaks_step(self):
        items = render.parse("1. 第一步\n\n新段落\n")
        self.assertEqual([i.kind for i in items], ["step", "gap", "p"])

    def test_url_split_and_spacing_blocks(self):
        items = render.parse("各端安装步骤：\nhttps://a.test/guide/install.html\n\n下载页：\nhttps://a.test/dl")
        self.assertEqual([i.kind for i in items], ["heading", "url", "gap", "heading", "url"])

    def test_label_and_url_on_same_line(self):
        # 模型真实回复常见写法：“安装步骤 https://...” / 句尾带链接
        items = render.parse(
            "安装步骤 https://a.test/install.html\n"
            "下载页 https://a.test/dl.html\n"
            "装好后导入源：设置 → 搜索与源，没现成源可先填 https://a.test/vod"
        )
        self.assertEqual(
            [i.kind for i in items],
            ["heading", "url", "heading", "url", "p", "url"],
        )
        self.assertEqual(items[0].text, "安装步骤")
        self.assertEqual(items[5].text, "https://a.test/vod")

    def test_break_token_prefers_url_boundaries(self):
        font = render.ImageFont.truetype(FONT, 24) if FONT else None
        if font is None:
            self.skipTest("无字体")
        pieces = render._break_token(
            "https://raw.githubusercontent.com/upchr/meow-sources-hub/main/docs/vod-raw",
            420, font,
        )
        self.assertGreater(len(pieces), 1)
        self.assertTrue(all(len(p) > 1 for p in pieces))


@unittest.skipUnless(FONT and MONO, "本机没有可用的中文字体")
class RenderTest(unittest.TestCase):
    def _render(self, text: str) -> bytes:
        return render.render_png(text, font_path=FONT, mono_path=MONO, icon_path="")

    def test_png_shape(self):
        png = self._render("1. 第一步\n2. 第二步\n参考：\n1. 文档\nhttps://a.test/x")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertGreater(len(png), 10_000)
        self.assertLess(len(png), 3_000_000)

    def test_height_grows_and_caps(self):
        small = self._render("一句话")
        big = self._render("\n".join(f"{i}. 第 {i} 步的说明文字" for i in range(1, 40)))
        # 解析 PNG 头部拿宽高（IHDR: 8 字节签名 + 4 长度 + 4 类型 + 宽 + 高）
        import struct

        def size(data):
            return struct.unpack(">II", data[16:24])

        self.assertEqual(size(small)[0], render.W)
        self.assertGreater(size(big)[1], size(small)[1])
        self.assertLessEqual(size(big)[1], render.MAX_H)

    def test_chinese_url_and_code_use_cjk_font(self):
        # 等宽字体缺中文；带中文的 URL/代码块曾渲染成方框。
        png = self._render("参考地址：\nhttps://xn--z7x900a.net/多仓\n```\n脚本路径：D:/猫窝/源\n```")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))

    def test_common_emoji_mapped_to_supported_text(self):
        font = render._f(FONT, 31)
        safe = render._font_safe_text(
            render._plain_emoji("✅ 安装成功 ❌ 失败 ⚠️ 注意 👍 好用"), font
        )
        self.assertIn("√", safe)
        self.assertIn("×", safe)
        self.assertIn("注意", safe)
        self.assertIn("赞", safe)
        self.assertNotIn("✅", safe)
        self.assertNotIn("❌", safe)
        self.assertNotIn("⚠", safe)
        self.assertNotIn("👍", safe)

    def test_emoji_fallback_text_when_no_color_font(self):
        font = render._f(FONT, 31)
        safe = render._prepare_text("✅ 安装成功 ❌ 失败 ⚠️ 注意 👍 好用", font, None)
        self.assertIn("√", safe)
        self.assertIn("×", safe)
        self.assertIn("注意", safe)
        self.assertIn("赞", safe)
        self.assertNotIn("✅", safe)

    def test_color_emoji_kept_and_drawn_when_font_available(self):
        bank = render._load_emoji_bank()
        if bank is None:
            self.skipTest("本机没有彩色 emoji 字体")
        font = render._f(FONT, 31)
        safe = render._prepare_text("确实热 ☀️ 开空调 🥵 ✅ 完成", font, bank)
        self.assertIn("☀", safe)
        self.assertIn("🥵", safe)
        self.assertIn("✅", safe)
        runs = render._runs("热 🥵 啊", font, font, font, font, emoji_bank=bank)
        self.assertTrue(any(r.emoji for r in runs))
        # 键帽 1️⃣ 不能被普通字体拆成 1 + 缺字
        self.assertFalse(render._cluster_regular_ok("1️⃣", font))
        if bank.supports("1️⃣"):
            self.assertIn("1️⃣", render._prepare_text("1️⃣", font, bank))
        else:
            self.assertEqual(render._prepare_text("1️⃣", font, bank), "1")
        png = self._render("确实热 🥵 开个空调 ☀️\n\n1. 第一步 🚀\n\n参考：\n1. 文档\nhttps://a.test/x")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))

    def test_render_without_emoji_font_still_works(self):
        from unittest import mock

        with mock.patch.object(render, "EMOJI_CANDIDATES", ()):
            png = self._render("确实热 ☀️ 开个空调 🥵 ✅ 完成\n参考：\nhttps://a.test/x")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))

    def test_unsupported_emoji_removed_before_draw(self):
        # 模型输出常见彩色 emoji（如 🥵/☀️）字体缺字会画成方框；按字体字形剔除。
        font = render._f(FONT, 31)
        raw = "确实热，这两天出门感觉人都要化了对吧 ☀️ 开个空调、备点冰饮续命 🥵\n\n另一段中文正常。"
        safe = render._font_safe_text(render._plain_emoji(raw), font)
        self.assertNotIn("☀", safe)
        self.assertNotIn("🥵", safe)
        self.assertIn("开个空调", safe)
        self.assertIn("另一段中文正常", safe)
        self.assertNotIn("  ", safe)
        png = self._render(raw + "\n参考：\nhttps://a.test/x")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))

    def test_missing_font_raises(self):
        from unittest import mock

        with mock.patch.object(render, "FONT_CANDIDATES", ()), self.assertRaises(render.RenderError):
            render.render_png("x", font_path="/nonexistent.ttf", mono_path=MONO)


class MergeTest(unittest.TestCase):
    def test_merge_vertical_width(self):
        import struct
        import tempfile

        from PIL import Image

        top = render.render_png("测试", font_path=FONT, mono_path=MONO)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "bottom.png"
            Image.new("RGB", (200, 100), (255, 255, 255)).save(path)
            data = render.merge_vertical(top, str(path))
        width, height = struct.unpack(">II", data[16:24])
        self.assertEqual(width, render.W)
        self.assertGreater(height, 100)


if __name__ == "__main__":
    unittest.main()
