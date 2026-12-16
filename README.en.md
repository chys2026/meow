<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="Meow" />
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <a href="https://upchr.github.io/meow/">Docs</a>
  ·
  <a href="https://github.com/upchr/meow/releases/latest">Download</a>
  ·
  <a href="#community">Community</a>
  ·
  <a href="docs/00-目录索引.md">Dev Docs</a>
</p>

# Meow

> **⚠️ AI end-to-end development notice**
> Code, documentation, tests and releases in this project are developed end-to-end with AI assistance, and the author has limited capacity to verify every release. Evaluate upgrade risks yourself: file an issue if you hit a problem, or roll back to an earlier version.

A cross-platform media client: **phone, desktop, TV and NAS share the same sources and playback progress**, with danmaku, live TV, a personal media library, in-app casting and DLNA casting.

One JVM host plus one spider jar serves the browser, Windows / macOS desktop, iOS and Android TV at the same time. The backend loads third-party content sources, aggregates search, danmaku and proxied playback; all clients share the same Vue frontend, with unified features and styling.

> This project ships no content sources. You are responsible for the compliance of what you import. Media, site configs and danmaku all come from third parties and are imported by you; this project only provides playback and loading capabilities.

<p align="center">
  <img src="site/docs/public/screenshots/preview-1.jpg" width="32%" alt="Home · Continue watching and categories" />
  <img src="site/docs/public/screenshots/preview-4.jpg" width="32%" alt="Player · Danmaku and episodes" />
  <img src="site/docs/public/screenshots/preview-2.jpg" width="32%" alt="Search · Multi-source results" />
</p>

```
Browser / PC / TV / phone / NAS ──→ one JVM host + one spider jar + one set of config semantics
                │
                └─→ all clients share the same Vue frontend (features and styling)
```

---

## What it does

| Area | Capability |
|---|---|
| Cross-device state | Favorites, progress, history, watch stats and preferences sync across devices; WebDAV backup and restore |
| Browse & search | Home recommendations, categories, detail pages, aggregated search, search history, favorites and follow-up updates |
| Playback | HLS/DASH, resolved playback, automatic/manual line switching, resume, speed control, intro/outro skip, subtitles, picture-in-picture, DLNA |
| Danmaku & live | Multi-source danmaku fallback, blocking and density control, live channel switching, auto-skip of dead channels, IPTV m3u/txt |
| Library & cache | WebDAV / local / SMB library, poster scraping, single-episode / whole-season offline cache, resumable downloads |
| Sources & config | CatVod spider jar, drpy JS, Apple CMS, multi-repo index, `/config.json` import; site health and disable |
| Settings & AI | Appearance / network / danmaku / playback / search / data maintenance; AI assistant (rules + retrieval + model layer) |
| Client forms | Web: four containers; PC: plugins + built-in MCP; TV: on-device gateway + remote navigation + QR config, and the same APK also installs on Android phones / tablets |

Known limitations:

- **Source freshness**: many playback URLs are bound to client IP and expire within minutes.
- **Line liveness**: upstream sources often die entirely; manual line switching is required.
- **type 0 sources**: need browser-side resolution; the backend has no WebView, so unsupported on Web.
- **Multiple qualities**: only a "try another quality" option on the playback-failure page; no persistent selector.
- **Some projectors**: aggregated search may crash on Android 9 / armeabi-v7a devices; not fixed yet.

---

## Download & install

All installers are on [GitHub Releases · latest](https://github.com/upchr/meow/releases/latest) (`latest` always points to the newest release). Pick by device (the docs site is in Chinese):

| Device | What to get | How to install |
|---|---|---|
| NAS / server / browser | Nothing to download: run the backend with Docker, open `http://<host>:30010` | [Web Docker](https://upchr.github.io/meow/guide/web-docker.html) |
| fnOS (Feiniu) | `MeowTV_01_fnos_x86_*.fpk` / `MeowTV_01_fnos_arm_*.fpk` | [fnOS guide](https://upchr.github.io/meow/guide/fnos.html) |
| Windows | `MeowTV_04_win_setup_*.exe` (installer) / `MeowTV_04_win_portable_*.zip` (portable) | [PC guide](https://upchr.github.io/meow/guide/pc.html) |
| macOS | `MeowTV_05_macos_arm64_*.dmg` (Apple silicon) / `MeowTV_05_macos_x64_*.dmg` (Intel) | [macOS guide](https://upchr.github.io/meow/guide/macos.html) |
| iPhone / iPad | `MeowTV_03_ios_*.ipa` (unsigned; self-sign required) | [iPhone / iPad guide](https://upchr.github.io/meow/guide/ios.html) |
| Android TV / projector / phone | `MeowTV_02_tv_*.apk` | [TV guide](https://upchr.github.io/meow/guide/tv.html) |

Not sure which one? See [Quick start · choose a route](https://upchr.github.io/meow/guide/quick-start.html). Full asset list and checksums: [Downloads & versions](https://upchr.github.io/meow/reference/downloads.html).

> After startup, import your own source config in Settings; the project ships no sources.

For build, source-pack and deployment details, see the [docs site](https://upchr.github.io/meow/).

---

## Source packs

Source packs are prepared by you; the repo ships no site config, spider jar or third-party token. Supported: CatVod / TVBox / Fongmi spider jars, drpy `.js`, Apple CMS direct, multi-repo index and `/config.json`.

Ready-made aggregated sources, source-service mirrors, import steps and validation scripts:

- [Import source pack](https://upchr.github.io/meow/guide/source-pack.html)
- [Source service & ecosystem](https://upchr.github.io/meow/ecosystem/source-service.html)
- [`deploy/source-pack/`](deploy/source-pack/README.md)

---

## Repository layout

```
meow/
├── client/          frontend + desktop shell + TV shell
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 shell
│   ├── apps/tv/        Android WebView shell + on-device ExoPlayer + local jar execution
│   └── brand/          single source of icons (SVG) + generation scripts
├── server/          backend host, drpy runtime, plugin builds
├── site/            docs site (VitePress)
├── deploy/          Docker, compose, standalone and release scripts
└── data/            runtime data mount
```

`node_modules/`, `build/`, `data/` and other local artifacts are not committed.

---

## Acknowledgements & upstream

This project stands on the shoulders of these open-source projects. They are grouped by how their work is used; each licence and attribution belongs to its original authors.

### A. Code derived from / embedded components

The following projects' code or build output is included directly in this project (some are under copyleft terms that apply when you redistribute derivatives):

| Project | Used for | License |
|---|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | `com/github/catvod/` derived source and QuickJS wrapper, TV contract (nine fields of `/config.json`, `spider;md5` semantics) | GPL-3.0 |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | Danmaku aggregation protocol and binary payloads, two-stage danmaku fetch | AGPL-3.0 |
| [FongMi/CatVodSpider](https://github.com/FongMi/CatVodSpider) | spider jar class structure and `Class.forName` dynamic loading model | — |
| [pxb1988/dex2jar](https://github.com/pxb1988/dex2jar) | dex→class conversion for loading external source packs on the JVM (`Dex2Jvm` and bundled tools) | Apache-2.0 |

<details>
<summary><strong>B. Third-party runtimes distributed with packages</strong> (click to expand)</summary>

The following runtime binaries are distributed with the installers of each client (taken from upstream releases or built with upstream scripts); this project does not modify their licence terms:

| Project | Used for | License |
|---|---|---|
| [Oct4Pie/lib-openjdk-9-ios](https://github.com/Oct4Pie/lib-openjdk-9-ios) | iOS JVM (OpenJDK 9 Zero static library), forked from openjdk/mobile | GPLv2+CPE |
| [openjdk/mobile](https://github.com/openjdk/mobile) | Upstream source of the JVM above | Dual licence |
| [nodejs-mobile/nodejs-mobile](https://github.com/nodejs-mobile/nodejs-mobile) | TV `:node` process and iOS drpy / danmaku runtime | MIT |
| [beeware/Python-Apple-support](https://github.com/beeware/Python-Apple-support) | Prebuilt CPython for iOS / TV (`.py` extension sources) | PSF |
| [videolan/vlc](https://github.com/videolan/vlc) | iOS native player MobileVLCKit | LGPL |

> Full licences and notices for the runtimes shipped with each client are in `client/apps/ios/THIRD-PARTY-NOTICES.md`.

</details>

<details>
<summary><strong>C. Read-only references</strong> (click to expand)</summary>

The following projects are used only as protocol / contract / interaction references, not as runtime dependencies; the public repo contains none of their source:

| Project | Referenced for |
|---|---|
| [xyoye/DanDanPlayForAndroid](https://github.com/xyoye/DanDanPlayForAndroid) | Danmaku track scheduling and density control |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | Line selection rules and season-aware filtering ideas |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | User-scoped storage interface ideas |
| [orion-lib/OrionTV](https://github.com/orion-lib/OrionTV) | Three-level TV back-key semantics, long-press repeat, control-bar visibility |
| [l429609201/misaka_danmu_server](https://github.com/l429609201/misaka_danmu_server) | Danmaku service protocol comparison |
| [motao123/webtv](https://github.com/motao123/webtv) | Android client source management, live TV and drpy support comparison |
| [Nwflower/Reims-Go](https://github.com/Nwflower/Reims-Go) | macOS virtual build machine setup |
| [XingYunStar/NapCatQQ](https://github.com/XingYunStar/NapCatQQ) | QQ group bot approach (deployed separately, not in this repo) |

> Thanks to all the projects above, and to the many open-source works that provided reference without individual attribution.

</details>

---

## License

This project is open source under [GNU General Public License v3.0](LICENSE) (GPL-3.0-only):

- Free to use, modify and distribute, including commercial use.
- When distributing, you must provide the corresponding source code, retain copyright and license notices, and license derivative works under the same license.
- The "猫窝 / Meow" name and icons are not covered by the GPL; modified versions must use a different name and icon.
- This project ships no content sources; you are responsible for the compliance of what you import.

---

## Community

For usage questions and bug reports, scan the QR code to join 猫窝 MeowTV (QQ group: 93217947), or [click to join the group chat](https://qm.qq.com/q/jSIVeE6uAw):

<p align="center">
  <img src="docs/qq-group.png" width="300" alt="MeowTV QQ group QR code (group 93217947)" />
</p>

---

## ⭐ Star history

<p align="center">
  <a href="https://star-history.com/#upchr/meow&Date">
    <img src="https://api.star-history.com/svg?repos=upchr/meow&type=Date" alt="Star History Chart" width="760">
  </a>
</p>
