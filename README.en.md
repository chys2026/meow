<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="Meow" />
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <a href="https://github.com/upchr/meow/releases/latest"><img src="https://img.shields.io/github/v/release/upchr/meow?label=release" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/upchr/meow?label=license" alt="License" /></a>
  <img src="https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20iOS%20%7C%20Android%20%7C%20fnOS%20%7C%20Docker-2ea44f" alt="Platforms" />
  <a href="https://github.com/upchr/meow/stargazers"><img src="https://img.shields.io/github/stars/upchr/meow?label=stars" alt="Stars" /></a>
</p>

<p align="center">
  <a href="https://upchr.github.io/meow/">Docs</a>
  ·
  <a href="https://github.com/upchr/meow/releases/latest">Download</a>
  ·
  <a href="https://upchr.github.io/meow/reference/changelog.html">Changelog</a>
  ·
  <a href="https://upchr.github.io/meow/reference/contributing.html">Contributing</a>
  ·
  <a href="#community">Community</a>
  ·
  <a href="docs/00-目录索引.md">Dev Docs</a>
</p>

# Meow

> **AI end-to-end development notice**: code, documentation, tests and releases in this project are developed end-to-end with AI assistance, and the author has limited capacity to verify every release. Evaluate upgrade risks yourself; file an issue or roll back to an earlier version if you hit a problem.

**A cross-platform media client: phone, desktop, TV and NAS share the same sources and playback progress.** Danmaku, live TV, a personal media library, in-app casting and DLNA casting.

- 🎨 **One UI**: the browser, Windows / macOS, iOS and Android TV share a single Vue frontend — identical layout, interactions and settings.
- ⚙️ **One feature set**: playback, danmaku, live TV, library cache and the AI assistant ship across every client together, with no forks.
- 🔌 **One source stack**: the same spider jar and config semantics, and the same source pack loads on every client.

> This project ships no content sources; media, site configs and danmaku are imported by you.

<p align="center">
  <img src="docs/screenshots/readme-home.jpg" width="32%" alt="Home · Continue watching and categories" />
  <img src="docs/screenshots/readme-player.jpg" width="32%" alt="Player · Danmaku and episodes" />
  <img src="docs/screenshots/readme-search.jpg" width="32%" alt="Search · Multi-source results" />
</p>

---

## What it does

1. 🔍 **Find: search every source at once** — Home recommendations, paginated categories and detail pages; aggregated search with result cache and automatic dead-source skipping; search history, favorites and follow-up updates are kept.
2. ▶️ **Play: click and play, auto-switch when stuck** — HLS / DASH and resolved sources; resume, 0.5–3x speed, intro/outro and mid-roll skip, episode autoplay, subtitles (SRT / ASS / embedded), picture-in-picture and DLNA casting.
3. 💬 **Danmaku: multi-source fallback, tuned your way** — Aggregated danmaku falls back automatically and can be searched manually; blocking words, density, opacity, size and speed are adjustable and cached locally.
4. 📺 **Live TV: skip dead channels, switch lines left/right** — Aggregated live sites + IPTV m3u/txt; channel switching, dead-channel skipping and left/right line switching.
5. 🗂️ **Library & offline: your media, even offline** — WebDAV / local / SMB library with poster scraping and on-demand transcoding; per-episode or whole-season cache with resumable downloads and offline-first playback.
6. 🔄 **Same state everywhere: start on phone, finish on TV** — Favorites, progress, history, watch stats and preferences sync across devices; WebDAV snapshot backup and restore.
7. 🤖 **AI assistant: finds media and diagnoses problems** — Queries search, source health, playback URLs, logs and cache to give actionable answers; works locally without a model and scales up when you add one.
8. 🧩 **Every client: one frontend, same experience** — Web (four Docker containers), Windows / macOS desktop (plugins + built-in MCP + in-app updates), iPhone / iPad, Android TV / projector (on-device gateway + remote navigation + QR config; the same APK also installs on phones / tablets), fnOS.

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
| fnOS (Feiniu) | `MeowTV_01_fnos_x86_*.fpk` / `MeowTV_01_fnos_arm_*.fpk` | [fnOS guide](https://upchr.github.io/meow/guide/fnos.html) |
| Android TV / projector / phone | `MeowTV_02_tv_*.apk` | [TV guide](https://upchr.github.io/meow/guide/tv.html) |
| iPhone / iPad | `MeowTV_03_ios_*.ipa` (unsigned; self-sign required) | [iPhone / iPad guide](https://upchr.github.io/meow/guide/ios.html) |
| Windows | `MeowTV_04_win_setup_*.exe` (installer) / `MeowTV_04_win_portable_*.zip` (portable) | [PC guide](https://upchr.github.io/meow/guide/pc.html) |
| macOS | `MeowTV_05_macos_arm64_*.dmg` (Apple silicon) / `MeowTV_05_macos_x64_*.dmg` (Intel) | [macOS guide](https://upchr.github.io/meow/guide/macos.html) |
| NAS / server / browser | Nothing to download: run the backend with Docker, open `http://<host>:30010` | [Web Docker](https://upchr.github.io/meow/guide/web-docker.html) |

Not sure which one? See [Quick start · choose a route](https://upchr.github.io/meow/guide/quick-start.html). Full asset list and checksums: [Downloads & versions](https://upchr.github.io/meow/reference/downloads.html).

> After startup, import your own source config in Settings; the project ships no sources.

For build, source-pack and deployment details, see the [docs site](https://upchr.github.io/meow/).

---

## Source ecosystem & packs

Meow ships no content sources; site configs, spider jars and tokens are prepared, imported and updated by you. Supported source ecosystems and upstream formats:

| Ecosystem | Site form / config | Support | Upstream |
|---|---|---|---|
| 🔌 CatVod / TVBox / Fongmi spiders | `csp_XXX`; `config.json` / `config.all.json` + `spider` jar | dex / class, per-site extension jars, hardened Guard shells and optional `spiderJvm` field | [Fongmi/TV](https://github.com/Fongmi/TV), [FongMi/CatVodSpider](https://github.com/FongMi/CatVodSpider) |
| 🧩 drpy rule sources | `api` ending in `.js` / `.mjs` or prefixed `js:` / `node:` | Executed by the drpy Node runtime (in-app on TV / iOS, or PC / Docker plugin) | [hjdhnx/dr_py](https://github.com/hjdhnx/dr_py) |
| 🐍 Python script sources | `api` ending in `.py` or prefixed `py:` | Executed by pyrt (CPython); TV installs the Python runtime module, iOS bundles it, PC / Docker / fnOS bundle pyrt | — |
| 🎡 Park sources | `park:<key>`, top-level `parkSources` | drpy's built-in Park engine for standard-DOM plugins; `index.json` + per-file downloads | [twobirdsfly/Hentai-Park](https://github.com/twobirdsfly/Hentai-Park) |
| 🧬 HGhubX packs | `hgx:<id>`, top-level `hgxSources` | drpy's built-in HGhubX v1 engine, whole-pack JSON (manifest + code) | [zxsos/HGhubX](https://github.com/zxsos/HGhubX) |
| ⚡ HPP plugins | `hpp:<id>`, top-level `hppSources` | drpy's built-in HPP 1.0 engine, single-file ES modules, supports manifest / plugin directory | [Minireel/HGhub](https://github.com/Minireel/HGhub) (HGhub Plugin Protocol) |
| 🐱 Cat source packs | `index.js.md5` entry (`index.js` / `index.config.js` + remote bundle alongside) | drpy's built-in Cat source engine in an isolated Node worker; expands into standard sites with home / category / search / detail / play / multi-quality; supported on PC / TV / mobile / fnOS / Docker / iOS (Node runtime required) | [qfw66/xiugou-tv](https://github.com/qfw66/xiugou-tv) (`.js.md5` entry format) |
| 🍎 Apple CMS direct | `type: 1`, `api` points to a CMS endpoint (`/api.php/provide/vod`) | Backend calls `ac=list/detail` directly; no spider jar needed | [magicblack/maccms10](https://github.com/magicblack/maccms10) |
| 📦 Multi-repo indexes & source services | `{"urls":[...]}`; static-directory source service | Reading probes every repo and lets you pick one to import; publish `config.all.json` + spider jars + `park-sources/` / `hgx-sources/` / `hpp-sources/`; `config.json` supports image-pack / Base64 wrapping | [Fongmi/TV](https://github.com/Fongmi/TV) `parseDepot` semantics |
| 📺 Live sources | IPTV m3u / txt, site-aggregated live sources | Managed, refreshed and sorted in Settings | — |

Import entry: `Settings → 搜索与源` (Search & Sources): enter the config URL → Read → Confirm import. For TV local execution, start the on-device gateway under `Settings → 本机执行` or use its quick-import section. For Cat sources, enter the `.js.md5` URL directly as the config address; no source service is needed (do not enter `index.js`, which is the bootstrap script).

More docs: [Import source pack](https://upchr.github.io/meow/guide/source-pack.html) · [Source pack & config format](https://upchr.github.io/meow/ecosystem/source-format.html) · [Source service](https://upchr.github.io/meow/ecosystem/source-service.html) · [`deploy/source-pack/`](deploy/source-pack/README.md)

---

## Repository layout

```
meow/
├── client/          frontend + client shells
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 shell (Windows / macOS)
│   ├── apps/tv/        Android WebView shell + on-device ExoPlayer + local jar execution
│   ├── apps/ios/       iOS shell (in-app OpenJDK + the same frontend)
│   ├── apps/fnos/      fnOS suite (meowd + fpk packaging)
│   └── brand/          single source of icons (SVG) + generation scripts
├── server/          backend host, source runtimes, plugin builds
│   ├── host/           ApiServer.java + routes + android.* stubs
│   ├── drpy/           external drpy Node runtime
│   ├── pyrt/           Python source runtime
│   └── qqbot/          QQ group assistant bot (deployed separately)
├── site/            docs site (VitePress)
├── deploy/          Docker, compose, standalone and release scripts
└── data/            runtime data mount
```

`node_modules/`, `build/`, `data/` and other local artifacts are not committed.

<details>
<summary><strong>Local development & build</strong> (click to expand)</summary>

```bash
# Backend: build and start on 127.0.0.1:9979
cd server/host && ./build.bat && ./start-api.bat

# Frontend: Vite proxies /api to 127.0.0.1:9979 by default
cd client && pnpm install && pnpm dev
```

See the [developer docs](https://upchr.github.io/meow/dev/) for architecture, build and deployment details.

</details>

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
| [qfw66/xiugou-tv](https://github.com/qfw66/xiugou-tv) | Cat source `.js.md5` bundle entry format and play / config protocol reference |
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

For usage questions and bug reports, join 猫窝 MeowTV (QQ group 93217947), or [click to join the group chat](https://qm.qq.com/q/jSIVeE6uAw). If you find it useful, a Star ⭐ is appreciated.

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
