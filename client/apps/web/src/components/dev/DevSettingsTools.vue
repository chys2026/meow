<script setup lang="ts">
/**
 * 设置页「开发工具」：模拟壳身份 + 设备尺寸预览。
 *
 * **只在 DEV 构建加载**：SettingsView 用 `import.meta.env.DEV` 动态引入本组件，
 * 生产构建不会把它打进包（也不会渲染任何入口）。
 *
 * 身份规范的约束不变：本组件只写 `localStorage` 覆盖，由 `deviceProfile`
 * 开机写入 `html[data-shell]`；切换后必须 reload，不能在运行中热切。
 */
import { computed, ref } from 'vue'
import TileSelect from '@/components/common/TileSelect.vue'
import { currentShell } from '@/compat/shell'
import { devIdentityChoice, setDevIdentity, type DevIdentity } from '@/compat/devShell'
import { found as updFound, openDialog as openUpdateDialog } from '@/stores/appUpdate'

const props = defineProps<{
  /** 自动识别出来的安装文档身份（pc / macos / tv / ios / fnos / web） */
  autoIdentity: string
  /** 「连接」说明的最终落点，用于核对 */
  installDocUrl: string
}>()

const devIdentity = ref<DevIdentity>(devIdentityChoice())
const identityOptions = computed(() => [
  { value: 'auto', label: `自动（${shellNow.value} · ${props.autoIdentity}）` },
  { value: 'pc', label: 'Windows PC' },
  { value: 'macos', label: 'macOS' },
  { value: 'tv', label: 'TV' },
  { value: 'ios', label: 'iOS' },
  { value: 'fnos', label: 'fnOS' },
  { value: 'web', label: 'Web' },
])

function pickIdentity(v: string | number) {
  setDevIdentity(String(v) as DevIdentity)
  location.reload()
}

/** 设备预览：应用内 iframe，尺寸就是真实视口，再等比缩放塞进当前窗口 */
const preview = ref<{ w: number; h: number; scale: number } | null>(null)
const previewSrc = location.origin + location.pathname + '?devPreview=1#/settings'

function openPreview(w: number, h: number) {
  const scale = Math.min((window.innerWidth - 48) / w, (window.innerHeight - 96) / h, 1)
  preview.value = { w, h, scale: Math.max(0.2, scale) }
}

const shellNow = computed(() => currentShell())

/** 预览升级弹框：假版本号，只用于看样式；不会真的下载。 */
function previewUpdate() {
  updFound.value = {
    version: '9.9.9',
    url: 'https://github.com/upchr/meow/releases',
    sha256: '',
    size: 12582912,
    notes: [
      '1. 修复播放页偶发黑屏。',
      '2. 增强搜索源的健康检查。',
      '3. 优化 TV 遥控器焦点路径。',
      '4. 修复部分网盘登录状态不刷新的问题。',
      '5. 调整设置页说明文字。',
      '6. 这是一条比较长的更新说明，用来检查自动换行、行高和滚动区域是否正常。',
      '7. 提升缓存清理的稳定性。',
      '8. 修复 iOS 外部后端切换后的状态显示。',
      '9. 更新依赖与构建脚本。',
      '10. 其他细节优化。',
    ].join(String.fromCharCode(10)),
    lasttime: '2026-12-17',
    kind: 'shell',
    packageId: 'meow-pc',
    fileName: 'Meow-9.9.9-preview.exe',
  }
  openUpdateDialog()
}
</script>

<template>
  <div
    class="mt-3 flex flex-wrap items-center gap-2 rounded-md border border-dashed border-line px-2.5 py-2 text-[11px] text-ink-3"
  >
    <div class="w-full max-w-[21rem]">
      <TileSelect
        :model-value="devIdentity"
        label="模拟身份（开发）"
        :options="identityOptions"
        menu-width="13rem"
        @update:model-value="pickIdentity"
      />
    </div>
    <span>切换后自动刷新；影响端专属分区</span>
    <code class="min-w-0 truncate text-[10px] text-ink-3">{{ props.installDocUrl }}</code>

    <span class="w-full text-[10px] text-ink-3">
      设备预览（应用内 iframe：尺寸就是真实视口，等比缩放显示）
    </span>
    <button
      type="button"
      class="rounded-md border border-line px-2 py-1 text-[11px] text-ink-2 hover:bg-card-hover"
      @click="openPreview(1280, 800)"
    >
      桌面 1280×800
    </button>
    <button
      type="button"
      class="rounded-md border border-line px-2 py-1 text-[11px] text-ink-2 hover:bg-card-hover"
      @click="openPreview(1920, 1080)"
    >
      TV 1920×1080
    </button>
    <button
      type="button"
      class="rounded-md border border-line px-2 py-1 text-[11px] text-ink-2 hover:bg-card-hover"
      @click="openPreview(390, 844)"
    >
      iPhone 390×844
    </button>
    <button
      type="button"
      class="rounded-md border border-line px-2 py-1 text-[11px] text-ink-2 hover:bg-card-hover"
      @click="openPreview(412, 915)"
    >
      Android 412×915
    </button>
    <button
      type="button"
      class="rounded-md border border-accent/40 px-2 py-1 text-[11px] text-accent hover:bg-accent/10"
      @click="previewUpdate"
    >
      预览升级弹框
    </button>
  </div>

  <Teleport to="body">
    <div v-if="preview" class="fixed inset-0 z-[1000] flex flex-col bg-black/85 backdrop-blur-sm">
      <div class="flex flex-wrap items-center gap-3 px-4 py-2 text-xs text-white/80">
        <span>
          设备预览：{{ preview.w }}×{{ preview.h }}（缩放 {{ Math.round(preview.scale * 100) }}%）
        </span>
        <button
          type="button"
          class="rounded border border-white/25 px-2 py-0.5 text-white/80 transition hover:bg-white/10"
          @click="preview = null"
        >
          关闭
        </button>
      </div>
      <div class="flex min-h-0 flex-1 items-center justify-center overflow-hidden p-4">
        <iframe
          :src="previewSrc"
          :style="{
            width: preview.w + 'px',
            height: preview.h + 'px',
            transform: 'scale(' + preview.scale + ')',
          }"
          class="shrink-0 origin-center rounded-md border border-white/20 bg-black shadow-2xl"
          title="设备预览"
        />
      </div>
    </div>
  </Teleport>
</template>
