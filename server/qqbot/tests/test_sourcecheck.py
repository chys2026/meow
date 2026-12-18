from __future__ import annotations

import io
import json
import sys
import tempfile
import threading
import unittest
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import sourcecheck  # noqa: E402


class _Handler(BaseHTTPRequestHandler):
    routes: dict[str, tuple[bytes, str]] = {}

    def do_GET(self):
        item = self.routes.get(self.path.split("?", 1)[0])
        if not item:
            self.send_error(404)
            return
        data, ctype = item
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class SourceCheckTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        # 一个假 dex（只验“识别为 dex”，不验 class 解析）
        dex = b"dex\n035\x00" + b"\x00" * 120
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("classes.dex", dex)
            z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        self.jar = buf.getvalue()
        self.jar_path = "/spider.jar"
        self.jar_md5 = sourcecheck._md5(self.jar)
        _Handler.routes[self.jar_path] = (self.jar, "application/java-archive")

    def config(self, **extra):
        cfg = {
            "spider": f"{self.base}{self.jar_path};md5;{self.jar_md5}",
            "sites": [
                {"key": "a", "api": "csp_AppRJ"},
                {"key": "b", "api": "csp_Gulu"},
                {"key": "c", "api": "https://example.com/api.php/provide/vod"},
                {"key": "d", "api": f"{self.base}/rule.py"},
            ],
        }
        cfg.update(extra)
        data = json.dumps(cfg, ensure_ascii=False).encode()
        _Handler.routes["/api.json"] = (data, "application/json")
        return f"{self.base}/api.json"

    def inspector(self, **kwargs):
        cfg = SimpleNamespace(
            issue_repo="upchr/meow",
            source_check_enabled=True,
            source_check_timeout=5,
            source_check_max_mb=4,
            source_check_daily_user=10,
            source_check_daily_group=20,
            source_check_cooldown=0,
        )
        return sourcecheck.SourceInspector(cfg, **kwargs)

    def test_detect_source_request(self):
        self.assertEqual(sourcecheck.detect_source_request("https://a.test/api.json 这个源能否兼容").url,
                         "https://a.test/api.json")
        adj = sourcecheck.detect_source_request(
            "https://9280.kstore.vip/newwex.json这个源  初中课堂，高中课堂，能解析显示，点进去播放黑屏，源是正常的"
        )
        self.assertEqual(adj.url, "https://9280.kstore.vip/newwex.json")
        self.assertEqual(sourcecheck.detect_source_request("这个源能不能用").url, "")
        self.assertIsNone(sourcecheck.detect_source_request("https://a.test/video 好看吗"))
        self.assertIsNone(sourcecheck.detect_source_request("导入源包"))
        self.assertFalse(sourcecheck.looks_deep("转码很卡怎么办"))
        self.assertTrue(sourcecheck.looks_deep("缺少 spider 类"))

    def test_fetch_chinese_path_is_percent_encoded(self):
        _Handler.routes["/%E4%B8%AD%E6%96%87.json"] = (b'{"sites":[]}', "application/json")
        result = sourcecheck.SafeFetcher(timeout=5, allow_private=True).fetch(
            self.base + "/中文.json"
        )
        self.assertEqual(result.content_type, "application/json")
        self.assertIn(b"sites", result.data)

    def test_config_and_dex_verdict(self):
        url = self.config()
        report = self.inspector(allow_private=True).inspect(url, "g", "u")
        self.assertEqual(report.meta.get("status"), "source_check")
        self.assertIn("4 站", report.text)
        self.assertIn("csp_ 2", report.text)
        self.assertIn("py 1", report.text)
        self.assertIn("TV / Fongmi", report.text)
        self.assertIn("Web / PC / Docker", report.text)
        self.assertIn("dex", report.text)

    def test_sites_only_is_risk_and_has_issue(self):
        data = json.dumps({"sites": [{"key": "a", "api": "csp_AppRJ"}]}).encode()
        _Handler.routes["/sites.json"] = (data, "application/json")
        report = self.inspector(allow_private=True).inspect(self.base + "/sites.json", "g", "u")
        self.assertIn("依赖当前基础包", report.text)
        self.assertTrue(report.issue_url.startswith("https://github.com/upchr/meow/issues/new?"))

    def test_md5_mismatch_warns(self):
        url = self.config(spider=f"{self.base}{self.jar_path};md5;{'0' * 32}")
        report = self.inspector(allow_private=True).inspect(url, "g", "u")
        self.assertIn("md5 不对", report.text)

    def test_private_url_blocked(self):
        with self.assertRaises(sourcecheck.SourceError):
            sourcecheck.SafeFetcher(timeout=2, allow_private=False).fetch(self.base + "/api.json")

    def test_fake_ip_allowed_but_private_still_blocked(self):
        import ipaddress

        self.assertTrue(sourcecheck._public_or_fake_ip(ipaddress.ip_address("198.18.0.7")))
        self.assertTrue(sourcecheck._public_or_fake_ip(ipaddress.ip_address("140.82.112.3")))
        self.assertFalse(sourcecheck._public_or_fake_ip(ipaddress.ip_address("127.0.0.1")))
        self.assertFalse(sourcecheck._public_or_fake_ip(ipaddress.ip_address("10.0.0.1")))
        self.assertFalse(sourcecheck._public_or_fake_ip(ipaddress.ip_address("192.168.1.20")))
        self.assertFalse(sourcecheck._public_or_fake_ip(ipaddress.ip_address("169.254.169.254")))

    def test_size_limit(self):
        data = b"x" * 2048
        _Handler.routes["/big.json"] = (data, "application/json")
        with self.assertRaises(sourcecheck.SourceError):
            sourcecheck.SafeFetcher(timeout=2, max_bytes=1024, allow_private=True).fetch(
                self.base + "/big.json"
            )

    def test_rate_limit(self):
        cfg = SimpleNamespace(
            issue_repo="upchr/meow", source_check_enabled=True, source_check_timeout=5,
            source_check_max_mb=4, source_check_daily_user=1, source_check_daily_group=10,
            source_check_cooldown=0,
        )
        ins = sourcecheck.SourceInspector(cfg, allow_private=True)
        self.config()
        a = ins.inspect(self.base + "/api.json", "g", "u")
        b = ins.inspect(self.base + "/api.json?x=1", "g", "u")
        self.assertTrue(a.ok)
        self.assertFalse(b.ok)
        self.assertIn("今天你已查了", b.text)

    def test_issue_url_redacts_query(self):
        issue = self.inspector()._issue("x", "https://a.test/api.json?token=secret", "md5", "v", "")
        decoded = __import__("urllib.parse", fromlist=["unquote"]).unquote(issue)
        self.assertIn("a.test", decoded)
        self.assertNotIn("secret", decoded)
        self.assertLess(len(issue), 500)


class DexTest(unittest.TestCase):
    @staticmethod
    def _mini_dex(descriptor: str) -> bytes:
        raw = descriptor.encode("utf-8")
        units = len(descriptor.encode("utf-16-le")) // 2
        if units >= 128:
            raise ValueError("test descriptor too long")
        sdata = bytes([units]) + raw + b"\x00"
        header = bytearray(0x98)
        header[0:8] = b"dex\n035\x00"
        header[32:36] = (0x98 + len(sdata)).to_bytes(4, "little")
        header[36:40] = (0x70).to_bytes(4, "little")
        header[40:44] = (0x12345678).to_bytes(4, "little")
        header[56:60] = (1).to_bytes(4, "little")
        header[60:64] = (0x70).to_bytes(4, "little")
        header[64:68] = (1).to_bytes(4, "little")
        header[68:72] = (0x74).to_bytes(4, "little")
        header[96:100] = (1).to_bytes(4, "little")
        header[100:104] = (0x78).to_bytes(4, "little")
        header[104:108] = (len(sdata)).to_bytes(4, "little")
        header[108:112] = (0x98).to_bytes(4, "little")
        header[0x70:0x74] = (0x98).to_bytes(4, "little")  # string_ids[0]
        header[0x74:0x78] = (0).to_bytes(4, "little")     # type_ids[0]
        header[0x78:0x98] = b"\x00" * 32                   # class_defs[0]: class_idx=0
        return bytes(header) + sdata

    def test_valid_dex_non_ascii(self):
        info = sourcecheck.parse_dex_classes(
            self._mini_dex("Lcom/github/catvod/bean/bili/测试;")
        )
        self.assertEqual(info.classes, 1)
        self.assertEqual(info.non_ascii, 1)

    def test_valid_dex_csp(self):
        info = sourcecheck.parse_dex_classes(
            self._mini_dex("Lcom/github/catvod/spider/Test;")
        )
        self.assertEqual(info.csp_classes, 1)
        self.assertEqual(info.non_ascii, 0)

    def test_invalid_dex(self):
        self.assertIsNone(sourcecheck.parse_dex_classes(b"not a dex"))
        self.assertIsNone(sourcecheck.parse_dex_classes(b"dex\n035\x00"))


if __name__ == "__main__":
    unittest.main()