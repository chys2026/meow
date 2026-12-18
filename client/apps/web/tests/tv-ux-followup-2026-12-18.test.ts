import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-18 TV 体验收口：
 * 1. 搜索框回退系统原生输入法（不再用内置键盘）；
 * 2. TV media 解码失败不自动切原生，只在进度条上方提示（复用控制栏刷新/重播 + 原生）；
 * 3. 轮询快照条目数没变时不重新赋值，避免 TV 列表反复重渲染；
 * 4. hls.js/dash.js 异步加载期间换源时，旧异步任务不能继续建播放器。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const SEARCH = readFileSync(join(ROOT, 'client/apps/web/src/views/SearchView.vue'), 'utf8')
const PLAY = readFileSync(join(ROOT, 'client/apps/web/src/views/PlayView.vue'), 'utf8')
const PLAYER = readFileSync(
  join(ROOT, 'client/apps/web/src/components/player/VideoPlayer.vue'),
  'utf8',
)
const SERVER = readFileSync(join(ROOT, 'server/host/src/shared/ApiServer.java'), 'utf8')

describe('TV 搜索输入恢复原生输入法', () => {
  it('SearchView 走 nativeBridge 原生输入，不再挂内置键盘', () => {
    expect(SEARCH).toContain("from '@/api/nativeBridge'")
    expect(SEARCH).toContain('beginInlineInput(el)')
    expect(SEARCH).toContain("nativeInputText('搜索影片'")
    expect(SEARCH).not.toContain('TvSearchKeyboard')
    expect(SEARCH).not.toContain(':readonly="tvMode"')
  })
})

describe('TV media 失败只提示不自动切原生', () => {
  it('onPlayerError 不再调用 embedPlay 自动切换，提示引导控制栏刷新/重新播放', () => {
    const i = PLAY.indexOf('async function onPlayerError')
    expect(i).toBeGreaterThan(-1)
    const end = PLAY.indexOf('function retryFromError', i)
    const seg = PLAY.slice(i, end > i ? end : i + 5000)
    expect(seg).not.toContain('embedPlay(')
    expect(seg).not.toContain('TV_MEDIA_EMBED')
    expect(seg).toContain('player.tv_media_hint')
    expect(seg).toContain('刷新')
    expect(seg).toContain('重新播放')
    expect(seg).toContain('dismissOnPlay: true')
    expect(seg).toContain('rememberNative: false')
    expect(seg).toContain('withPlaybackRecovery: true')
  })

  it('提示条直接提供「刷新」「重新播放」「用原生播放」，不依赖自动隐藏的控制栏', () => {
    expect(PLAY).not.toContain('重试网页')
    expect(PLAY).not.toContain('retryWebPlayerFromHint')
    expect(PLAY).toContain('silentHintDismissOnPlay')
    expect(PLAY).toContain('silentHintRecovery')
    expect(PLAY).toContain('refreshFromHint')
    expect(PLAY).toContain('replayFromHint')
    expect(PLAY).toContain('player.value?.softenError?.()')
    expect(PLAY).toContain('withPlaybackRecovery: true')
    expect(PLAY).toContain('player.value?.refresh?.()')
    expect(PLAY).toContain('player.value?.restart?.()')
    const j = PLAY.indexOf('function useNativeFromHint')
    expect(PLAY.slice(j, j + 700)).toContain('if (remember) setPref')
  })

  it('TV 解码失败隐藏播放器整屏错误遮罩但保留错误态', () => {
    expect(PLAYER).toContain('errorOverlaySuppressed')
    expect(PLAYER).toContain('errorMsg && !errorOverlaySuppressed')
    expect(PLAYER).toContain('function softenError()')
    expect(PLAYER).toContain('if (errorMsg.value) errorOverlaySuppressed.value = true')
    expect(PLAYER).toContain('errorMsg.value = \'\'\n  errorOverlaySuppressed.value = false')
    expect(PLAYER).toContain('softenError,')
    expect(PLAYER).toContain('refresh,')
    expect(PLAYER).toContain('title="重新播放"')
  })

  it('控制栏刷新/重新播放都能从错误态恢复：刷新重建并续播，重播错误态重建并从头', () => {
    const reload = PLAYER.indexOf('function reloadSrc(')
    expect(reload).toBeGreaterThan(-1)
    const reloadSeg = PLAYER.slice(reload, reload + 500)
    expect(reloadSeg).toContain('fromStart = false')
    expect(reloadSeg).toContain('resumeAfterReload = fromStart ? 0')
    expect(reloadSeg).toContain('setupSource(props.src)')
    const restart = PLAYER.indexOf('function restart()')
    expect(restart).toBeGreaterThan(-1)
    const restartSeg = PLAYER.slice(restart, restart + 900)
    expect(restartSeg).toContain('if (errorMsg.value)')
    expect(restartSeg).toContain('errorMsg.value = \'\'')
    expect(restartSeg).toContain('reloadSrc(true)')
  })

  it('VideoPlayer 暴露 retryNow 并防止异步引擎加载竞态', () => {
    expect(PLAYER).toContain('retryNow,')
    expect(PLAYER).toContain('sourceSetupToken')
    const i = PLAYER.indexOf("const Hls = await loadHls()")
    expect(i).toBeGreaterThan(-1)
    expect(PLAYER.slice(i, i + 320)).toContain('setupToken !== sourceSetupToken')
  })
})

describe('搜索并发对齐 Fongmi + 轮次隔离', () => {
  it('32 位不再硬编码串行/12 并发上限，仍保留 debug.meow.serial 回退', () => {
    expect(SERVER).not.toContain('is32BitAndroid() && !boolProp("debug.meow.noserial")')
    expect(SERVER).toContain('if (boolProp("debug.meow.serial"))')
    expect(SERVER).toContain('32 位并发模式')
    expect(SERVER).not.toContain('memBound = Math.min(memBound, 12)')
    expect(SERVER).toContain('if (userSet) {')
    // 共享池初始 core=4/max=32，必须显式把 core 对齐到 want，否则 20 线程只跑 4 个 worker
    expect(SERVER).toContain('if (SEARCH_POOL.getCorePoolSize() < want)')
    expect(SERVER).toContain('SEARCH_POOL.setCorePoolSize(want)')
    expect(SERVER).toContain('o.put("searchPoolCore", sp.getCorePoolSize())')
  })

  it('旧轮收尾不能 drain 新轮队列，新一轮开始时取消旧轮外层 Future', () => {
    expect(SERVER).toContain('roundFutures')
    expect(SERVER).toContain('SEARCH_EPOCH.get() == myEpoch')
    expect(SERVER).toContain('cancelSearchFutures(CURRENT_SEARCH_FUTURES)')
    expect(SERVER).toContain('CURRENT_SEARCH_FUTURES = roundFutures')
  })
})

describe('搜索轮询避免无变化重渲染', () => {
  it('条目数没变且未 done 时不重复赋值 groups', () => {
    expect(SEARCH).toContain('renderedCount')
    expect(SEARCH).toMatch(/groupsNow\.length !== renderedCount\s*\|\|\s*snapshot\.done/)
  })
})