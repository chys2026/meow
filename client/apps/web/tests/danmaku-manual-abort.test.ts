import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 手选弹幕 / 视频播放互相拖累的门禁（2026-12-08）。
 *
 * 实测症状：手选一条弹幕源后视频开始抖，换线路也播不了，只能退出播放页
 * 重进；重进后手选源又变回自动。根因有三类：
 *  1. 手选请求没有 Abort/超时：慢源/限流时一直占着同源连接和 HTTP 线程，
 *     视频分片与换线请求排在后面；
 *  2. 手选状态只在组件内存里，退出播放页就丢；
 *  3. 换线路时 `danmakuUrl` watcher 对同一个手选 URL 重复发请求。
 *
 * 这里锁住三处，防止以后重构把其中一条删掉又回到原症状。
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('手选弹幕：请求可取消 + 状态可恢复', () => {
  const view = read('src/components/player/VideoPlayer.vue')

  it('手选/首屏加载用 AbortController，且旧请求会被新请求掐掉', () => {
    expect(view).toContain('let dmAbort: AbortController | null = null')
    expect(view).toContain('dmAbort?.abort()')
    expect(view).toContain('ctl = new AbortController()')
    expect(view).toContain('init.signal = ctl.signal')
    expect(view).toContain("if ((e as { name?: string } | null)?.name === 'AbortError')")
  })

  it('手选有超时，超时只提示不拖住视频', () => {
    expect(view).toContain('pick ? 12_000 : 20_000')
    expect(view).toContain('弹幕源响应超时，视频继续播放')
  })

  it('手选源按 site+vod+当前集持久化，重进播放页能恢复', () => {
    expect(view).toContain("const DM_OVERRIDE_PREFIX = 'meow.dm.override:'")
    expect(view).toContain('sessionStorage.setItem(')
    expect(view).toContain('function restoreDmOverride()')
    expect(view).toContain('if (restoreDmOverride())')
    expect(view).toContain('void loadDanmaku(proxyDanmakuByUrl(dmOverrideUrl.value), { pick: true })')
  })

  it('同一集换线路不重复请求同一个手选 URL', () => {
    expect(view).toContain('const epKey = dmEpisodeKey()')
    expect(view).toContain('if (dmOverrideUrl.value && dmOverrideEpKey === epKey) return')
    expect(view).toContain('if (!pick && dmLoadingUrl === url) return')
  })

  it('退出播放页要 abort 并清掉定时器', () => {
    expect(view).toContain('dmAbort?.abort()')
    expect(view).toContain("dmAbortTimer = undefined")
    expect(view).toContain("dmLoadingUrl = ''")
  })
})

describe('后端手选直连：不能无限等', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')

  it('iqiyi 分片探测有 8 秒总截止，超时不写错误缓存', () => {
    expect(server).toContain('long deadline = System.currentTimeMillis() + 8_000L')
    expect(server).toContain('while (frag <= 30 && System.currentTimeMillis() < deadline)')
    expect(server).toContain('if (complete) IQIYI_DURATION.put(tvId, seconds)')
  })

  it('直取外部 URL 超时改为 4 秒（失败后回退标题不串行长等），并支持透传 Referer/UA', () => {
    expect(server).toContain('private static final int DANMAKU_DIRECT_TIMEOUT_MS = 4_000;')
    expect(server).toContain('String body = fetchText(url, DANMAKU_DIRECT_TIMEOUT_MS, referer.isEmpty() ? null : referer, ua);')
  })
})
