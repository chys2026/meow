import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import {
  createPlayFailure,
  fakeStreamFailure,
  hlsFailure,
  isFakeStreamResponse,
  mediaErrorFailure,
  parseHlsError,
} from '../src/components/player/playError'

const REPO = join(__dirname, '..', '..', '..', '..')
function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8')
}

const play = read('client', 'apps', 'web', 'src', 'views', 'PlayView.vue')
const player = read('client', 'apps', 'web', 'src', 'components', 'player', 'VideoPlayer.vue')
const apiIndex = read('client', 'apps', 'web', 'src', 'api', 'index.ts')
const logs = read('client', 'apps', 'web', 'src', 'api', 'logs.ts')
const events = read('client', 'apps', 'web', 'src', 'api', 'playerEvents.ts')
const state = read('server', 'host', 'src', 'shared', 'routes', 'StateRoutes.java')
const traceRoutes = read('server', 'host', 'src', 'shared', 'routes', 'TraceRoutes.java')

describe('PlayFailure 错误契约', () => {
  it('HLS 新 detail 映射为稳定错误码', () => {
    expect(parseHlsError({ details: 'fragParsingError' })).toMatchObject({
      code: 'PLAY_HLS_FRAG_PARSE', stage: 'hls_fragment', kind: 'network',
    })
    expect(parseHlsError({ details: 'manifestParsingError' })).toMatchObject({
      code: 'PLAY_HLS_MANIFEST_PARSE', stage: 'hls_manifest',
    })
    expect(parseHlsError({ details: 'levelEmptyError' })).toMatchObject({
      code: 'PLAY_HLS_LEVEL_EMPTY', stage: 'hls_manifest',
    })
    expect(parseHlsError({ details: 'manifestIncompatibleCodecsError' })).toMatchObject({
      code: 'PLAY_HLS_CODEC',
    })
    expect(parseHlsError({ details: 'audioTrackLoadError' })).toMatchObject({
      code: 'PLAY_HLS_AUDIO_TRACK',
    })
    expect(parseHlsError({ details: 'fragLoadError', response: { code: 429 } })).toMatchObject({
      code: 'PLAY_HTTP_429', httpCode: 429, retryable: true,
    })
  })

  it('502 只有带 fakeStream 标记才判假流', () => {
    expect(isFakeStreamResponse({ response: { code: 502 } })).toBe(false)
    expect(isFakeStreamResponse({
      response: { code: 502, headers: { 'X-Meow-Fake-Stream': '1' } },
    })).toBe(true)
    expect(isFakeStreamResponse({
      response: { code: 502, data: '{"fakeStream":true}' },
    })).toBe(true)
    expect(isFakeStreamResponse({
      response: { code: 502, data: { fakeStream: true } },
    })).toBe(true)
    expect(fakeStreamFailure().code).toBe('PLAY_PROXY_FAKE')
  })

  it('hlsFailure / mediaErrorFailure 带 detail，不丢诊断信息', () => {
    const h = hlsFailure({
      details: 'fragLoadError',
      response: { code: 403 },
      frag: { sn: 12 },
      error: { message: 'forbidden' },
    })
    expect(h.code).toBe('PLAY_HTTP_403_FRAGMENT')
    expect(h.detail).toContain('fragLoadError')
    expect(h.detail).toContain('HTTP 403')
    expect(h.detail).toContain('sn=12')

    const m = mediaErrorFailure({ code: 3, message: 'decode boom' }, {
      networkState: 1, readyState: 2, host: 'cdn.example',
    })
    expect(m.code).toBe('PLAY_MEDIA_DECODE')
    expect(m.kind).toBe('media')
    expect(m.detail).toContain('decode boom')
    expect(m.detail).toContain('networkState=1')
    expect(m.detail).toContain('host=cdn.example')
  })

  it('createPlayFailure 默认动作按错误类别区分', () => {
    const media = createPlayFailure({ code: 'X', userMessage: 'x', kind: 'media' })
    expect(media.actions).toContain('transcode')
    expect(media.actions).toContain('native')
    const http = createPlayFailure({ code: 'X', userMessage: 'x', kind: 'http', httpStatus: 403 })
    expect(http.actions).toContain('switch_line')
  })
})

describe('播放错误页与日志贯通（静态契约）', () => {
  it('needsParser 不再盖住真实解析错误', () => {
    expect(play).toContain('v-else-if="needsParser && !src && !error"')
    expect(play).toContain('检查解析器设置')
  })

  it('错误页有错误码、trace、环境、复制诊断与折叠详情', () => {
    expect(play).toContain('{{ failure.code }}')
    expect(play).toContain('failure.traceId')
    expect(play).toContain('copyFailureDiagnostics')
    expect(play).toContain('failureDiagnostics')
    expect(play).toContain('技术详情')
    expect(play).toContain("schema: 'meow.playFailure.v1'")
  })

  it('线路尝试持久化，自动换线不清空', () => {
    expect(play).toContain('const lineAttempts = ref<LineAttempt[]>(readAttempts())')
    expect(play).toContain('resetLineAttempts()')
    expect(play).toContain('lineAttempts.value = readAttempts()')
    expect(play).toContain('saveAttempts()')
  })

  it('最终失败同时写本地事件与后端日志', () => {
    expect(play).toContain("logEvent('error', 'play', summary)")
    expect(play).toContain("reportClientLog('warn'")
  })

  it('VideoPlayer 使用统一错误对象、fakeStream 标记与 DASH 错误监听', () => {
    expect(player).toContain('isFakeStreamResponse(data)')
    expect(player).toContain("player.on(errEvent")
    expect(player).toContain('mediaErrorFailure(v.error')
    expect(player).toContain('{{ lastFailure.code }}')
    expect(player).toContain('failureToPayload(f)')
  })

  it('日志模块接入 netFail、player-events 白名单与诊断包', () => {
    expect(logs).toContain('netFail')
    expect(events).toContain('FINAL_THROTTLE_MS')
    expect(events).toContain('traceId?: string')
    expect(state).toContain('rec.put("httpCode"')
    expect(state).toContain('rec.put("errorCode"')
    expect(state).toContain('rec.put("traceId"')
    expect(state).toContain('rec.put("retryable"')
    expect(state).toContain('rec.put("line"')
    expect(traceRoutes).toContain('player-events.jsonl')
    expect(traceRoutes).toContain('StateRoutes.PLAYER_EVENTS_FILE')
  })

  it('probeLine 返回结构化预检结果', () => {
    expect(apiIndex).toContain('export interface ProbeLineResult')
    expect(apiIndex).toContain('status?: number')
    expect(apiIndex).toContain("code: name === 'AbortError' ? 'timeout' : 'network'")
  })
})
