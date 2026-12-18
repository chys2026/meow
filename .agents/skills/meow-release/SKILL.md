---
name: meow-release
description: 发布猫窝新版本时使用：打 release tag、跑 CI 发版、写更新说明、验证并出报告、等待维护者 Publish 指令后再发布、重发/补发资产、核对 packages.json 与 fnOS 索引。用户说“发版/发个版/打 tag/出新资产/提交推送并 tag”时先读本技能。
---

# 猫窝发版

本技能只做**路由和门禁**。完整契约在 `deploy/README.md`（唯一操作手册），
本技能不复制它；两者冲突以 `deploy/README.md` 和代码为准。

## 先确认三件事（缺一不可）

1. **用户明确要求发版**。不要主动打任何 tag（tag 会触发全量 CI，见 `AGENTS.md §5.0`）。
2. **版本号**：用户明确给了就用 `bump-version.ps1 -Version x.y.z`；**没给就由 AI 运行
   `bump-version.ps1 -Next` 按当前 patch 自动顺延**（如 `1.5.14 → 1.5.15`），
   不手改、不停下来问版本号。
3. **Publish 默认不做**：除非用户当轮明确说“发版后 publish / 发布 Release”，
   AI 正常做到 **tag → CI 建 draft → 验证 → 出报告** 即停，等维护者审核并给 Publish 指令。
   只打 tag 不 Publish，客户端和飞牛收不到更新；是否执行 Publish 必须等明确指令。

## 版本号与更新说明

```powershell
./deploy/scripts/bump-version.ps1 -Check                 # 校验一致性
./deploy/scripts/bump-version.ps1 -Next                  # 未指定版本：patch +1 自动顺延
./deploy/scripts/bump-version.ps1 -Version 1.2.17        # 用户明确指定版本时
```

- **禁止手改版本号**。脚本清单之外还有运行期读 `VERSION` 的（ApiServer/meowd），
  单独 grep 必漏。
- `CHANGELOG.md` 顶部写 `## x.y.z` 小节：`1. 2. 3.` 编号、每条 ≤60 字、≤10 条、
  **面向用户**（不写类名/内部实现名/`fix:`；禁 `drpy`/`hppSources`/`manifest`/`Range`/`熔断`/
  `Guard`/`jar`/`javac`/`fix(`/`commit`/`PR` 等开发术语，`verify.ps1` 会拦格式与禁词）。
- **禁止把 `git log` 技术标题直接搬进 CHANGELOG**；更新说明只写“用户能感知的变化”，
  内部技术摘要写到 `tmp/<日期>-<主题>/git-log-*.txt` 或验证报告。
- **取数兜底**（`sync-packages.ps1` 的 `Get-ReleaseNotes`）：CHANGELOG 小节优先；
  缺节才用 `git log <上一个发版 tag>..<main 最新>` 里的 `feat/fix/perf`（最多 8 条，
  终点优先 `origin/main` → 本地 `main` → `HEAD`）；再没有才用模板串。
- **站点更新日志页**由 `site/scripts/sync-docs.mjs` 从 CHANGELOG 生成、**只列有发版 tag
  的版本**。`pages.yml` **只监听 tag**（用户 2026-11-19 口径）：发版 tag
  （`release-v*` / `fpk-v*` / `tv-v*` / `pc-v*` / `plugins-v*` / `tv-plugins-v*` / `ipa-v*`）
  顺带重建；纯文档改动打 `site-*` tag 单独重建（不进版本列表）。不随 main 推送重建；
  漏了重建就 `gh workflow run pages.yml`。

## 标准流程（CI 发版）

```powershell
./deploy/scripts/verify.ps1 -Fast        # 13 项门禁，必须全绿
```

`verify.ps1` 里包含**载荷契约覆盖**审计：源目录新增文件既没 `include` 也没
`exclude` 会直接红。构建后还会自动跑 `verify-payloads.ps1 -ArtifactDir`，
CI 缓存命中和 Release 继承资产之后也会跑；**不要用“a/b 会话说验过了”替代**。
文件集真源与新增文件操作见 `deploy/payloads/README.md`。

```powershell
# 写 CHANGELOG + bump 版本
git status --short                       # ★ 先看有没有并行会话的改动
git add <本次文件>                        # ★ 不要无脑 git add -A
git commit -m "chore(release): x.y.z"
git push origin main
git tag -a release-vx.y.z -m "release x.y.z"
git push origin release-vx.y.z           # 触发 release.yml
gh run list --limit 5                    # 找到 release 那次
gh run watch <run-id> --exit-status
```

CI 成功后是 **draft**。**默认在这里停**：

1. 验证：可以用当前开着的 MuMu TV（如 `.76`），或直接启动 dev server/浏览器；
   按本次改动面选择最小可信验证并记录证据（验证了什么、没验证什么）。
2. 输出发版报告：版本、tag、commit、CI run、draft 资产清单、验证结果/未验证项。
3. **停下等维护者审核并给 Publish 指令**，不要自行发布。

只有维护者明确要求 publish（例如“发版后 publish / 发布 Release”）时才执行：

```bash
gh release view release-vx.y.z --json isDraft,assets -q '.assets[].name'
gh release edit release-vx.y.z --draft=false --latest
```

发布后 `release: published` 会再跑两个 workflow：
`sync-packages`（写 `updates` 分支 `packages.json`）和 `fpk` 的
`index-after-publish`（写 FnDepot `fnpack.json` + 主仓 `fpk-updates` 分支 `fpk.json`）。

## tag 选择

| tag | 用途 | 建 Release |
|---|---|---|
| `release-v*` | 全量（PC + TV + 插件 + Docker + fpk 两条） | draft |
| `tv-v*` / `pc-v*` / `plugins-v*` / `tv-plugins-v*` | 单链补发 | draft |
| `fpk-v*` | 单独补 fpk | draft（仅单链） |
| `docker-v*` | 只推镜像 | 不建 Release（重发优先用 workflow_dispatch） |
| `v*`（无前缀） | 只是版本标记 | 不触发 CI |

- 全量 `release-v*` 已经包含 fpk（workflow_call），**不需要再补 `fpk-v*`**。
- `tv-node` 属于 `tv-plugins-v*`，不在 PC `plugins-v*` 里。
- 前缀后面必须紧跟数字，`tv-verify-*` 这类名字不会触发。

## 发布后必查（三索引 + 资产）

一条命令（仓库根目录，依赖 `git` + `gh`）：

```bash
python .agents/skills/meow-release/scripts/check-release-indexes.py <version>
```

它检查：
1. `updates` 分支 `packages.json`：meow-pc / meow-tv / apiserver = 目标版本
2. FnDepot `fnpack.json`：`apps.meowtv.releases` 含目标版本（键 = 应用中心 appName，1.4.0 起）
3. 主仓 `fpk-updates` 分支 `fpk.json`：`apps.meow.releases` 含目标版本（旧客户端协议键，不要改）

任一项 FAIL 就不要宣布发版完成。手工排查时用：

```bash
git fetch origin updates && git show origin/updates:packages.json | head -c 400
gh api repos/upchr/FnDepot/contents/fnpack.json -H 'Accept: application/vnd.github.raw' | head -c 400
git fetch origin fpk-updates && git show origin/fpk-updates:fpk.json | head -c 400
```

资产至少应包含：Windows `MeowTV_04_win_setup_*.exe` / `MeowTV_04_win_portable_*.zip`、TV `MeowTV_02_tv_*.apk`、
`MeowTV_01_fnos_x86_<版本>.fpk` + `_arm.fpk`、iOS `MeowTV_03_ios_*.ipa`、
macOS `MeowTV_05_macos_<arch>_*.dmg`、`MeowTV_04_win_*.zip` / `MeowTV_05_macos_*-*.zip` 插件、`SHA256SUMS.txt`。
发现漏项：单链补 tag（`tv-v*`/`pc-v*`/`fpk-v*`）→ 再 Publish。

## 不发 CI 的路线（本地，零额度）

```powershell
./deploy/scripts/release.ps1 -Plan       # 只看会做什么
./deploy/scripts/release.ps1             # 本地构建，产物落 release/vx.y.z/
./deploy/scripts/release.ps1 -Publish    # 构建 + 建无前缀 tag + draft Release
```

`-Publish` 建的是 `v*`（不触发 CI），**仍要人工 Publish**。需要先 commit 源码，
它只让 tag 指向当前 HEAD。

## 会重复踩的坑

- **默认不要 Publish**：AI 做到 draft + 验证 + 报告就停；除非维护者当轮明确要求 publish/发布 Release。
- **发版窗口**：先推 main，等 `warm-cache` / `warm-cache-macos` 完成并确认无进行中任务后再推
  `release-v*` tag；不要 main + tag 连着推；同一 tag 只推一次。
- **发布测试门禁**：`release.yml` 的 `ci` job 会调用 `ci.yml`（前端 build/vue-tsc/vitest、后端 javac、
  dex2jar、drpy test）；`publish` 需要它 success，不能绕过。
- **CHANGELOG 只写用户语言**：禁止内部开发术语，`verify.ps1` 会拦截；不要用 git log 标题直接当文案。
- **draft 忘 Publish**（仅在维护者已明确给 publish 指令时相关）：资产对 API 不可见，客户端永远“已是最新”。
- **Publish 必须显式 `--latest`**：裸 API PATCH 只翻 `draft=false` 不带 `make_latest` 时，GitHub 会保留旧 Latest（2026-12-15 1.5.12 踩过：徽章仍挂 1.5.11，`/releases/latest` 与 `releases/latest/download/...` 全指旧版）。发完必须复核：`gh api repos/<o>/<r>/releases/latest --jq .tag_name` 应等于目标版本。
- **`actions/cache` 按 ref 隔离**：新 tag 首次跑是冷启动，慢属正常；
  插件缓存 key 含 `client/package.json` 版本号 → **每版必 miss**。
- **同版本重打包守卫**：同 tag 重跑会因 `size 校验失败` 被挡；用新版本号或
  dispatch 只重跑索引，不要手改索引。
- **并行会话**：`git add -A` 会把别人的未提交改动带进来；先 `git status --short`
  逐个 `git add`。
- **CHANGELOG 第一条版本**必须是要发的版本，`verify.ps1` 只检查最上面那一节。
- **keystore**（`client/apps/tv/*.jks`、`keystore.properties`）绝不入库。
- **`.env` 里的版本**被 bump 改但常被 gitignore，别以为漏改。
- **tag 建在 commit 之后**：先 commit 再 tag，否则 tag 指向旧代码。

## 更多细节

- 完整契约、产物矩阵、历史耗时：`deploy/README.md`
- 构建单元唯一真源：`deploy/units.json`
- 发版门禁实现：`deploy/scripts/verify.ps1`
- 客户端更新源与清单读取：`site/docs/dev/build-release.md`
- 需要发完版做真机验收：读 `.agents/skills/meow-control/SKILL.md`
