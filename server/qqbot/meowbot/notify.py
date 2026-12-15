"""发版通知：轮询 GitHub Releases（Atom + 资产直链），不依赖 GitHub API。

为什么不用 API：容器出口共享 IP，未认证 60 次/小时已经被打满（403）。
Atom feed 和 release 资产直链走 CDN，5 分钟一次没有配额问题。

为什么以 packages.json 资产为准：CI 先建 draft，Publish 后 sync-packages
才把 packages.json 挂到 release；draft 阶段该资产 404，天然不会误报。
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from datetime import date
from pathlib import Path

from .autoanswer import in_quiet

log = logging.getLogger("meowbot.notify")

_ATOM_ID = re.compile(r"<id>tag:github\.com,2008:Repository/\d+/([^<]+)</id>")
_VERSION = re.compile(r"release-v(\d+\.\d+\.\d+)")


@dataclass(frozen=True)
class ReleaseInfo:
    version: str
    tag: str
    ready: bool
    notes: list[str] = field(default_factory=list)


def version_tuple(text: str) -> tuple[int, int, int]:
    m = re.search(r"(\d+)\.(\d+)\.(\d+)", text or "")
    return tuple(int(x) for x in m.groups()) if m else (0, 0, 0)


def parse_release_tags(atom_xml: str) -> list[str]:
    tags = _ATOM_ID.findall(atom_xml or "")
    found = []
    for tag in tags:
        if tag.startswith("release-v") and _VERSION.fullmatch(tag):
            found.append(tag)
    return found


def _get(url: str, timeout: int = 20) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "meow-qqbot"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def _notes(packages: dict) -> list[str]:
    pkgs = packages.get("packages") or {}
    for key in ("meow-pc", "meow-tv"):
        desc = str((pkgs.get(key) or {}).get("desc") or "").strip()
        if not desc:
            continue
        lines = [line.strip() for line in desc.splitlines() if line.strip()]
        lines = [re.sub(r"^\d+[.、]\s*", "", line) for line in lines]
        # 上限跟 CHANGELOG 的 10 条对齐：截断太短会让群里看到的条目比应用内少。
        return lines[:10]
    return []


def _fetch_mirror(config) -> ReleaseInfo | None:
    """Atom/资产被墙时的兜底：updates 分支清单（sync-packages 已生成）。"""
    repo = config.notify_repo
    for url in (
        f"https://cdn.jsdelivr.net/gh/{repo}@updates/packages.json",
        f"https://raw.githubusercontent.com/{repo}/updates/packages.json",
    ):
        try:
            data = json.loads(_get(url).decode("utf-8"))
            tag = str(data.get("source_tag") or "")
            if not tag.startswith("release-v") or not _VERSION.fullmatch(tag):
                continue
            version = ".".join(str(x) for x in version_tuple(tag))
            return ReleaseInfo(version, tag, True, _notes(data))
        except Exception as exc:
            log.warning("镜像清单失败 %s：%s", url, exc)
    return None


def fetch_releases(config, since_version: str = "0.0.0") -> tuple[list[ReleaseInfo], ReleaseInfo | None]:
    """返回 (待通知的已就绪版本，升序, 最新版本状态)。"""
    repo = config.notify_repo
    since = version_tuple(since_version)
    try:
        atom = _get(f"https://github.com/{repo}/releases.atom").decode("utf-8", "ignore")
    except Exception as exc:
        log.warning("Atom 获取失败，尝试镜像：%s", exc)
        mirror = _fetch_mirror(config)
        if mirror and version_tuple(mirror.version) > since:
            return [mirror], mirror
        return [], mirror
    tags = sorted(set(parse_release_tags(atom)), key=version_tuple)
    if not tags:
        mirror = _fetch_mirror(config)
        if mirror and version_tuple(mirror.version) > since:
            return [mirror], mirror
        return [], mirror

    infos: list[ReleaseInfo] = []
    for tag in tags:
        ver = version_tuple(tag)
        if ver <= since:
            continue
        version_text = ".".join(str(x) for x in ver)
        asset_url = f"https://github.com/{repo}/releases/download/{tag}/packages.json"
        try:
            raw = _get(asset_url)
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                infos.append(ReleaseInfo(version_text, tag, False, []))
                continue
            raise
        data = json.loads(raw.decode("utf-8"))
        infos.append(ReleaseInfo(version_text, tag, True, _notes(data)))

    ready = [info for info in infos if info.ready]
    latest = max(infos, key=lambda x: version_tuple(x.version)) if infos else None
    return ready, latest


def fetch_release(config) -> ReleaseInfo | None:
    """兼容单版本调用：返回最新版本状态。"""
    ready, latest = fetch_releases(config, "0.0.0")
    return latest or (ready[-1] if ready else None)


def build_message(config, release: ReleaseInfo, at_all: bool, links: bool | None = None) -> str:
    if links is None:
        links = bool(getattr(config, "notify_links", False))
    head = "<qqbot-at-everyone /> " if at_all else ""
    notes = release.notes or ["本次更新详见更新日志。"]
    body = "\n".join(f"{i}. {line}" for i, line in enumerate(notes, 1))
    if links:
        base = config.site_base.rstrip("/")
        tail = (
            f"下载与更新：{base}/reference/downloads.html\n"
            f"完整说明：{base}/reference/changelog.html"
        )
    else:
        tail = "请在猫窝应用内「设置 → 更新」检查；完整说明见应用内更新日志。"
    return f"{head}猫窝 v{release.version} 已发布\n\n{body}\n\n{tail}"


class NotifyState:
    def __init__(self, path: Path, baseline: str):
        self.path = path
        self.last_version = baseline
        self.last_at_all: dict[str, str] = {}
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            self.last_version = str(data.get("last_version") or baseline)
            self.last_at_all = dict(data.get("last_at_all") or {})
        except (OSError, ValueError):
            pass

    def can_at_all(self, group: str, today: str | None = None) -> bool:
        return self.last_at_all.get(group) != (today or date.today().isoformat())

    def mark_at_all(self, group: str) -> None:
        self.last_at_all[group] = date.today().isoformat()

    def advance(self, version: str) -> None:
        if version_tuple(version) >= version_tuple(self.last_version):
            self.last_version = version

    def save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(
                json.dumps(
                    {"last_version": self.last_version, "last_at_all": self.last_at_all},
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
            tmp.replace(self.path)
        except OSError as exc:
            log.warning("通知状态写入失败：%s", exc)


class Notifier:
    def __init__(self, config, status, settings=None):
        self.config = config
        self.status = status
        self.settings = settings
        self.state = NotifyState(config.notify_state, config.notify_baseline)

    def _value(self, key: str, default):
        if self.settings is None:
            return default
        try:
            return self.settings.value(key)
        except Exception:
            return default

    def _enabled(self) -> bool:
        return bool(self._value("notify_enabled", self.config.notify_enabled))

    def _groups(self) -> set[str]:
        raw = str(
            self._value(
                "notify_groups", ",".join(sorted(self.config.notify_groups))
            )
            or ""
        )
        return {
            item.strip()
            for item in raw.replace("，", ",").split(",")
            if item.strip()
        }

    async def run(self, send):
        log.info(
            "发版通知启动：轮询 %ss，基线 v%s，@all=%s，免打扰=%s",
            self.config.notify_poll,
            self.config.notify_baseline,
            bool(self._value("notify_at_all", self.config.notify_at_all)),
            self._value("notify_quiet", self.config.notify_quiet) or "无",
        )
        await asyncio.sleep(5)
        while True:
            if not self._enabled():
                self.status.notify_poll(self.state.last_version, "")
                await asyncio.sleep(max(60, self.config.notify_poll))
                continue
            groups = self._groups()
            if not groups:
                self.status.notify_poll(self.state.last_version, "")
                await asyncio.sleep(max(60, self.config.notify_poll))
                continue
            try:
                releases, latest = await asyncio.to_thread(
                    fetch_releases, self.config, self.state.last_version
                )
                if latest is None:
                    self.status.notify_poll(self.state.last_version, "")
                elif not latest.ready:
                    self.status.notify_poll(f"{latest.version}（等待 packages.json）", "")
                else:
                    self.status.notify_poll(latest.version, "")

                for release in releases[-1:]:
                    if len(releases) > 1:
                        log.info("检测到 %d 个新版本，只发最新 v%s", len(releases), release.version)
                    sent = await self._send_release(release, send)
                    if sent:
                        self.state.advance(release.version)
                        self.state.save()
            except Exception as exc:
                self.status.notify_poll("", f"{type(exc).__name__}: {exc}")
                log.warning("发版轮询失败：%s", exc)
            await asyncio.sleep(max(60, self.config.notify_poll))

    async def _send_release(self, release: ReleaseInfo, send) -> bool:
        groups = self._groups()
        if not groups:
            return False
        quiet = str(self._value("notify_quiet", self.config.notify_quiet) or "")
        if in_quiet(quiet):
            log.info("发版通知处于免打扰时间（%s），本次跳过", quiet)
            return False
        at_all_setting = bool(
            self._value("notify_at_all", self.config.notify_at_all)
        )
        links = bool(self._value("notify_links", self.config.notify_links))
        sent_any = False
        for group in sorted(groups):
            use_at_all = at_all_setting and self.state.can_at_all(group)
            content = build_message(self.config, release, use_at_all, links=links)
            try:
                await send(group, content)
            except Exception as exc:
                log.warning("发版通知失败 group=%s @all=%s：%s", group, use_at_all, exc)
                if not use_at_all:
                    continue
                try:
                    content = build_message(self.config, release, False, links=links)
                    await send(group, content)
                except Exception as exc2:
                    log.warning("发版通知降级仍失败 group=%s：%s", group, exc2)
                    continue
                use_at_all = False
            if use_at_all:
                self.state.mark_at_all(group)
            self.status.notified(release.version)
            announce = getattr(self.status, "announce", None)
            if announce is not None:
                try:
                    announce.store.record_sent(
                        group=group,
                        text=content,
                        at_all=use_at_all,
                        batch=f"notify-{release.version}",
                        operator="发版通知",
                    )
                except Exception as exc:
                    log.warning("发版通知写群发审计失败 group=%s：%s", group, exc)
            log.info("发版通知已发：v%s -> group=%s（@all=%s）", release.version, group, use_at_all)
            sent_any = True
            await asyncio.sleep(1)
        return sent_any
