import { apiBase } from '@/api'

/**
 * 播放器诊断事件上报（缓冲空洞 / 卡死 / token 过期）。
 *
 * 后端落 JSONL 并可按 kind/site 聚合（`GET /api/state/player-events`），
 * 用来回答"哪个源、哪个时间点容易出洞"——只靠用户复现太慢。
 *
 * 约束：
 *   · 同一 (kind, site, vod) 30 秒内只发一条，密集跳洞不会刷爆；
 *   · 不传完整 URL（只传 host），token 不进日志；
 *   · 失败静默：诊断上报绝不影响播放。
 */
export type PlayerEventKind =
  | 'buffer_hole'
  | 'buffer_stall'
  | 'token_stale'
  | 'buffer_ladder'
  | 'play_fail'

export interface PlayerEvent {
  kind: PlayerEventKind
  site?: string
  vod?: string
  ep?: string
  /** 事件发生时的播放位置（秒） */
  pos?: number
  /** 空洞大小（秒），仅 buffer_hole */
  gap?: number
  /** 关联的 hls 最后错误文本（截断） */
  msg?: string
  /** 源站 host（不含路径/参数） */
  host?: string
  codec?: string
  pixfmt?: string
  /** 卡住分类（network/decode/gap/hard），buffer_stall / buffer_ladder */
  stallKind?: string
  /** 恢复阶梯的级数 / 动作名（nudge/downshift/reload/flush/wait） */
  step?: number
  action?: string
  /** 事件时刻的前向缓冲（秒） */
  ahead?: number
  /** 关联的 HTTP 状态码（play_fail / buffer_stall 带 403/404 等真实值） */
  httpCode?: number
  /** 稳定播放错误码（PLAY_*），用于日志/诊断与 AI 定位 */
  errorCode?: string
  stage?: string
  source?: string
  retryable?: boolean
  line?: string
  traceId?: string
  mediaErrorCode?: number
  nativeCode?: string
}

const lastSent = new Map<string, number>()
const THROTTLE_MS = 30_000
/** 最终失败允许按线路/错误码分别记录，避免自动换线被 30 秒总节流吞掉 */
const FINAL_THROTTLE_MS = 1_500

export function reportPlayerEvent(ev: PlayerEvent): void {
  try {
    if (!ev || !ev.kind) return
    const finalFail = ev.kind === 'play_fail'
    const key = finalFail
      ? `${ev.kind}|${ev.site || ''}|${ev.vod || ''}|${ev.line || ''}|${ev.errorCode || ''}`
      : `${ev.kind}|${ev.site || ''}|${ev.vod || ''}`
    const now = Date.now()
    const windowMs = finalFail ? FINAL_THROTTLE_MS : THROTTLE_MS
    if (now - (lastSent.get(key) || 0) < windowMs) return
    lastSent.set(key, now)
    const body = JSON.stringify({ ...ev, ts: now })
    void fetch(`${apiBase()}/api/state/player-events`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body,
    }).catch(() => {
      /* 诊断上报失败静默 */
    })
  } catch {
    /* 序列化/网络异常都不允许影响播放 */
  }
}
