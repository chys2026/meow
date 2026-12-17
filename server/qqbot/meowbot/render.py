"""把答疑文本渲染成一张 900px 宽的卡片图（Pillow）。

为什么不用 satori/Chromium：satori 是 flexbox-only，行内富文本会把一句话拆成多列；
Chromium 在 OECT 上太重。Pillow 能精确控制行内 chip、代码块和中文换行，字体用
文泉驿 MicroHei（TTC，Apache-2.0），容器里 apt 装一个包即可。

排版规则：
  · 空行断段；`1.` 开头的行是步骤；命令行成块并缩进到所属步骤下；
  · `参考：` 之后是参考区；
  · 宽度固定 900px，高度按内容算，上限 2400px（超出截断）。
"""

from __future__ import annotations

import io
import logging
import re
from dataclasses import dataclass, field
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

log = logging.getLogger("meowbot.render")

W = 900
OUTER = 34
CARD_PAD_X = 42
CARD_PAD_Y = 40
CARD_W = W - OUTER * 2
CONTENT_W = CARD_W - CARD_PAD_X * 2

BODY, LH = 31, 52
REF, LH_REF = 23, 38
CODE, LH_CODE = 23, 34
MAX_H = 2800
FOOTER_H = 68
PARA_GAP = 20
STEP_GAP = 12
HEAD_GAP = 8
URL_LH = 34

ACCENT = (0, 168, 150)
ACCENT_SOFT = (3, 218, 197)
INK = (76, 88, 110)
HEAD_INK = (44, 55, 74)
LINK_INK = (0, 124, 114)
LINK_BG = (237, 250, 248)
LINK_LINE = (191, 234, 228)
NUM = (129, 150, 205)
MUTED = (138, 147, 165)
CHIP_BG = (238, 241, 251)
CHIP_INK = (104, 118, 146)
CODE_BG = (244, 246, 251)
CODE_LINE = (230, 234, 243)
SEP = (237, 240, 246)
REPO = "github.com/upchr/meow"

CMD_RE = re.compile(r"^(docker|java|curl|pwsh|powershell|sudo|\./|adb|ffmpeg|git|uname)\b")
NO_LINE_START = "，。、；：！？）」』】…"

# 字体里没有彩色 emoji，直接画会变方框；常见表情先映射成字体支持的文字/符号，
# 其余无法识别的 emoji 在 _font_safe_text 里按实际字形剔除，避免再出缺字方框。
EMOJI_MAP = {
    "😮‍💨": "", "❤️": "♥", "❤": "♥",
    "🎉": "！", "🎊": "！", "💥": "！",
    "⭐": "★", "🌟": "★", "✨": "✦",
    "👍": "赞", "👎": "踩",
    "✅": "√", "✔": "√", "✓": "√",
    "❌": "×", "✗": "×", "✘": "×",
    "⚠️": "注意", "⚠": "注意",
    "🔥": "", "🥵": "", "😅": "", "😮": "",
    "👉": "这里", "💡": "提示", "📌": "重点", "📝": "记录", "🚀": "升级", "🤔": "考虑",
    "😎": "", "😂": "", "🙂": "", "😄": "", "😁": "", "🤩": "", "🥳": "", "😭": "", "😓": "",
    "🌐": "网络", "💻": "电脑", "📺": "电视", "🔧": "修复", "📦": "包", "🔗": "链接",
    "📱": "手机", "🔍": "搜索", "⚙️": "设置", "⚙": "设置", "📂": "目录", "📥": "下载",
    "☀️": "", "☀": "", "🍧": "", "🥶": "",
}


def _plain_emoji(text: str) -> str:
    for emoji, repl in EMOJI_MAP.items():
        text = text.replace(emoji, repl)
    return text


def _is_emoji_modifier(ch: str) -> bool:
    cp = ord(ch)
    return (
        cp in (0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0xFE0E, 0xFE0F, 0x20E3)
        or 0x1F3FB <= cp <= 0x1F3FF
        or 0xE0020 <= cp <= 0xE007F
    )


def _font_safe_text(text: str, font: ImageFont.FreeTypeFont) -> str:
    """按实际字体字形剔除缺字（彩色 emoji/特殊符号），避免渲染成方框。

    不依赖固定 emoji 列表：Pillow 对字体里不存在的字符会返回与 U+10FFFF
    相同的 .notdef 字模，逐个字符比对即可判断；中文、英文和字体支持的符号原样保留。
    """
    if not text or text.isascii():
        return text
    try:
        missing = bytes(font.getmask("\U0010FFFF"))
    except Exception:
        return text
    if not missing:
        return text
    out: list[str] = []
    dropped = False
    for ch in text:
        if ch in "\n\r\t":
            out.append(ch)
            dropped = False
            continue
        if ch in " \u00a0":
            if not (out and out[-1] == " "):
                out.append(ch)
            continue
        if _is_emoji_modifier(ch):
            dropped = True
            continue
        try:
            mask = bytes(font.getmask(ch))
        except Exception:
            mask = b""
        if not mask or mask == missing:
            dropped = True
            continue
        out.append(ch)
        dropped = False
    return "".join(out)

FONT_CANDIDATES = (
    "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
    "C:/Windows/Fonts/msyhl.ttc",
    "C:/Windows/Fonts/msyh.ttc",
)
MONO_CANDIDATES = (
    "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
    "C:/Windows/Fonts/consola.ttf",
)


class RenderError(RuntimeError):
    pass


@dataclass
class Run:
    text: str
    font: ImageFont.FreeTypeFont
    color: tuple
    chip: bool = False


@dataclass
class Item:
    kind: str
    text: str = ""
    number: str = ""
    lines: list[str] = field(default_factory=list)


@dataclass
class Block:
    kind: str
    lines: list[list[tuple[Run, str]]] = field(default_factory=list)
    number: str = ""
    height: int = 0
    indent: int = 0


def want_image(text: str, mode: str, min_chars: int) -> bool:
    """auto：长回答才转图；短回答保持文本（可复制、可搜索）。"""
    mode = (mode or "auto").lower()
    if mode == "always":
        return True
    if mode == "off":
        return False
    return len((text or "").strip()) >= max(80, int(min_chars))


def _pick(candidates, override: str = "") -> str:
    if override and Path(override).exists():
        return override
    for path in candidates:
        if Path(path).exists():
            return path
    raise RenderError(f"找不到字体：{override or candidates}")


def _f(path: str, size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(path, size)


def _bold(draw, xy, text, font, fill) -> None:
    # MicroHei 只有一个字重，用 1px 双描边补出品牌字的粗度
    draw.text(xy, text, font=font, fill=fill)
    draw.text((xy[0] + 1, xy[1]), text, font=font, fill=fill)


URL_RE = re.compile(r"https?://[^\s，。；）)]+")


def _runs(text, base, mono, chip_font, chip_cjk):
    out = []
    for i, part in enumerate(re.split(r"`([^`]+)`", text)):
        if not part:
            continue
        if i % 2 == 1:
            font = chip_font if all(ord(c) < 128 for c in part) else chip_cjk
            out.append(Run(part, font, CHIP_INK, chip=True))
        else:
            # 行内链接用主题色标出来，避免和正文混在一起
            pos = 0
            for m in URL_RE.finditer(part):
                if m.start() > pos:
                    out.append(Run(part[pos : m.start()], base, INK))
                out.append(Run(m.group(0), base, LINK_INK))
                pos = m.end()
            if pos < len(part):
                out.append(Run(part[pos:], base, INK))
    return out


def _tokens(run: Run):
    if run.chip:
        return [run.text]
    out, buf = [], ""
    for ch in run.text:
        if "\u4e00" <= ch <= "\u9fff" or ch in NO_LINE_START:
            if buf:
                out.append(buf)
                buf = ""
            out.append(ch)
        elif ch == " ":
            if buf:
                out.append(buf)
                buf = ""
            out.append(" ")
        else:
            buf += ch
    if buf:
        out.append(buf)
    return out


def _break_token(tok: str, max_w: float, font) -> list[str]:
    """把超宽 token 拆行：URL 优先在 / ? & - _ = 之后断，避免把 html 拆成两半。"""
    if len(tok) <= 1:
        return [tok]
    units: list[str] = []
    if "://" in tok or "/" in tok:
        curr = ""
        for ch in tok:
            curr += ch
            if ch in "/?&-_=":
                units.append(curr)
                curr = ""
        if curr:
            units.append(curr)
    else:
        units = list(tok)
    out: list[str] = []
    buf = ""
    for unit in units:
        if buf and font.getlength(buf + unit) > max_w:
            out.append(buf)
            buf = unit
        elif not buf and len(unit) > 1 and font.getlength(unit) > max_w:
            # 单个路径段仍然太长：退回逐字符切
            piece = ""
            for ch in unit:
                if piece and font.getlength(piece + ch) > max_w:
                    out.append(piece)
                    piece = ch
                else:
                    piece += ch
            buf = piece
        else:
            buf += unit
    if buf:
        out.append(buf)
    return out or [tok]


def _needs_cjk(text: str) -> bool:
    """等宽字体不含中文；URL/代码里出现非 ASCII 字符时必须回退到中文字体。"""
    return any(ord(c) > 127 for c in (text or ""))


def _code_runs(text: str, mono_font, cjk_font) -> list[Run]:
    """代码块按 ASCII / 非 ASCII 切 run：英文保持等宽，中文用中文字体避免方框。"""
    if not _needs_cjk(text):
        return [Run(text, mono_font, (55, 65, 81))]
    runs: list[Run] = []
    buf = ""
    ascii_part = None
    for ch in text:
        is_ascii = ord(ch) <= 127
        if ascii_part is None or ascii_part == is_ascii:
            buf += ch
            ascii_part = is_ascii
        else:
            runs.append(Run(buf, mono_font if ascii_part else cjk_font, (55, 65, 81)))
            buf, ascii_part = ch, is_ascii
    if buf:
        runs.append(Run(buf, mono_font if ascii_part else cjk_font, (55, 65, 81)))
    return runs


def _wrap_url_lines(url: str, max_w: float, fonts: dict) -> tuple[object, list[str]]:
    """给单独一行的 URL 选尽量大的字号，尽量保持完整一行可读。"""
    for size in (24, 23, 22, 21, 20, 19):
        font = fonts[size]
        if font.getlength(url) <= max_w:
            return font, [url]
    font = fonts[19]
    return font, _break_token(url, max_w, font)


def _wrap(runs, max_w):
    lines, cur, cur_w = [], [], 0.0
    for run in runs:
        for tok in _tokens(run):
            tw = run.font.getlength(tok) + (12 if run.chip else 0)
            if tw > max_w and not run.chip:
                if cur:
                    lines.append((cur, cur_w))
                    cur, cur_w = [], 0.0
                pieces = _break_token(tok, max_w, run.font)
                if len(pieces) == 1:
                    lines.append(([(run, pieces[0])], run.font.getlength(pieces[0])))
                else:
                    for piece in pieces[:-1]:
                        lines.append(([(run, piece)], run.font.getlength(piece)))
                    cur = [(run, pieces[-1])]
                    cur_w = run.font.getlength(pieces[-1])
                continue
            if cur and cur_w + tw > max_w:
                if tok in NO_LINE_START:
                    cur.append((run, tok))
                    cur_w += tw
                    continue
                lines.append((cur, cur_w))
                cur, cur_w = [], 0.0
            if not cur and tok == " ":
                continue
            cur.append((run, tok))
            cur_w += tw
    if cur:
        lines.append((cur, cur_w))
    # 末行只剩 1-2 个字时从上一行挪 token，避免“试。”这种孤字
    if len(lines) >= 2:
        last_runs, last_w = lines[-1]
        chars = sum(len(t.strip()) for _, t in last_runs)
        prev_runs, prev_w = lines[-2]
        while chars <= 2 and len(prev_runs) > 4:
            run, tok = prev_runs.pop()
            if not tok.strip():
                continue
            last_runs.insert(0, (run, tok))
            chars += len(tok.strip())
            prev_w -= run.font.getlength(tok)
            last_w += run.font.getlength(tok)
            if last_w > max_w + 30:
                break
        lines[-2] = (prev_runs, prev_w)
        lines[-1] = (last_runs, last_w)
    return lines


URL_ONLY_RE = re.compile(r"^https?://\S+$")
TRAIL_URL_RE = re.compile(r"^(.+?)\s*(https?://\S+)$")
MD_LINK_RE = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
HEADING_MD_RE = re.compile(r"^#{1,6}\s+(.+?)\s*#*$")
BULLET_RE = re.compile(r"^[-•·]\s+(.+)$")
MD_BOLD_RE = re.compile(r"(\*\*|__)(.+?)\1")


def _clean_inline_md(text: str) -> str:
    text = MD_BOLD_RE.sub(lambda m: m.group(2), text)
    text = text.replace("**", "")
    text = MD_LINK_RE.sub(lambda m: f"{m.group(1)}：{m.group(2)}", text)
    return text.strip()


def parse(raw: str) -> list[Item]:
    lines = (raw or "").replace("\r", "").split("\n")
    items: list[Item] = []
    code_buf: list[str] = []
    refs: Item | None = None
    step: Item | None = None
    in_fence = False

    def flush_code():
        nonlocal code_buf
        if code_buf:
            items.append(Item("code", lines=code_buf))
            code_buf = []

    for raw_line in lines:
        t = raw_line.strip()
        if t.startswith("```"):
            flush_code()
            in_fence = not in_fence
            step = None
            continue
        if in_fence:
            if t:
                code_buf.append(raw_line.rstrip()[:500])
            continue
        if not t:
            flush_code()
            step = None
            # 保留空行形成的段落呼吸感；开头、结尾和参考区不额外插空
            if refs is None and items and items[-1].kind != "gap":
                items.append(Item("gap"))
            continue
        if refs is not None:
            refs.lines.append(_clean_inline_md(t))
            continue
        if t.startswith("参考："):
            flush_code()
            refs = Item("refs")
            items.append(refs)
            step = None
            continue
        hm = HEADING_MD_RE.match(t)
        if hm:
            flush_code()
            step = None
            items.append(Item("heading", text=_clean_inline_md(hm.group(1))))
            continue
        m = re.match(r"^(\d+)[.、)）]\s+(.*)$", t)
        if m:
            flush_code()
            step = Item("step", text=_clean_inline_md(m.group(2)), number=m.group(1))
            items.append(step)
            continue
        bm = BULLET_RE.match(t)
        if bm:
            flush_code()
            step = Item("step", text=_clean_inline_md(bm.group(1)), number="•")
            items.append(step)
            continue
        t = _clean_inline_md(t)
        if URL_ONLY_RE.match(t):
            flush_code()
            step = None
            items.append(Item("url", text=t))
            continue
        m = TRAIL_URL_RE.match(t)
        if m:
            prefix = m.group(1).strip()
            if prefix:
                flush_code()
                if step is None:
                    # 模型可能写“安装步骤 https://...”而不是“安装步骤：\n...”
                    kind = (
                        "heading"
                        if len(prefix) <= 14 and not re.search(r"[，。；！？]", prefix)
                        else "p"
                    )
                    items.append(Item(kind, text=prefix))
                    items.append(Item("url", text=m.group(2)))
                    continue
                # 步骤行尾带链接：把链接从步骤文本拆出来，避免步骤里折行
                step.text = prefix
                items.append(Item("url", text=m.group(2)))
                step = None
                continue
        if CMD_RE.match(t) or "&&" in t:
            code_buf.append(t)
            step = None
            continue
        flush_code()
        if step is not None and items and items[-1] is step:
            step.text += " " + t
        else:
            step = None
            kind = "heading" if (t.endswith(("：", ":")) and len(t) <= 40) else "p"
            items.append(Item(kind, text=t))
    flush_code()
    # 去掉尾部空行产生的 gap
    while items and items[-1].kind == "gap":
        items.pop()
    # 没有冒号的小标题：短句且后面紧跟步骤/链接/代码块，提升为 heading
    for i, item in enumerate(items):
        if item.kind != "p":
            continue
        text = item.text.strip()
        if not (2 <= len(text) <= 18) or re.search(r"[，。；！？]", text):
            continue
        j = i + 1
        while j < len(items) and items[j].kind == "gap":
            j += 1
        if j < len(items) and items[j].kind in ("step", "url", "code"):
            item.kind = "heading"
    return items


def _build(items, fonts, url_fonts, url_cjk_fonts=None) -> list[Block]:
    reg, mono, chip_font, chip_cjk, ref_reg, ref_mono, code_font, heading_font = fonts[:8]
    code_cjk_font = fonts[8] if len(fonts) > 8 else reg
    blocks: list[Block] = []
    prev_kind = ""
    for idx, item in enumerate(items):
        next_kind = items[idx + 1].kind if idx + 1 < len(items) else ""
        if item.kind == "gap":
            if blocks and blocks[-1].kind != "gap":
                blocks.append(Block("gap", height=PARA_GAP))
        elif item.kind == "heading":
            if blocks and blocks[-1].kind not in ("gap", "sep"):
                blocks.append(Block("gap", height=HEAD_GAP))
            for line, _ in _wrap(
                _runs(item.text, heading_font, mono, chip_font, chip_cjk), CONTENT_W
            ):
                blocks.append(Block("heading", [line], height=56))
        elif item.kind == "url":
            if blocks and blocks[-1].kind not in ("gap", "heading", "url"):
                blocks.append(Block("gap", height=4))
            chosen_url_fonts = (
                url_cjk_fonts
                if url_cjk_fonts and _needs_cjk(item.text)
                else url_fonts
            )
            url_font, url_lines = _wrap_url_lines(item.text, CONTENT_W - 28, chosen_url_fonts)
            blocks.append(
                Block(
                    "url",
                    [[(Run(ln, url_font, LINK_INK), ln)] for ln in url_lines],
                    height=len(url_lines) * URL_LH + 22,
                )
            )
            if next_kind not in ("url", "gap", ""):
                blocks.append(Block("gap", height=12))
        elif item.kind == "p":
            for line, _ in _wrap(_runs(item.text, reg, mono, chip_font, chip_cjk), CONTENT_W):
                blocks.append(Block("p", [line], height=LH))
        elif item.kind == "step":
            indent = 32 if item.number == "•" else 44
            for i, (line, _) in enumerate(
                _wrap(_runs(item.text, reg, mono, chip_font, chip_cjk), CONTENT_W - indent)
            ):
                blocks.append(Block("step", [line], item.number if i == 0 else "", LH, indent=indent))
            if next_kind == "step":
                gap = STEP_GAP
            elif next_kind in ("gap", ""):
                gap = 0
            else:
                gap = PARA_GAP
            if gap:
                blocks.append(Block("gap", height=gap))
        elif item.kind == "code":
            indent = 44 if prev_kind == "step" else 0
            inner = CONTENT_W - indent - 40
            wrapped = []
            for raw in item.lines:
                wrapped.extend(_wrap(_code_runs(raw, code_font, code_cjk_font), inner))
            blocks.append(
                Block("code", [l for l, _ in wrapped], height=len(wrapped) * LH_CODE + 36, indent=indent)
            )
            if next_kind not in ("code", "gap", ""):
                blocks.append(Block("gap", height=10))
        elif item.kind == "refs":
            if blocks and blocks[-1].kind != "gap":
                blocks.append(Block("gap", height=6))
            blocks.append(Block("sep", height=27))
            blocks.append(Block("refhead", height=LH_REF))
            for raw in item.lines:
                runs = _runs(raw.replace("`", ""), ref_reg, ref_mono, ref_mono, ref_reg)
                for run in runs:
                    run.color = (122, 132, 152)
                for line, _ in _wrap(runs, CONTENT_W):
                    blocks.append(Block("ref", [line], height=LH_REF))
        prev_kind = item.kind
    return blocks


def _background(total_h: int) -> Image.Image:
    """朦胧底版：低饱和三段渐变 + 两个大范围光晕（重模糊）。"""
    stops = [(249, 250, 255), (240, 243, 255), (247, 242, 255)]
    img = Image.new("RGB", (W, total_h))
    draw = ImageDraw.Draw(img)
    for y in range(total_h):
        t = y / max(1, total_h - 1) * (len(stops) - 1)
        i = min(len(stops) - 2, int(t))
        f = t - i
        a, b = stops[i], stops[i + 1]
        draw.line([(0, y), (W, y)], fill=tuple(int(a[j] + (b[j] - a[j]) * f) for j in range(3)))

    glow = Image.new("RGBA", (W, total_h), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse([-300, -260, 560, 520], fill=(*ACCENT_SOFT, 32))
    gd.ellipse([W - 560, total_h - 620, W + 260, total_h + 200], fill=(98, 0, 238, 28))
    glow = glow.filter(ImageFilter.GaussianBlur(150))
    img = Image.alpha_composite(img.convert("RGBA"), glow).convert("RGB")

    spark = Image.new("RGBA", (W, total_h), (0, 0, 0, 0))
    sd = ImageDraw.Draw(spark)
    import random

    rnd = random.Random(7)
    for _ in range(10):
        x = rnd.randint(0, W)
        y = rnd.randint(0, total_h)
        r = rnd.choice([1, 2])
        sd.ellipse([x, y, x + r, y + r], fill=(255, 255, 255, rnd.randint(30, 60)))
    spark = spark.filter(ImageFilter.GaussianBlur(2.2))
    return Image.alpha_composite(img.convert("RGBA"), spark).convert("RGB")


def render_png(
    text: str,
    *,
    font_path: str = "",
    mono_path: str = "",
    icon_path: str = "",
    footer_note: str | None = None,
) -> bytes:
    """把文本渲染成 PNG 字节；字体/图标缺失时抛 RenderError，由调用方回退文本。

    首行以 `# ` 开头时按标题渲染（欢迎卡片用）；footer_note=None 用默认评价提示，
    传空字符串则不画第二行。
    """
    reg_path = _pick(FONT_CANDIDATES, font_path)
    mono_path = _pick(MONO_CANDIDATES, mono_path)

    body = _plain_emoji(text or "").strip()
    reg = _f(reg_path, BODY)
    body = _font_safe_text(body, reg)
    title = ""
    if body.startswith("# "):
        first, _, rest = body.partition("\n")
        title = first[2:].strip()
        body = rest.strip()

    mono = _f(mono_path, BODY)
    heading_font = _f(reg_path, 33)
    chip_font, chip_cjk = _f(mono_path, 26), _f(reg_path, 27)
    ref_reg, ref_mono = _f(reg_path, REF), _f(mono_path, REF)
    code_font = _f(mono_path, CODE)
    code_cjk_font = _f(reg_path, CODE)
    url_fonts = {size: _f(mono_path, size) for size in (24, 23, 22, 21, 20, 19)}
    url_cjk_fonts = {size: _f(reg_path, size) for size in (24, 23, 22, 21, 20, 19)}
    blocks = _build(
        parse(body),
        (
            reg, mono, chip_font, chip_cjk, ref_reg, ref_mono,
            code_font, heading_font, code_cjk_font,
        ),
        url_fonts,
        url_cjk_fonts,
    )

    header_h = 46
    title_h = 64 if title else 0
    card_h = CARD_PAD_Y * 2 + title_h + sum(b.height for b in blocks)
    budget = MAX_H - (OUTER * 2 + header_h + 22 + FOOTER_H + title_h)
    if card_h > budget:
        # 截断：保留能放下的块，末尾补一行提示
        kept, used = [], CARD_PAD_Y * 2 + title_h
        for block in blocks:
            if used + block.height + LH > budget:
                break
            kept.append(block)
            used += block.height
        kept.append(
            Block(
                "p",
                [[(Run("…（内容较长，完整说明见文档站）", reg, MUTED), "…（内容较长，完整说明见文档站）")]],
                height=LH,
            )
        )
        blocks = kept
        card_h = min(budget, used + LH)
    total_h = OUTER * 2 + header_h + 22 + card_h + FOOTER_H

    img = _background(total_h)
    draw = ImageDraw.Draw(img)

    card_x, card_y = OUTER, OUTER + header_h + 22
    shadow = Image.new("RGBA", (W, total_h), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle(
        [card_x + 4, card_y + 8, card_x + CARD_W - 4, card_y + card_h - 4],
        radius=26, fill=(45, 58, 112, 26),
    )
    img = Image.alpha_composite(img.convert("RGBA"), shadow.filter(ImageFilter.GaussianBlur(24))).convert("RGB")
    draw = ImageDraw.Draw(img)
    draw.rounded_rectangle([card_x, card_y, card_x + CARD_W, card_y + card_h], radius=26, fill=(255, 255, 255))

    if icon_path and Path(icon_path).exists():
        icon = Image.open(icon_path).convert("RGBA").resize((46, 46), Image.LANCZOS)
        img.paste(icon, (OUTER + 6, OUTER + 6), icon)
    brand_font = _f(reg_path, 26)
    _bold(draw, (OUTER + 6 + 46 + 12, OUTER + 16), "猫窝 · MeowTV", brand_font, INK)
    bot_label = "MeowBot · AI"
    _bold(draw, (W - OUTER - 8 - brand_font.getlength(bot_label), OUTER + 16), bot_label, brand_font, ACCENT)

    y = card_y + CARD_PAD_Y
    x0 = card_x + CARD_PAD_X
    if title:
        title_font = _f(reg_path, 38)
        _bold(draw, (x0, y + 6), title, title_font, INK)
        y += title_h
    for block in blocks:
        if block.kind == "gap":
            y += block.height
            continue
        if block.kind == "sep":
            draw.line([(x0, y + 10), (x0 + CONTENT_W, y + 10)], fill=SEP, width=1)
            y += block.height
            continue
        if block.kind == "refhead":
            draw.text((x0, y), "参考", font=ref_reg, fill=MUTED)
            y += block.height
            continue
        if block.kind == "code":
            cx = x0 + block.indent
            cw = CONTENT_W - block.indent
            draw.rounded_rectangle(
                [cx, y, cx + cw, y + block.height], radius=14, fill=CODE_BG, outline=CODE_LINE, width=1
            )
            ty = y + 18
            for line in block.lines:
                tx = cx + 20
                for run, tok in line:
                    draw.text((tx, ty + (LH_CODE - CODE) // 2), tok, font=run.font, fill=run.color)
                    tx += run.font.getlength(tok)
                ty += LH_CODE
            y += block.height
            continue
        if block.kind == "heading":
            line = block.lines[0]
            tx = x0
            base_y = y + 32
            for run, tok in line:
                tw = run.font.getlength(tok)
                draw.text((tx, base_y), tok, font=run.font, fill=HEAD_INK, anchor="ls")
                draw.text((tx + 1, base_y), tok, font=run.font, fill=HEAD_INK, anchor="ls")
                tx += tw + (12 if run.chip else 0)
            y += block.height
            continue
        if block.kind == "url":
            draw.rounded_rectangle(
                [x0, y, x0 + CONTENT_W, y + block.height],
                radius=12, fill=LINK_BG, outline=LINK_LINE, width=1,
            )
            ty = y + 36
            for line in block.lines:
                tx = x0 + 14
                for run, tok in line:
                    draw.text((tx, ty), tok, font=run.font, fill=run.color, anchor="ls")
                    tx += run.font.getlength(tok)
                ty += URL_LH
            y += block.height
            continue

        line = block.lines[0]
        step_indent = block.indent or (32 if block.number == "•" else 44)
        if block.kind == "step" and block.number:
            num_text = block.number if block.number == "•" else f"{block.number}."
            draw.text((x0, y + int(BODY * 0.95)), num_text, font=reg, fill=NUM, anchor="ls")
            draw.text((x0 + 1, y + int(BODY * 0.95)), num_text, font=reg, fill=NUM, anchor="ls")
        tx = x0 + (step_indent if block.kind == "step" else 0)
        base_y = y + int(BODY * 0.95)
        for run, tok in line:
            tw = run.font.getlength(tok)
            if run.chip:
                draw.rounded_rectangle([tx - 6, base_y - BODY, tx + tw + 6, base_y + 8], radius=8, fill=CHIP_BG)
            draw.text((tx, base_y), tok, font=run.font, fill=run.color, anchor="ls")
            tx += tw + (12 if run.chip else 0)
        y += block.height

    footer_font = _f(reg_path, 20)
    hint_font = _f(reg_path, 18)
    fy = card_y + card_h + 12
    draw.text(
        ((W - footer_font.getlength(REPO)) / 2, fy),
        REPO, font=footer_font, fill=(148, 156, 173),
    )
    hint = "引用本条回复发「赞」或「踩」可评价" if footer_note is None else footer_note
    if hint:
        draw.text(
            ((W - hint_font.getlength(hint)) / 2, fy + 24),
            hint, font=hint_font, fill=(170, 177, 192),
        )

    buf = io.BytesIO()
    img.save(buf, format="PNG", optimize=True)
    return buf.getvalue()


def merge_vertical(top_png: bytes, bottom_path: str, *, gap: int = 16) -> bytes:
    """把欢迎卡片和公告图拼成一张等宽竖图（手机端友好）。

    底部图按顶部宽度等比缩放；间隔取顶部图底部颜色，避免白边突兀。
    PNG 超过 3.8MB 时转 JPEG（QQ 上传上限 4MB）。
    """
    top = Image.open(io.BytesIO(top_png)).convert("RGB")
    bottom = Image.open(bottom_path).convert("RGB")
    width = top.width
    if bottom.width != width:
        bottom = bottom.resize(
            (width, round(bottom.height * width / bottom.width)), Image.LANCZOS
        )
    bg = top.getpixel((width // 2, max(0, top.height - 2)))
    canvas = Image.new("RGB", (width, top.height + gap + bottom.height), bg)
    canvas.paste(top, (0, 0))
    canvas.paste(bottom, (0, top.height + gap))
    buf = io.BytesIO()
    canvas.save(buf, format="PNG", optimize=True)
    data = buf.getvalue()
    if len(data) > 3_800_000:
        buf = io.BytesIO()
        canvas.save(buf, format="JPEG", quality=88, optimize=True)
        data = buf.getvalue()
    return data
