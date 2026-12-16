"""文本处理：中文 bigram 分词、口语同义词扩展、回复分段。

不引入 jieba：60 篇文档的规模下 bigram + 单字已经够用，少一个依赖就少一处
安装失败。同义词表只收真实群里出现过的说法，加词前先想要命中哪篇文档。
"""

from __future__ import annotations

import re

STOPWORDS = {
    "怎么", "怎么办", "什么", "如何", "为什么", "哪", "哪能", "能不能",
    "可以", "是否", "这个", "那个", "的", "了", "吗", "呢", "啊", "吧",
    "怎", "么", "我", "你", "他", "它", "们", "在", "是", "有", "和", "与", "或",
    "一个", "一些", "请", "帮", "问", "下", "上", "到", "给", "用",
    "现在", "然后", "还是", "就是", "一直",
}

# 含这些字的 bigram 基本是“怎么/什么/不了”这类虚词跨词产物，
# 保留会把“Docker 怎么部署”里 docker 的分数压下去（实测 top 会跑到 backup）。
STOP_CHARS = set("的了呢吗啊吧怎什")


def _is_noise(term: str) -> bool:
    if term in STOPWORDS:
        return True
    return len(term) == 2 and any(ch in STOP_CHARS for ch in term)


def term_weight(term: str) -> float:
    """单字只给 0.25 权重：保留“卡/慢”这类单字查询的召回，但别盖过实词。"""
    if len(term) == 1 and "\u4e00" <= term <= "\u9fff":
        return 0.25
    return 1.0

QUERY_SYNONYMS = {
    "播不了": "播放失败 无法播放 出问题",
    "放不出": "播放失败 无法播放",
    "看不了": "播放失败 无法播放",
    "转圈": "一直转圈 加载中 卡住 缓冲",
    "卡顿": "卡顿 慢 不流畅",
    "连不上": "连接失败 连不上 后端未连接 无法连接",
    "连不到": "连接失败 连不上",
    "没弹幕": "弹幕 没有弹幕 弹幕源",
    "没源": "站点 源包 导入 未生效",
    "白屏": "白屏 空白 页面空白",
    "闪退": "闪退 崩溃 退出",
    "导入": "源包 导入 配置",
    "端口": "端口 占用 冲突 30010 30011",
    "片库": "片库 媒体库 扫描 海报",
    "转码": "转码 直连 卡顿 硬解",
    "遥控": "遥控器 焦点 返回键 按键",
    "哪些平台": "兼容性 端支持 应用 端能力",
    "支持哪些": "兼容性 端支持",
    "安装应用": "安装 客户端 下载 快速开始",
    "在线更新": "升级 更新 更新中心",
    "离线": "离线缓存 缓存 下载到本机 离线播放 我的缓存",
    "整季": "缓存 下载整季 缓存整季",
    "源地址": "源配置历史 检查更新 刷新源地址 导入 源包",
    "不见了": "源配置历史 上一次配置 撤回 备份 恢复",
}


def tokenize(text: str, unigrams: bool = False) -> list[str]:
    """中文按 bigram（可选单字），英文/数字按词；虚词碎片在入口就滤掉。

    默认不再索引/匹配中文单字：单字命中噪声太大（例如“怎么安装应用”的“装”
    会把“伪装配置”顶上来）。只有整句切不出一个 bigram 时，调用方才传 unigrams=True。
    """
    text = text.lower()
    words = [w for w in re.findall(r"[a-z0-9]+", text) if not _is_noise(w)]
    zh = re.findall(r"[\u4e00-\u9fff]", text)
    grams = ["".join(zh[i : i + 2]) for i in range(len(zh) - 1)]
    if unigrams:
        grams += zh
    return [t for t in (words + grams) if not _is_noise(t)]


def expand_query(query: str) -> str:
    extra = [v for k, v in QUERY_SYNONYMS.items() if k in query]
    return query + " " + " ".join(extra) if extra else query


_BARE_MENTION = re.compile(r"(?<!<)@([0-9A-Fa-f]{32})(?!>)")


def normalize_mentions(text: str) -> str:
    """把裸 openid 的 @ 串改成 QQ 能识别的 mention。

    模型有时会把日志/问题里的 openid 原样抄进回答，群里就会显示成一串
    32 位数字。这里只处理 32 位十六进制，不碰普通 @昵称。
    """
    return _BARE_MENTION.sub(r"<@\1>", text or "")


def plainify(text: str) -> str:
    """QQ 群不渲染 Markdown：去掉链接语法、**、反引号、行首 #。"""
    text = normalize_mentions(text).replace("**", "").replace("`", "")
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)  # [文字](链接) -> 文字
    text = re.sub(r"(?m)^#{1,6}\s*", "", text)
    return text.strip()


def format_reply(text: str) -> str:
    """把模型挤在一起的步骤拉开：编号项/参考前补空行，压缩多余空行。"""
    text = normalize_mentions(text).replace("\r\n", "\n").strip()
    lines = text.split("\n")
    out: list[str] = []
    for line in lines:
        stripped = line.strip()
        if re.match(r"^\d+[.、]\s+", stripped) and out and out[-1].strip():
            out.append("")
        if stripped.startswith("参考：") and out and out[-1].strip():
            out.append("")
        out.append(line.rstrip())
    return re.sub(r"\n{3,}", "\n\n", "\n".join(out)).strip()


def _split_body(text: str, limit: int) -> list[str]:
    """按行贪心切分，超长行硬切。"""
    parts: list[str] = []
    buf = ""
    for line in text.split("\n"):
        while len(line) > limit:
            if buf:
                parts.append(buf)
                buf = ""
            parts.append(line[:limit])
            line = line[limit:]
        candidate = f"{buf}\n{line}".strip() if buf else line
        if len(candidate) > limit:
            parts.append(buf)
            buf = line
        else:
            buf = candidate
    if buf:
        parts.append(buf)
    return parts


def split_reply(text: str, limit: int = 700, max_segments: int = 3) -> list[str]:
    """分段回复：正文按行切，**「参考：」整块不切**，避免第二条只剩一个链接。

    实测（2026-12-09）：543 字的安装步骤按 500 硬切，把「3. 下载与版本 + URL」
    甩到第二条，群里看起来像“答案没说完”。QQ 单条上限 4500 字，700 字一段更稳。
    """
    text = (text or "").replace("\r\n", "\n").strip()
    if not text:
        return []
    limit = max(80, int(limit))
    max_segments = max(1, int(max_segments))

    body, citation = text, ""
    marker = text.rfind("\n参考：")
    if marker >= 0:
        body, citation = text[:marker].rstrip(), text[marker + 1 :].strip()
    elif text.startswith("参考："):
        body, citation = "", text.strip()

    parts = _split_body(body, limit) if body else []
    if citation:
        if not parts:
            parts = [citation]
        elif len(parts[-1]) + len(citation) + 2 <= limit + 150:
            # 参考块跟着上一段走，最多超出 limit 150 字（远低于 QQ 单条上限）。
            parts[-1] = f"{parts[-1]}\n\n{citation}"
        else:
            parts.append(citation)

    # 尾巴太短（一个链接/一行）就并回上一段，别单独发一条。
    if len(parts) >= 2 and len(parts[-1]) < 60 and len(parts[-2]) + len(parts[-1]) + 1 <= limit + 150:
        parts[-2] = f"{parts[-2]}\n{parts[-1]}"
        parts.pop()

    if len(parts) > max_segments:
        tail = "…（回答较长，已截断，可在文档站搜索完整内容）"
        parts = parts[:max_segments]
        last = parts[-1]
        keep = max(1, limit - len(tail))
        parts[-1] = last[:keep].rstrip() + tail
    return parts
