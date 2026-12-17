"""模型调用与后台维护观测测试。"""

from __future__ import annotations

import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import llm, operations  # noqa: E402
from meowbot.analytics import MetricsStore  # noqa: E402


class ObservabilityTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.metrics = MetricsStore(Path(self.tmp.name) / "analytics.sqlite3")
        self.addCleanup(self._cleanup)

    def _cleanup(self):
        try:
            llm.set_call_observer(None)
        except Exception:
            pass
        self.metrics.close()
        self.tmp.cleanup()

    def test_model_call_stats_by_task(self):
        for _ in range(3):
            self.metrics.record_model_call(task="gate", provider="p", model="m", ok=True, ms=100)
        self.metrics.record_model_call(task="gate", provider="p", model="m", ok=False, ms=300, error="HTTP 500")
        self.metrics.record_model_call(task="chat", provider="p2", model="m2", ok=True, ms=50, fallback=True)
        stats = self.metrics.model_call_stats(hours=24)
        by_task = {t["task"]: t for t in stats["tasks"]}
        self.assertEqual(stats["total"], 5)
        self.assertEqual(by_task["gate"]["count"], 4)
        self.assertEqual(by_task["gate"]["ok"], 3)
        self.assertEqual(by_task["gate"]["failed"], 1)
        self.assertEqual(by_task["gate"]["ok_rate"], 0.75)
        self.assertEqual(by_task["chat"]["fallback"], 1)

    def test_background_calls_today_and_history(self):
        for task in ("summarize", "consolidate", "conflict", "judge", "chat", "gate"):
            self.metrics.record_model_call(task=task, provider="p", model="m", ok=True, ms=10)
        self.assertEqual(self.metrics.background_calls_today(), 4)
        self.metrics.record_maintenance("topics", True, 50, {"updated": 1})
        hist = self.metrics.maintenance_history(days=7)
        self.assertEqual(len(hist), 1)
        self.assertEqual(hist[0]["kind"], "topics")

    def test_maintenance_status_keeps_latest_per_kind(self):
        self.metrics.record_maintenance("consolidate", True, 100, {"sessions": 1})
        self.metrics.record_maintenance("consolidate", False, 200, {"error": "Timeout"})
        self.metrics.record_maintenance("hourly", True, 300, {"maintenance": {"pruned": 1}})
        rows = {r["kind"]: r for r in self.metrics.maintenance_status()}
        self.assertFalse(rows["consolidate"]["ok"])
        self.assertEqual(rows["consolidate"]["detail"]["error"], "Timeout")
        self.assertTrue(rows["hourly"]["ok"])

    def test_llm_chat_notifies_observer_with_task_and_fallback(self):
        calls = []
        llm.set_call_observer(lambda **kw: calls.append(kw))
        cfg = SimpleNamespace(
            llm_base_url="http://x", llm_api_key="k", llm_model="m",
            llm_timeout=5, llm_max_tokens=100, llm_providers="", llm_config="",
            llm_route_models="", llm_strategy="provider_first",
        )
        deps = [
            {"provider": "p1", "model": "m1", "base_url": "http://x/v1", "api_key": "k",
             "timeout": 5, "max_tokens": 100},
            {"provider": "p2", "model": "m2", "base_url": "http://x/v1", "api_key": "k",
             "timeout": 5, "max_tokens": 100},
        ]
        responses = [RuntimeError("down"), {"choices": [{"message": {"content": "ok"}}]}]
        def fake_post(*args, **kwargs):
            item = responses.pop(0)
            if isinstance(item, Exception):
                raise item
            return item
        with patch("meowbot.llm.deployments", return_value=deps), patch(
            "meowbot.llm._post_chat", side_effect=fake_post
        ):
            msg = llm.chat(cfg, [{"role": "user", "content": "hi"}], task="gate", retry=False)
        self.assertEqual(msg["content"], "ok")
        self.assertEqual(len(calls), 1)
        call = calls[0]
        self.assertEqual(call["task"], "gate")
        self.assertTrue(call["ok"])
        self.assertTrue(call["fallback"])
        self.assertEqual(call["provider"], "p2")
        self.assertGreaterEqual(call["ms"], 0)

    def test_health_snapshot_warns_failed_or_stale_maintenance(self):
        self.metrics.record_maintenance("consolidate", False, 100, {"error": "Bad"})
        self.metrics.record_maintenance("hourly", True, 100, {})
        # 手动把 hourly 时间推老，验证 2 小时未运行告警
        with self.metrics._lock:
            self.metrics._db.execute("UPDATE maintenance_runs SET ts=? WHERE kind='hourly'", (time.time() - 3 * 3600,))
            self.metrics._db.commit()
        status = SimpleNamespace(gateway_ready=True, gateway_paused=False, last_event_at=time.time(), engine=None)
        health = operations.health_snapshot(status, outbox=None, metrics=self.metrics, memory=None)
        self.assertTrue(any("consolidate" in w for w in health["warnings"]))
        self.assertTrue(any("2 小时" in w for w in health["warnings"]))


if __name__ == "__main__":
    unittest.main()