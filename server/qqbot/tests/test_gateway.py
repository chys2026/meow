from __future__ import annotations

import asyncio
import sys
import threading
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.gateway import GatewayController  # noqa: E402


class FakeRecent:
    def __init__(self):
        self.closed = False

    def close(self):
        self.closed = True


class FakeClient:
    def __init__(self):
        self.started = threading.Event()
        self.finished = threading.Event()
        self.recent = FakeRecent()

    def run(self, appid, secret):
        loop = asyncio.get_event_loop()
        self.started.set()
        try:
            loop.run_until_complete(asyncio.sleep(3600))
        finally:
            self.finished.set()


class FakeStatus:
    def __init__(self):
        self.ready = False
        self.paused = False

    def gateway(self, ready):
        self.ready = bool(ready)

    def gateway_pause(self, paused):
        self.paused = bool(paused)
        if paused:
            self.ready = False


class GatewayControllerTest(unittest.TestCase):
    def test_start_stop_restart(self):
        made = []

        def factory():
            client = FakeClient()
            made.append(client)
            return client

        status = FakeStatus()
        ctl = GatewayController(factory, "app", "secret", status)
        self.assertTrue(ctl.start())
        deadline = time.time() + 3
        while not made and time.time() < deadline:
            time.sleep(0.02)
        self.assertTrue(made, "factory 未被调用")
        self.assertTrue(made[0].started.wait(3))
        self.assertTrue(ctl.running())
        self.assertFalse(status.paused)
        self.assertTrue(ctl.stop())
        self.assertFalse(ctl.running())
        self.assertTrue(status.paused)
        self.assertTrue(made[0].finished.wait(3))
        self.assertTrue(made[0].recent.closed)

        # 同一控制器可以再次启动一个新客户端
        self.assertTrue(ctl.start())
        deadline = time.time() + 3
        while len(made) < 2 and time.time() < deadline:
            time.sleep(0.02)
        self.assertEqual(len(made), 2)
        self.assertTrue(made[1].started.wait(3))
        self.assertFalse(status.paused)
        self.assertTrue(ctl.stop())
        self.assertEqual(len(made), 2)


if __name__ == "__main__":
    unittest.main()
