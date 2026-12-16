#!/usr/bin/env python3
"""端到端 Agent 评测：在真实模型配置下跑 questions.md 的问法。

与 tests/eval.py 只测 BM25 不同，这里走完整 Engine.answer：
- 检查状态（agent / intent / fixed）、调用过的工具、模型标注的依据；
- 用期望文档命中证据/参考链接/命中文档综合判定；
- 模型不可用或 e2e 测试不通过时返回非 0，方便上线前在容器里跑。

用法（在 server/qqbot 下）：
    python tests/eval_agent.py --limit 10
    python tests/eval_agent.py --only "怎么导入源,播不了怎么办"
    python tests/eval_agent.py --min-rate 0.8
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.config import Config  # noqa: E402
from meowbot.engine import Engine  # noqa: E402
from meowbot.facts import Facts  # noqa: E402
from meowbot.retrieve import DocStore  # noqa: E402
from meowbot.session import Sessions  # noqa: E402
from meowbot.settings import SettingsStore  # noqa: E402
from eval import load_cases  # noqa: E402


def _evidence_sources(meta: dict) -> list[str]:
    found = []
    for key in ("evidence",):
        for item in meta.get(key) or []:
            if item not in found:
                found.append(str(item))
    for step in meta.get("tool_trace") or []:
        for item in step.get("sources") or []:
            if item not in found:
                found.append(str(item))
    return found


def _hit(answer, expected: list[str], store: DocStore) -> bool:
    meta = answer.meta or {}
    sources = _evidence_sources(meta)
    top = str(meta.get("top") or "")
    text = answer.text or ""
    for exp in expected:
        if any(exp == s or exp in s for s in sources):
            return True
        if exp and (exp == top or exp in top):
            return True
        html = exp[:-3] + ".html" if exp.endswith(".md") else exp
        if html in text:
            return True
    return False


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--questions", default=str(HERE / "questions.md"))
    parser.add_argument("--limit", type=int, default=0, help="只跑前 N 题（0=全部）")
    parser.add_argument("--only", default="", help="逗号分隔的题目子串，只跑匹配的题")
    parser.add_argument("--min-rate", type=float, default=0.8)
    args = parser.parse_args()

    config = Config.from_env(require_credentials=False)
    faq_root = config.faq_root if Path(config.faq_root).exists() else None
    store = DocStore(
        config.docs_root,
        extra_roots=[faq_root] if faq_root else (),
    )
    facts = Facts(config.group_no, config.site_base, config.version)
    settings_path = Path(config.state_dir) / "settings.sqlite3"
    settings = SettingsStore(settings_path, config) if settings_path.exists() else None
    engine = Engine(
        config, store, facts, settings=settings,
        sessions=Sessions(max_turns=6, ttl=600),
    )

    cases = load_cases(Path(args.questions))
    if args.only.strip():
        needles = [x.strip() for x in args.only.split(",") if x.strip()]
        cases = [c for c in cases if any(n in c[0] for n in needles)]
    if args.limit > 0:
        cases = cases[: args.limit]
    if not cases:
        print("没有可评测的用例")
        return 1

    passed = 0
    for question, expected in cases:
        started = time.monotonic()
        answer = engine.answer(
            "eval", "eval-user", question, allow_source_check=False, remember=False
        )
        ms = int((time.monotonic() - started) * 1000)
        meta = answer.meta or {}
        ok = _hit(answer, expected, store)
        passed += 1 if ok else 0
        status = meta.get("status") or "-"
        tools = meta.get("tools") or "-"
        evidence = ",".join(meta.get("evidence") or []) or "-"
        print(
            f"{'OK  ' if ok else 'MISS'} [{status:<10}] {question:<26} "
            f"tools={tools:<24} evidence={evidence:<36} {ms}ms"
        )
        if not ok:
            print(f"     expect={expected} top={meta.get('top')} text={answer.text[:160]!r}")

    rate = passed / len(cases)
    print(f"\n端到端命中率 {passed}/{len(cases)} = {rate:.0%}（阈值 {args.min_rate:.0%}）")
    return 0 if rate >= args.min_rate else 1


if __name__ == "__main__":
    raise SystemExit(main())