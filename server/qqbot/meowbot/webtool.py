"""只读 web_fetch：只抓公网公开页面，DNS 固定、SSRF 防护、限时限量。

给模型补文档站之外的第一手资料（版本页、issue、状态页等），但绝不访问内网。
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from html import unescape
from html.parser import HTMLParser
from urllib.parse import urlsplit

from .sourcecheck import SafeFetcher, SourceError

MAX_REDIRECTS = 4
DEFAULT_TIMEOUT = 12.0
DEFAULT_MAX_BYTES = 1024 * 1024
DEFAULT_MAX_CHARS = 6000


class WebFetchError(Exception):
    pass


@dataclass
class WebPage:
    url: str
    title: str
    text: str
    content_type: str = ""


class _TextExtractor(HTMLParser):
    SKIP_TAGS = {"script", "style", "noscript", "svg", "template", "iframe", "nav", "header", "footer", "aside"}
    BLOCK_TAGS = {"p", "div", "br", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "section", "article"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._skip = 0
        self._in_title = False
        self._title: list[str] = []
        self._parts: list[str] = []

    def handle_starttag(self, tag: str, attrs) -> None:
        tag = tag.lower()
        if tag in self.SKIP_TAGS:
            self._skip += 1
        elif tag == "title":
            self._in_title = True
        if tag in self.BLOCK_TAGS:
            self._parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        tag = tag.lower()
        if tag in self.SKIP_TAGS and self._skip:
            self._skip -= 1
        elif tag == "title":
            self._in_title = False
        if tag in self.BLOCK_TAGS:
            self._parts.append("\n")

    def handle_data(self, data: str) -> None:
        if self._skip:
            return
        if self._in_title:
            self._title.append(data)
            return
        text = re.sub(r"\s+", " ", data or "")
        if text.strip():
            self._parts.append(text)

    def result(self) -> tuple[str, str]:
        title = " ".join("".join(self._title).split())
        raw = "".join(self._parts)
        lines = [" ".join(line.split()) for line in raw.splitlines()]
        noise = {"Uh oh!", "There was an error while loading. Please reload this page."}
        text = "\n".join(line for line in lines if line and line not in noise)
        text = re.sub(r"\n{3,}", "\n\n", text).strip()
        return title, text


_GITHUB_REPO_RE = re.compile(
    r'<a\s[^>]*href="/([^"/\s]+)/([^"/\s]+)"[^>]*itemprop="name codeRepository"[^>]*>(.*?)</a>',
    re.I | re.S,
)
_GITHUB_DESC_RE = re.compile(r'itemprop="description"[^>]*>\s*(.*?)\s*</p>', re.I | re.S)


def _github_repo_list(html_text: str) -> list[str]:
    """把 GitHub 用户仓库页压成紧凑的“仓库名：简介”清单，避免导航噪声占满截断预算。"""
    matches = list(_GITHUB_REPO_RE.finditer(html_text or ""))
    out: list[str] = []
    for i, m in enumerate(matches):
        name = re.sub(r"\s+", " ", unescape(re.sub(r"<[^>]+>", " ", m.group(3)))).strip() or m.group(2)
        end = matches[i + 1].start() if i + 1 < len(matches) else len(html_text)
        dm = _GITHUB_DESC_RE.search(html_text, m.end(), end)
        desc = ""
        if dm:
            desc = re.sub(r"\s+", " ", unescape(re.sub(r"<[^>]+>", " ", dm.group(1)))).strip()
        line = f"- {name}"
        if desc:
            line += f"：{desc[:100]}"
        out.append(line)
    return out


def _allowed_host(host: str, domains: tuple[str, ...] | list[str]) -> bool:
    allow = [str(d).strip().lower().lstrip(".") for d in (domains or ()) if str(d).strip()]
    if not allow:
        return True
    host = host.lower().strip(".")
    return any(host == d or host.endswith("." + d) for d in allow)


def _decode(data: bytes, content_type: str) -> str:
    charset = ""
    m = re.search(r"charset=([\w-]+)", content_type or "", re.I)
    if m:
        charset = m.group(1)
    for enc in (charset, "utf-8", "gb18030", "latin-1"):
        if not enc:
            continue
        try:
            return data.decode(enc)
        except (UnicodeDecodeError, LookupError):
            continue
    return data.decode("utf-8", "ignore")


def fetch_page(
    url: str,
    *,
    timeout: float = DEFAULT_TIMEOUT,
    max_bytes: int = DEFAULT_MAX_BYTES,
    max_chars: int = DEFAULT_MAX_CHARS,
    allowed_domains: tuple[str, ...] | list[str] = (),
) -> WebPage:
    raw = str(url or "").strip()
    if not raw:
        raise WebFetchError("缺少网址")
    try:
        parts = urlsplit(raw)
    except ValueError as exc:
        raise WebFetchError(f"网址格式不对：{exc}") from exc
    if parts.scheme.lower() not in ("http", "https"):
        raise WebFetchError("只支持 http/https 网址")
    host = (parts.hostname or "").strip().lower()
    if not host:
        raise WebFetchError("网址没有主机名")
    if not _allowed_host(host, allowed_domains):
        raise WebFetchError(f"域名不在白名单里：{host}")
    try:
        fetched = SafeFetcher(timeout=timeout, max_bytes=max_bytes).fetch(raw)
    except SourceError as exc:
        raise WebFetchError(str(exc)) from exc
    ctype = (fetched.content_type or "").lower()
    if ctype and not (
        ctype.startswith("text/")
        or ctype in ("application/json", "application/xml", "application/xhtml+xml")
        or ctype.endswith("+json")
    ):
        raise WebFetchError(f"这个地址不是文本页面（{ctype}）")
    decoded = _decode(fetched.data, ctype)
    if ctype == "application/json" or ctype.endswith("+json"):
        title = ""
        text = decoded
    else:
        parser = _TextExtractor()
        try:
            parser.feed(decoded)
            parser.close()
        except Exception:
            pass
        title, text = parser.result()
        if not text:
            text = decoded
    final_host = (urlsplit(fetched.url).hostname or "").lower()
    if final_host in ("github.com", "www.github.com"):
        repos = _github_repo_list(decoded)
        if repos:
            # 结构化仓库清单放正文前面，保证作者开源项目类问题能拿到完整列表
            text = f"GitHub 仓库列表（{len(repos)} 个）：\n" + "\n".join(repos) + "\n\n" + text
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text).strip()
    if len(text) > max_chars:
        text = text[:max_chars].rstrip() + "…"
    return WebPage(url=fetched.url, title=title, text=text, content_type=ctype)