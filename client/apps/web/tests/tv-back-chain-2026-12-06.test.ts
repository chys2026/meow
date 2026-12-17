import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'

/**
 * 2026-12-06：TV 返回链修复的门禁。
 *
 * 背景（用户实报）：
 *   1. 弹幕搜索弹框按返回后焦点到了搜索按钮，但再按返回关不掉弹框；
 *   2. 之后详情页要按两次返回、播放页要按三次 —— 返回链里残留了
 *      已卸载播放器的闭包，把一次返回静默吃掉。
 *
 * 根因有两条，缺一不可：
 *   · tv-nav 的焦点是虚拟的（只加 `.meow-tv-focus` 类，不改 DOM 焦点），
 *     所以判"焦点是否已在按钮上"不能用 `document.activeElement`；
 *   · App 的返回包装器把 inner 闭包捕获了，页面卸载方只能改 `__meowInner`
 *     属性 —— 必须让包装器每次调用时重新读属性。
 */
const ROOT = join(__dirname, '..', '..', '..', '..')
const read = (...p: string[]) => readFileSync(join(ROOT, ...p), 'utf8')
const PLAYER = read('client', 'apps', 'web', 'src', 'components', 'player', 'VideoPlayer.vue')
const APP = read('client', 'apps', 'web', 'src', 'App.vue')
const TV_NAV_SRC = read('client', 'apps', 'tv', 'app', 'src', 'main', 'assets', 'tv-nav.js')

type Win = Window & { __meowTvNav?: (a: string) => boolean; __meowTvFocus?: (t: Element, pin?: boolean) => boolean }

function giveBox(el: Element, w = 100, h = 30, top = 200, left = 100): void {
  ;(el as HTMLElement).getBoundingClientRect = () =>
    ({ x: left, y: top, top, left, width: w, height: h, right: left + w, bottom: top + h, toJSON: () => ({}) }) as DOMRect
}

beforeEach(() => {
  document.documentElement.innerHTML = '<head></head><body></body>'
  document.querySelectorAll('#meow-tv-focus-style').forEach((e) => e.remove())
})

afterEach(() => {
  delete (window as any).__meowTvNav
  delete (window as any).__meowTvFocus
  delete (window as any).__meowTvDispose
  delete (window as any).__meowTvKeyOwner
})

describe('tv-nav 焦点是虚拟焦点（这条不成立，返回键判据就会写错）', () => {
  it('__meowTvFocus 只画类，不改 document.activeElement；方向键从它正常移动', () => {
    document.body.innerHTML = `
      <div id="dlg" data-tv-scope>
        <button id="close">✕</button>
        <input id="q">
        <button id="search">搜索</button>
        <div id="list"><button id="r1">第01集</button><button id="r2">第02集</button></div>
      </div>`
    giveBox(document.getElementById('dlg')!, 600, 600, 0, 0)
    giveBox(document.getElementById('close')!, 40, 30, 65, 520)
    giveBox(document.getElementById('q')!, 380, 30, 145, 20)
    giveBox(document.getElementById('search')!, 160, 30, 145, 410)
    giveBox(document.getElementById('r1')!, 560, 30, 200, 20)
    giveBox(document.getElementById('r2')!, 560, 30, 240, 20)
    // eslint-disable-next-line no-new-func
    new Function(TV_NAV_SRC)()
    const w = window as Win

    expect(w.__meowTvFocus!(document.getElementById('r2')!, true)).toBe(true)
    expect(document.querySelector('.meow-tv-focus')!.id).toBe('r2')

    // 关键不变量：虚拟焦点不等于 DOM 焦点
    expect(document.activeElement).toBe(document.body)

    expect(w.__meowTvFocus!(document.getElementById('search')!, true)).toBe(true)
    expect(document.querySelector('.meow-tv-focus')!.id).toBe('search')
    expect(document.activeElement).toBe(document.body)

    // 从搜索按钮按左键回到输入框（用户期望的"回顶"后导航仍然正常）
    w.__meowTvNav!('left')
    expect(document.querySelector('.meow-tv-focus')!.id).toBe('q')
  })
})

describe('弹幕搜索弹框：返回判据用虚拟焦点，且只在列表里才"回顶"', () => {
  it('用 .meow-tv-focus + 列表包含关系，不用 activeElement', () => {
    // 只切弹框分支本身（到 debugOn 分支为止），别把后面别的 activeElement 用法算进来
    const own = PLAYER.indexOf('ownConsumeBack = () =>')
    expect(own).toBeGreaterThan(-1)
    const i = PLAYER.indexOf('if (showDmSearch.value)', own)
    const j = PLAYER.indexOf('if (debugOn.value)', i)
    expect(i).toBeGreaterThan(own)
    expect(j).toBeGreaterThan(i)
    const block = PLAYER.slice(i, j)
    expect(block).toContain("document.querySelector<HTMLElement>('.meow-tv-focus')")
    expect(block).toContain('list.contains(focused)')
    // 注释里会提到 activeElement（解释为什么不能用），这里只禁代码里的比较
    expect(block).not.toContain('document.activeElement !==')
    // 关闭仍是统一出口
    expect(block).toContain('closeDmSearch()')
  })
})

describe('返回链不残留已卸载页面的闭包', () => {
  it('App 包装器每次调用都重新读 __meowInner（不闭包捕获）', () => {
    const i = APP.indexOf('function installTvBackHandler()')
    expect(i).toBeGreaterThan(-1)
    const block = APP.slice(i, i + 1600)
    const wrappedAt = block.indexOf('const wrapped = () => {')
    expect(wrappedAt).toBeGreaterThan(-1)
    const body = block.slice(wrappedAt, wrappedAt + 900)
    expect(body).toContain('const inner = (wrapped as')
    expect(body).toContain('.__meowInner')
  })

  it('播放器卸载：先关弹框，并把 App 包装器的 inner 换回下一任', () => {
    const i = PLAYER.indexOf('if (showDmSearch.value) closeDmSearch()')
    expect(i).toBeGreaterThan(-1)
    const block = PLAYER.slice(i, i + 900)
    expect(block).toContain('__meowInner')
    expect(block).toContain('prevConsumeBack')
  })
})

describe('搜索页 → 详情页：搜索页的返回钩子不能吃掉详情页的第一次返回', () => {
  const SEARCH = read('client', 'apps', 'web', 'src', 'views', 'SearchView.vue')

  it('跳详情前主动释放 __meowTvPageBack，且 handler 只在 search 路由生效', () => {
    expect(SEARCH).toContain('function releaseTvPageBack()')
    expect(SEARCH).toContain('releaseTvPageBack()')
    expect(SEARCH).toContain("if (route.name !== 'search') return false")
    expect(SEARCH).toContain("window.dispatchEvent(new Event('meow:tv-pageback'))")
  })
})
