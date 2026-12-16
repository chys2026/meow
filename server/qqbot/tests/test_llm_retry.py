from __future__ import annotations

import io
import json
import sys
import unittest
import urllib.error
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import llm  # noqa: E402


class _Resp:
    def __init__(self, data):
        self._data = data

    def read(self):
        return json.dumps(self._data).encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def _http_error(url: str, code: int) -> urllib.error.HTTPError:
    return urllib.error.HTTPError(url, code, "boom", {}, io.BytesIO(b"err"))


class LlmRetryTest(unittest.TestCase):
    def setUp(self):
        self.config = SimpleNamespace(
            llm_api_key="k",
            llm_base_url="http://127.0.0.1:1/v1",
            llm_model="m",
            llm_timeout=1,
            llm_max_tokens=32,
        )
        self.messages = [{"role": "user", "content": "hi"}]

    def test_retry_5xx_then_success(self):
        ok = {"choices": [{"message": {"content": "ok", "tool_calls": []}}]}
        calls = []

        def fake_urlopen(req, timeout=None):
            calls.append(req)
            if len(calls) <= 2:
                raise _http_error(req.full_url, 500)
            return _Resp(ok)

        with patch("meowbot.llm.urllib.request.urlopen", side_effect=fake_urlopen), patch(
            "meowbot.llm.time.sleep"
        ) as sleep:
            msg = llm.chat(self.config, self.messages)

        self.assertEqual(msg["content"], "ok")
        self.assertEqual(len(calls), 3)
        self.assertEqual([c.args[0] for c in sleep.call_args_list], [1.0, 3.0])

    def test_401_not_retried(self):
        calls = []

        def fake_urlopen(req, timeout=None):
            calls.append(req)
            raise _http_error(req.full_url, 401)

        with patch("meowbot.llm.urllib.request.urlopen", side_effect=fake_urlopen), patch(
            "meowbot.llm.time.sleep"
        ) as sleep:
            msg = llm.chat(self.config, self.messages)

        self.assertIsNone(msg)
        self.assertEqual(len(calls), 1)
        self.assertFalse(sleep.called)

    def test_reasoning_only_backoff_then_success(self):
        empty = {"choices": [{"message": {"content": "", "reasoning_content": "thinking..."}}]}
        ok = {"choices": [{"message": {"content": "ok", "tool_calls": []}}]}
        payloads = []

        def fake_urlopen(req, timeout=None):
            payloads.append(json.loads(req.data))
            return _Resp(empty if len(payloads) == 1 else ok)

        with patch("meowbot.llm.urllib.request.urlopen", side_effect=fake_urlopen), patch(
            "meowbot.llm.time.sleep"
        ) as sleep:
            msg = llm.chat(self.config, self.messages)

        self.assertEqual(msg["content"], "ok")
        self.assertEqual(len(payloads), 2)
        self.assertEqual(payloads[0]["max_tokens"], 32)
        self.assertEqual(payloads[1]["max_tokens"], 64)
        self.assertEqual([c.args[0] for c in sleep.call_args_list], [llm.REASONING_BACKOFF])

    def test_reasoning_only_twice_degrades_to_next_candidate(self):
        empty = {"choices": [{"message": {"content": "", "reasoning_content": "thinking..."}}]}
        chain = [
            {"provider": "p1", "base_url": "http://p1/v1", "api_key": "k", "model": "m1",
             "max_tokens": 16, "timeout": 5},
            {"provider": "p2", "base_url": "http://p2/v1", "api_key": "k", "model": "m2",
             "max_tokens": 16, "timeout": 5},
        ]
        calls = []

        def fake_urlopen(req, timeout=None):
            calls.append(json.loads(req.data)["model"])
            return _Resp(empty)

        with patch("meowbot.llm.deployments", return_value=chain), patch(
            "meowbot.llm.urllib.request.urlopen", side_effect=fake_urlopen
        ), patch("meowbot.llm.time.sleep") as sleep:
            msg = llm.chat(self.config, self.messages)

        self.assertIsNone(msg)
        self.assertEqual(calls, ["m1", "m1", "m2", "m2"])
        # 每个候选只在第一次空回复后退避一次
        self.assertEqual([c.args[0] for c in sleep.call_args_list],
                         [llm.REASONING_BACKOFF, llm.REASONING_BACKOFF])


if __name__ == "__main__":
    unittest.main()
