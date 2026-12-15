import { describe, it, expect, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 网盘扫码登录（PC/Web）的三个硬契约。
 *
 * 这套功能最容易被"下一轮重构"悄悄改坏，而 typecheck / 普通单测都发现不了：
 *  1. 路由必须写成显式 equals，且排在 `/api/{site}/{action}` 分派之前，
 *     否则 `/api/pan/qrcode` 会被当成 site=pan 去加载类；
 *  2. play 分支必须调 `ensureInjected()`，否则扫码成功但 jar 仍"未登录"；
 *  3. 播放页必须在 r.msg 里认出「未登录」并弹层，否则用户只会看到错误页。
 */
const SRC = join(__dirname, '..', 'src')
const REPO = join(SRC, '..', '..', '..', '..')
const API = join(REPO, 'server', 'host', 'src', 'shared', 'ApiServer.java')
const PLAY = join(SRC, 'views', 'PlayView.vue')
const SETTINGS = join(SRC, 'views', 'SettingsView.vue')
const DIALOG = join(SRC, 'components', 'common', 'PanLoginDialog.vue')

function read(p: string): string {
  return readFileSync(p, 'utf8')
}

describe('网盘扫码登录：后端路由与注入', () => {
  it('四条 /api/pan/* 路由在显式表里，且排在 webdav 之前（站点分派更后）', () => {
    const src = read(API)
    const idx = (s: string) => src.indexOf(s)
    const qr = idx('"/api/pan/qrcode".equals(path)')
    const poll = idx('"/api/pan/qrcode/poll".equals(path)')
    const cookie = idx('"/api/pan/cookie".equals(path)')
    const status = idx('"/api/pan/status".equals(path)')
    for (const [n, v] of [['qrcode', qr], ['poll', poll], ['cookie', cookie], ['status', status]] as const) {
      expect(v, `缺少显式路由 ${n}`).toBeGreaterThan(-1)
    }
    // webdav 是已知位于站点分派之前的锚点；/api/pan 必须在它之前，
    // 否则会被 /api/{site}/{action} 兜底吃掉（AGENTS §4.3）。
    expect(qr).toBeLessThan(idx('"/api/webdav".equals(path)'))
    expect(cookie).toBeLessThan(idx('"/api/webdav".equals(path)'))
  })

  it('play 分支在调用 playerContent 之前注入 cookie', () => {
    const src = read(API)
    const play = src.indexOf('case "play": {')
    const inject = src.indexOf('routes.PanRoutes.ensureInjected();', play)
    const call = src.indexOf('"playerContent"', play)
    expect(play).toBeGreaterThan(-1)
    expect(inject, 'play 分支缺少 ensureInjected').toBeGreaterThan(play)
    expect(inject).toBeLessThan(call)
  })
})

describe('网盘扫码登录：前端弹层与播放页联动', () => {
  it('播放页识别「未登录」并打开弹层，成功后重试当前线路', () => {
    const src = read(PLAY)
    expect(src).toContain('maybeOpenPanLogin(r.msg')
    expect(src).toContain('PanLoginDialog')
    expect(src).toContain("if (!/未登录/.test(msg)) return")
    // TV 壳有 jar 原生弹窗，不能再弹 Web 弹层（双弹）
    expect(src).toContain('if (isTvShell()) return')
    expect(src).toContain('void load()')
  })

  it('弹层自己取二维码并轮询，不把二维码逻辑散在页面里', () => {
    const src = read(DIALOG)
    expect(src).toContain('createPanQr')
    expect(src).toContain('pollPanQr')
    // 轮询间隔必须 < 服务端 5 分钟有效期，且不能每帧都打
    expect(src).toMatch(/setInterval\(async \(\) => \{[\s\S]*?\}, 1500\)/)
  })

  it('设置页入口只在非 TV 壳显示，并挂载同一个弹层', () => {
    const src = read(SETTINGS)
    expect(src).toContain('panLoginSupported')
    expect(src).toContain("const panLoginSupported = currentShell() !== 'tv'")
    expect(src).toContain('PanLoginDialog')
    // 入口文案是盘无关的「登录网盘」：弹层里再按盘切扫码/Cookie/Token/账号密码
    expect(src).toContain('登录网盘')
    expect(src).toContain('fetchPanStatus')
  })
})

/*
 * 多网盘弹层的渲染契约（真挂载，不是读源码字符串）。
 *
 * 为什么必须挂载：这一层最容易出的错是"列表渲染了但切盘没接上"，
 * 或者"某种 kind 落到空白面板"。只 grep 源码发现不了。
 */
// vi.mock 的工厂会被提升到文件顶部，引用普通 const 会踩 TDZ，必须用 vi.hoisted
const STATUS = vi.hoisted(() => ({
  ok: true,
  sites: [
    { id: 'quark', name: '夸克网盘', kind: 'qr', hint: '扫码或粘贴 Cookie', loggedIn: true },
    { id: 'baidu', name: '百度网盘', kind: 'cookie', hint: '粘贴 BDUSS', loggedIn: false },
    { id: 'cloud123', name: '123 云盘', kind: 'password', hint: '手机号 + 密码', loggedIn: false },
    { id: 'cloud189', name: '天翼云盘', kind: 'unsupported', hint: '要图形验证码', loggedIn: false },
  ],
}))

/*
 * 不打桩 '@/api/pan' 这个模块：组件里是按别名声明的，模块 mock 与别名解析
 * 对不上时会静默失效（列表一片空白，看起来像组件写错）。直接桩 fetch 更贴近
 * 真实调用链——api/pan.ts 本来就是薄薄一层 fetch。
 */
function stubPanApi(): void {
  vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
    const url = String(input)
    const json = (body: unknown) => ({
      ok: true,
      status: 200,
      json: async () => body,
      text: async () => JSON.stringify(body),
    })
    if (url.includes('/api/pan/status')) return json(STATUS)
    if (url.includes('/api/pan/qrcode/poll')) return json({ ok: true, state: 'pending' })
    if (url.includes('/api/pan/qrcode'))
      return json({ ok: true, site: 'quark', token: 'tk', qr: 'https://x', tip: '用夸克扫' })
    return json({ ok: true })
  }) as unknown as typeof fetch
}

describe('网盘登录弹层：多网盘渲染与切换', async () => {
  const { mount } = await import('@vue/test-utils')
  const Dialog = (await import('../src/components/common/PanLoginDialog.vue')).default

  /*
   * 弹层内部是 Teleport to body（避免被顶栏盖住），所以断言必须读 document.body，
   * 不能读 wrapper.text()——那里永远只有注释节点，看起来像"渲染失败"。
   */
  async function openAt(site?: string) {
    stubPanApi()
    const w = mount(Dialog, { props: { open: true, site } })
    // 等一轮 fetchPanStatus 落定（列表来自 /api/pan/status）
    await new Promise((r) => setTimeout(r, 20))
    await w.vm.$nextTick()
    return w
  }

  it('列出后端给的全部网盘，并标出已登录', async () => {
    const w = await openAt('baidu')
    const text = document.body.textContent || ''
    for (const s of STATUS.sites) expect(text).toContain(s.name)
    expect(text).toContain('已登录') // 夸克那条
    w.unmount()
  })

  it('按调用方指定的网盘打开（播放页从报错里认出来的那个）', async () => {
    const w = await openAt('cloud123')
    // 123 是账号密码型：应该有手机号和密码输入框
    expect(document.querySelector('input[type="tel"]')).not.toBeNull()
    expect(document.querySelector('input[type="password"]')).not.toBeNull()
    w.unmount()
  })

  it('不支持的类型给出可读说明，不留空白面板', async () => {
    const w = await openAt('cloud189')
    expect(document.body.textContent || '').toContain('本端登录做不了')
    w.unmount()
  })

  it('Cookie/Token 型是粘贴框，夸克额外提供扫码与手动粘贴互切', async () => {
    const cookieW = await openAt('baidu')
    expect(document.querySelector('textarea')).not.toBeNull()
    cookieW.unmount()

    const qrW = await openAt('quark')
    const before = document.body.textContent || ''
    expect(before).toContain('手动粘贴 Cookie')
    expect(document.querySelector('textarea')).toBeNull()
    const btn = Array.from(document.querySelectorAll('button')).find((b) =>
      (b.textContent || '').includes('手动粘贴 Cookie'),
    ) as HTMLButtonElement
    btn.click()
    await qrW.vm.$nextTick()
    expect(document.querySelector('textarea')).not.toBeNull()
    qrW.unmount()
  })
})