"""按自然日的提问配额：防单个群/单个人把模型额度刷穿。

只统计“会调模型”的问题；固定事实、无命中、被拦截的不计。
0 表示不限制。
"""

from __future__ import annotations

import threading
from collections import Counter
from datetime import date


class Quota:
    def __init__(self, group_limit: int = 0, user_limit: int = 0, token_limit: int = 0):
        self.group_limit = max(0, int(group_limit))
        self.user_limit = max(0, int(user_limit))
        # 近似 token 预算（按字符数/2 估算），0=不限；仅限制模型调用，不影响文档兜底
        self.token_limit = max(0, int(token_limit or 0))
        self._day = ""
        self._groups: Counter = Counter()
        self._users: Counter = Counter()
        self._tokens: Counter = Counter()
        self._lock = threading.Lock()

    def update(self, group_limit: int, user_limit: int, token_limit: int | None = None) -> None:
        """运行期改上限（面板/群内命令），不清当天已用计数。"""
        with self._lock:
            self.group_limit = max(0, int(group_limit))
            self.user_limit = max(0, int(user_limit))
            if token_limit is not None:
                self.token_limit = max(0, int(token_limit))

    def _roll(self) -> None:
        today = date.today().isoformat()
        if today != self._day:
            self._day = today
            self._groups.clear()
            self._users.clear()
            self._tokens.clear()

    def allow(self, group_openid: str, user_key: str) -> bool:
        if self.group_limit <= 0 and self.user_limit <= 0:
            return True
        with self._lock:
            self._roll()
            if self.group_limit and self._groups[group_openid] >= self.group_limit:
                return False
            if self.user_limit and self._users[user_key] >= self.user_limit:
                return False
            self._groups[group_openid] += 1
            self._users[user_key] += 1
            return True

    def tokens_allowed(self, group_openid: str, budget: int | None = None) -> bool:
        limit = self.token_limit if budget is None else max(0, int(budget))
        if limit <= 0:
            return True
        with self._lock:
            self._roll()
            return int(self._tokens[group_openid]) < limit

    def spend_tokens(self, group_openid: str, tokens: int) -> None:
        if tokens <= 0:
            return
        with self._lock:
            self._roll()
            self._tokens[group_openid] += int(tokens)

    def tokens_used(self, group_openid: str) -> int:
        with self._lock:
            self._roll()
            return int(self._tokens[group_openid])
