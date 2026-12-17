<script setup lang="ts">
/**
 * 设置页统一的“高级”折叠。
 *
 * 用原生 details/summary：Chrome 66 / 老 WebView / TV 都能用，不引入新 API。
 * TV 上 summary 本身可聚焦，沿用现有 tv-nav 的焦点逻辑。
 */
withDefaults(
  defineProps<{
    title?: string
    hint?: string
  }>(),
  { title: '高级', hint: '' },
)
</script>

<template>
  <details class="settings-advanced mt-3 rounded-lg border border-line bg-white/[0.02] px-3 py-2">
    <summary
      class="flex cursor-pointer list-none items-center gap-2 rounded-md text-[11px] text-ink-2 outline-none focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent/60"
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
      <span class="font-medium">{{ title }}</span>
      <span v-if="hint" class="min-w-0 truncate text-ink-3">{{ hint }}</span>
    </summary>
    <div class="mt-2">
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
