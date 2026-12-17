import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

/**
 * 片库 Alist / OpenList 类型（2026-12-17）。
 *
 * 重点锁三类东西：① 协议端点与鉴权（token 放 Authorization、sign 现取、分页）；
 * ② 流代理（Range 透传 + 探测/转码走内部回环流）；③ 凭据不回显、留空 = 不改。
 */
const HERE = dirname(fileURLToPath(import.meta.url))
const ROOT = join(HERE, '..', 'src')
/** 仓库根：web/tests → web → apps → client → root */
const REPO = join(HERE, '..', '..', '..', '..')

function src(rel: string): string {
  return readFileSync(join(ROOT, rel), 'utf8')
}

function repo(rel: string): string {
  return readFileSync(join(REPO, rel), 'utf8')
}

describe('后端：Alist / OpenList 协议实现', () => {
  const lib = repo('server/host/src/shared/core/Library.java')

  it('browse 分派到 listAlist，readText 也认 alist（.strm 直链）', () => {
    expect(lib).toContain('if ("alist".equals(type)) return listAlist(lib, rel);')
    const iRead = lib.indexOf('} else if ("alist".equals(type)) {')
    expect(iRead).toBeGreaterThan(0)
    expect(lib.slice(iRead, iRead + 200)).toContain('alistReadBytes')
  })

  it('端点齐全：登录 / 列目录 / 取文件信息，token 原样放 Authorization 头', () => {
    expect(lib).toContain('/api/auth/login')
    expect(lib).toContain('/api/fs/list')
    expect(lib).toContain('/api/fs/get')
    expect(lib).toContain('rb.header("Authorization", token)')
    // 登录 token 有缓存（AList 对登录失败按 IP 限流），并支持 401 重登一次
    expect(lib).toContain('ALIST_TOKENS')
    expect(lib).toContain('ALIST_TOKEN_TTL_MS')
    expect(lib).toContain('alistToken(lib, true)')
  })

  it('分页：per_page=500 循环取到 total / has_more 结束（上限 40 页）', () => {
    expect(lib).toContain('final int pageSize = 500;')
    expect(lib).toContain('put("per_page", pageSize)')
    expect(lib).toContain('data.optBoolean("has_more", false)')
    expect(lib).toContain('guard < 40')
  })

  it('路径必须相对库根：拒绝 .. 段，再拼 root', () => {
    expect(lib).toContain('路径不能包含 ..')
    const i = lib.indexOf('private static String alistFullPath')
    expect(i).toBeGreaterThan(0)
    expect(lib.slice(i, i + 900)).toContain('alistRoot')
  })

  it('文件地址是 /d/<path>?sign=...（sign 每次现取 + URL 编码）', () => {
    const i = lib.indexOf('public static String alistFileUrl')
    expect(i).toBeGreaterThan(0)
    const body = lib.slice(i, i + 2600)
    expect(body).toContain('/d/')
    expect(body).toContain('optString("sign", "")')
    expect(body).toContain('URLEncoder.encode(sign, "UTF-8")')
  })

  it('令牌与密码一样「留空 = 不改」，对外只回 hasToken 不回显真值', () => {
    expect(lib).toContain('oldToken')
    expect(lib).toContain('o.put("hasToken", !x.optString("token", "").isEmpty());')
    expect(lib).not.toContain('o.put("token", x.optString("token"')
  })

  it('fillSecrets：编辑态回填已保存的密码/令牌（测连/浏览与保存后行为一致）', () => {
    expect(lib).toContain('public static JSONObject fillSecrets')
    expect(lib).toContain('lib = fillSecrets(lib);')
    expect(lib).toContain('out.put("token", saved.optString("token", ""));')
  })

  it('explain 把 Alist 常见错误翻成人话（游客关闭/账号密码/权限/404）', () => {
    const i = lib.indexOf('if (low.contains("alist"))')
    expect(i).toBeGreaterThan(0)
    const block = lib.slice(i, i + 1300)
    expect(block).toContain('guest user is disabled')
    expect(block).toContain('账号、密码或令牌不对')
  })
})

describe('路由：流 / 探测 / 转码', () => {
  const routes = repo('server/host/src/shared/routes/LibraryRoutes.java')

  it('stream 分派 alist → sendAlistLibraryFile，并与 WebDAV 共用 Range 透传代理', () => {
    expect(routes).toContain('if ("alist".equals(libType)) {\n            sendAlistLibraryFile(ex, lib, path);')
    expect(routes).toContain('private static void pipeUpstreamHttp(')
    expect(routes).toContain('alistFileUrl(lib, rel)')
    // 两处都要经过共用代理（Range/206/Content-Range）
    const webdavPipe = routes.indexOf('pipeUpstreamHttp(ex, rb);')
    expect(webdavPipe).toBeGreaterThan(0)
    const alistBlock = routes.slice(routes.indexOf('public static void sendAlistLibraryFile'))
    expect(alistBlock).toContain('pipeUpstreamHttp(ex, rb);')
    // 原 WebDAV 的 Basic 鉴权仍保留（重构不能丢）
    expect(routes).toContain('rb.header("Authorization", "Basic " + token);')
  })

  it('probe 与转码都走内部回环流（ffmpeg 不直接拿 Alist token/sign）', () => {
    expect(routes).toContain('"smb".equals(ptype) || "alist".equals(ptype)')
    expect(routes).toContain('} else if ("alist".equals(type)) {')
    const i = routes.indexOf('} else if ("alist".equals(type)) {')
    const block = routes.slice(i, i + 500)
    expect(block).toContain('/api/library/stream?lib=')
    expect(block).toContain('core.Transcode.apiPort')
  })
})

describe('前端：类型可选 + 令牌字段', () => {
  const dlg = src('components/library/LibraryAddDialog.vue')
  const api = src('api/library.ts')

  it('Alist / OpenList 类型可选（不再置灰），地址提示给 5244', () => {
    expect(dlg).toContain("id: 'alist'")
    expect(dlg).toContain('Alist / OpenList')
    expect(dlg).not.toContain('Alist网页')
    expect(dlg).not.toContain('disabled: true')
    expect(dlg).toContain("if (type.value === 'alist') return 'http://192.168.1.19:5244'")
    expect(dlg).toContain("if (type.value === 'alist') {")
  })

  it('令牌输入框只在 alist 出现，编辑留空 = 不修改；保存时空串不发', () => {
    expect(dlg).toContain('v-if="type === \'alist\'"')
    expect(dlg).toContain('v-model="form.token"')
    expect(dlg).toContain('留空 = 不修改')
    const i = dlg.indexOf('if (form.value.token) item.token = form.value.token')
    expect(i).toBeGreaterThan(0)
    // 编辑回填后 token 必须清空（后端不回显）
    expect(dlg).toMatch(/token: '',\n\s*dirPass: '',\n\s*\}\n\s*stage\.value = 'form'/)
  })

  it('测试连接 / 浏览目录带原 id 与令牌（编辑时让后端补已保存密钥）', () => {
    expect(dlg).toContain("id: editId.value || 'probe'")
    expect(dlg).toContain('...(editId.value ? { id: editId.value } : {})')
    expect(dlg).toContain('...(form.value.token ? { token: form.value.token } : {})')
  })

  it('前端类型契约包含 alist / hasToken', () => {
    expect(api).toContain('webdav | smb | local | alist')
    expect(api).toContain('hasToken?: boolean')
    expect(api).toContain('token?: string')
  })
})

describe('Alist / OpenList：目录密码、分享链接、搜索（2026-12-17）', () => {
  const lib = repo('server/host/src/shared/core/Library.java')
  const routes = repo('server/host/src/shared/routes/LibraryRoutes.java')
  const view = src('views/LibraryView.vue')

  it('目录密码：dirPass 留空不改、hasDirPass 不回显真值，fs/list 与 fs/get 都带上', () => {
    expect(lib).toContain('oldDirPass')
    expect(lib).toContain('o.put("hasDirPass", !x.optString("dirPass", "").isEmpty());')
    expect(lib).toContain('.put("password", lib.optString("dirPass", ""))')
    // 加/解密路径都有：列表与取文件信息
    expect((lib.match(/dirPass/g) || []).length).toBeGreaterThan(5)
  })

  it('分享链接 /s/<id>：走 public share API，token 进 query，文件用 preview/download URL', () => {
    expect(lib).toContain('/api/public/share/auth')
    expect(lib).toContain('/api/public/share/list')
    expect(lib).toContain('/api/public/share/get')
    expect(lib).toContain('ALIST_SHARE_TOKENS')
    expect(lib).toContain('preview_url')
    expect(lib).toContain('download_url')
  })

  it('搜索：优先 /api/fs/search，失败/分享/其它类型退化为有预算扫描', () => {
    expect(lib).toContain('public static JSONObject search(')
    expect(lib).toContain('/api/fs/search')
    expect(lib).toContain('scanSearch')
    expect(lib).toContain('System.currentTimeMillis() + 6000')
    expect(routes).toContain('"search".equals(action)')
    expect(routes).toContain('searchWithTimeout')
  })

  it('前端：片库页有搜索框、防抖、结果分支与 TV 原生输入', () => {
    expect(view).toContain('searchLibrary')
    expect(view).toContain('const searchW')
    expect(view).toContain('@click="tvInputDelegate"')
    expect(view).not.toContain('onLibSearchInput')
    expect(view).toContain(":data-tv-key=\"'search-dir-'")
    expect(view).toContain(":data-tv-key=\"'search-grp-'")
    expect(view).toContain('searchActive')
    expect(view).toContain('搜索当前目录')
    // setup 期不能读后声明的 currentPath（TDZ → 整页白屏）
    expect(view).toContain("watch(() => trail.value[trail.value.length - 1]?.path || ''")
    expect(view).not.toContain('watch(() => currentPath.value')
  })

  it('添加弹框：目录密码字段 + 分享链接提示', () => {
    const dlg = src('components/library/LibraryAddDialog.vue')
    expect(dlg).toContain('form.dirPass')
    expect(dlg).toContain('目录密码')
    expect(dlg).toContain('/s/<分享ID>')
    // TV 遥控：新字段都在表单输入委托里（data-tv-input-owner + 根节点 tvInputDelegate）
    expect(dlg).toContain('@click="tvInputDelegate"')
    const iTok = dlg.indexOf('v-model="form.token"')
    const iDir = dlg.indexOf('v-model="form.dirPass"')
    expect(dlg.slice(iTok, iTok + 200)).toContain('data-tv-input-owner')
    expect(dlg.slice(iDir, iDir + 200)).toContain('data-tv-input-owner')
  })
})
