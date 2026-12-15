"""网关启停控制器：面板开关控制 botpy 客户端，不重启容器。

为什么不能复用同一个 Client：botpy 1.2.1 的 `Client.close()` 只关 HTTP，不关
WebSocket；`_pool_init` 是阻塞循环。停网关只能取消该线程事件循环里的任务，
让 `async with` 退出并关闭 WS。再次启动必须新建 Client（旧实例的 `_closed` 已置位）。

主线程只做控制器；客户端在独立线程的独立事件循环里跑，面板线程才能随时停/启。
"""

from __future__ import annotations

import asyncio
import logging
import threading
import time

from . import watchdog

log = logging.getLogger("meowbot.gateway")


class GatewayController:
    def __init__(self, factory, appid: str, secret: str, status):
        self._factory = factory
        self._appid = appid
        self._secret = secret
        self._status = status
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._client = None
        self._stopping = False

    def running(self) -> bool:
        thread = self._thread
        return bool(thread and thread.is_alive())

    def start(self) -> bool:
        with self._lock:
            if self._thread and self._thread.is_alive():
                return False
            self._stopping = False
            self._thread = threading.Thread(
                target=self._run, name="gateway-client", daemon=True
            )
        self._status.gateway_pause(False)
        watchdog.set_active(True)
        self._thread.start()
        log.info("网关启动中")
        return True

    def stop(self) -> bool:
        with self._lock:
            thread = self._thread
            self._stopping = True
        # 刚启动时客户端可能还没建好事件循环；给它一点时间拿到 loop 再取消。
        loop = None
        for _ in range(20):
            with self._lock:
                loop = self._loop
            if loop is not None:
                break
            time.sleep(0.1)
        self._status.gateway_pause(True)
        watchdog.set_active(False)
        if loop is not None and not loop.is_closed():
            def cancel_all() -> None:
                current = asyncio.current_task()
                for task in asyncio.all_tasks(loop):
                    if task is not current:
                        task.cancel()

            try:
                loop.call_soon_threadsafe(cancel_all)
            except RuntimeError:
                pass
        if thread is not None:
            thread.join(timeout=6)
            alive = thread.is_alive()
            if alive:
                log.warning("网关线程 6 秒内未退出")
            return not alive
        return True

    def _run(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        client = None
        try:
            with self._lock:
                self._loop = loop
            client = self._factory()
            with self._lock:
                self._client = client
            client.run(appid=self._appid, secret=self._secret)
        except BaseException as exc:
            if not self._stopping:
                log.exception("网关线程异常退出")
            else:
                log.info("网关已停止（%s）", type(exc).__name__)
        finally:
            with self._lock:
                self._client = None
                self._loop = None
                self._thread = None
            self._status.gateway(False)
            if client is not None:
                recent = getattr(client, "recent", None)
                if recent is not None:
                    try:
                        recent.close()
                    except Exception:
                        pass
            try:
                loop.close()
            except Exception:
                pass
            log.info("网关线程已退出")
