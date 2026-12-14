<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="Meow" />
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <a href="https://upchr.github.io/meow/">Docs</a>
  ·
  <a href="https://github.com/upchr/meow/releases">Downloads</a>
  ·
  <a href="#community">Community</a>
  ·
  <a href="docs/00-目录索引.md">Dev Docs</a>
</p>

# Meow

> **⚠️ AI end-to-end development notice**
> Code, documentation, tests and releases in this project are developed with AI end-to-end involvement and may contain changes that were not reviewed line by line by a human. Evaluate upgrade risks yourself: back up data, verify in a test environment, and only then use it in production.

A cross-platform media client: **phone, desktop, TV and NAS share the same sources and playback progress**, with danmaku, live TV, a personal media library, in-app casting and DLNA casting.

One JVM host plus one spider jar serves the browser, Windows / macOS desktop, iOS and Android TV at the same time. The backend loads third-party content sources, aggregates search and danmaku, and proxies playback; all clients share the same Vue frontend.

> **This project ships no content sources. You are responsible for the compliance of what you import.**
> Media, site configs and danmaku all come from third parties and are imported by you; this project only provides playback and loading capabilities.

```
Browser / PC / TV / phone / NAS ──→ one JVM host + one spider jar + one set of config semantics
                │
                └─→ all clients share the same Vue frontend (features and styling)
```

The version number is in [`client/package.json`](client/package.json).

---

## Background

Content sources (spiders) are distributed as jars by third parties; every platform used to need its own loader. This project extracts the "host" once and reuses it across all clients:

| Client | Where the backend runs | How spider is loaded |
|---|---|---|
| **Web** | Inside a Docker container (standalone apiserver service) | JVM `classpath` (`Class.forName`) |
| **PC** | A sidecar process started with the app | Same as above |
| **TV** | None (the client executes locally) | `DexClassLoader` |

> **The spider jar and site config come from a "Source Pack"; the repository bundles none of them.**
> - **Single entry**: `config.all.json`, where the top-level `spider` points to a **CatVod dex jar**
>   (a ZIP containing `classes.dex`, URL carrying `;md5;<32 hex>`).
> - **Fongmi / TVBox / Meow TV**: load that dex directly; when a site has no `jar`, fall back to the top-level
>   `spider`, so you don't repeat the jar for every `csp_` site.
> - **Meow JVM** (Docker / PC / self-hosted backend): import the same config directly; without `spiderJvm`
>   the import step runs `Dex2Jvm` to convert dex to class and cache it. `spiderJvm` is an optional
>   JVM optimization / legacy compatibility field, not a required artifact.
> - Rules, validation scripts and OECT source-service deployment: [`deploy/source-pack/`](deploy/source-pack/README.md)
>   and [`deploy/SOURCE_PACK.md`](deploy/SOURCE_PACK.md).
> - Import entry: Web/PC Settings → "Search & Sources" → "Configure Source"; TV Settings → "Local Execution" → fill in the config URL and tap **"Import to device"**;
>   scanning a QR code from your phone pushes the **backend address + config URL** to TV (backend mode).
> - Host the source pack on a private Release / NAS / object storage; the repo keeps only loaders, sample configs and build scripts.
> - **PC installers and public Releases bundle no source pack**: a fresh install is an empty shell; import a source pack to restore jar-based sites.

### Supported source formats

No sources are bundled, but common ecosystem formats can be imported — CatVod / TVBox / Fongmi spider jars, drpy scripts, Apple CMS configs, etc.:

| Format | Loading method |
|---|---|
| CatVod spider jar (`csp_*`) | JVM `Class.forName` / TV `DexClassLoader` |
| drpy `.js` | external Node runtime in `server/drpy` |
| Apple CMS direct (`type: 1`) | fetched via the CMS protocol |
| Multi-repo index (`{"urls":[...]}`) | probes each repo's availability; repo list persists and can be switched with one tap (one active at a time) |
| `/config.json` | CatVod export config; imports sites / live / parse tables |

Sources are prepared by you; the repo ships no site config, spider jar or third-party token.

---

## Repository layout

```
meow/
├── client/          frontend + desktop shell + TV shell
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 shell
│   ├── apps/tv/        Android WebView shell + on-device ExoPlayer + local jar execution
│   └── brand/          single source of icons (SVG) + generation scripts
├── server/          backend host
│   ├── host/src/       ApiServer.java + routes/ + 51 android.* stubs + core/
│   ├── host/libs/      10 public dependency jars (spider.jar must be supplied / imported)
│   ├── drpy/           external drpy Node runtime (packaged as a plugin)
│   ├── plugin-manifests/  plugin manifest templates
│   └── build-plugin*.ps1  plugin builds (fat jar + jlink JRE)
├── site/            docs site (VitePress): guide/ + ecosystem/ + reference/ + dev/
├── deploy/          deployment & release (3 Dockerfiles + 4 compose files, incl. clone-free standalone + scripts)
└── data/            runtime data (apiserver and danmu are mounted separately)
```

`node_modules/`, `build/`, `data/` and other local artifacts are not committed.

---

## Features

Current capabilities (see [Releases](https://github.com/upchr/meow/releases) for specific versions):

| Area | Capability |
|---|---|
| Browse & search | Home recommendations, paginated categories, detail pages, aggregated search (adaptive budget / skip dead sources / result cache), search history, favorites and follow-up updates |
| Playback | HLS/DASH, `parse=1` resolution (type 1/4), manual/auto line switching, resume, 0.5–3x speed, intro/outro/mid-roll skip, episode autoplay, subtitles (SRT/ASS/HLS embedded), PiP, DLNA casting, stall & 404 watchdog |
| Danmaku | Multi-source fallback (configurable order), manual search, block/density/opacity/size/speed, local cache, 60fps canvas, prefetch at credits |
| Live TV | Site aggregation + IPTV m3u/txt, channel switching, auto-skip dead channels, left/right line switching |
| Library & cache | WebDAV / local / SMB library, Range passthrough, on-demand HLS transcode, poster scraping; per-episode/whole-season offline cache, resumable download, offline-first |
| Cross-device state | Favorites / progress / history / watch stats / preferences sync; WebDAV backup & restore (snapshot, not real-time) |
| Sources & config | Multi-repo config import (probe + auto backup), site health / disable / batch management, secure DNS/DoH, drpy JS runtime |
| Settings & AI | Appearance / network / danmaku / playback / search / data maintenance; AI assistant (rules + semantic tools + model layer) |
| Client forms | Web: four containers; PC: plugins + built-in MCP + in-app update; TV: on-device gateway with 41 routes + DexClassLoader + remote navigation + QR config + remote debugging (**the same APK also installs on Android phones / tablets**, with touch portrait layout) |

Known limitations:

- **Source freshness**: many playback URLs are bound to client IP and expire within minutes.
- **Line liveness**: upstream sources often die entirely; manual line switching is required.
- **Sources needing browser resolution (type 0)**: the backend has no WebView; unsupported on Web.
- **Multiple qualities**: only a "try another quality" exit on the playback-failure page; no persistent selector.
- **Projectors (Android 9 / armeabi-v7a)**: aggregated search can still crash the process; unfixed.

---

## Getting started

> After startup, import your own source config in Settings; the project ships no sources.

### Web (Docker, four containers)

**Use published images** (recommended, no source needed):

```bash
cd deploy/docker
cp .env.example .env
docker compose up -d
# open http://localhost:30010 in your browser
```

**Or don't even clone**: download the standalone compose file and start (defaults are inlined, no `.env` needed; data lands in `./data` next to it):

```bash
mkdir meow && cd meow
curl -O https://upchr.github.io/meow/docker-compose.yml
docker compose up -d
```

**Build from source**:

```bash
cd deploy/docker && docker compose -f docker-compose.build.yml up -d --build
```

| Container | Contents | Port |
|---|---|---|
| `web` | nginx + static files (**no JVM**) | 30010 |
| `apiserver` | JVM + spider jar + ffmpeg (**no nginx**) | 30011 (localhost by default) |
| `drpy` | Node runtime for `.js`/drpy sources | 30013 |
| `danmu_api` | Danmaku aggregation (optional) | 30012 (localhost by default) |

Both `web` and `apiserver` include **amd64 + arm64**; Docker picks the host architecture automatically.
Don't drop `drpy`: large configs contain hundreds of `.js` sites, which would all be marked "unavailable" without it.

Need a ready source distribution point (serving `config.all.json` to TV / Fongmi)? Run the community source-service image
`chrplus/meow-sources` (five default repos, 349 site entries / 344 unique, separate version line). See the docs site's "Ready-made source service image" in
[Import Source Pack](https://upchr.github.io/meow/guide/source-pack.html#现成的源服务镜像).

Combine as needed:

```bash
docker compose up -d                             # all four
docker compose up -d apiserver drpy danmu_api    # backend only (for TV / other clients)
docker compose up -d web                         # frontend only (connect to a remote backend)
```

To run only the frontend against another backend: set `MEOW_APISERVER=http://192.0.2.10:30011` in `.env`, then `up -d web`.

### PC

Requires Rust + MinGW (no MSVC):

```bash
rustup toolchain install stable-x86_64-pc-windows-gnu
winget install BrechtSanders.WinLibs.POSIX.UCRT

cd client && pnpm install
cd apps/desktop
powershell -ExecutionPolicy Bypass -File ./build-gnu.ps1 --bundles nsis
```

Output: `client/apps/desktop/src-tauri/target/x86_64-pc-windows-gnu/release/bundle/nsis/`

> Build the backend plugin first (`server/build-plugin.ps1`);
> `tauri.conf.json`'s `bundle.resources` points to `server/build/plugins/apiserver/*`.

### Local development

```bash
# backend (one of two terminals)
cd server && powershell -ExecutionPolicy Bypass -File ./build-plugin.ps1
# or quick version:
cd server/host && ./build.bat && ./start-api.bat      # → 127.0.0.1:9979

# frontend hot reload
cd client && pnpm install && pnpm dev                 # → localhost:5173
```

Vite proxies `/api` to `127.0.0.1:9979`, so there is no CORS issue in the browser.

---

## Reference projects

The following projects are reference-only for protocols, contracts and interactions — not runtime dependencies:

| Project | Referenced for |
|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | TV contract: nine fields of `/config.json`, `spider;md5` semantics, five `ParseJob` modes, three-state `Site` switch |
| [Fongmi/CatVodSpider](https://github.com/Fongmi/CatVodSpider) | spider jar class structure and `Class.forName` dynamic loading model |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | Danmaku aggregation protocol, `SOURCE_ORDER`, two-stage (candidate JSON → XML) |
| [motao123/webtv](https://github.com/motao123/webtv) | Android client source management, live TV and drpy support mechanisms |
| [xyoye/DanDanPlayForAndroid](https://github.com/xyoye/DanDanPlayForAndroid) | Danmaku track scheduling and density control interactions |
| [l429609201/misaka_danmu_server](https://github.com/l429609201/misaka_danmu_server) | Danmaku service protocol differences |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | Line selection rules, season-aware relevance filtering, SSRF normalization (rewritten) |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | Idea of user-scoped storage interfaces (rewritten) |
| [orion-lib/OrionTV](https://github.com/orion-lib/OrionTV) | Three-level TV back-key semantics, long-press repeat, arrow-key blocking while controls are visible |

> These projects are read-only references in private development; the public repo contains none of their source.

---

## Ecosystem links

| Project | Description |
|---|---|
| [youhunwl/TVAPP](https://github.com/youhunwl/TVAPP) | A collection of Android TV box apps — media, live TV, karaoke, tools, games — with TVBox / media-warehouse interface configs |

---

## License

This project is open source under [GNU General Public License v3.0](LICENSE) (GPL-3.0-only):
you may freely use, modify, distribute and use it commercially; when distributing you must provide the corresponding source,
retain copyright and license notices, and license derivative works under the same license.

The "Meow / 猫窝" name and icons are not covered by the GPL; modified versions must use a different name and icon.

This project ships no content sources; you are responsible for the compliance of what you import.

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
