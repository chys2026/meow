"""记忆检索排序：分词、版本识别、关键词 + 向量 RRF 混合排序。

纯函数模块，不持有数据库连接；embedder 为 None 或不可用时自动退回关键词。
"""

from __future__ import annotations

import logging
import re

log = logging.getLogger("meowbot.memory.rank")

STOP_WORDS = {
    "这个", "那个", "怎么", "如何", "什么", "为什么", "可以", "不能", "没有", "不是",
    "一下", "请问", "大佬", "群友", "有没有", "还是", "就是", "然后", "但是", "现在",
    "今天", "昨天", "问题", "帮忙", "看看", "谢谢", "直接", "可以吗", "是不是",
}
RELATION_LABELS = {
    "admin": "群主/管理员",
    "new": "新来的群友",
    "regular": "群里的常客",
    "familiar": "老熟人",
}
_WORD_RE = re.compile(r"[a-z][a-z0-9_.+-]{1,}|[0-9]+(?:\.[0-9]+)*", re.I)
_CJK_RE = re.compile(r"[\u4e00-\u9fff]+")
_VERSION_RE = re.compile(r"(?<![0-9A-Za-z])v?(\d+\.\d+(?:\.\d+)?)(?![0-9A-Za-z])", re.I)


def tokens(text: str) -> list[str]:
    raw = str(text or "").lower()
    out: list[str] = []
    for word in _WORD_RE.findall(raw):
        if len(word) >= 2 and word not in out:
            out.append(word)
    for run in _CJK_RE.findall(raw):
        if len(run) == 1:
            continue
        for i in range(len(run) - 1):
            bigram = run[i : i + 2]
            if bigram in STOP_WORDS or bigram in out:
                continue
            out.append(bigram)
    return out[:24]


def overlap(a: list[str], b: list[str]) -> int:
    if not a or not b:
        return 0
    set_b = set(b)
    return sum(1 for item in a if item in set_b)


def jaccard(a: list[str], b: list[str]) -> float:
    if not a or not b:
        return 0.0
    sa, sb = set(a), set(b)
    return len(sa & sb) / max(1, len(sa | sb))


def versions(text: str) -> list[str]:
    """提取文本中出现的版本号（如 1.5.13），供旧版本话题/记忆降权。"""
    out: list[str] = []
    for m in _VERSION_RE.finditer(str(text or "")):
        v = m.group(1)
        if v not in out:
            out.append(v)
    return out[:8]


def rank_items(
    query: str,
    items: list[dict],
    text_fn,
    *,
    embedder=None,
    pinned_fn=None,
    versions_fn=None,
    current_version: str = "",
    limit: int | None = None,
) -> list[tuple]:
    """关键词 + 向量 RRF 混合排序（embedder 不可用时纯关键词，不发起网络）。

    返回 `(score, idx, item, reason, kw_hits, semantic)` 列表，按分数降序。
    """
    q = str(query or "").strip()
    qtokens = tokens(q)
    sem_available = bool(
        embedder is not None and getattr(embedder, "available", lambda: False)()
    )
    sem = [0.0 for _ in items]
    if sem_available and q and items:
        try:
            qv = embedder.embed_query(q)
            if qv is not None:
                from .embed import chunk_key

                texts = [text_fn(item) for item in items]
                keys = [
                    chunk_key("memctx", str(item.get("id") or idx), text)
                    for idx, (item, text) in enumerate(zip(items, texts))
                ]
                embedder.ensure(keys, texts)
                for idx, key in enumerate(keys):
                    vec = embedder.vector(key)
                    if vec:
                        sem[idx] = max(0.0, float(embedder.dot(qv, vec)))
        except Exception as exc:
            log.debug("记忆向量排序失败，退回关键词：%s", type(exc).__name__)
            sem = [0.0 for _ in items]
    kw_hits = []
    jac = []
    updated = []
    for item in items:
        toks = tokens(text_fn(item))
        kw_hits.append(overlap(qtokens, toks) if qtokens else 0)
        jac.append(jaccard(qtokens, toks) if qtokens else 0.0)
        updated.append(float(item.get("updated_ts") or 0))
    kw_order = sorted(
        range(len(items)),
        key=lambda i: (kw_hits[i], jac[i], updated[i]),
        reverse=True,
    )
    kw_rank = {idx: rank for rank, idx in enumerate(kw_order)}
    if sem_available:
        sem_order = sorted(
            range(len(items)), key=lambda i: (sem[i], updated[i]), reverse=True
        )
        sem_rank = {idx: rank for rank, idx in enumerate(sem_order)}
    else:
        sem_rank = {}
    out = []
    for idx, item in enumerate(items):
        score = 0.65 / (30 + kw_rank.get(idx, 999))
        if sem_available and sem[idx] > 0:
            score += 0.35 / (30 + sem_rank.get(idx, 999))
        pinned = bool(pinned_fn(item)) if pinned_fn else bool(item.get("pinned"))
        if pinned:
            score += 0.02
        stale = False
        vers = []
        if versions_fn:
            try:
                vers = list(versions_fn(item) or [])
            except Exception:
                vers = []
        if current_version and vers:
            if current_version in vers:
                score *= 1.12
            else:
                score *= 0.55
                stale = True
        reasons = []
        if pinned:
            reasons.append("置顶")
        if kw_hits[idx]:
            reasons.append(f"关键词命中{kw_hits[idx]}")
        if sem_available and sem[idx] >= 0.35:
            reasons.append(f"语义{sem[idx]:.2f}")
        if stale:
            reasons.append(f"旧版本降权(当前{current_version})")
        if not reasons:
            reasons.append("最近活跃")
        out.append(
            (score, idx, item, "；".join(reasons), kw_hits[idx], round(sem[idx], 3))
        )
    out.sort(key=lambda x: (x[0], updated[x[1]]), reverse=True)
    return out[:limit] if limit else out