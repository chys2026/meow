import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { parseHlsError } from '../src/components/player/playError'

const REPO = join(__dirname, '..', '..', '..', '..')

function read(...parts: string[]): string {
  return readFileSync(join(REPO, ...parts), 'utf8')
}

const player = read('client', 'apps', 'web', 'src', 'components', 'player', 'VideoPlayer.vue')
const play = read('client', 'apps', 'web', 'src', 'views', 'PlayView.vue')

describe('parseHlsError：hls 错误 → 用户文案映射表（2026-12-05 交接清单 T1）', () => {
  it('清单 403 → 已被源站拒绝，大概率已失效（妈祖标本案例）', () => {
    const r = parseHlsError({ details: 'manifestLoadError', response: { code: 403 }, fatal: true })
    expect(r.human).toBe('这条线路已被源站拒绝（403），大概率已失效')
    expect(r.kind).toBe('http')
    expect(r.httpCode).toBe(403)
  })

  it('清单 451 → 本机代理拦截（不是源站拒绝，2026-12-15 咕噜 4K 案例）', () => {
    const r = parseHlsError({ details: 'manifestLoadError', response: { code: 451 }, fatal: true })
    expect(r.human).toContain('本机代理拦截')
    expect(r.human).not.toContain('已被源站拒绝')
    expect(r.kind).toBe('http')
    expect(r.httpCode).toBe(451)
  })

  it('清单 404 → 资源已下架', () => {
    const r = parseHlsError({ details: 'manifestLoadError', response: { code: 404 } })
    expect(r.human).toBe('这条线路的资源已下架（404）')
    expect(r.kind).toBe('http')
  })

  it('清单超时（无响应码）→ 连不上', () => {
    const r = parseHlsError({ details: 'manifestLoadTimeOut', fatal: true })
    expect(r.human).toBe('这条线路连不上（超时）')
    expect(r.kind).toBe('network')
  })

  it('清单 200 + 分片 403 → 防盗链（与清单 403 是两回事，旧文案正好说反）', () => {
    const r = parseHlsError({ details: 'fragLoadError', response: { code: 403 } })
    expect(r.human).toBe('清单能打开，但视频分片被源站拒绝（防盗链）')
    expect(r.kind).toBe('http')
  })

  it('清单 200 + 分片 404 → 分片已不存在', () => {
    const r = parseHlsError({ details: 'fragLoadError', response: { code: 404 } })
    expect(r.human).toBe('清单能打开，但视频分片已不存在（404）')
  })

  it('keyLoadError → 密钥拿不到', () => {
    expect(parseHlsError({ details: 'keyLoadError', fatal: true }).human).toContain('解密密钥')
  })

  it('bufferStalledError → 供流不稳（kind=stall，换线不转码）', () => {
    const r = parseHlsError({ details: 'bufferStalledError' })
    expect(r.human).toContain('供流不稳')
    expect(r.kind).toBe('stall')
  })

  it('kind 语义与旧 classifyHlsDetail 等价（换线/转码决策依赖它）', () => {
    expect(parseHlsError({ details: 'x', response: { code: 500 } }).kind).toBe('network')
    expect(parseHlsError({ details: 'bufferAppendError' }).kind).toBe('media')
    expect(parseHlsError({ details: 'whatever' }).kind).toBe('network')
  })

  it('human 里不允许出现 hls.js 英文 code（正则上锁）', () => {
    for (const details of [
      'manifestLoadError', 'fragLoadError', 'keyLoadError',
      'bufferStalledError', 'levelLoadTimeOut',
    ]) {
      for (const code of [403, 404, 500]) {
        const r = parseHlsError({ details, response: { code } })
        expect(r.human, `${details}/${code}`).not.toMatch(/Error/)
        expect(r.human, `${details}/${code}`).not.toMatch(/manifest|frag|level/i)
      }
    }
  })
})

describe('错误页人性化（T2~T6）', () => {
  it('错误页不再漏英文原文：回调/看门狗不再拼 ${data.details}', () => {
    // 妈祖案例的四处英文直拼点，全部换成 parseHlsError().human
    expect(player).not.toContain('无法播放：${data.details}')
    expect(player).not.toContain('（清单能打开但分片全部失败')
    expect(player).not.toContain('（该地址可能已失效，或源站拒绝本次请求）')
    expect(player).not.toContain('（源站返回 ${httpCode}，地址可能已失效）')
    expect(player).not.toContain('网络错误：${data.details}')
    expect(player).not.toContain('解码错误：${data.details}')
  })

  it('看门狗与回调都改用统一 hlsFailure / parseHlsError 映射', () => {
    expect(player).toContain('lastHlsParsed.value = parseHlsError(data)')
    expect(player).toContain('const hlsFail = hlsFailure(data)')
    expect(player).toContain('failPlay(hlsFail.userMessage, hlsFail.kind, hlsFail)')
  })

  it('T3：起播确认 emit started，PlayView 收到就无条件清错误状态', () => {
    expect(player).toContain("emit('started')")
    expect(play).toContain('@started="onPlayStarted"')
    const i = play.indexOf('function onPlayStarted')
    const body = play.slice(i, i + 400)
    expect(body).toContain('clearFailureState()')
    const clear = play.indexOf('function clearFailureState')
    expect(play.slice(clear, clear + 260)).toContain("failure.value = null")
  })

  it('T4：错误页列线路清单，主按钮直接指向可用线路', () => {
    expect(play).toContain('const lineAttempts = ref<LineAttempt[]>(readAttempts())')
    expect(play).toContain('interface LineAttempt')
    expect(play).toContain('code?: string')
    expect(play).toContain('切换到「{{ nextLineCandidate.name }}」')
    // 旧统计口吻两句都要从**模板**里消失（注释里的交接说明不算）
    expect(play).not.toContain('条线路均失败，通常是源站整体不可用')
    expect(play).not.toContain('已尝试 {{ lines.length }} 条线路均失败')
    // allLinesFailed 新定义：本轮清单 + 无候选
    const i = play.indexOf('const allLinesFailed = computed(')
    expect(play.slice(i, i + 320)).toContain('!nextLineCandidate.value')
  })

  it('T5：开发者遥测（链路 spans）撤出错误页', () => {
    expect(play).not.toContain('链路：{{ traceHint }}')
  })

  it('T6：错误页出口统一为「返回」，不再有「回首页」', () => {
    // 按钮文本级断言（注释里的交接说明不算）；needsParser 页也改为 router.back()
    expect(play).not.toMatch(/>\s*回首页\s*</)
    expect(play).not.toContain('to="/"')
  })

  it('T7：最终失败落 play_fail 诊断事件（带真实 HTTP 码）', () => {
    expect(player).toContain("kind: 'play_fail'")
    expect(player).toContain('errorCode: f.code')
    expect(player).toContain('httpCode: f.httpStatus')
    const ev = read('client', 'apps', 'web', 'src', 'api', 'playerEvents.ts')
    expect(ev).toContain("'play_fail'")
    expect(ev).toContain('httpCode?: number')
  })
})
