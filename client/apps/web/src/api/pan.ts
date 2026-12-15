import { apiBase } from './index'

/**
 * 网盘扫码登录（PC / Web）。
 *
 * 后端复刻了肥猫 jar 里的夸克二维码流程（Android 弹窗只能真机显示），
 * 这里只负责"取二维码 → 轮询 → 保存结果"。
 */

export interface PanSiteStatus {
  id: string
  name: string
  loggedIn: boolean
}

export interface PanQr {
  ok: boolean
  site: string
  token: string
  qr: string
  tip: string
}

async function req<T>(path: string, init?: RequestInit): Promise<T> {
  const r = await fetch(`${apiBase()}${path}`, init)
  if (!r.ok) throw new Error(`HTTP ${r.status}`)
  return (await r.json()) as T
}

export function fetchPanStatus(): Promise<{ ok: boolean; sites: PanSiteStatus[] }> {
  return req('/api/pan/status')
}

/** 申请一张二维码。token 是轮询凭据，qr 是二维码内容。 */
export function createPanQr(site = 'quark'): Promise<PanQr> {
  return req('/api/pan/qrcode', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ site }),
  })
}

export type PanPollState = 'pending' | 'success' | 'expired'

export function pollPanQr(site: string, token: string): Promise<{ ok: boolean; state: PanPollState }> {
  const q = new URLSearchParams({ site, token })
  return req(`/api/pan/qrcode/poll?${q}`)
}

/** 手动粘贴 Cookie（扫码拿不到时的兜底，也方便高级用户）。 */
export function savePanCookie(site: string, cookie: string): Promise<{ ok: boolean }> {
  return req('/api/pan/cookie', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ site, cookie }),
  })
}

export function deletePanCookie(site: string): Promise<{ ok: boolean }> {
  const q = new URLSearchParams({ site })
  return req(`/api/pan/cookie?${q}`, { method: 'DELETE' })
}
