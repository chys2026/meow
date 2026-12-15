import { apiBase } from './index'

/**
 * 网盘登录（PC / Web / iOS）。
 *
 * 后端把凭据写成肥猫 jar 认的那几个文件（jar 的"未登录"判定就是看文件在不在），
 * 所以这里只需要：列状态、扫码/粘贴/账号密码三种登录方式、登出。
 *
 * 夸克是唯一有扫码链路的（jar 里那套夸克开放接口可复刻）；其余网盘在 jar 里
 * 本来就是「设置 Cookie / 设置 Token / 账号密码」，这里提供同等入口。
 */

/** 本端支持的登录方式：qr=扫码，cookie=粘贴 Cookie，token=粘贴 Token，password=账号密码。 */
export type PanKind = 'qr' | 'cookie' | 'token' | 'password' | 'unsupported'

export interface PanSiteStatus {
  id: string
  name: string
  kind: PanKind
  /** 去哪拿凭据的一句话说明（后端给，避免前后端两套说法） */
  hint: string
  loggedIn: boolean
}

export interface PanQr {
  ok: boolean
  site: string
  token: string
  qr: string
  tip: string
}

/**
 * 后端返回非 2xx 时会带一句中文原因（"域名解析失败…"），
 * 直接 `HTTP 502` 抛出去用户看不懂，所以把 body 的 message 也带出来。
 */
async function req<T>(path: string, init?: RequestInit): Promise<T> {
  const r = await fetch(`${apiBase()}${path}`, init)
  if (!r.ok) {
    let detail = ''
    try {
      const j = (await r.json()) as { message?: string; error?: string; msg?: string }
      detail = j.message || j.error || j.msg || ''
    } catch {
      /* 非 JSON 响应：保持原样 */
    }
    throw new Error(detail || `HTTP ${r.status}`)
  }
  return (await r.json()) as T
}

export function fetchPanStatus(): Promise<{ ok: boolean; sites: PanSiteStatus[] }> {
  return req('/api/pan/status')
}

/** 申请一张二维码（仅夸克）。token 是轮询凭据，qr 是二维码内容。 */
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

/** 粘贴 Cookie / Token（扫码拿不到时的兜底，也方便高级用户）。 */
export function savePanCookie(site: string, cookie: string): Promise<{ ok: boolean }> {
  return req('/api/pan/cookie', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ site, cookie }),
  })
}

/** 账号密码登录（123 云盘）：服务端直连 login.123pan.com 换 Token。 */
export function loginPanPassword(
  site: string,
  passport: string,
  password: string,
): Promise<{ ok: boolean }> {
  return req('/api/pan/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ site, passport, password }),
  })
}

export function deletePanCookie(site: string): Promise<{ ok: boolean }> {
  const q = new URLSearchParams({ site })
  return req(`/api/pan/cookie?${q}`, { method: 'DELETE' })
}