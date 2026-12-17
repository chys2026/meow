#!/usr/bin/env python3
"""隔离沙箱 Job 内的单次验证执行器（只读、输出 JSON）。

由 sandbox_probe 控制器以固定镜像 + 固定命令启动，不接受任意命令。
模式：
  diagnose - 解析群友贴出的报错/日志文本
  source   - 检查源配置地址（config/jar/跳转/HTML/坏 JSON）兼容性
  search   - 用源配置地址导入临时后端并按关键词真实搜索
  play     - 本地片库保存/列目录/Range 播放/中文文件名/路径穿越验证
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))


def _summarize_groups(groups) -> list[str]:
    titles: list[str] = []
    if not isinstance(groups, list):
        return titles
    for group in groups[:8]:
        if not isinstance(group, dict):
            continue
        items = group.get("items") or group.get("list") or group.get("videos") or []
        if not isinstance(items, list):
            continue
        for item in items[:3]:
            if not isinstance(item, dict):
                continue
            title = (
                item.get("title")
                or item.get("name")
                or item.get("vod_name")
                or item.get("vodName")
                or ""
            )
            if title:
                titles.append(str(title)[:80])
    return titles


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=["diagnose", "source", "search", "play"], required=True)
    parser.add_argument("--url", default="")
    parser.add_argument("--keyword", default="")
    parser.add_argument("--text", default="")
    parser.add_argument("--platform", default="")
    args = parser.parse_args()

    # 新 Pod 创建后 k3s 网络策略控制器需要几秒下发 iptables 规则；
    # 先等待再发起任何网络访问，避免极短寿命 Job 抢跑绕过隔离。
    wait = float(os.environ.get("SANDBOX_NETPOL_WAIT", "6") or 0)
    if wait > 0:
        time.sleep(wait)

    from sandbox_verify import (
        Backend,
        Checks,
        _http,
        check_diagnose,
        check_play,
        check_source,
    )

    checks = Checks()
    try:
        if args.mode == "diagnose":
            check_diagnose(checks, args.text)
        elif args.mode == "source":
            if not args.url:
                raise ValueError("source 模式需要提供源配置地址 url")
            with Backend(timeout=30) as backend:
                check_source(checks, args.url, backend.base)
        elif args.mode == "search":
            if not args.url:
                raise ValueError("search 模式需要提供源配置地址 url")
            with Backend(timeout=30) as backend:
                t0 = time.time()
                st, body, _ = _http(
                    "POST",
                    backend.base + "/api/config/import",
                    {"url": args.url},
                    timeout=35,
                )
                body_ok = (
                    st == 200
                    and isinstance(body, dict)
                    and not body.get("error")
                )
                checks.add(
                    "probe.config_import",
                    body_ok,
                    f"HTTP {st} keys={list(body)[:6] if isinstance(body, dict) else body}",
                    int((time.time() - t0) * 1000),
                )
                sites: list = []
                if body_ok:
                    t1 = time.time()
                    st_sites, sites_body, _ = _http("GET", backend.base + "/api/sites", timeout=20)
                    raw_sites = sites_body.get("sites") if isinstance(sites_body, dict) else None
                    sites = raw_sites if isinstance(raw_sites, list) else []
                    checks.add(
                        "probe.sites_loaded",
                        st_sites == 200 and len(sites) > 0,
                        f"HTTP {st_sites} sites={len(sites)}",
                        int((time.time() - t1) * 1000),
                    )
                keyword = (args.keyword or "测试").strip()[:80] or "测试"
                t2 = time.time()
                st_search, out, _ = _http(
                    "POST",
                    backend.base + "/api/search",
                    {"wd": keyword},
                    timeout=45,
                )
                groups = out.get("groups") if isinstance(out, dict) else None
                titles = _summarize_groups(groups)
                checks.add(
                    "probe.search",
                    st_search == 200 and isinstance(groups, list),
                    f"HTTP {st_search} groups={len(groups) if isinstance(groups, list) else groups} kw={keyword}",
                    int((time.time() - t2) * 1000),
                )
                checks.add(
                    "probe.search_results",
                    len(titles) > 0,
                    "样例：" + (" / ".join(titles[:6]) if titles else "无结果"),
                    int((time.time() - t2) * 1000),
                )
        elif args.mode == "play":
            with Backend(timeout=30) as backend:
                check_play(checks, backend.base)
    except Exception as exc:  # noqa: BLE001
        checks.add("probe.fatal", False, f"{type(exc).__name__}: {exc}")

    payload = {"ok": checks.ok(), "mode": args.mode, "checks": checks.items}
    print("PROBE_RESULT " + json.dumps(payload, ensure_ascii=False))
    return 0 if checks.ok() else 1


if __name__ == "__main__":
    raise SystemExit(main())