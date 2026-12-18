<script setup lang="ts">
/**
 * TV 搜索内置键盘（遥控器专用，不唤起系统输入法）。
 *
 * 交互：
 *  - 方向键在 26 键网格 / 候选字 / 功能键之间移动，OK 选择；
 *  - 输入拼音后候选字横排展示（最多 16 个，按词频排序），按 ↑ 到候选行选字；
 *  - `分词` 键插入 `'`，用于 fang'an 这类歧义音节；
 *  - 未选候选直接「搜索」时，剩余的拼音字母按字面拼进关键词（方便搜英文）。
 *  - 弹层用 `data-tv-scope` 把焦点锁在里面；返回键（Escape）关闭并还原页面焦点。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import {
  formatPinyinBuffer,
  getPinyinCandidates,
  pickPinyinCandidate,
} from '@/utils/tvPinyin'

const props = defineProps<{ modelValue: string }>()
const emit = defineEmits<{
  (e: 'update:modelValue', v: string): void
  (e: 'confirm', v: string): void
  (e: 'close'): void
}>()

const text = ref(props.modelValue || '')
const comp = ref('')
const numMode = ref(false)
const lastKeyId = ref('q')
const keyEls = new Map<string, HTMLButtonElement>()

type KeyDef = {
  id: string
  label: string
  act: 'char' | 'sep' | 'back' | 'space' | 'clear' | 'toggle' | 'confirm' | 'close'
  char?: string
  accent?: boolean
}

function charKeys(s: string): KeyDef[] {
  return s.split('').map((c) => ({ id: c, label: c, act: 'char', char: c }))
}

const letterRows: KeyDef[][] = [
  charKeys('qwertyuiop'),
  [
    ...charKeys('asdfghjkl'),
    { id: 'back', label: '⌫', act: 'back' },
  ],
  [
    ...charKeys('zxcvbnm'),
    { id: 'sep', label: "分词 '", act: 'sep' },
    { id: 'toggle', label: '123', act: 'toggle' },
  ],
]

const symbolRows: KeyDef[][] = [
  charKeys('1234567890'),
  [
    ...charKeys('-_:;,.?!/'),
    { id: 'back', label: '⌫', act: 'back' },
  ],
  [
    ...charKeys('@#%&*()[]'),
    { id: 'toggle', label: 'ABC', act: 'toggle' },
  ],
]

const rows = computed(() => (numMode.value ? symbolRows : letterRows))

const candidates = computed(() => getPinyinCandidates(comp.value))
const compDisplay = computed(() => formatPinyinBuffer(comp.value))
const previewText = computed(() => text.value + comp.value.replace(/'/g, ''))

function tvFocus(el: HTMLElement | undefined) {
  if (!el) return
  const w = window as unknown as {
    __meowTvFocus?: (target: Element, pin?: boolean) => boolean
  }
  if (document.documentElement.dataset.tv === '1' && typeof w.__meowTvFocus === 'function') {
    w.__meowTvFocus(el, true)
  } else {
    try {
      el.focus()
    } catch {
      /* 忽略 */
    }
  }
}

function setKeyRef(id: string, el: unknown) {
  if (el instanceof HTMLButtonElement) keyEls.set(id, el)
  else keyEls.delete(id)
}

function syncText() {
  emit('update:modelValue', text.value)
}

function pick(ch: string) {
  if (!comp.value) return
  const r = pickPinyinCandidate(comp.value, ch)
  text.value += r.char
  comp.value = r.rest
  syncText()
  nextTick(() => tvFocus(keyEls.get(lastKeyId.value) || keyEls.get('q')))
}

function backspace() {
  if (comp.value) {
    comp.value = comp.value.slice(0, -1)
    return
  }
  if (text.value) {
    text.value = text.value.slice(0, -1)
    syncText()
  }
}

function clearAll() {
  const had = !!text.value || !!comp.value
  text.value = ''
  comp.value = ''
  if (had) syncText()
}

function pressKey(k: KeyDef) {
  if (k.act === 'char' && k.char) {
    lastKeyId.value = k.id
    comp.value += k.char
    return
  }
  if (k.act === 'sep') {
    lastKeyId.value = k.id
    if (comp.value && !comp.value.endsWith("'")) comp.value += "'"
    return
  }
  if (k.act === 'back') {
    backspace()
    return
  }
  if (k.act === 'space') {
    lastKeyId.value = 'space'
    if (candidates.value.length) pick(candidates.value[0])
    else {
      text.value += ' '
      syncText()
    }
    return
  }
  if (k.act === 'clear') {
    clearAll()
    return
  }
  if (k.act === 'toggle') {
    numMode.value = !numMode.value
    return
  }
  if (k.act === 'confirm') {
    finish()
    return
  }
  if (k.act === 'close') close()
}

function finish() {
  // 未选候选的拼音按字面拼进关键词（英文名/拼音检索仍可用；中文需先选候选字）
  const out = (text.value + comp.value.replace(/'/g, '')).trim()
  text.value = out
  comp.value = ''
  emit('update:modelValue', out)
  emit('confirm', out)
}

function close() {
  emit('close')
}

function onDocKeydown(e: KeyboardEvent) {
  if (e.ctrlKey || e.metaKey || e.altKey) return
  if (e.key === 'Escape') {
    e.preventDefault()
    e.stopPropagation()
    close()
    return
  }
  if (e.key === 'Backspace') {
    e.preventDefault()
    e.stopPropagation()
    backspace()
    return
  }
  if (e.key === 'Enter') {
    e.preventDefault()
    e.stopPropagation()
    finish()
    return
  }
  if (e.key.length === 1) {
    e.preventDefault()
    e.stopPropagation()
    lastKeyId.value = e.key.toLowerCase()
    comp.value += e.key.toLowerCase()
  }
}

onMounted(() => {
  window.addEventListener('keydown', onDocKeydown, true)
  // 进弹层先把焦点放到 q 键；tv-nav 的 activeScope 也会做同样的事，重复调用无副作用
  nextTick(() => tvFocus(keyEls.get('q')))
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onDocKeydown, true)
})
</script>

<template>
  <Teleport to="body">
    <div
      class="fixed inset-0 z-[150] flex items-end justify-center bg-black/60 px-4 pb-5"
      @click.self="close"
    >
      <div
        class="tvkb-panel w-full max-w-[1040px] rounded-2xl border border-line bg-elevated p-4 text-ink shadow-2xl"
        role="dialog"
        aria-modal="true"
        aria-label="搜索键盘"
        data-tv-scope
      >
        <!-- 输入预览 -->
        <div class="flex items-center gap-3">
          <div
            class="tvkb-preview flex min-h-[46px] min-w-0 flex-1 items-center gap-1 overflow-hidden rounded-xl border border-line bg-base px-4 text-[20px] leading-none"
          >
            <span v-if="!previewText" class="text-[15px] text-ink-3">输入片名（拼音选字）…</span>
            <span class="truncate">{{ text }}</span>
            <span v-if="comp" class="tvkb-comp shrink-0 text-accent">{{ compDisplay }}</span>
          </div>
          <span class="shrink-0 text-[12px] text-ink-3">↑ 选字 · ⌫ 删除 · OK 输入</span>
        </div>

        <!-- 候选字 -->
        <div v-if="candidates.length" class="tvkb-cands mt-3 flex min-h-[42px] flex-wrap items-center" data-tv-hrow>
          <button
            v-for="(c, i) in candidates"
            :key="c + i"
            type="button"
            class="tvkb-cand h-[38px] w-[48px] shrink-0 rounded-lg border border-line bg-panel text-[19px] font-medium text-ink hover:border-accent/60"
            @click="pick(c)"
          >{{ c }}</button>
        </div>
        <div v-else class="mt-3 flex min-h-[42px] items-center justify-center text-[12px] text-ink-3">
          {{ comp ? '继续输入拼音字母…' : '选择字母输入拼音；直接按「搜索」按当前文字检索' }}
        </div>

        <!-- 键盘 -->
        <div class="tvkb-rows mt-2">
          <div v-for="(row, ri) in rows" :key="ri" class="tvkb-row flex">
            <button
              v-for="k in row"
              :key="k.id"
              :ref="(el) => setKeyRef(k.id, el)"
              type="button"
              class="tvkb-key h-[46px] min-w-0 flex-1 rounded-lg border border-line bg-panel px-1 text-[18px] font-medium text-ink hover:border-accent/60"
              :class="{ 'tvkb-key-wide': k.act === 'back' }"
              :data-tv-first="k.id === 'q' ? true : undefined"
              @click="pressKey(k)"
            >{{ k.label }}</button>
          </div>
          <div class="tvkb-row flex">
            <button
              :ref="(el) => setKeyRef('space', el)"
              type="button"
              class="tvkb-key tvkb-space min-w-0 rounded-lg border border-line bg-panel px-2 text-[16px] font-medium text-ink hover:border-accent/60"
              @click="pressKey({ id: 'space', label: '空格', act: 'space' })"
            >空格</button>
            <button
              :ref="(el) => setKeyRef('clear', el)"
              type="button"
              class="tvkb-key tvkb-fn min-w-0 rounded-lg border border-line bg-panel px-2 text-[15px] font-medium text-ink-2 hover:border-accent/60"
              @click="pressKey({ id: 'clear', label: '清空', act: 'clear' })"
            >清空</button>
            <button
              :ref="(el) => setKeyRef('close', el)"
              type="button"
              class="tvkb-key tvkb-fn min-w-0 rounded-lg border border-line bg-panel px-2 text-[15px] font-medium text-ink-2 hover:border-accent/60"
              @click="close"
            >关闭</button>
            <button
              :ref="(el) => setKeyRef('confirm', el)"
              type="button"
              class="tvkb-key tvkb-go min-w-0 rounded-lg bg-accent px-2 text-[16px] font-semibold text-on-accent hover:bg-accent-dim"
              @click="finish"
            >搜索</button>
          </div>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.tvkb-comp {
  text-decoration: underline;
  text-decoration-style: dashed;
  text-underline-offset: 4px;
}
.tvkb-row + .tvkb-row {
  margin-top: 6px;
}
.tvkb-key + .tvkb-key {
  margin-left: 6px;
}
.tvkb-key-wide {
  flex: 1.35 1 0%;
}
.tvkb-space {
  flex: 3 1 0%;
}
.tvkb-fn {
  flex: 1.15 1 0%;
}
.tvkb-go {
  flex: 1.7 1 0%;
}
.tvkb-cand + .tvkb-cand {
  margin-left: 6px;
}
.tvkb-panel :deep(.meow-tv-focus) {
  border-color: var(--color-accent, #03dac5);
}
</style>