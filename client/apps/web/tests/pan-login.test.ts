import { describe, it, expect } from 'vitest'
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
    expect(src).toContain('登录夸克网盘')
  })
})