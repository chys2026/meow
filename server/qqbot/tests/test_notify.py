from __future__ import annotations

import asyncio
import json
import sys
import tempfile
import unittest
import urllib.error
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from meowbot import announce, notify, view  # noqa: E402


class NotifyParsingTest(unittest.TestCase):
    def test_version_tuple(self):
        self.assertEqual(notify.version_tuple("release-v1.5.6"), (1, 5, 6))
        self.assertEqual(notify.version_tuple("v1.5.6"), (1, 5, 6))

    def test_parse_release_tags_filters(self):
        atom = """
        <id>tag:github.com,2008:Repository/1/site-2026-12-08</id>
        <id>tag:github.com,2008:Repository/1/release-v1.5.6</id>
        <id>tag:github.com,2008:Repository/1/release-v1.5.5</id>
        <id>tag:github.com,2008:Repository/1/tv-v1.0.0</id>
        """
        self.assertEqual(
            notify.parse_release_tags(atom),
            ["release-v1.5.6", "release-v1.5.5"],
        )

    def test_fetch_releases_backfill(self):
        atom = """
        <id>tag:github.com,2008:Repository/1/release-v1.5.7</id>
        <id>tag:github.com,2008:Repository/1/release-v1.5.6</id>
        <id>tag:github.com,2008:Repository/1/release-v1.5.5</id>
        """
        packages = {"packages": {"meow-pc": {"desc": "1. 修复"}}}

        def fake_get(url):
            return atom.encode() if url.endswith(".atom") else json.dumps(packages).encode()

        config = SimpleNamespace(notify_repo="upchr/meow")
        with patch("meowbot.notify._get", side_effect=fake_get):
            releases, latest = notify.fetch_releases(config, "1.5.5")
        self.assertEqual([r.version for r in releases], ["1.5.6", "1.5.7"])
        self.assertEqual(latest.version, "1.5.7")

    def test_fetch_release_uses_packages_asset(self):
        atom = '<id>tag:github.com,2008:Repository/1/release-v1.5.6</id>'
        packages = {
            "packages": {
                "meow-pc": {"desc": "1. 修复 A\n2. 修复 B"},
            }
        }

        def fake_get(url):
            return atom.encode() if url.endswith(".atom") else json.dumps(packages).encode()

        config = SimpleNamespace(notify_repo="upchr/meow")
        with patch("meowbot.notify._get", side_effect=fake_get):
            release = notify.fetch_release(config)
        self.assertIsNotNone(release)
        self.assertTrue(release.ready)
        self.assertEqual(release.version, "1.5.6")
        self.assertEqual(release.notes, ["修复 A", "修复 B"])

    def test_build_message(self):
        config = SimpleNamespace(site_base="https://upchr.github.io/meow/", notify_links=True)
        release = notify.ReleaseInfo("1.5.6", "release-v1.5.6", True, ["修复 A", "修复 B"])
        text = notify.build_message(config, release, True)
        self.assertTrue(text.startswith("<qqbot-at-everyone /> 猫窝 v1.5.6 已发布"))
        self.assertIn("1. 修复 A", text)
        self.assertIn("downloads.html", text)
        self.assertNotIn(".md", text)
        plain = notify.build_message(config, release, False)
        self.assertFalse(plain.startswith("<qqbot-at-everyone"))

    def test_build_message_without_links(self):
        config = SimpleNamespace(site_base="https://upchr.github.io/meow/")
        release = notify.ReleaseInfo("1.5.6", "release-v1.5.6", True, ["修复 A"])
        text = notify.build_message(config, release, True)
        self.assertNotIn("http", text)
        self.assertIn("应用内", text)

    def test_fetch_release_mirror_on_atom_error(self):
        packages = {
            "source_tag": "release-v1.5.6",
            "packages": {"meow-pc": {"desc": "1. 镜像修复"}},
        }

        def fake_get(url):
            if url.endswith(".atom"):
                raise urllib.error.URLError("blocked")
            if "jsdelivr" in url:
                return json.dumps(packages).encode()
            raise urllib.error.URLError("blocked")

        config = SimpleNamespace(notify_repo="upchr/meow")
        with patch("meowbot.notify._get", side_effect=fake_get):
            release = notify.fetch_release(config)
        self.assertIsNotNone(release)
        self.assertTrue(release.ready)
        self.assertEqual(release.version, "1.5.6")
        self.assertEqual(release.notes, ["镜像修复"])


class NotifyStateTest(unittest.TestCase):
    def test_version_and_at_all_once_per_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.json"
            state = notify.NotifyState(path, "1.5.5")
            state.advance("1.5.6")
            self.assertTrue(state.can_at_all("g1"))
            state.mark_at_all("g1")
            self.assertFalse(state.can_at_all("g1"))
            state.save()

            reloaded = notify.NotifyState(path, "0.0.0")
            self.assertEqual(reloaded.last_version, "1.5.6")
            self.assertFalse(reloaded.can_at_all("g1"))
            self.assertTrue(reloaded.can_at_all("g2"))


class NotifierSettingsTest(unittest.IsolatedAsyncioTestCase):
    async def test_quiet_skips_and_dynamic_groups(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = SimpleNamespace(
                notify_state=Path(tmp) / "notify.json",
                notify_baseline="1.5.5",
                notify_enabled=True,
                notify_groups=frozenset({"g1"}),
                notify_at_all=True,
                notify_links=False,
                notify_quiet="",
                notify_poll=300,
                site_base="https://upchr.github.io/meow/",
            )
            sent = []

            async def send(group, content):
                sent.append((group, content))

            store = announce.AnnouncementStore(Path(tmp) / "announce.sqlite3")
            status = SimpleNamespace(
                notified=lambda version: None,
                notify_poll=lambda *args: None,
                announce=SimpleNamespace(store=store),
            )
            values = {
                "notify_enabled": True,
                "notify_groups": "g1",
                "notify_at_all": True,
                "notify_links": False,
                "notify_quiet": "00:00-23:59",
            }

            class Settings:
                def value(self, key):
                    return values[key]

            notifier = notify.Notifier(cfg, status, settings=Settings())
            release = notify.ReleaseInfo("1.5.7", "release-v1.5.7", True, ["修复"])
            self.assertFalse(await notifier._send_release(release, send))
            self.assertEqual(sent, [])
            values["notify_quiet"] = ""
            self.assertTrue(await notifier._send_release(release, send))
            self.assertEqual(len(sent), 1)
            self.assertTrue(sent[0][1].startswith("<qqbot-at-everyone /> "))
            self.assertIn("猫窝 v1.5.7", sent[0][1])
            rows = store.recent(limit=5)
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["status"], "sent")
            self.assertEqual(rows[0]["operator"], "发版通知")
            self.assertIn("猫窝 v1.5.7", rows[0]["text"])
            store.close()


class ViewTest(unittest.TestCase):
    def test_page_renders(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = SimpleNamespace(
                appid="123",
                version="1.5.6",
                group_allowlist={"g"},
                notify_enabled=True,
                log_path=Path(tmp) / "events.jsonl",
            )
            status = view.Status(config, 61, 100)
            text = view._page(status)
            self.assertIn("MeowBot", text)
            self.assertIn("v1.5.6", text)
            self.assertIn("61", text)


if __name__ == "__main__":
    unittest.main()
