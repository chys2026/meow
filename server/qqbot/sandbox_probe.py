#!/usr/bin/env python3
"""k3s 隔离沙箱探针控制器（只读探测，不接触仓库/分支）。

运行在 meow-sandbox 命名空间内，仅拥有该命名空间内创建/删除 Job、读 Pod 日志的权限。
POST /probe 根据 mode 创建一个固定镜像、固定命令、受限安全上下文的短命 Job，
等待结果后立刻删除 Job 并返回结构化结论。

安全边界：
  - 不接受任意命令/镜像/环境变量；容器命令由本服务固定拼装；
  - Job 禁 ServiceAccount Token、非 root、只读根文件系统、无 hostPath/docker.sock；
  - 输入只允许 mode/url/keyword/text/platform，且有长度上限；
  - Job 启动后先等待网络策略同步，再由公网出口访问；内网地址由网络策略 + SafeFetcher 拦截。
"""
from __future__ import annotations

import json
import logging
import os
import secrets
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("sandbox-probe")

SA_DIR = Path("/var/run/secrets/kubernetes.io/serviceaccount")
NS_FILE = SA_DIR / "namespace"
TOKEN_FILE = SA_DIR / "token"
CA_FILE = SA_DIR / "ca.crt"

MODE_ARGS = {
    "diagnose": ["--mode", "diagnose"],
    "source": ["--mode", "source"],
    "search": ["--mode", "search"],
    "play": ["--mode", "play"],
}
MODE_NEEDS_URL = {"source", "search"}
MODE_NEEDS_TEXT = {"diagnose"}
MAX_CONCURRENT = int(os.environ.get("SANDBOX_MAX_CONCURRENT", "2") or 2)
JOB_TTL_SECONDS = int(os.environ.get("SANDBOX_JOB_TTL", "60") or 60)
JOB_DEADLINE_SECONDS = int(os.environ.get("SANDBOX_JOB_DEADLINE", "70") or 70)
PROBE_WAIT_SECONDS = int(os.environ.get("SANDBOX_REQUEST_TIMEOUT", "85") or 85)
IMAGE = os.environ.get(
    "SANDBOX_PROBE_IMAGE",
    "harbor.chrmjj.fun:18888/1ms/meow-sandbox-probe:latest",
)
WAIT_SECONDS = float(os.environ.get("SANDBOX_NETPOL_WAIT", "6") or 6)
AUTH_TOKEN = str(os.environ.get("SANDBOX_PROBE_TOKEN") or "").strip()


class K8sError(RuntimeError):
    pass


class K8s:
    def __init__(self) -> None:
        self.host = os.environ.get("KUBERNETES_SERVICE_HOST", "kubernetes.default.svc")
        self.port = os.environ.get("KUBERNETES_SERVICE_PORT", "443")
        try:
            self.namespace = NS_FILE.read_text(encoding="utf-8").strip() or "meow-sandbox"
        except OSError:
            self.namespace = os.environ.get("POD_NAMESPACE", "meow-sandbox")
        self._ssl = None
        if CA_FILE.exists():
            self._ssl = ssl.create_default_context(cafile=str(CA_FILE))

    def _token(self) -> str:
        return TOKEN_FILE.read_text(encoding="utf-8").strip()

    def request(self, method: str, path: str, body=None, timeout: float = 20.0):
        url = f"https://{self.host}:{self.port}{path}"
        data = None
        headers = {"Authorization": f"Bearer {self._token()}", "Accept": "application/json"}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout, context=self._ssl) as resp:
                raw = resp.read()
                if not raw:
                    return {}
                try:
                    return json.loads(raw.decode("utf-8"))
                except Exception:
                    return {"_raw": raw.decode("utf-8", "replace")}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", "replace")
            raise K8sError(f"{method} {path} -> HTTP {exc.code}: {raw[:300]}") from exc
        except Exception as exc:  # noqa: BLE001
            raise K8sError(f"{method} {path} 请求失败: {type(exc).__name__}: {exc}") from exc


def validate_payload(raw: dict) -> dict:
    if not isinstance(raw, dict):
        raise ValueError("请求体必须是 JSON 对象")
    mode = str(raw.get("mode") or "").strip().lower()
    if mode not in MODE_ARGS:
        raise ValueError("mode 只支持 diagnose/source/search/play")
    url = str(raw.get("url") or "").strip()
    keyword = str(raw.get("keyword") or "").strip()[:80]
    text = str(raw.get("text") or "").strip()[:4000]
    platform = str(raw.get("platform") or "").strip()[:30]
    if len(url) > 2048:
        raise ValueError("url 过长")
    if url:
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme.lower() not in ("http", "https") or not parsed.hostname:
            raise ValueError("url 只支持 http/https 公网地址")
        if any(ch in url for ch in ("\r", "\n", "\x00")):
            raise ValueError("url 含非法字符")
    if mode in MODE_NEEDS_URL and not url:
        raise ValueError(f"{mode} 模式需要 url")
    if mode in MODE_NEEDS_TEXT and not text:
        raise ValueError("diagnose 模式需要 text")
    return {
        "mode": mode,
        "url": url,
        "keyword": keyword,
        "text": text,
        "platform": platform,
    }


def build_job_spec(payload: dict, name: str) -> dict:
    args = list(MODE_ARGS[payload["mode"]])
    if payload["url"]:
        args += ["--url", payload["url"]]
    if payload["keyword"]:
        args += ["--keyword", payload["keyword"]]
    if payload["text"]:
        args += ["--text", payload["text"]]
    if payload["platform"]:
        args += ["--platform", payload["platform"]]
    return {
        "apiVersion": "batch/v1",
        "kind": "Job",
        "metadata": {
            "name": name,
            "labels": {"app": "sandbox-probe-job"},
            "annotations": {"meow.io/probe-mode": payload["mode"]},
        },
        "spec": {
            "backoffLimit": 0,
            "activeDeadlineSeconds": JOB_DEADLINE_SECONDS,
            "ttlSecondsAfterFinished": JOB_TTL_SECONDS,
            "template": {
                "metadata": {"labels": {"app": "sandbox-probe-job"}},
                "spec": {
                    "restartPolicy": "Never",
                    "automountServiceAccountToken": False,
                    "imagePullSecrets": [{"name": "harbor"}],
                    "affinity": {
                        "nodeAffinity": {
                            "requiredDuringSchedulingIgnoredDuringExecution": {
                                "nodeSelectorTerms": [
                                    {
                                        "matchExpressions": [
                                            {
                                                "key": "kubernetes.io/hostname",
                                                "operator": "In",
                                                "values": ["panther0", "panther1", "panther2"],
                                            }
                                        ]
                                    }
                                ]
                            }
                        }
                    },
                    "securityContext": {
                        "runAsNonRoot": True,
                        "runAsUser": 65534,
                        "runAsGroup": 65534,
                        "seccompProfile": {"type": "RuntimeDefault"},
                    },
                    "containers": [
                        {
                            "name": "probe",
                            "image": IMAGE,
                            "imagePullPolicy": "IfNotPresent",
                            "command": ["python", "/app/server/qqbot/sandbox_probe_runner.py"] + args,
                            "env": [
                                {"name": "TZ", "value": "Asia/Shanghai"},
                                {"name": "PYTHONDONTWRITEBYTECODE", "value": "1"},
                                {"name": "SANDBOX_NETPOL_WAIT", "value": str(WAIT_SECONDS)},
                                {
                                    "name": "JAVA_TOOL_OPTIONS",
                                    "value": "-Xms32m -Xmx192m -Djava.awt.headless=true -XX:+UseSerialGC",
                                },
                            ],
                            "securityContext": {
                                "allowPrivilegeEscalation": False,
                                "readOnlyRootFilesystem": True,
                                "capabilities": {"drop": ["ALL"]},
                            },
                            "resources": {
                                "requests": {"cpu": "100m", "memory": "160Mi"},
                                "limits": {"cpu": "1", "memory": "448Mi"},
                            },
                            "volumeMounts": [{"name": "tmp", "mountPath": "/tmp"}],
                        }
                    ],
                    "volumes": [{"name": "tmp", "emptyDir": {"sizeLimit": "64Mi"}}],
                },
            },
        },
    }


def active_jobs(k8s: K8s) -> int:
    data = k8s.request(
        "GET",
        f"/api/v1/namespaces/{k8s.namespace}/pods?"
        + urllib.parse.urlencode({"labelSelector": "app=sandbox-probe-job"}),
    )
    count = 0
    for pod in data.get("items", []) if isinstance(data, dict) else []:
        phase = str(((pod or {}).get("status") or {}).get("phase") or "")
        if phase in ("Pending", "Running"):
            count += 1
    return count


def run_probe(k8s: K8s, payload: dict) -> dict:
    if active_jobs(k8s) >= MAX_CONCURRENT:
        raise RuntimeError("沙箱同时运行的验证任务已达上限，请稍后再试")
    name = "probe-" + uuid.uuid4().hex[:10]
    job = build_job_spec(payload, name)
    started = time.time()
    k8s.request(
        "POST",
        f"/apis/batch/v1/namespaces/{k8s.namespace}/jobs",
        job,
    )
    try:
        deadline = time.time() + PROBE_WAIT_SECONDS
        while time.time() < deadline:
            data = k8s.request(
                "GET",
                f"/apis/batch/v1/namespaces/{k8s.namespace}/jobs/{name}",
            )
            status = data.get("status") or {}
            succeeded = int(status.get("succeeded") or 0)
            failed = int(status.get("failed") or 0)
            if succeeded or failed:
                break
            time.sleep(0.6)
        else:
            raise RuntimeError("等待沙箱任务完成超时")

        pods = k8s.request(
            "GET",
            f"/api/v1/namespaces/{k8s.namespace}/pods?"
            + urllib.parse.urlencode({"labelSelector": f"job-name={name}"}),
        )
        items = pods.get("items") or []
        if not items:
            raise RuntimeError("沙箱任务没有产生 Pod")
        pod_name = str(items[0]["metadata"]["name"])
        phase = str(((items[0].get("status") or {}).get("phase") or ""))
        log_text = k8s.request(
            "GET",
            f"/api/v1/namespaces/{k8s.namespace}/pods/{pod_name}/log?tailLines=200",
        )
        if isinstance(log_text, dict):
            log_text = str(log_text.get("_raw") or "")
        result = parse_result(str(log_text))
        if result is None:
            tail = "\n".join(str(log_text).strip().splitlines()[-8:])
            raise RuntimeError(f"沙箱任务结束但没有结果（phase={phase}）：{tail[:500]}")
        result["job"] = name
        result["elapsed_ms"] = int((time.time() - started) * 1000)
        return result
    finally:
        try:
            k8s.request(
                "DELETE",
                f"/apis/batch/v1/namespaces/{k8s.namespace}/jobs/{name}?"
                + urllib.parse.urlencode({"propagationPolicy": "Background"}),
            )
        except Exception as exc:  # noqa: BLE001
            log.warning("清理沙箱 Job 失败 %s: %s", name, exc)


def parse_result(log_text: str) -> dict | None:
    for line in reversed(log_text.splitlines()):
        line = line.strip()
        if line.startswith("PROBE_RESULT "):
            try:
                payload = json.loads(line[len("PROBE_RESULT "):])
                if isinstance(payload, dict):
                    return payload
            except Exception:
                return None
    return None


def format_summary(result: dict) -> str:
    checks = result.get("checks") or []
    ok = bool(result.get("ok"))
    lines = [f"沙箱验证（{result.get('mode', '')}）：{'通过' if ok else '未通过'}"]
    for item in checks[:12]:
        name = str(item.get("name") or "")
        passed = bool(item.get("ok"))
        detail = str(item.get("detail") or "").replace("\n", " ")[:180]
        lines.append(f"- [{'PASS' if passed else 'FAIL'}] {name}" + (f"：{detail}" if detail else ""))
    return "\n".join(lines)


class Handler(BaseHTTPRequestHandler):
    k8s: K8s

    def log_message(self, fmt, *args):  # noqa: A003
        log.info(fmt, *args)

    def _json(self, status: int, payload: dict) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):  # noqa: N802
        if self.path.split("?")[0] == "/healthz":
            self._json(200, {"ok": True})
            return
        self._json(404, {"ok": False, "error": "not found"})

    def do_POST(self):  # noqa: N802
        if self.path.split("?")[0] != "/probe":
            self._json(404, {"ok": False, "error": "not found"})
            return
        if AUTH_TOKEN:
            auth = str(self.headers.get("Authorization") or "")
            if not secrets.compare_digest(auth, f"Bearer {AUTH_TOKEN}"):
                self._json(401, {"ok": False, "error": "unauthorized"})
                return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            if length <= 0 or length > 64 * 1024:
                raise ValueError("请求体为空或过大")
            raw = json.loads(self.rfile.read(length).decode("utf-8"))
            payload = validate_payload(raw)
        except Exception as exc:  # noqa: BLE001
            self._json(400, {"ok": False, "error": str(exc)})
            return
        try:
            result = run_probe(self.k8s, payload)
            result["summary"] = format_summary(result)
            self._json(200, result)
        except RuntimeError as exc:
            self._json(429 if "上限" in str(exc) else 502, {"ok": False, "error": str(exc)})
        except Exception as exc:  # noqa: BLE001
            log.exception("probe failed")
            self._json(500, {"ok": False, "error": f"{type(exc).__name__}: {exc}"})


def main() -> None:
    if not AUTH_TOKEN:
        log.warning("SANDBOX_PROBE_TOKEN 未设置，/probe 将不校验认证（仅限集群内临时调试）")
    handler = type("BoundHandler", (Handler,), {"k8s": K8s()})
    port = int(os.environ.get("PORT", "8765") or 8765)
    server = ThreadingHTTPServer(("0.0.0.0", port), handler)
    log.info("sandbox-probe listening on :%s namespace=%s", port, handler.k8s.namespace)
    server.serve_forever()


if __name__ == "__main__":
    main()