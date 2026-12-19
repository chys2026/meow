import { describe, expect, it } from 'vitest'
import {
  hongguoDanmakuUrlFromPlayUrl,
  resolveDirectDanmakuTarget,
} from '@/utils/hongguoDanmaku'

describe('hongguoDanmakuUrlFromPlayUrl', () => {
  it('把红果 stream 地址精确替换为 danmaku 并保留分集参数', () => {
    const input = 'http://127.0.0.1:19342/hongguo/stream?vid=v1&quality=best&sid=s1&duration=142000'
    const out = hongguoDanmakuUrlFromPlayUrl(input)
    const u = new URL(out)
    expect(u.origin).toBe('http://127.0.0.1:19342')
    expect(u.pathname).toBe('/hongguo/danmaku')
    expect(u.searchParams.get('vid')).toBe('v1')
    expect(u.searchParams.get('sid')).toBe('s1')
    expect(u.searchParams.get('duration')).toBe('142000')
    expect(u.searchParams.get('quality')).toBe('best')
  })

  it('兼容带网关前缀和结尾斜杠的 stream 路径', () => {
    expect(hongguoDanmakuUrlFromPlayUrl('http://host/drpy/hongguo/stream/')).toContain(
      '/drpy/hongguo/danmaku',
    )
  })

  it('解包通用流代理中的真实红果地址', () => {
    const target = encodeURIComponent('http://127.0.0.1:19342/hongguo/stream?sid=s&vid=v')
    const out = hongguoDanmakuUrlFromPlayUrl(`http://meow/api/proxy/stream?url=${target}`)
    expect(new URL(out).pathname).toBe('/hongguo/danmaku')
  })

  it('从多线路地址数组中选择第一个有效红果地址', () => {
    const out = hongguoDanmakuUrlFromPlayUrl([
      '',
      'http://127.0.0.1:19342/hongguo/stream?sid=s&vid=v',
    ])
    expect(new URL(out).searchParams.get('vid')).toBe('v')
  })

  it.each([
    ['腾讯', 'https://v.qq.com/x/cover/example.m3u8'],
    ['爱奇艺', 'https://cache.m.iqiyi.com/example.ts'],
    ['其他 CMS', 'http://127.0.0.1:9978/api/proxy/stream?url=https%3A%2F%2Fexample.com%2Fa.m3u8'],
    ['空地址', ''],
    ['非法地址', 'not a url'],
  ])('不接管%s播放地址', (_name, url) => {
    expect(hongguoDanmakuUrlFromPlayUrl(url)).toBe('')
  })
})

describe('resolveDirectDanmakuTarget', () => {
  it('红果播放地址优先于通用 spider 弹幕字段，且不透传播放 header', () => {
    const target = resolveDirectDanmakuTarget({
      url: 'http://127.0.0.1:19342/hongguo/stream?sid=s&vid=v',
      danmaku: 'https://example.com/old-danmaku.xml',
      header: { Referer: 'https://example.com' },
    })

    expect(target?.source).toBe('hongguo')
    expect(target?.url).toContain('/hongguo/danmaku?')
    expect(target?.header).toBeUndefined()
  })

  it('非红果地址保留原有 spider 弹幕地址和 header', () => {
    const header = { 'User-Agent': 'spider-ua' }
    const target = resolveDirectDanmakuTarget({
      url: 'https://v.qq.com/x/cover/example.m3u8',
      danmaku: 'https://dm.example.com/100.xml',
      header,
    })

    expect(target).toEqual({
      source: 'spider',
      url: 'https://dm.example.com/100.xml',
      header,
    })
  })

  it('没有精确弹幕地址时返回 null，交由剧名搜索链处理', () => {
    expect(resolveDirectDanmakuTarget({ url: 'https://v.qq.com/a.m3u8' })).toBeNull()
    expect(resolveDirectDanmakuTarget(null)).toBeNull()
  })
})
