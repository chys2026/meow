<script setup lang="ts">
/**
 * 网盘扫码登录弹层（PC / Web）。
 *
 * 背景：肥猫 jar 的网盘扫码界面是 Android AlertDialog，JVM 宿主弹不出来，
 * 电脑端播放网盘资源只会报「未登录夸克」。这里复刻同一套夸克二维码流程，
 * 由前端自己画码、后端轮询并保存 cookie。
 *
 * 三个照搬设置页弹层的约定（与 AboutDialog 相同，踩过的坑不再重复踩）：
 *  1. Teleport to body：否则被 sticky 顶栏盖住；
 *  2. data-tv-scope：TV 方向键收窄到弹层内；
 *  3. 首项 data-tv-first + 渲染后 __meowTvFocus：Vue 重渲染会抹掉焦点 class。
 */
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { createPanQr, pollPanQr, savePanCookie } from '@/api/pan'
import { qrSvg } from '@/utils/qr'

const props = defineProps<{
  open: boolean
  site?: string
  /** 播放页带过来的原始错误（「未登录夸克…」），显示在提示里 */
  reason?: string
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'success'): void
}>()

const phase = ref<'loading' | 'ready' | 'expired' | 'error'>('loading')
const qrImage = ref('')
const tip = ref('请使用夸克 APP 扫码登录')
const error = ref('')
const token = ref('')
const secondsLeft = ref(0)
const manualOpen = ref(false)
const manualCookie = ref('')
const manualBusy = ref(false)
const firstBtn = ref<HTMLElement>()

let pollTimer: ReturnType<typeof setInterval> | null = null
let countdownTimer: ReturnType<typeof setInterval> | null = null
let polling = false

function stopTimers(): void {
  if (pollTimer) clearInterval(pollTimer)
  if (countdownTimer) clearInterval(countdownTimer)
  pollTimer = null
  countdownTimer = null
  polling = false
}

function focusFirst(): void {
  void nextTick(() => {
    const el = firstBtn.value
    if (!el) return
    const w = window as unknown as {
      __meowTvNav?: unknown
      __meowTvFocus?: (t: Element, pin?: boolean) => boolean
    }
    if (typeof w.__meowTvNav === 'function' && typeof w.__meowTvFocus === 'function') {
      w.__meowTvFocus(el, true)
    } else {
      el.focus()
    }
  })
}

function startCountdown(): void {
  secondsLeft.value = 4 * 60
  countdownTimer = setInterval(() => {
    secondsLeft.value = Math.max(0, secondsLeft.value - 1)
    if (secondsLeft.value <= 0) {
      stopTimers()
      phase.value = 'expired'
    }
  }, 1000)
}

function startPoll(site: string, qrToken: string): void {
  pollTimer = setInterval(async () => {
    if (polling) return
    polling = true
    try {
      const r = await pollPanQr(site, qrToken)
      if (r.state === 'success') {
        stopTimers()
        emit('success')
        emit('close')
      } else if (r.state === 'expired') {
        stopTimers()
        phase.value = 'expired'
      }
    } catch {
      // 单次轮询失败不打断：偶发网络抖动不该让二维码立即作废
    } finally {
      polling = false
    }
  }, 1500)
}

async function refresh(): Promise<void> {
  stopTimers()
  phase.value = 'loading'
  error.value = ''
  qrImage.value = ''
  const site = props.site || 'quark'
  try {
    const r = await createPanQr(site)
    token.value = r.token
    qrImage.value = qrSvg(r.qr, 240)
    tip.value = r.tip || '请使用夸克 APP 扫码登录'
    phase.value = 'ready'
    startCountdown()
    startPoll(site, r.token)
    focusFirst()
  } catch (e) {
    phase.value = 'error'
    error.value = e instanceof Error ? e.message : String(e)
    focusFirst()
  }
}

async function saveManual(): Promise<void> {
  const cookie = manualCookie.value.trim()
  if (!cookie || manualBusy.value) return
  manualBusy.value = true
  error.value = ''
  try {
    const r = await savePanCookie(props.site || 'quark', cookie)
    if (r.ok) {
      stopTimers()
      emit('success')
      emit('close')
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    manualBusy.value = false
  }
}

function close(): void {
  stopTimers()
  emit('close')
}

watch(
  () => props.open,
  (v) => {
    if (v) {
      manualOpen.value = false
      manualCookie.value = ''
      void refresh()
    } else {
      stopTimers()
    }
  },
)

onBeforeUnmount(stopTimers)
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      data-tv-scope
      class="fixed inset-0 z-[120] flex items-center justify-center bg-black/70 p-4 sm:p-6"
      @click.self="close"
    >
      <div
        class="glass-dialog flex max-h-full w-full max-w-md flex-col overflow-hidden rounded-xl border border-line-hover"
      >
        <div class="flex shrink-0 items-center gap-3 border-b border-line px-4 py-3">
          <div class="min-w-0 flex-1">
            <div class="text-sm font-medium text-ink">登录网盘</div>
            <div class="mt-0.5 text-[12px] text-ink-3">夸克网盘 · 扫码登录</div>
          </div>
          <button
            ref="firstBtn"
            type="button"
            class="shrink-0 rounded-md bg-card px-2.5 py-1.5 text-[11px] text-ink-2 transition hover:bg-card-hover hover:text-ink"
            @click="close"
          >
            关闭
          </button>
        </div>

        <div class="min-h-0 flex-1 overflow-y-auto px-4 py-4">
          <p v-if="reason" class="mb-3 rounded-md bg-warn/10 px-2.5 py-2 text-[11px] text-warn">
            {{ reason }}
          </p>

          <div class="flex flex-col items-center">
            <div
              v-if="phase === 'ready'"
              class="flex h-[240px] w-[240px] items-center justify-center rounded-lg bg-white p-2"
              v-html="qrImage"
            ></div>
            <div
              v-else-if="phase === 'loading'"
              class="flex h-[240px] w-[240px] flex-col items-center justify-center gap-2 rounded-lg border border-line bg-field/40 text-xs text-ink-3"
            >
              <span class="inline-block h-5 w-5 animate-spin rounded-full border-2 border-line border-t-accent"></span>
              正在申请二维码…
            </div>
            <div
              v-else
              class="flex h-[240px] w-[240px] flex-col items-center justify-center gap-2 rounded-lg border border-line bg-field/40 text-xs text-ink-3"
            >
              <span>{{ phase === 'expired' ? '二维码已过期' : '二维码申请失败' }}</span>
              <span v-if="error" class="px-4 text-center text-[11px] text-ink-4">{{ error }}</span>
            </div>

            <p v-if="phase === 'ready'" class="mt-3 text-center text-xs text-ink-2">{{ tip }}</p>
            <p v-if="phase === 'ready'" class="mt-1 text-[11px] text-ink-4">
              剩余 {{ Math.floor(secondsLeft / 60) }}:{{ String(secondsLeft % 60).padStart(2, '0') }}，扫码成功后自动完成
            </p>

            <div class="mt-3 flex flex-wrap items-center justify-center gap-2">
              <button
                type="button"
                class="rounded-md border border-line bg-field px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
                :disabled="phase === 'loading'"
                @click="refresh()"
              >
                {{ phase === 'expired' ? '刷新二维码' : '重新获取' }}
              </button>
              <button
                type="button"
                class="rounded-md border border-line bg-field px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
                @click="manualOpen = !manualOpen"
              >
                {{ manualOpen ? '收起手动输入' : '手动粘贴 Cookie' }}
              </button>
            </div>
          </div>

          <div v-if="manualOpen" class="mt-4 rounded-lg border border-line bg-field/40 p-3">
            <p class="text-[11px] text-ink-3">
              扫码不方便时，可从已登录的夸克网页版复制 Cookie（含 <code>__pus=</code>）粘贴到这里。
            </p>
            <textarea
              v-model="manualCookie"
              rows="3"
              spellcheck="false"
              placeholder="__pus=...; __kp=...; ..."
              class="mt-2 w-full resize-y rounded-md border border-line bg-field px-2.5 py-2 font-mono text-[11px] text-ink outline-none transition focus:border-accent"
            ></textarea>
            <div class="mt-2 flex items-center justify-end gap-2">
              <button
                type="button"
                class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                :disabled="manualBusy || !manualCookie.trim()"
                @click="saveManual()"
              >
                {{ manualBusy ? '保存中…' : '保存' }}
              </button>
            </div>
            <p v-if="error" class="mt-1.5 text-[11px] text-warn">{{ error }}</p>
          </div>
        </div>
      </div>
    </div>
  </Teleport>
</template>
