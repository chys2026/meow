"""向量化：OpenAI 兼容 /embeddings 客户端 + 本地二进制缓存 + 查询向量。

只做“候选重排”：BM25 先取 topN，再用余弦相似度混合排序，避免全量向量检索
在 OECT 上把内存/延迟打爆。模型不可用时完全退回 BM25。

缓存格式（state/embeddings-<model>.json + .bin）：
  · json 存模型名、维度、chunk key 顺序；
  · bin 存 float32 行向量（已归一化，余弦=点积）。
"""

from __future__ import annotations

import array
import hashlib
import json
import logging
import math
import os
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

log = logging.getLogger("meowbot.embed")


def chunk_key(source: str, title: str, body: str) -> str:
    raw = f"{source}\x1f{title}\x1f{body}".encode("utf-8", "ignore")
    return hashlib.sha256(raw).hexdigest()[:24]


def _unit(values) -> array.array:
    vec = array.array("f", values)
    norm = math.sqrt(sum(v * v for v in vec))
    if norm:
        for i in range(len(vec)):
            vec[i] /= norm
    return vec


def embed_texts(config, texts: list[str]) -> list[list[float]] | None:
    if not config.embed_enabled:
        return None
    if not config.embed_base_url or not config.embed_model or not texts:
        log.warning("embedding 已开但 base_url/model/texts 不完整")
        return None
    url = config.embed_base_url.rstrip("/") + "/embeddings"
    headers = {"Content-Type": "application/json"}
    if config.embed_api_key:
        headers["Authorization"] = "Bearer " + config.embed_api_key
    req = urllib.request.Request(
        url,
        data=json.dumps({"model": config.embed_model, "input": texts}).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    started = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=config.embed_timeout) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        vectors = [item["embedding"] for item in data.get("data", [])]
        log.info(
            "embedding ok: %d 条 %.0fms dim=%s",
            len(vectors),
            (time.monotonic() - started) * 1000,
            len(vectors[0]) if vectors else 0,
        )
        return vectors
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", "ignore")[:300]
        log.warning("embedding HTTP %s：%s", exc.code, body)
    except Exception as exc:
        log.warning("embedding 失败：%s", exc)
    return None


class Embedder:
    """补齐/缓存 chunk 向量，并提供归一化的查询向量。"""

    def __init__(self, config, state_dir: Path | str):
        self.config = config
        self.state_dir = Path(state_dir)
        safe_model = "".join(c if c.isalnum() or c in "-_." else "_" for c in config.embed_model)
        self.meta_path = self.state_dir / f"embeddings-{safe_model}.json"
        self.bin_path = self.state_dir / f"embeddings-{safe_model}.bin"
        self._lock = threading.Lock()
        self._query_cache: dict[str, tuple[float, array.array]] = {}
        self._vectors: dict[str, array.array] = {}
        self.dim = 0
        self._load()

    def available(self) -> bool:
        return bool(self.config.embed_enabled and self.config.embed_base_url and self.config.embed_model)

    def _load(self) -> None:
        if not (self.meta_path.exists() and self.bin_path.exists()):
            return
        try:
            meta = json.loads(self.meta_path.read_text(encoding="utf-8"))
            dim = int(meta.get("dim") or 0)
            keys = list(meta.get("keys") or [])
            if not dim or not keys:
                return
            data = array.array("f")
            with self.bin_path.open("rb") as fh:
                data.fromfile(fh, dim * len(keys))
            for i, key in enumerate(keys):
                self._vectors[key] = data[i * dim : (i + 1) * dim]
            self.dim = dim
            log.info("加载向量缓存：%d 条 / dim=%d", len(keys), dim)
        except Exception as exc:
            log.warning("向量缓存损坏，忽略：%s", exc)
            self._vectors = {}
            self.dim = 0

    def _save(self) -> None:
        try:
            keys = list(self._vectors)
            if not keys or not self.dim:
                return
            self.state_dir.mkdir(parents=True, exist_ok=True)
            tmp_bin = self.bin_path.with_suffix(".bin.tmp")
            with tmp_bin.open("wb") as fh:
                for key in keys:
                    self._vectors[key].tofile(fh)
            os.replace(tmp_bin, self.bin_path)
            tmp_meta = self.meta_path.with_suffix(".json.tmp")
            tmp_meta.write_text(
                json.dumps({"model": self.config.embed_model, "dim": self.dim, "keys": keys}),
                encoding="utf-8",
            )
            os.replace(tmp_meta, self.meta_path)
        except Exception as exc:
            log.warning("向量缓存写入失败：%s", exc)

    def ensure(self, keys: list[str], texts: list[str], batch: int = 32) -> int:
        """补齐缺失向量；返回本次新算条数。失败时保持已有缓存。"""
        if not self.available():
            return 0
        with self._lock:
            missing = [(k, t) for k, t in zip(keys, texts) if k and k not in self._vectors]
            if not missing:
                return 0
            added = 0
            started = time.monotonic()
            for start in range(0, len(missing), batch):
                part = missing[start : start + batch]
                vectors = embed_texts(self.config, [t for _, t in part])
                if not vectors:
                    break
                for (key, _), values in zip(part, vectors):
                    vec = _unit(values)
                    self.dim = len(vec)
                    self._vectors[key] = vec
                    added += 1
            if added:
                self._save()
                log.info("补齐向量 %d 条，用时 %.1fs", added, time.monotonic() - started)
            return added

    def vector(self, key: str) -> array.array | None:
        return self._vectors.get(key)

    def embed_query(self, text: str) -> array.array | None:
        if not self.available() or not text.strip():
            return None
        key = " ".join(str(text).split())[:500]
        now = time.time()
        with self._lock:
            cached = self._query_cache.get(key)
            if cached and now - cached[0] < 300:
                return cached[1]
        vectors = embed_texts(self.config, [text])
        if not vectors:
            return None
        vec = _unit(vectors[0])
        with self._lock:
            if len(self._query_cache) >= 128:
                oldest = min(self._query_cache, key=lambda k: self._query_cache[k][0])
                self._query_cache.pop(oldest, None)
            self._query_cache[key] = (now, vec)
        return vec

    @staticmethod
    def dot(a: array.array, b: array.array) -> float:
        if len(a) != len(b):
            return 0.0
        return sum(x * y for x, y in zip(a, b))
