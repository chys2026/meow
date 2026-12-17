<script setup lang="ts">
/**
 * 设置页统一的“高级”折叠。
 *
 * 用原生 details/summary：Chrome 66 / 老 WebView / TV 都能用，不引入新 API。
 *
 * 实测（2026-12-17，tv-nav）：summary 带 tabindex 会进入候选集，
 * OK 键触发 click 能展开，不是“TV 无法聚焦”。真正的问题是标题区太矮，
 * 焦点环只有一行字高；这里把点击区抬到 36px，并显示展开/收起。
 */
import { onMounted, ref } from 'vue'

const props = withDefaults(
  defineProps<{
    title?: string
    hint?: string
    /** 首次渲染就展开（连接页的后端地址属于主配置，不该藏起来） */
    defaultOpen?: boolean
  }>(),
  { title: '高级', hint: '', defaultOpen: false },
)

const root = ref<HTMLDetailsElement | null>(null)
const open = ref(props.defaultOpen)

onMounted(() => {
  if (root.value && props.defaultOpen) root.value.open = true
})

function onToggle(e: Event): void {
  open.value = (e.target as HTMLDetailsElement).open
}
</script>

<template>
  <details
    ref="root"
    class="settings-advanced mt-3 rounded-lg border border-line bg-white/[0.02] px-3 py-1.5"
    @toggle="onToggle"
  >
    <summary
      tabindex="0"
      class="flex min-h-[36px] cursor-pointer list-none items-center gap-2 rounded-md text-xs text-ink-2 outline-none focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent/60"
    >
      <svg
        class="h-3 w-3 shrink-0 text-ink-3 transition-transform"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="2.5"
        aria-hidden="true"
      >
        <path d="m9 18 6-6-6-6" />
      </svg>
      <span class="shrink-0 font-medium">{{ title }}</span>
      <span v-if="hint" class="hidden min-w-0 truncate text-[11px] text-ink-3 sm:inline">{{ hint }}</span>
      <span class="ml-auto shrink-0 text-[11px] text-ink-3">{{ open ? '收起' : '展开' }}</span>
    </summary>
    <div class="mt-1">
      <slot />
    </div>
  </details>
</template>

<style scoped>
summary::-webkit-details-marker {
  display: none;
}
details[open] > summary > svg {
  transform: rotate(90deg);
}
</style>
