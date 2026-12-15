"""Agent 工具：文档检索/读取 + 管理员代码检索。

安全边界：只读、无 shell、路径白名单、输出截断、代码工具仅管理员。
"""

from __future__ import annotations

import json
import logging
import re
import shutil
import subprocess
from dataclasses import dataclass, field
from pathlib import Path

from .retrieve import DocStore
from .text import expand_query, tokenize

log = logging.getLogger("meowbot.tools")

MAX_TOOL_CHARS = 5000
MAX_DOC_BYTES = 12 * 1024
MAX_CODE_LINES = 160
CODE_EXTS = {
    ".py", ".ts", ".tsx", ".js", ".jsx", ".java", ".kt", ".go", ".rs", ".c", ".h",
    ".cpp", ".gradle", ".json", ".yaml", ".yml", ".toml", ".sh", ".ps1", ".md",
}
SKIP_DIRS = {".git", "node_modules", ".venv", "venv", "dist", "build", "target", "logs", "state", "__pycache__"}
SECRET_NAMES = (".env", "keystore", "secret", "token", "password", ".jks", ".pem", ".key")


@dataclass
class ToolResult:
    content: str
    sources: list[tuple[str, str]] = field(default_factory=list)


def _clip(text: str, limit: int = MAX_TOOL_CHARS) -> str:
    text = text.strip()
    return text if len(text) <= limit else text[:limit].rstrip() + "\n…（已截断）"


class Toolbox:
    def __init__(self, config, store: DocStore, settings=None):
        self.config = config
        self.store = store
        self.settings = settings

    def is_admin(self, member_openid: str) -> bool:
        return bool(member_openid and member_openid in self.config.admin_openids)

    def code_search_public(self, group_openid: str = "") -> bool:
        if self.settings is not None and group_openid:
            try:
                return bool(self.settings.value("code_search_public", group_openid))
            except Exception:
                pass
        return bool(getattr(self.config, "code_search_public", True))

    def schemas(
        self, include_code: bool, include_read: bool = False, include_docs: bool = True
    ) -> list[dict]:
        tools = []
        if include_docs:
            tools.extend(
                [
                    {
                        "type": "function",
                        "function": {
                            "name": "search_docs",
                            "description": "搜索猫窝官方文档，返回最相关的片段和出处。",
                            "parameters": {
                                "type": "object",
                                "properties": {"query": {"type": "string"}},
                                "required": ["query"],
                            },
                        },
                    },
                    {
                        "type": "function",
                        "function": {
                            "name": "read_doc",
                            "description": "读取一篇猫窝官方文档的完整内容。",
                            "parameters": {
                                "type": "object",
                                "properties": {"path": {"type": "string", "description": "例如 guide/faq.md"}},
                                "required": ["path"],
                            },
                        },
                    },
                ]
            )
        if include_code:
            tools.extend(
                [
                    {
                        "type": "function",
                        "function": {
                            "name": "search_code",
                            "description": "在挂载的猫窝代码仓库中搜索实现/报错文案；只读，返回少量片段。",
                            "parameters": {
                                "type": "object",
                                "properties": {"query": {"type": "string"}},
                                "required": ["query"],
                            },
                        },
                    },
                ]
            )
        if include_read:
            tools.append(
                {
                    "type": "function",
                    "function": {
                        "name": "read_code",
                        "description": "读取挂载仓库中的代码片段，仅维护者可用。",
                        "parameters": {
                            "type": "object",
                            "properties": {
                                "path": {"type": "string"},
                                "start": {"type": "integer", "default": 1},
                                "lines": {"type": "integer", "default": 120},
                            },
                            "required": ["path"],
                        },
                    },
                }
            )
        return tools

    def run(self, name: str, arguments: str, member_openid: str, group_openid: str = "") -> ToolResult:
        try:
            args = json.loads(arguments or "{}")
        except ValueError:
            return ToolResult("工具参数不是合法 JSON")
        if name == "search_docs":
            return self._search_docs(str(args.get("query") or ""))
        if name == "read_doc":
            return self._read_doc(str(args.get("path") or ""))
        if name in ("search_code", "read_code"):
            if not self.config.code_roots:
                return ToolResult("未配置代码目录（QQBOT_CODE_ROOTS）。")
            if name == "search_code":
                # 源码是公开仓库；检索只回少量片段，不读整文件。
                if not (self.code_search_public(group_openid) or self.is_admin(member_openid)):
                    return ToolResult("代码检索仅维护者可用。")
                return self._search_code(str(args.get("query") or ""))
            if not self.is_admin(member_openid):
                return ToolResult("读整文件仅维护者可用；可以先用代码检索。")
            return self._read_code(
                str(args.get("path") or ""),
                int(args.get("start") or 1),
                int(args.get("lines") or 120),
            )
        return ToolResult(f"未知工具：{name}")

    def _search_docs(self, query: str) -> ToolResult:
        if not query.strip():
            return ToolResult("query 为空")
        hits = self.store.search(query, top_k=self.config.top_k)
        if not hits:
            return ToolResult("未检索到相关文档。")
        blocks = []
        sources = []
        for c in hits:
            blocks.append(f"【{c.source} · {c.title}】\n{c.body[:900]}")
            sources.append((c.source, c.doc_title or c.title))
        return ToolResult(_clip("\n\n".join(blocks)), sources)

    def _doc_path(self, raw: str) -> Path | None:
        rel = raw.strip().replace("\\", "/")
        if rel.startswith("site/docs/"):
            rel = rel[len("site/docs/"):]
        rel = rel.lstrip("/")
        if not rel or ".." in rel.split("/"):
            return None
        path = (self.config.docs_root / rel).resolve()
        try:
            path.relative_to(self.config.docs_root.resolve())
        except ValueError:
            return None
        return path if path.suffix == ".md" and path.is_file() else None

    def _read_doc(self, raw: str) -> ToolResult:
        path = self._doc_path(raw)
        if not path:
            return ToolResult("文档路径无效，只允许 site/docs 下的 .md")
        text = path.read_text(encoding="utf-8", errors="ignore")[:MAX_DOC_BYTES]
        rel = str(path.relative_to(self.config.docs_root)).replace("\\", "/")
        m = re.search(r"(?m)^#\s+(.+)", text)
        title = m.group(1).strip() if m else rel
        return ToolResult(_clip(text), [(rel, title)])

    def _search_code(self, query: str) -> ToolResult:
        terms = []
        for term in tokenize(expand_query(query)):
            if len(term) >= 2 and term not in terms:
                terms.append(term)
        terms = terms[:4]
        if not terms:
            return ToolResult("query 没有可用关键词")
        roots = [str(p) for p in self.config.code_roots if p.exists()]
        if not roots:
            return ToolResult("代码目录不存在。")
        rg = shutil.which("rg")
        if rg:
            for code_only in (True, False):
                cmd = [rg, "-i", "-F", "-n", "-m", "3", "--no-heading", "--color", "never",
                       "--max-columns", "300", "--max-filesize", "512K"]
                for term in terms:
                    cmd.extend(["-e", term])
                for skip in (".git", "node_modules", ".venv", "dist", "build", "target", "logs", "state"):
                    cmd.extend(["--glob", f"!**/{skip}/**"])
                # rg 默认只读 .gitignore 能覆盖的范围；挂载目录不是 git 仓库时 .env 仍可被搜到，
                # 所以这里按 SECRET_NAMES 显式排除，和回退扫描/read_code 的口径保持一致。
                cmd.extend(["--glob-case-insensitive"])
                for secret in (".env*", "*.pem", "*.key", "*.jks", "*keystore*", "*secret*", "*password*"):
                    cmd.extend(["--glob", f"!**/{secret}"])
                if code_only:
                    cmd.extend(["--glob", "!**/*.md"])
                cmd.extend(roots)
                try:
                    out = subprocess.run(cmd, capture_output=True, text=True, timeout=12).stdout
                except Exception as exc:
                    log.warning("rg 失败：%s", exc)
                    out = ""
                if out.strip():
                    return ToolResult(_clip(out))
        return self._scan_code(roots, terms)

    def _scan_code(self, roots: list[str], terms: list[str]) -> ToolResult:
        rows = []
        seen = 0
        for root in roots:
            for path in Path(root).rglob("*"):
                if seen > 3000 or len(rows) >= 8:
                    break
                if not path.is_file() or path.suffix.lower() not in CODE_EXTS:
                    continue
                if any(part in SKIP_DIRS for part in path.parts):
                    continue
                if any(s in path.name.lower() for s in SECRET_NAMES):
                    continue
                try:
                    if path.stat().st_size > 512 * 1024:
                        continue
                    lines = path.read_text(encoding="utf-8", errors="ignore").splitlines()
                except OSError:
                    continue
                seen += 1
                for i, line in enumerate(lines, 1):
                    if any(t.lower() in line.lower() for t in terms):
                        rows.append(f"{path}:{i}: {line.strip()[:240]}")
                        break
                if len(rows) >= 8:
                    break
        return ToolResult(_clip("\n".join(rows)) if rows else "未检索到代码片段。")

    def _read_code(self, raw: str, start: int, lines: int) -> ToolResult:
        raw = raw.strip()
        if not raw:
            return ToolResult("path 为空")
        candidates = []
        p = Path(raw)
        if p.is_absolute():
            candidates.append(p)
        for root in self.config.code_roots:
            candidates.append(root / raw)
            candidates.append(root / Path(raw).name)
        for candidate in candidates:
            try:
                resolved = candidate.resolve()
                root = next((r for r in self.config.code_roots if resolved.is_relative_to(r.resolve())), None)
            except (OSError, ValueError):
                continue
            if root is None or not resolved.is_file():
                continue
            if resolved.suffix.lower() not in CODE_EXTS:
                return ToolResult("只允许读取代码/文本文件")
            if any(s in resolved.name.lower() for s in SECRET_NAMES):
                return ToolResult("该文件不允许读取")
            try:
                text = resolved.read_text(encoding="utf-8", errors="ignore").splitlines()
            except OSError:
                continue
            start = max(1, start)
            end = min(len(text), start + max(1, min(lines, MAX_CODE_LINES)) - 1)
            body = "\n".join(f"{i}: {text[i-1]}" for i in range(start, end + 1))
            return ToolResult(_clip(body))
        return ToolResult("文件不在允许的代码目录内")
