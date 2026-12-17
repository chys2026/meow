"""MeowBot 仓库只读硬约束。

Bot 可以读文档/代码、给出排查建议、沉淀 FAQ、创建反馈 issue；
但绝不能修改仓库代码、创建/删除/合并分支或提交 main。
这里集中做调用前校验，所有需要访问 GitHub API 的写操作必须经过它。
"""

from __future__ import annotations

import re

# 仅允许创建 issue（以及后续人工确认后给 issue 评论）。不得调用 contents / git refs /
# merge / releases / workflows 等会改变仓库或分支的端点。
_ALLOWED_ISSUE_WRITE = re.compile(r"^/repos/[^/\s]+/[^/\s]+/issues(?:/\d+/comments)?$")

# 如果未来新增工具名，不能包含这些代表“写仓库/执行命令/分支操作”的词。
FORBIDDEN_TOOL_WORDS = (
    "write", "edit", "delete", "remove", "commit", "push", "merge", "rebase",
    "branch", "checkout", "reset", "shell", "exec", "command", "run_code",
    "publish", "release", "workflow", "dispatch",
)


def guard_github_request(method: str, path: str) -> None:
    """校验 bot 对 GitHub 的写请求；不符合只读边界直接拒绝。"""
    verb = (method or "GET").upper()
    if verb in ("GET", "HEAD"):
        return
    clean = "/" + str(path or "").lstrip("/")
    if verb == "POST" and _ALLOWED_ISSUE_WRITE.match(clean):
        return
    raise PermissionError(
        f"MeowBot 只读约束：禁止仓库写操作 {verb} {clean}（只允许创建反馈 issue/评论）"
    )


def assert_read_only_tools(names) -> None:
    """工具清单门禁：不允许暴露任何能改仓库或执行命令的工具。"""
    bad = []
    for name in names:
        low = str(name or "").lower()
        if any(word in low for word in FORBIDDEN_TOOL_WORDS):
            bad.append(name)
    if bad:
        raise PermissionError(f"MeowBot 只读约束：发现危险工具 {bad}")