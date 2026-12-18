/**
 * 源导入优化 1~8（issue #22，2026-12-02）。
 *
 * 1 站点级相对 jar 绝对化；2 预览暴露顶层 jar；3 jar 冲突禁用并入；
 * 4 历史标「使用中」；5 单站移除；6 可选的整表替换；7 api 变化时清健康记录；
 * 8 预览提示 py/js 运行时缺口。
 *
 * 全部是源码级契约：这些行为藏在导入/历史/站点明细里，typecheck 发现不了。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const REPO = join(__dirname, '..', '..', '..', '..')
const view = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'views', 'SettingsView.vue'),
  'utf8',
)
const api = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'api', 'index.ts'),
  'utf8',
)
const history = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'components', 'common', 'SourceConfigDialog.vue'),
  'utf8',
)
const server = readFileSync(
  join(REPO, 'server', 'host', 'src', 'shared', 'ApiServer.java'),
  'utf8',
)
const push = readFileSync(
  join(REPO, 'client', 'apps', 'tv', 'app', 'src', 'main', 'java', 'com', 'meow', 'tv', 'PushServer.java'),
  'utf8',
)
const setup = readFileSync(
  join(REPO, 'client', 'apps', 'tv', 'app', 'src', 'main', 'java', 'com', 'meow', 'tv', 'SetupActivity.java'),
  'utf8',
)

describe('源导入优化 1~8', () => {
  it('1 站点级相对 jar 会补成绝对 URL', () => {
    expect(server).toContain('if ("jar".equals(k) && v instanceof String)')
    expect(server).toContain('v = resolveUrl(configBase, j);')
  })

  it('2 预览暴露顶层 jar 与 py/js 数量', () => {
    expect(server).toContain('.put("importedSpider", importedSpider)')
    expect(server).toContain('.put("localSpider", localSpider)')
    expect(server).toContain('.put("pySites", pySites)')
    expect(api).toContain('importedSpider?: string')
    expect(view).toContain('cfgPreview.importedSpider')
  })

  it('3 顶层 jar 不同不再禁用并入：新站使用自己的程序包/表', () => {
    expect(view).toContain('const mergeBlocked = computed(')
    expect(view).toContain(':disabled="mergeBlocked"')
    expect(view).toContain('并入（追加）')
    expect(view).toContain('新站会使用它自己的程序包和表')
    expect(view).toContain('cfgPreview.packJvmOnly')
    // 提交路径不再拦截（多包追加由后端下放 jar + _packs 快照）
    expect(view).not.toContain("if (importMode.value === 'merge' && mergeBlocked.value)")
  })

  it('4 历史能标出「使用中」', () => {
    expect(server).toContain('saved.put("_activeUrl", url)')
    expect(server).toContain('o.put("active", active.equals')
    expect(history).toContain('使用中')
  })

  it('5 站点明细可以移除配置里的站（有备份、内置站删不到）', () => {
    expect(server).toContain('"/api/config/site/remove"')
    expect(server).toContain('private static int removeConfigSite(')
    expect(server).toContain('配置里没有这个站（内置站不能删）')
    expect(api).toContain('export async function removeConfigSite(')
    expect(view).toContain('async function removeSite(')
    expect(view).toContain('@click="removeSite(s)"')
  })

  /*
   * 2026-12-04 收敛：切换 = 整套（站点/jar/全局表）跟随配置，并入只追加站点。
   * 不再有"只换一半"的选项，前端固定按 mode 传参；后端逻辑保持可兼容老客户端。
   */
  it('6 切换固定带 jar + 全局表，并入一律不带', () => {
    expect(server).toContain('CONFIG_TABLES_TO_REPLACE_ON_SWITCH')
    expect(server).toContain('if (!isMerge && replaceTables)')
    expect(api).toContain('replaceTables?: boolean')
    expect(view).toContain("replaceSpider: importMode.value === 'replace'")
    expect(view).toContain("replaceTables: importMode.value === 'replace'")
  })

  it('7 key 不变但 api 变了时清掉旧的健康/停用记录', () => {
    expect(server).toContain('pruneHealthForChangedApi(existingSites')
    expect(server).toContain('private static void pruneHealthKeys(')
  })

  it('8 预览提示 py/js 需要运行时组件', () => {
    expect(view).toContain('需要先装对应的「Python / Node 运行时」组件')
  })

  /*
   * 2026-12-04 第三轮：用户口径「用户为什么要做主」「顶层 jar 不该做选择」。
   * 高级选项整块删除：界面不再出现 jar / 全局表复选框，也没有折叠按钮。
   */
  it('9 不再暴露 jar / 全局表 的选择', () => {
    expect(view).not.toContain('高级选项')
    expect(view).not.toContain('showImportAdvanced')
    expect(view).not.toContain('cfgReplaceSpider')
    expect(view).not.toContain('cfgReplaceTables')
    expect(view).not.toContain('v-model="cfgReplaceTables"')
  })

  it('10 预览用一行说明代替开关', () => {
    expect(view).toContain('整份换：站点和全局设置（解析、规则、hosts 等）都跟随这个源')
    expect(view).toContain('它自带的程序包也一起换过来')
    expect(view).toContain('只追加站点：现有 jar 与全局表都不动')
  })

  /*
   * 手机推送页必须同一套语义：手机上切仓 / 导入也不能只换一半。
   */
  it('11 推送页切仓与导入同样成套跟随', () => {
    expect(push).toContain('"replaceTables\\":true')
    expect(push).toContain('切换=站点/jar/全局表整套换')
    expect(setup).toContain('replaceSpider\\":" + full + ",\\"replaceTables\\":" + full')
  })
})
