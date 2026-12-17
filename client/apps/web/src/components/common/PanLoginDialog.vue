<script setup lang="ts">
/**
 * 网盘登录弹层（PC / Web / iOS）。
 *
 * 背景：肥猫 jar 的网盘登录界面是 Android AlertDialog（配置中心里那些
 * 「设置XX Cookie / 设置XX Token / 设置XX账号密码」），JVM 宿主弹不出来，
 * 电脑端播放网盘资源只会报「未登录XX」。这里按同一套凭据契约做前端入口：
 *
 *   夸克  扫码（复刻 jar 的夸克开放接口）+ 粘贴 Cookie
 *   UC/百度  粘贴 Cookie
 *   阿里/迅雷/光鸭  粘贴 Token
 *   123   手机号 + 密码（后端直连登录接口换 Token）
 *   天翼  本端不支持（图形验证码），说明原因并给替代路径
 *
 * 三个照搬设置页弹层的约定（与 AboutDialog 相同，踩过的坑不再重复踩）：
 *  1. Teleport to body：否则被 sticky 顶栏盖住；
 *  2. data-tv-scope：TV 方向键收窄到弹层内；
 *  3. 首项 data-tv-first + 渲染后 __meowTvFocus：Vue 重渲染会抹掉焦点 class。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  createPanQr,
  fetchPanStatus,
  loginPanPassword,
  pollPanQr,
  savePanCookie,
  type PanSiteStatus,
} from '@/api/pan'
import { qrSvg } from '@/utils/qr'

const props = defineProps<{
  open: boolean
  /** 想直接打开的网盘 id（播放页从错误信息里解析出来的那个） */
  site?: string
  /** 播放页带过来的原始错误（「未登录夸克…」），显示在提示里 */
  reason?: string
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'success'): void
}>()

const sites = ref<PanSiteStatus[]>([])
const activeId = ref('')
const phase = ref<'idle' | 'loading' | 'ready' | 'expired' | 'error'>('idle')
const qrImage = ref('')
const tip = ref('')
const error = ref('')
const token = ref('')
const secondsLeft = ref(0)
const manualCookie = ref('')
const busy = ref(false)
const qrPasteMode = ref(false)
const passport = ref('')
const password = ref('')
const firstBtn = ref<HTMLElement>()

let pollTimer: ReturnType<typeof setInterval> | null = null
let countdownTimer: ReturnType<typeof setInterval> | null = null
let polling = false

const active = computed(() => sites.value.find((s) => s.id === activeId.value) || null)
const isQr = computed(() => active.value?.kind === 'qr')

/** 网盘首字徽标：不依赖图片资源，TV/老内核也能稳定显示。 */
const PAN_BADGES: Record<string, string> = {
  quark: '夸',
  uc: 'UC',
  baidu: '百',
  ali: '阿',
  cloud123: '123',
  xunlei: '迅',
  guangya: '光',
  cloud189: '天',
}
function panBadge(id: string): string {
  return PAN_BADGES[id] || id.slice(0, 1).toUpperCase()
}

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

async function refreshQr(): Promise<void> {
  if (!isQr.value) return
  stopTimers()
  phase.value = 'loading'
  error.value = ''
  qrImage.value = ''
  const site = activeId.value
  try {
    const r = await createPanQr(site)
    token.value = r.token
    qrImage.value = qrSvg(r.qr, 240)
    tip.value = r.tip || '用手机扫码登录'
    phase.value = 'ready'
    startCountdown()
    startPoll(site, r.token)
  } catch (e) {
    phase.value = 'error'
    error.value = e instanceof Error ? e.message : String(e)
  }
}

/** 切到另一个网盘：清掉上一个的二维码与输入，别串味。 */
async function selectSite(id: string): Promise<void> {
  stopTimers()
  activeId.value = id
  manualCookie.value = ''
  passport.value = ''
  password.value = ''
  error.value = ''
  qrImage.value = ''
  phase.value = 'idle'
  qrPasteMode.value = false
  if (isQr.value) await refreshQr()
  focusFirst()
}

async function saveCredential(): Promise<void> {
  const v = manualCookie.value.trim()
  if (!v || busy.value || !active.value) return
  busy.value = true
  error.value = ''
  try {
    const r = await savePanCookie(active.value.id, v)
    if (r.ok) {
      await reloadStatus()
      emit('success')
      emit('close')
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    busy.value = false
  }
}

async function savePassword(): Promise<void> {
  if (!active.value || busy.value) return
  if (!passport.value.trim() || !password.value) {
    error.value = '手机号和密码都要填'
    return
  }
  busy.value = true
  error.value = ''
  try {
    const r = await loginPanPassword(active.value.id, passport.value.trim(), password.value)
    if (r.ok) {
      await reloadStatus()
      emit('success')
      emit('close')
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    busy.value = false
  }
}

async function reloadStatus(): Promise<void> {
  try {
    const r = await fetchPanStatus()
    sites.value = r.sites || []
  } catch {
    /* 状态刷新失败不影响本次登录结果 */
  }
}

function close(): void {
  stopTimers()
  emit('close')
}

/* TV 返回键：只在本弹框打开期间接管，关闭后还原下层处理器。 */
let prevBackHandler: (() => boolean) | null = null
function takeOverBackKey(): void {
  const w = window as unknown as { __meowTvConsumeBack?: (() => boolean) | null }
  prevBackHandler = w.__meowTvConsumeBack || null
  w.__meowTvConsumeBack = () => {
    close()
    return true
  }
}
function releaseBackKey(): void {
  const w = window as unknown as { __meowTvConsumeBack?: (() => boolean) | null }
  w.__meowTvConsumeBack = prevBackHandler
  prevBackHandler = null
}
function onEsc(e: KeyboardEvent): void {
  if (props.open && e.key === 'Escape') close()
}

watch(
  () => props.open,
  async (v) => {
    if (!v) {
      stopTimers()
      releaseBackKey()
      return
    }
    takeOverBackKey()
    await reloadStatus()
    // 优先打开调用方指定的网盘；否则第一个支持登录的
    const want = props.site && sites.value.some((s) => s.id === props.site)
      ? props.site
      : (sites.value.find((s) => s.kind !== 'unsupported') || sites.value[0])?.id || 'quark'
    await selectSite(want)
  },
  // immediate：调用方有可能直接以 open=true 挂载（比如诊断页深链），
  // 少了它列表会一直是空的
  { immediate: true },
)

onMounted(() => window.addEventListener('keydown', onEsc))
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onEsc)
  releaseBackKey()
  stopTimers()
})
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
        class="glass-dialog flex max-h-full w-full max-w-2xl flex-col overflow-hidden rounded-xl border border-line-hover"
      >
        <div class="flex shrink-0 items-center gap-3 border-b border-line px-4 py-3">
          <div class="min-w-0 flex-1">
            <div class="text-sm font-medium text-ink">登录网盘</div>
            <div class="mt-0.5 text-[12px] text-ink-3">
              登录一次即可，凭据存在后端，播放时自动带上
            </div>
          </div>
          <button
            ref="firstBtn"
            type="button"
            class="shrink-0 rounded-md border border-line bg-field px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover hover:text-ink"
            @click="close"
          >
            关闭
          </button>
        </div>

        <div class="flex min-h-0 flex-1 flex-col sm:flex-row">
          <!-- 左侧：网盘列表（卡片式；移动端两列，桌面端竖排） -->
          <div class="shrink-0 border-b border-line p-2 sm:w-52 sm:border-b-0 sm:border-r">
            <div class="mb-1.5 flex items-center gap-2 px-1">
              <span class="text-[11px] font-medium text-ink-2">选择网盘</span>
              <span class="text-[10px] text-ink-3">
                {{ sites.length }} 个 · {{ sites.filter((x) => x.loggedIn).length }} 个已登录
              </span>
            </div>
            <div
              v-if="sites.length"
              class="grid max-h-[55vh] grid-cols-2 gap-1 overflow-y-auto sm:grid-cols-1"
            >
              <button
                v-for="s in sites"
                :key="s.id"
                type="button"
                class="flex min-w-0 items-center gap-2 rounded-lg border px-2 py-2 text-left text-xs transition"
                :class="
                  s.id === activeId
                    ? 'border-accent/40 bg-accent/15 text-accent'
                    : 'border-line bg-field/30 text-ink-2 hover:border-accent/30 hover:bg-card-hover hover:text-ink'
                "
                @click="selectSite(s.id)"
              >
                <span
                  class="grid h-6 w-6 shrink-0 place-items-center rounded-md text-[10px] font-medium"
                  :class="s.id === activeId ? 'bg-accent/20 text-accent' : 'bg-card-hover text-ink-2'"
                >
                  {{ panBadge(s.id) }}
                </span>
                <span class="min-w-0 flex-1 truncate">{{ s.name }}</span>
                <span
                  class="shrink-0 text-[10px]"
                  :class="s.loggedIn ? (s.id === activeId ? 'text-accent' : 'text-ok') : 'text-ink-3'"
                >
                  {{ s.loggedIn ? '已登录' : '未登录' }}
                </span>
              </button>
            </div>
            <p v-else class="px-1 py-2 text-[11px] text-ink-3">正在读取网盘列表…</p>
          </div>

          <!-- 右侧：当前网盘的登录方式 -->
          <div class="min-h-0 flex-1 overflow-y-auto px-4 py-4">
            <p v-if="reason" class="mb-3 rounded-md bg-warn/10 px-2.5 py-2 text-[11px] text-warn">
              {{ reason }}
            </p>

            <template v-if="active">
              <div class="mb-2 flex items-center gap-2">
                <span class="grid h-7 w-7 shrink-0 place-items-center rounded-md bg-accent/15 text-[11px] font-medium text-accent">
                  {{ panBadge(active.id) }}
                </span>
                <span class="text-sm font-medium text-ink">{{ active.name }}</span>
                <span
                  class="rounded-full px-2 py-0.5 text-[10px]"
                  :class="active.loggedIn ? 'bg-ok/15 text-ok' : 'bg-field text-ink-3'"
                >
                  {{ active.loggedIn ? '已登录' : '未登录' }}
                </span>
              </div>
              <p class="mb-3 text-[11px] leading-relaxed text-ink-3">{{ active.hint }}</p>

              <!-- 扫码 -->
              <div v-if="isQr && !qrPasteMode" class="flex flex-col items-center">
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
                  class="flex h-[240px] w-[240px] flex-col items-center justify-center gap-2 rounded-lg border border-line bg-field/40 px-4 text-center text-xs text-ink-3"
                >
                  <span>{{ phase === 'expired' ? '二维码已过期' : '二维码申请失败' }}</span>
                  <span v-if="error" class="text-[11px] text-ink-4">{{ error }}</span>
                </div>

                <p v-if="phase === 'ready'" class="mt-3 text-center text-xs text-ink-2">{{ tip }}</p>
                <p v-if="phase === 'ready'" class="mt-1 text-[11px] text-ink-4">
                  剩余 {{ Math.floor(secondsLeft / 60) }}:{{ String(secondsLeft % 60).padStart(2, '0') }}，扫码成功后自动完成
                </p>
                <button
                  type="button"
                  class="mt-3 rounded-md border border-line bg-field px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover disabled:opacity-40"
                  :disabled="phase === 'loading'"
                  @click="refreshQr()"
                >
                  {{ phase === 'expired' ? '刷新二维码' : '重新获取' }}
                </button>
                <button
                  type="button"
                  class="mt-2 text-[11px] text-ink-3 underline decoration-dotted transition hover:text-ink"
                  @click="qrPasteMode = true"
                >
                  扫码不方便？手动粘贴 Cookie
                </button>
              </div>

              <!-- 账号密码（123） -->
              <div v-else-if="active.kind === 'password'" class="space-y-2">
                <input
                  v-model="passport"
                  type="tel"
                  inputmode="numeric"
                  placeholder="123 云盘手机号"
                  class="w-full rounded-md border border-line bg-field px-2.5 py-2 text-xs text-ink outline-none transition focus:border-accent"
                />
                <input
                  v-model="password"
                  type="password"
                  placeholder="密码"
                  class="w-full rounded-md border border-line bg-field px-2.5 py-2 text-xs text-ink outline-none transition focus:border-accent"
                  @keyup.enter="savePassword()"
                />
                <div class="flex items-center gap-2">
                  <button
                    type="button"
                    class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                    :disabled="busy || !passport.trim() || !password"
                    @click="savePassword()"
                  >
                    {{ busy ? '登录中…' : '登录' }}
                  </button>
                  <span class="text-[11px] text-ink-4">密码只发给 123 换 token，结果写进本机的登录文件（与 Android 端同格式）</span>
                </div>
                <p v-if="error" class="text-[11px] text-warn">{{ error }}</p>
              </div>

              <!-- 不支持 -->
              <div
                v-else-if="active.kind === 'unsupported'"
                class="rounded-md border border-line bg-field/40 px-3 py-2 text-[11px] text-ink-3"
              >
                这个网盘本端登录做不了（要图形验证码）。在 Android/TV 端登录过一次后，把数据目录里对应的凭据文件拷到这台机器同样的位置即可复用。
              </div>

              <!-- 粘贴 Cookie / Token -->
              <div v-else-if="active.kind === 'cookie' || active.kind === 'token' || isQr" class="space-y-2">
                <textarea
                  v-model="manualCookie"
                  rows="4"
                  spellcheck="false"
                  :placeholder="active.kind === 'cookie' ? 'BDUSS=...; STOKEN=...' : '粘贴 Token 或 JSON'"
                  class="w-full resize-y rounded-md border border-line bg-field px-2.5 py-2 font-mono text-[11px] text-ink outline-none transition focus:border-accent"
                ></textarea>
                <div class="flex items-center gap-2">
                  <button
                    type="button"
                    class="rounded-md bg-accent px-3 py-1.5 text-xs font-medium text-on-accent transition hover:bg-accent-dim disabled:opacity-40"
                    :disabled="busy || !manualCookie.trim()"
                    @click="saveCredential()"
                  >
                    {{ busy ? '保存中…' : '保存' }}
                  </button>
                  <button
                    v-if="isQr"
                    type="button"
                    class="rounded-md border border-line bg-field px-3 py-1.5 text-xs text-ink-2 transition hover:bg-card-hover"
                    @click="qrPasteMode = false"
                  >
                    回到扫码
                  </button>
                </div>
                <p v-if="error" class="text-[11px] text-warn">{{ error }}</p>
              </div>
            </template>
          </div>
        </div>
      </div>
    </div>
  </Teleport>
</template>