from __future__ import annotations

import io
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import coderelease  # noqa: E402


def make_tar(tag: str, files: dict[str, str]) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tf:
        for name, content in files.items():
            data = content.encode("utf-8")
            info = tarfile.TarInfo(f"meow-{tag}/{name}")
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
    return buf.getvalue()


class CodeReleaseTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name) / "release"
        self.cfg = SimpleNamespace(
            code_release_dir=self.base,
            code_release_repo="upchr/meow",
            code_roots=(self.base / "repo",),
        )

    def test_sync_latest_release_and_preserve_docs_inode(self):
        tag = "release-v1.5.13"
        tar = make_tar(
            tag,
            {
                "README.md": "v1.5.13",
                "client/a.rs": "fn main() {}",
                "site/docs/guide/pc.md": "old",
                "site/docs/old.md": "stale",
                "site/theme/a.js": "x",
            },
        )
        # 模拟已有目录结构（与 bind mount 一致），记录 docs inode
        docs = self.base / "repo" / "site" / "docs"
        docs.mkdir(parents=True)
        inode_before = docs.stat().st_ino
        res = coderelease.sync(self.cfg, tag=tag, tarball=tar)
        self.assertTrue(res["ok"])
        self.assertTrue(res["changed"])
        self.assertEqual(res["tag"], tag)
        repo = self.base / "repo"
        self.assertEqual((repo / "README.md").read_text(encoding="utf-8"), "v1.5.13")
        self.assertTrue((repo / "client" / "a.rs").exists())
        self.assertEqual((docs / "guide" / "pc.md").read_text(encoding="utf-8"), "old")
        self.assertEqual(docs.stat().st_ino, inode_before)
        st = coderelease.status(self.cfg)
        self.assertTrue(st["enabled"])
        self.assertEqual(st["tag"], tag)
        self.assertTrue(st["ok"])
        self.assertGreater(st["files"], 0)

    def test_sync_replaces_old_files(self):
        self.assertIsNotNone(
            coderelease.sync(
                self.cfg,
                tag="release-v1.5.13",
                tarball=make_tar(
                    "release-v1.5.13",
                    {"README.md": "a", "site/docs/a.md": "one"},
                ),
            )
        )
        res = coderelease.sync(
            self.cfg,
            tag="release-v1.5.14",
            tarball=make_tar(
                "release-v1.5.14",
                {"README.md": "b", "site/docs/b.md": "two"},
            ),
        )
        self.assertTrue(res["changed"])
        repo = self.base / "repo"
        self.assertEqual((repo / "README.md").read_text(encoding="utf-8"), "b")
        self.assertFalse((repo / "site" / "docs" / "a.md").exists())
        self.assertEqual((repo / "site" / "docs" / "b.md").read_text(encoding="utf-8"), "two")

    def test_rejects_non_release_tag_and_records_error(self):
        with self.assertRaises(ValueError):
            coderelease.sync(self.cfg, tag="main", tarball=b"")
        st = coderelease.status(self.cfg)
        self.assertFalse(st["ok"])
        self.assertIn("release-v", st["error"])

    def test_rejects_path_traversal_in_tarball(self):
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as tf:
            data = b"bad"
            info = tarfile.TarInfo("meow-release-v1.5.13/../../etc/passwd")
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
        with self.assertRaises(ValueError):
            coderelease.sync(self.cfg, tag="release-v1.5.13", tarball=buf.getvalue())


if __name__ == "__main__":
    unittest.main()