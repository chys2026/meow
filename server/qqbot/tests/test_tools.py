from __future__ import annotations

import dataclasses
import json
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.config import Config  # noqa: E402
from meowbot.engine import Engine  # noqa: E402
from meowbot.facts import Facts  # noqa: E402
from meowbot.retrieve import DocStore  # noqa: E402
from meowbot.tools import Toolbox  # noqa: E402

DOC = """# 片库

## 添加片库
打开片库，选择目录，扫描媒体文件。

## 转码很卡
优先直连播放；卡顿时切换直连或降低码率。
"""


class ToolboxTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        docs = root / "docs"
        code = root / "code"
        docs.mkdir()
        code.mkdir()
        (docs / "guide").mkdir()
        (docs / "guide" / "library.md").write_text(DOC, encoding="utf-8")
        (code / "app.py").write_text("def hello():\n    return 'world'\n", encoding="utf-8")
        self.store = DocStore(docs)
        self.config = SimpleNamespace(
            docs_root=docs,
            code_roots=(code,),
            admin_openids={"admin"},
            top_k=4,
        )
        self.tools = Toolbox(self.config, self.store)

    def tearDown(self):
        self.tmp.cleanup()

    def test_search_docs(self):
        result = self.tools.run("search_docs", '{"query":"转码"}', "u")
        self.assertIn("guide/library.md", result.content)
        self.assertTrue(result.sources)

    def test_read_doc_and_traversal(self):
        result = self.tools.run("read_doc", '{"path":"guide/library.md"}', "u")
        self.assertIn("扫描媒体文件", result.content)
        bad = self.tools.run("read_doc", '{"path":"../secret.md"}', "u")
        self.assertIn("无效", bad.content)

    def test_web_search_and_sandbox_probe_tools(self):
        config = dataclasses.replace(
            Config.from_env(require_credentials=False),
            admin_openids={"admin"},
            search_base_url="http://search.local",
            sandbox_probe_url="http://probe.local",
            sandbox_probe_token="tok",
        )
        tools = Toolbox(config, self.store)
        names = {t["function"]["name"] for t in tools.schemas(False)}
        self.assertIn("web_search", names)
        self.assertIn("sandbox_probe", names)

        class Resp:
            def __init__(self, payload):
                self.payload = json.dumps(payload, ensure_ascii=False).encode("utf-8")

            def __enter__(self):
                return self

            def __exit__(self, *_a):
                return False

            def read(self, *_a):
                return self.payload

        search_payload = {
            "results": [
                {"title": "Meow 文档", "url": "https://upchr.github.io/meow/", "content": "猫窝官方文档"},
            ]
        }
        with patch("meowbot.tools.urllib.request.urlopen", return_value=Resp(search_payload)):
            res = tools._web_search("猫窝 文档")
        self.assertIn("Meow 文档", res.content)
        self.assertEqual(res.sources[0][0], "https://upchr.github.io/meow/")

        probe_payload = {
            "ok": True,
            "mode": "diagnose",
            "summary": "沙箱验证（diagnose）：通过\n- [PASS] diagnose.parse_diagnostics",
        }
        with patch("meowbot.tools.urllib.request.urlopen", return_value=Resp(probe_payload)) as mocked:
            res2 = tools._sandbox_probe({"mode": "diagnose", "text": "导入源失败"}, "", "admin")
        self.assertIn("通过", res2.content)
        req = mocked.call_args[0][0]
        self.assertEqual(req.headers.get("Authorization"), "Bearer tok")
        denied = tools._sandbox_probe({"mode": "diagnose", "text": "导入源失败"}, "", "u")
        self.assertIn("仅维护者可用", denied.content)
        missing = tools._sandbox_probe({"mode": "source"}, "", "u")
        self.assertIn("需要用户提供", missing.content)

    def test_web_fetch_cache_and_fresh_bypass(self):
        calls = {"n": 0}

        def fake_fetch_page(url, **kwargs):
            calls["n"] += 1
            return SimpleNamespace(title="T", url=url, text="网页正文")

        with patch("meowbot.webtool.fetch_page", side_effect=fake_fetch_page):
            r1 = self.tools.run("web_fetch", '{"url":"https://example.com/doc"}', "u", "g")
            r2 = self.tools.run("web_fetch", '{"url":"https://example.com/doc"}', "u", "g")
            self.assertEqual(calls["n"], 1)
            self.assertEqual(r1.content, r2.content)
            r3 = self.tools.run("web_fetch", '{"url":"https://example.com/doc","fresh":true}', "u", "g")
            self.assertEqual(calls["n"], 2)
            # 时间/版本/状态类 URL 自动跳过缓存
            r4 = self.tools.run(
                "web_fetch", '{"url":"https://timeanddate.com/worldclock/china/beijing"}', "u", "g"
            )
            self.assertEqual(calls["n"], 3)

    def test_code_search_public_but_read_admin_only(self):
        # 源码检索对群友开放（只回片段）；读整文件仍只给管理员。
        result = self.tools.run("search_code", '{"query":"hello"}', "u")
        self.assertIn("app.py", result.content)
        denied = self.tools.run("read_code", '{"path":"app.py"}', "u")
        self.assertIn("仅维护者", denied.content)
        admin = self.tools.run("search_code", '{"query":"hello"}', "admin")
        self.assertIn("app.py", admin.content)

    def test_read_code(self):
        result = self.tools.run("read_code", '{"path":"app.py","start":1,"lines":5}', "admin")
        self.assertIn("def hello", result.content)

    def test_search_code_excludes_secret_files(self):
        seen = {}

        def fake_run(cmd, **kwargs):
            seen["cmd"] = cmd
            return SimpleNamespace(stdout="app.py:1: hello")

        with patch("meowbot.tools.shutil.which", return_value="rg"), patch(
            "meowbot.tools.subprocess.run", side_effect=fake_run
        ):
            result = self.tools.run("search_code", '{"query":"hello"}', "admin")
        self.assertIn("app.py", result.content)
        self.assertIn("--glob-case-insensitive", seen["cmd"])
        self.assertIn("!**/.env*", seen["cmd"])
        self.assertIn("!**/*.pem", seen["cmd"])

    def test_search_code_symbol_and_relation_ranking(self):
        code = Path(self.tmp.name) / "code"
        (code / "svc.py").write_text(
            "class SourceService:\n"
            "    def fetch_config(self, url):\n"
            "        return decode_config(url)\n\n"
            "def decode_config(url):\n"
            "    return url\n\n"
            "def run_source(url):\n"
            "    return SourceService().fetch_config(url)\n",
            encoding="utf-8",
        )
        result = self.tools.run("search_code", '{"query":"fetch_config"}', "admin")
        self.assertIn("符号定义", result.content)
        self.assertIn("svc.py", result.content)
        self.assertIn("fetch_config", result.content)
        self.assertIn("调用/引用点", result.content)
        self.assertIn("return SourceService().fetch_config(url)", result.content)

    def test_read_group_context_tool_passes_images(self):
        self.tools.context_provider = lambda group, member, **kw: {
            "text": "群里最近消息：\n- 09:59 群友1：肥猫读不了",
            "images": ["data:image/jpeg;base64,AA=="],
            "image_notes": ["09:58 群友1 的截图（消息 m_img）"],
            "total_images": 1,
        }
        self.tools.begin_turn("g1", "u1", "m_cur")
        result = self.tools.run("read_group_context", '{"max_images":8}', "u1", "g1")
        self.assertIn("肥猫读不了", result.content)
        self.assertIn("09:58 群友1", result.content)
        self.assertEqual(result.images, ["data:image/jpeg;base64,AA=="])

    def test_parse_diagnostics_extracts_client_env_block(self):
        text = (
            "## 猫窝运行环境\\n"
            "端型: TV (Android)\\n"
            "系统: Android 9 (SDK 28)\\n"
            "内核: 4.9.233-perf\\n"
            "架构/位数: arm64 / 64 位\\n"
            "应用版本: 壳 1.5.14（构建 1514） / Web 1.5.14\\n"
            "当前后端: 本机插件后端 · 已连接 · http://127.0.0.1:9979\\n"
            "后端版本: 1.5.14 · Docker 容器\\n"
            "运行时: JS 熔断：closed（未熔断） · PY 能力：不支持\\n"
        )
        result = self.tools.run("parse_diagnostics", '{"text":"' + text.replace('"', '\\"') + '"}', "u1")
        self.assertIn("本机环境", result.content)
        self.assertIn("端型=TV (Android)", result.content)
        self.assertIn("内核=4.9.233-perf", result.content)
        self.assertIn("TV / Android", result.content)
        self.assertIn("1.5.14", result.content)
        self.assertIn("9979", result.content)

    def test_parse_diagnostics_classifies_source_import(self):
        result = self.tools.run(
            "parse_diagnostics",
            '{"text":"depot entry is not a JSON config: Value <html> of type java.lang.String; [POST] /api/config/depot -> 400"}',
            "u1",
        )
        self.assertIn("问题分类：源导入", result.content)
        self.assertIn("html", result.content.lower())

    def test_version_info_mentions_unreleased_fixes(self):
        result = self.tools.run("get_version_info", '{"current":"1.5.13"}', "u1")
        self.assertIn("尚未进入当前发布 tag", result.content)
        self.assertIn("跨协议跳转", result.content)

    def test_read_code_header_clamps_to_new_limit(self):
        code = Path(self.tmp.name) / "code"
        (code / "big.py").write_text(
            "".join(f"line {i}\n" for i in range(1, 601)), encoding="utf-8"
        )
        result = self.tools.run("read_code", '{"path":"big.py","start":1,"lines":999}', "admin")
        self.assertIn("第 1-480 行 / 共 600 行", result.content)
        self.assertIn("后面还有 120 行", result.content)


class AgentTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        (root / "guide").mkdir()
        (root / "guide" / "library.md").write_text(DOC, encoding="utf-8")
        self.config = dataclasses.replace(
            Config.from_env(require_credentials=False),
            llm_api_key="test-key",
            rewrite_enabled=False,
        )
        self.store = DocStore(root)
        self.engine = Engine(self.config, self.store, Facts("1", "https://example.com/", "1.0"))

    def tearDown(self):
        self.tmp.cleanup()

    def test_agent_tool_loop(self):
        first = {
            "content": "",
            "tool_calls": [
                {
                    "id": "c1",
                    "type": "function",
                    "function": {"name": "search_docs", "arguments": '{"query":"转码"}'},
                }
            ],
        }
        second = {"content": "打开片库，选择目录扫描。\n依据：guide/library.md", "tool_calls": []}
        with patch("meowbot.engine.llm.chat", side_effect=[first, second]) as chat:
            answer = self.engine.answer("g", "u", "转码很卡怎么办")
        self.assertEqual(answer.meta["status"], "agent")
        self.assertIn("search_docs", answer.meta["tools"])
        self.assertEqual(answer.meta["evidence"], ["guide/library.md"])
        self.assertTrue(answer.meta["tool_trace"])
        self.assertIn("打开片库", answer.text)
        self.assertIn("参考：", answer.text)
        self.assertNotIn("依据：", answer.text)
        self.assertGreaterEqual(chat.call_count, 2)


if __name__ == "__main__":
    unittest.main()
