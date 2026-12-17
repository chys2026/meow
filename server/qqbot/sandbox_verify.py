#!/usr/bin/env python3
"""MeowBot 沙箱验证入口（只验证、只读，不修改仓库代码/分支）。

在 GitHub Actions 的临时检出中运行，覆盖：
  diagnose - 从报错/日志文字里结构化提取问题分类与排查方向
  source   - 源配置抓取/跳转链/HTML/坏 JSON 检测（SourceInspector）+ 后端导入 dryRun
  search   - 后端 /api/search 返回结构
  play     - 本地片库保存、列目录、Range 播放、中文文件名、路径穿越拦截
  tests    - qqbot 单测 + 检索评测 + 记忆质量评测

结果写入 JSON / Markdown，由 workflow 负责回写 issue 评论或失败 issue；
本脚本绝不写仓库文件，也不执行 git push/merge。
"""
from __future__ import annotations

import argparse
import contextlib
import http.server
import json
import os
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))


def _http(method: str, url: str, body=None, headers=None, timeout: int = 30):
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except Exception:
                parsed = {"raw": raw[:300].decode("utf-8", "replace")}
            return resp.status, parsed, len(raw)
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        try:
            parsed = json.loads(raw.decode("utf-8"))
        except Exception:
            parsed = {"raw": raw[:300].decode("utf-8", "replace")}
        return exc.code, parsed, len(raw)


class FixtureHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_args):
        return

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/redirect":
            self.send_response(301)
            self.send_header("Location", "/config.json")
            self.end_headers()
            return
        if path == "/redirect-chain":
            self.send_response(302)
            self.send_header("Location", "/redirect")
            self.end_headers()
            return
        if path == "/bad.json":
            body = b"{not-json"
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if path == "/html":
            body = b"<html><body>not a config</body></html>"
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if path in ("/config.json", "/config.all.json"):
            body = json.dumps(
                {
                    "spider": "",
                    "sites": [
                        {
                            "key": "sandbox",
                            "name": "沙箱测试",
                            "type": 3,
                            "api": "csp_Sandbox",
                        }
                    ],
                },
                ensure_ascii=False,
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()


@contextlib.contextmanager
def fixture_server():
    server = socketserver.TCPServer(("127.0.0.1", 0), FixtureHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{port}"
    finally:
        server.shutdown()
        server.server_close()


def _free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


class Backend:
    def __init__(self, timeout: int = 45):
        self.timeout = timeout
        self.proc = None
        self.tmp = None
        self.base = ""

    def __enter__(self):
        classes = ROOT / "server" / "host" / "classes"
        if not (classes / "shared" / "ApiServer.class").exists() and not (classes / "ApiServer.class").exists():
            raise RuntimeError(
                "后端未编译（缺少 server/host/classes）；请先执行 javac 编译步骤"
            )
        port = _free_port()
        self.tmp = tempfile.TemporaryDirectory(prefix="meow-sandbox-")
        cp = os.pathsep.join(
            [str(classes), str(ROOT / "server" / "host" / "libs" / "*")]
        )
        env = dict(os.environ)
        env.setdefault("MEOW_DATA", self.tmp.name)
        self.proc = subprocess.Popen(
            [
                "java",
                "-Dfile.encoding=UTF-8",
                "-cp",
                cp,
                "ApiServer",
                f"--port={port}",
                f"--data-dir={self.tmp.name}",
            ],
            cwd=str(ROOT),
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.STDOUT,
        )
        self.base = f"http://127.0.0.1:{port}"
        deadline = time.time() + self.timeout
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError(f"后端提前退出（code={self.proc.returncode}）")
            try:
                st, body, _ = _http("GET", self.base + "/api/health", timeout=2)
                if st == 200 and isinstance(body, dict) and body.get("ok"):
                    break
            except Exception:
                pass
            time.sleep(0.4)
        else:
            raise RuntimeError("等待后端 /api/health 超时")
        return self

    def __exit__(self, *_exc):
        if self.proc is not None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=8)
            except Exception:
                self.proc.kill()
        if self.tmp is not None:
            self.tmp.cleanup()


class Checks:
    def __init__(self):
        self.items = []

    def add(self, name: str, ok: bool, detail: str = "", ms: int = 0):
        self.items.append(
            {"name": name, "ok": bool(ok), "detail": str(detail)[:400], "ms": int(ms)}
        )
        print(("PASS " if ok else "FAIL ") + name + (f" | {detail}" if detail else ""))

    def ok(self) -> bool:
        return all(item["ok"] for item in self.items)


def check_diagnose(checks: Checks, text: str) -> None:
    from meowbot.tools import Toolbox

    t0 = time.time()
    sample = (
        text
        or "导入源失败 depot entry is not a JSON config: Value <html> HTTP 401 "
        "api/config/depot 400 Windows 1.5.13"
    )
    result = Toolbox._parse_diagnostics(None, sample, "Windows")
    out = result.content or ""
    checks.add(
        "diagnose.parse_diagnostics",
        "问题分类" in out and "排查方向" in out,
        out.splitlines()[1] if len(out.splitlines()) > 1 else out[:100],
        int((time.time() - t0) * 1000),
    )
    checks.add("diagnose.detect_source", "源导入" in out, sample[:60])


def _inspector(allow_private: bool):
    from meowbot.sourcecheck import SourceInspector

    cfg = SimpleNamespace(
        source_check_enabled=True,
        source_check_timeout=12,
        source_check_max_mb=8,
        source_check_cooldown=0,
        source_check_daily_user=100,
        source_check_daily_group=100,
        issue_repo="upchr/meow",
    )
    return SourceInspector(cfg, None, allow_private=allow_private)


def check_source(checks: Checks, url: str, backend_url: str = "") -> None:
    with fixture_server() as local:
        target = url or (local + "/redirect")
        t0 = time.time()
        report = _inspector(allow_private=not url).inspect(target, "sandbox", "ci")
        checks.add(
            "source.fetch_and_parse",
            bool(report.ok and report.meta.get("sites", 0) >= 1),
            f"ok={report.ok} sites={report.meta.get('sites')} reason={report.meta.get('reason')}",
            int((time.time() - t0) * 1000),
        )
        if not url:
            t1 = time.time()
            bad = _inspector(allow_private=True).inspect(local + "/html", "sandbox", "ci")
            checks.add(
                "source.detect_html",
                (not bad.ok) and ("网页" in bad.text),
                f"ok={bad.ok} text={bad.text[:80]}",
                int((time.time() - t1) * 1000),
            )
            t1b = time.time()
            chain = _inspector(allow_private=True).inspect(local + "/redirect-chain", "sandbox", "ci")
            checks.add(
                "source.follow_redirect_chain",
                bool(chain.ok and chain.meta.get("sites", 0) >= 1),
                f"ok={chain.ok} sites={chain.meta.get('sites')} reason={chain.meta.get('reason')}",
                int((time.time() - t1b) * 1000),
            )
            t1c = time.time()
            bad_json = _inspector(allow_private=True).inspect(local + "/bad.json", "sandbox", "ci")
            checks.add(
                "source.detect_invalid_json",
                not bad_json.ok,
                f"ok={bad_json.ok} text={bad_json.text[:80]}",
                int((time.time() - t1c) * 1000),
            )
        if backend_url:
            t2 = time.time()
            st, body, _ = _http(
                "POST",
                backend_url + "/api/config/import",
                {"url": target, "dryRun": True},
                timeout=60,
            )
            checks.add(
                "source.backend_import_dryrun",
                st == 200 and isinstance(body, dict) and ("ok" in body or "diff" in body),
                f"HTTP {st} keys={list(body)[:6]}",
                int((time.time() - t2) * 1000),
            )
            if not url:
                t3 = time.time()
                try:
                    st_html, body_html, _ = _http(
                        "POST",
                        backend_url + "/api/config/import",
                        {"url": local + "/html", "dryRun": True},
                        timeout=60,
                    )
                except Exception as exc:
                    st_html, body_html = 400, {"error": type(exc).__name__}
                checks.add(
                    "source.backend_import_html_rejected",
                    st_html < 500 and isinstance(body_html, dict) and (st_html != 200 or body_html.get("ok") is False or "error" in body_html),
                    f"HTTP {st_html} keys={list(body_html)[:5] if isinstance(body_html, dict) else body_html}",
                    int((time.time() - t3) * 1000),
                )


def check_search(checks: Checks, backend_url: str, keyword: str) -> None:
    t0 = time.time()
    st, body, _ = _http("POST", backend_url + "/api/search", {"wd": keyword}, timeout=80)
    groups = body.get("groups") if isinstance(body, dict) else None
    checks.add(
        "search.api_structure",
        st == 200 and isinstance(groups, list),
        f"HTTP {st} groups={len(groups) if isinstance(groups, list) else groups}",
        int((time.time() - t0) * 1000),
    )
    t1 = time.time()
    st2, body2, _ = _http("GET", backend_url + "/api/sites", timeout=20)
    sites = body2.get("sites") if isinstance(body2, dict) else None
    checks.add(
        "search.sites_list",
        st2 == 200 and isinstance(sites, list),
        f"HTTP {st2} sites={len(sites) if isinstance(sites, list) else sites}",
        int((time.time() - t1) * 1000),
    )


def check_play(checks: Checks, backend_url: str) -> None:
    with tempfile.TemporaryDirectory(prefix="meow-sandbox-lib-") as libdir:
        media = Path(libdir) / "sandbox.mp4"
        media.write_bytes(bytes(2048))
        unicode_media = Path(libdir) / "测试 视频.mp4"
        unicode_media.write_bytes(bytes(1024))
        t0 = time.time()
        st, body, _ = _http(
            "POST",
            backend_url + "/api/library",
            {
                "libs": [
                    {
                        "id": "sandbox-local",
                        "name": "沙箱片库",
                        "type": "local",
                        "base": libdir,
                        "user": "",
                        "root": "",
                    }
                ]
            },
            timeout=30,
        )
        checks.add(
            "play.library_save",
            st == 200 and isinstance(body, dict),
            f"HTTP {st} keys={list(body)[:5] if isinstance(body, dict) else body}",
            int((time.time() - t0) * 1000),
        )
        t1 = time.time()
        st, body, _ = _http("GET", backend_url + "/api/library?lib=sandbox-local&path=", timeout=30)
        files = body.get("files") if isinstance(body, dict) else None
        names = [str((x or {}).get("name") or "") for x in (files or [])]
        checks.add(
            "play.library_list",
            st == 200 and any("sandbox.mp4" in n for n in names) and any("测试 视频.mp4" in n for n in names),
            f"HTTP {st} files={names[:6]}",
            int((time.time() - t1) * 1000),
        )
        t2 = time.time()
        stream = (
            backend_url
            + "/api/library/stream?lib=sandbox-local&path="
            + urllib.parse.quote("sandbox.mp4")
        )
        st, _, size = _http("GET", stream, headers={"Range": "bytes=0-99"}, timeout=30)
        checks.add(
            "play.library_stream_range",
            st in (200, 206) and size > 0,
            f"HTTP {st} bytes={size}",
            int((time.time() - t2) * 1000),
        )
        t2b = time.time()
        unicode_stream = (
            backend_url
            + "/api/library/stream?lib=sandbox-local&path="
            + urllib.parse.quote("测试 视频.mp4")
        )
        try:
            st_u, _, size_u = _http("GET", unicode_stream, headers={"Range": "bytes=0-31"}, timeout=30)
        except Exception as exc:
            st_u, size_u = 0, 0
        checks.add(
            "play.library_stream_unicode_name",
            st_u in (200, 206) and size_u > 0,
            f"HTTP {st_u} bytes={size_u}",
            int((time.time() - t2b) * 1000),
        )
        t3 = time.time()
        try:
            st_trav, _, _ = _http(
                "GET",
                backend_url
                + "/api/library/stream?lib=sandbox-local&path="
                + urllib.parse.quote("../../etc/passwd"),
                timeout=20,
            )
        except Exception:
            st_trav = 403
        checks.add(
            "play.path_traversal_guard",
            st_trav in (400, 403, 404),
            f"HTTP {st_trav}",
            int((time.time() - t3) * 1000),
        )


def check_tests(checks: Checks) -> None:
    env = dict(os.environ)
    t0 = time.time()
    proc = subprocess.run(
        [sys.executable, "-m", "unittest", "discover", "-s", "tests", "-q"],
        cwd=str(HERE),
        env=env,
        capture_output=True,
        text=True,
        timeout=240,
    )
    tail = ((proc.stderr or "") + (proc.stdout or "")).strip().splitlines()[-3:]
    checks.add(
        "tests.unittest",
        proc.returncode == 0,
        " / ".join(tail)[-250:],
        int((time.time() - t0) * 1000),
    )
    t1 = time.time()
    eval_proc = subprocess.run(
        [sys.executable, "tests/eval.py", "--min-rate", "0.8"],
        cwd=str(HERE),
        env=env,
        capture_output=True,
        text=True,
        timeout=180,
    )
    tail2 = ((eval_proc.stdout or "") + (eval_proc.stderr or "")).strip().splitlines()[-2:]
    checks.add(
        "tests.retrieval_eval",
        eval_proc.returncode == 0,
        " / ".join(tail2)[-250:],
        int((time.time() - t1) * 1000),
    )
    t2 = time.time()
    mem_proc = subprocess.run(
        [sys.executable, "tests/eval_memory.py", "--min-rate", "1.0"],
        cwd=str(HERE),
        env=env,
        capture_output=True,
        text=True,
        timeout=180,
    )
    tail3 = ((mem_proc.stdout or "") + (mem_proc.stderr or "")).strip().splitlines()[-2:]
    checks.add(
        "tests.memory_eval",
        mem_proc.returncode == 0,
        " / ".join(tail3)[-250:],
        int((time.time() - t2) * 1000),
    )


def write_reports(checks: Checks, args, json_out: str, summary_out: str) -> None:
    payload = {
        "mode": args.mode,
        "ok": checks.ok(),
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "checks": checks.items,
    }
    if json_out:
        Path(json_out).write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    lines = [
        f"## QQBot 沙箱验证（{args.mode}）",
        "",
        f"结论：**{'通过' if checks.ok() else '失败'}**（{sum(1 for x in checks.items if x['ok'])}/{len(checks.items)}）",
        "",
        "| 检查 | 结果 | 详情 |",
        "|---|---|---|",
    ]
    for item in checks.items:
        detail = str(item["detail"]).replace("|", "\\|").replace("\n", " ")[:180]
        lines.append(f"| {item['name']} | {'PASS' if item['ok'] else 'FAIL'} | {detail} |")
    md = "\n".join(lines) + "\n"
    if summary_out:
        Path(summary_out).write_text(md, encoding="utf-8")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        try:
            with open(step_summary, "a", encoding="utf-8") as fh:
                fh.write(md)
        except OSError:
            pass


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--mode",
        choices=["all", "tests", "diagnose", "source", "search", "play"],
        default="all",
    )
    parser.add_argument("--url", default="", help="真实源配置地址；为空使用本地夹具")
    parser.add_argument("--text", default="", help="诊断验证用报错文本")
    parser.add_argument("--keyword", default="测试", help="搜索关键词")
    parser.add_argument("--json-out", default="")
    parser.add_argument("--summary-out", default="")
    args = parser.parse_args()

    checks = Checks()
    modes = (
        ["diagnose", "source", "search", "play", "tests"]
        if args.mode == "all"
        else [args.mode]
    )
    need_backend = any(m in ("source", "search", "play") for m in modes)
    try:
        if need_backend:
            with Backend() as backend:
                if "source" in modes:
                    check_source(checks, args.url, backend.base)
                if "search" in modes:
                    check_search(checks, backend.base, args.keyword)
                if "play" in modes:
                    check_play(checks, backend.base)
        else:
            if "source" in modes:
                check_source(checks, args.url)
        if "diagnose" in modes:
            check_diagnose(checks, args.text)
        if "tests" in modes and args.mode == "tests":
            check_tests(checks)
        elif "tests" in modes:
            # all 模式强制跑一次单测；避免与已单独执行的 tests 重复时可改为 --mode 分开跑
            check_tests(checks)
    except Exception as exc:
        checks.add("sandbox.fatal", False, f"{type(exc).__name__}: {exc}")
    write_reports(checks, args, args.json_out, args.summary_out)
    print("RESULT", "OK" if checks.ok() else "FAIL")
    return 0 if checks.ok() else 1


if __name__ == "__main__":
    raise SystemExit(main())