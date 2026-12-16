from __future__ import annotations

import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot.attachments import _decode, collect  # noqa: E402


class FakeConfig:
    max_images = 2
    attach_chars = 200
    asr_url = ""
    asr_key = ""
    asr_model = "whisper-1"
    asr_timeout = 5


FILES = {
    "/a.log": "第一行报错\n第二行细节\n".encode("utf-8"),
    "/b.txt": "中文内容".encode("gb18030"),
    "/c.bin": b"\x00\x01\x02",
}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        data = FILES.get(self.path)
        if data is None:
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class AttachmentsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_port}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()

    def test_empty(self):
        bundle = collect(FakeConfig(), [])
        self.assertEqual((bundle.images, bundle.texts, bundle.notes), ([], [], []))

    def test_text_attachment(self):
        bundle = collect(
            FakeConfig(),
            [{"content_type": "text/plain", "url": self.base + "/a.log", "filename": "a.log"}],
        )
        self.assertEqual(len(bundle.texts), 1)
        self.assertIn("第一行报错", bundle.texts[0])
        self.assertIn("附件内容", bundle.prompt_block())

    def test_gbk_decode(self):
        self.assertEqual(_decode("中文内容".encode("gb18030")), "中文内容")

    def test_unknown_type_note(self):
        bundle = collect(
            FakeConfig(),
            [{"content_type": "application/zip", "url": self.base + "/c.bin", "filename": "c.zip"}],
        )
        self.assertEqual(bundle.texts, [])
        self.assertTrue(any(("压缩包" in n or "未解析" in n) for n in bundle.notes))

    def test_voice_without_asr(self):
        bundle = collect(
            FakeConfig(),
            [{"content_type": "voice", "url": self.base + "/a.log", "filename": "v.silk"}],
        )
        self.assertTrue(any("语音" in n for n in bundle.notes))


if __name__ == "__main__":
    unittest.main()


class LocalImageTest(unittest.TestCase):
    def test_local_card_image(self):
        import tempfile

        with tempfile.NamedTemporaryFile(suffix=".png", delete=False) as fh:
            fh.write(b"\x89PNG\r\n\x1a\n" + b"x" * 20)
            path = fh.name
        try:
            bundle = collect(
                FakeConfig(),
                [{"content_type": "image/png", "url": "", "local_path": path, "size": 28}],
            )
            self.assertEqual(len(bundle.images), 1)
            self.assertTrue(bundle.images[0].startswith("data:image/png;base64,"))
        finally:
            Path(path).unlink(missing_ok=True)
