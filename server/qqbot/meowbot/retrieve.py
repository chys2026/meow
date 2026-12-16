"""BM25 文档检索：按二级标题切块，标题命中加权，文档改动自动热重建。

纯标准库实现，不引向量库。60 篇文档、约 500 块的规模下，bigram BM25 +
口语同义词已经能覆盖“播不了/连不上/没弹幕”这类真实问法。
"""

from __future__ import annotations

import logging
import math
import re
import threading
from collections import Counter
from dataclasses import dataclass, replace
from pathlib import Path

from .text import expand_query, term_weight, tokenize

log = logging.getLogger(__name__)

MAX_CHUNK_BODY = 900
MIN_CHUNK_BODY = 20


@dataclass(frozen=True)
class Chunk:
    source: str
    title: str
    body: str
    tokens: tuple[str, ...]
    tf: dict[str, int]
    title_tf: dict[str, int]
    score: float = 0.0
    doc_title: str = ""
    rank: float = 0.0  # 混合检索排序分；score 始终保留 BM25 原始分供阈值判断


_HTML_TAG = re.compile(
    r"</?(?:div|span|p|br|img|a|strong|em|code|pre|table|thead|tbody|tr|td|th|"
    r"ul|ol|li|h[1-6]|video|source|figure|figcaption)\b[^>]*>",
    re.I,
)


def _clean_markdown(text: str) -> str:
    text = re.sub(r"^---\s*\n.*?\n---\s*\n", "", text, count=1, flags=re.S)
    text = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", text)  # 图片
    text = re.sub(r"^import\s+.*$", "", text, flags=re.M)  # MDX import
    text = re.sub(r"(?m)^:::+.*$", "", text)  # ::: tip 标记行
    # 只删已知 HTML 标签：`<后端 IP>` `<版本>` 这类占位符必须保留，
    # 否则 iOS 文档会变成“Safari 打开 http://:30010”（实测）。
    text = _HTML_TAG.sub("", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _split_body(body: str, limit: int = MAX_CHUNK_BODY) -> list[str]:
    """长章节按段落切成多块，避免截断丢内容，也避免单块过长稀释 BM25。"""
    paras = [p.strip() for p in re.split(r"\n\s*\n", body) if p.strip()]
    if not paras:
        return []
    pieces: list[str] = []
    buf = ""
    for para in paras:
        while len(para) > limit:
            if buf:
                pieces.append(buf)
                buf = ""
            pieces.append(para[:limit])
            para = para[limit:]
        candidate = f"{buf}\n\n{para}".strip() if buf else para
        if len(candidate) > limit:
            pieces.append(buf)
            buf = para
        else:
            buf = candidate
    if buf:
        pieces.append(buf)
    return pieces


def _make_chunk(source: str, title: str, body: str, doc_title: str = "") -> Chunk | None:
    body = body.strip()
    if len(body) < MIN_CHUNK_BODY:
        return None
    body = body[:MAX_CHUNK_BODY]
    # 文件名本身是强信号：“ios.md / web-docker.md”里的 ios/docker 要能命中，
    # 否则“iOS 怎么安装”会被 FAQ 的“安装与启动”抢走（实测）。
    stem = " ".join(tokenize(Path(source).stem))
    # 索引保留单字（权重 0.25），只给“卡/慢”这类整句切不出 bigram 的查询兜底；
    # 正常查询默认只发 bigram，避免“装”这种单字把“伪装配置”误捞上来。
    tokens = tuple(tokenize(f"{title} {body} {stem}", unigrams=True))
    if not tokens:
        return None
    return Chunk(
        source=source,
        title=title.strip() or source,
        body=body,
        tokens=tokens,
        tf=dict(Counter(tokens)),
        title_tf=dict(Counter(tokenize(f"{title} {stem}", unigrams=True))),
        doc_title=doc_title.strip(),
    )


def _add_chunks(chunks: list[Chunk], source: str, title: str, body: str, doc_title: str) -> None:
    for piece in _split_body(body):
        chunk = _make_chunk(source, title, piece, doc_title)
        if chunk:
            chunks.append(chunk)


def build_index(docs_root: Path, extra_roots=()) -> tuple[list[Chunk], Counter, float, int]:
    """docs_root 是站点文档；extra_roots（如 state/faq）以 `faq/` 前缀并入，权重更高。"""
    chunks: list[Chunk] = []
    docs = 0
    sources = [(docs_root, "")] + [(Path(p), "faq/") for p in extra_roots if p]
    for root, prefix in sources:
        if not root.exists():
            continue
        for md in sorted(root.rglob("*.md")):
            try:
                raw = md.read_text(encoding="utf-8", errors="ignore")
            except OSError as exc:
                log.warning("读取文档失败 %s: %s", md, exc)
                continue
            docs += 1
            text = _clean_markdown(raw)
            rel = prefix + str(md.relative_to(root)).replace("\\", "/")

            parts = re.split(r"(?m)^##\s+", text)
            head = parts[0].strip()
            h1 = re.search(r"(?m)^#\s+(.+)$", head)
            doc_title = h1.group(1).strip() if h1 else md.stem

            _add_chunks(chunks, rel, doc_title, head, doc_title)

            for part in parts[1:]:
                lines = part.splitlines()
                title = lines[0].strip() if lines else doc_title
                _add_chunks(chunks, rel, title, part, doc_title)

    df: Counter = Counter()
    for c in chunks:
        df.update(set(c.tokens))
    avg = sum(len(c.tokens) for c in chunks) / max(len(chunks), 1)
    return chunks, df, avg, docs


def bm25_search(
    query: str,
    chunks: list[Chunk],
    df: Counter,
    avg_len: float,
    top_k: int = 4,
    k1: float = 1.5,
    b: float = 0.75,
    n_total: int | None = None,
) -> list[Chunk]:
    if not chunks:
        return []
    terms = tokenize(expand_query(query))
    if not terms:
        # 整句都是单字碎片（例如“卡”“弹幕？”已拆不出 bigram）时才退回单字，避免漏召回
        terms = tokenize(expand_query(query), unigrams=True)
    if not terms:
        return []
    n = n_total or len(chunks)
    avg_len = avg_len or 1.0
    scored: list[Chunk] = []
    for c in chunks:
        length = len(c.tokens) or 1
        score = 0.0
        for term in terms:
            tf = c.tf.get(term, 0)
            if not tf:
                continue
            freq = df.get(term, 0)
            idf = math.log(1 + (n - freq + 0.5) / (freq + 0.5))
            tw = term_weight(term)
            score += tw * idf * (tf * (k1 + 1)) / (tf + k1 * (1 - b + b * length / avg_len))
            if term in c.title_tf:
                score += tw * idf * 2
        if score <= 0:
            continue
        src = c.source
        if src.startswith("faq/"):
            weight = 1.9  # 人工沉淀的真实问答优先于站点文档
        elif src == "reference/changelog.md":
            weight = 0.35  # 更新日志词量大、重复多，答疑时几乎都是噪声
        elif src == "reference/roadmap.md":
            weight = 0.8
        elif src.startswith(("guide/", "reference/")):
            weight = 1.6
        elif src.startswith("dev/"):
            weight = 0.5
        else:
            weight = 1.0
        scored.append(replace(c, score=score * weight))
    scored.sort(key=lambda c: -c.score)
    return scored[: max(1, top_k)]


class DocStore:
    """线程安全的索引容器；mtime/大小变化时在下一条消息前自动重建。

    embedder 可选：给了就做“BM25 topN → 余弦重排”，没给/模型不可用时纯 BM25。
    """

    def __init__(
        self, root: Path, embedder=None, weight: float = 0.35, candidates: int = 20, extra_roots=()
    ):
        self.root = root
        self.roots = [root] + [Path(p) for p in extra_roots if p]
        self.extra_roots = [Path(p) for p in extra_roots if p]
        self.embedder = embedder
        self.weight = max(0.0, min(1.0, weight))
        self.candidates = max(1, candidates)
        self.lock = threading.RLock()
        self.chunks: list[Chunk] = []
        self.df: Counter = Counter()
        self.avg_len = 0.0
        self.docs = 0
        self.sig: tuple | None = None
        self._keys: list[str] = []
        self.rebuild(force=True)

    def _signature(self) -> tuple:
        files = [f for root in self.roots if root.exists() for f in root.rglob("*.md")]
        if not files:
            return (0, 0.0, 0)
        return (
            len(files),
            max(f.stat().st_mtime for f in files),
            sum(f.stat().st_size for f in files),
        )

    def _prepare_embeddings(self) -> None:
        if not self.embedder or not self.embedder.available():
            self._keys = []
            return
        from .embed import chunk_key

        self._keys = [chunk_key(c.source, c.title, c.body) for c in self.chunks]
        self.embedder.ensure(self._keys, [f"{c.title}\n{c.body}" for c in self.chunks])

    def rebuild(self, force: bool = False) -> bool:
        with self.lock:
            sig = self._signature()
            if not force and sig == self.sig:
                return False
            self.chunks, self.df, self.avg_len, self.docs = build_index(self.root, self.extra_roots)
            self.sig = sig
            log.info("索引重建：%d 篇 / %d 块 / 平均 %.0f token", self.docs, len(self.chunks), self.avg_len)
            self._prepare_embeddings()
            return True

    def maybe_refresh(self) -> bool:
        try:
            if self._signature() != self.sig:
                return self.rebuild()
        except OSError as exc:
            log.warning("索引热更新失败：%s", exc)
        return False

    def search(self, query: str, top_k: int = 4) -> list[Chunk]:
        with self.lock:
            hybrid = bool(self._keys) and self.embedder and self.embedder.available()
            base = bm25_search(
                query,
                self.chunks,
                self.df,
                self.avg_len,
                top_k=max(top_k, self.candidates) if hybrid else top_k,
            )
            if not hybrid or not base:
                return base[:top_k]
            qv = self.embedder.embed_query(query)
            if qv is None:
                return base[:top_k]
            # RRF 融合：两路排名各自转成 1/(k+rank)，避免 BM25 分数量纲压死余弦。
            # 实测（2026-12-08，官方 20 题 + 语义 10 题）：weight=0.7 时 100% / 90%，
            # 线性加权最好只有 100% / 70%（BM25 归一化后仍占主导）。
            from .embed import chunk_key

            cosine: list[float] = []
            for chunk in base:
                vec = self.embedder.vector(chunk_key(chunk.source, chunk.title, chunk.body))
                cosine.append(self.embedder.dot(qv, vec) if vec else 0.0)
            vec_rank = {idx: rank for rank, idx in enumerate(sorted(range(len(base)), key=lambda i: -cosine[i]))}
            k = 30
            blended = [
                replace(
                    chunk,
                    rank=(1 - self.weight) / (k + idx) + self.weight / (k + vec_rank[idx]),
                )
                for idx, chunk in enumerate(base)
            ]
            blended.sort(key=lambda c: -c.rank)
            return blended[:top_k]

    def anchors(self, query: str, sources, per_doc: int = 1) -> list[Chunk]:
        """意图锚点：从指定文档里按 query 找最相关的一块；找不到也要给首块。"""
        out: list[Chunk] = []
        with self.lock:
            for src in sources:
                sub = [c for c in self.chunks if c.source == src]
                if not sub:
                    continue
                hits = bm25_search(
                    query, sub, self.df, self.avg_len, top_k=per_doc, n_total=len(self.chunks)
                )
                if hits:
                    out.extend(hits[:per_doc])
                else:
                    first = next((c for c in sub if len(c.body) >= 40), sub[0])
                    out.append(first)
        return out

    def stats(self) -> dict:
        with self.lock:
            return {"docs": self.docs, "chunks": len(self.chunks)}
