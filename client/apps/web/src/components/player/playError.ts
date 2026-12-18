/**
 * 播放失败的类型。
 *
 * <p>为什么不能只传一句话：父组件的兜底顺序依赖"失败属于哪一类"。
 * 只有**解码/容器**类失败值得转码（同一集在不同源上编码基本一样，换线没用）；
 * 网络、超时、403 换线才有意义——原来一律先转码，PC 上白等 90 秒、
 * TV 上直接弹"找不到 ffmpeg"，而真实原因只是一次网络抖动。
 */
export type PlayErrorKind =
  /** 解码/容器不支持（MEDIA_ERROR、video.error 3/4） */
  | 'media'
  /** 清单/分片网络错误（重试耗尽、连接断开） */
  | 'network'
  /** 起播看门狗超时（连清单/首帧都没拿到） */
  | 'timeout'
  /** 清单能开、分片全部失败（假死） */
  | 'stall'
  /** 源站返回 4xx（404/410/403 等） */
  | 'http'
  /** 源站把分片换成了图片（伪流） */
  | 'fake'
  /** 地址本身不是媒体（解析器给错） */
  | 'src'
  | 'unknown'

export type PlayErrorStage =
  | 'resolve'
  | 'parse'
  | 'probe'
  | 'hls_manifest'
  | 'hls_fragment'
  | 'dash'
  | 'media'
  | 'transcode'
  | 'native'
  | 'network'
  | 'config'
  | 'unknown'

export type PlayErrorSource =
  | 'origin'
  | 'proxy'
  | 'backend'
  | 'browser'
  | 'native'
  | 'config'
  | 'unknown'

export type PlayAction =
  | 'retry'
  | 'switch_line'
  | 'transcode'
  | 'native'
  | 'open_logs'
  | 'open_settings'
  | 'open_playback_guide'
  | 'open_guard'
  | 'copy_diag'
  | 'none'

/**
 * 一个播放失败的唯一结构化描述。
 *
 * <p>错误页、诊断、日志、复制诊断都只认这个形状。原始字符串可以留在
 * {@link detail} 里给支持/日志用，但主文案只使用 {@link userMessage}。
 */
export interface PlayFailure {
  /** 稳定错误码，例如 PLAY_HTTP_403_FRAGMENT；只增不改语义 */
  code: string
  kind: PlayErrorKind
  stage: PlayErrorStage
  source: PlayErrorSource
  httpStatus?: number
  retryable: boolean
  userMessage: string
  /** 原始技术信息，不直接上屏主文案 */
  detail: string
  line?: string
  traceId?: string
  /** 可供错误页/诊断卡选择的主操作 */
  actions: PlayAction[]
}

export interface PlayErrorPayload {
  kind: PlayErrorKind
  msg: string
  /** 新字段；老代码仍可只读 kind/msg */
  failure?: PlayFailure
}

export function isPlayErrorPayload(v: unknown): v is PlayErrorPayload {
  return !!v && typeof v === 'object'
    && typeof (v as PlayErrorPayload).kind === 'string'
    && typeof (v as PlayErrorPayload).msg === 'string'
}

/** 这一类失败换线有用，转码没用 */
export function shouldTranscode(kind: PlayErrorKind): boolean {
  return kind === 'media' || kind === 'src' || kind === 'fake'
}

/** 创建统一失败对象，补全默认值，避免各调用点漏字段。 */
export function createPlayFailure(
  input: Partial<PlayFailure> & { code: string; userMessage: string },
): PlayFailure {
  const kind = input.kind || 'unknown'
  const stage = input.stage || 'unknown'
  const source = input.source || 'unknown'
  return {
    code: input.code,
    kind,
    stage,
    source,
    httpStatus: input.httpStatus,
    retryable: input.retryable ?? defaultRetryable(kind, input.httpStatus),
    userMessage: input.userMessage,
    detail: input.detail || '',
    line: input.line,
    traceId: input.traceId,
    actions: input.actions || defaultActions(kind, input.httpStatus),
  }
}

function defaultRetryable(kind: PlayErrorKind, httpCode?: number): boolean {
  if (httpCode === 403 || httpCode === 401 || httpCode === 408 || httpCode === 429) return true
  if (httpCode && httpCode >= 400 && httpCode < 500) return false
  if (httpCode && httpCode >= 500) return true
  return kind === 'network' || kind === 'timeout' || kind === 'stall' || kind === 'unknown'
}

function defaultActions(kind: PlayErrorKind, httpCode?: number): PlayAction[] {
  if (httpCode === 451) return ['switch_line', 'retry']
  if (httpCode && httpCode >= 400 && httpCode < 500) return ['switch_line', 'retry']
  if (kind === 'media' || kind === 'src') return ['transcode', 'native', 'retry']
  if (kind === 'fake') return ['switch_line']
  if (kind === 'network' || kind === 'timeout' || kind === 'stall') return ['retry', 'switch_line']
  return ['retry', 'switch_line']
}

export function failureToPayload(f: PlayFailure): PlayErrorPayload {
  return { kind: f.kind, msg: `播放失败：${f.userMessage}`, failure: f }
}

export interface HlsErrorShape {
  details?: string
  fatal?: boolean
  type?: string
  reason?: string
  response?: {
    code?: number
    text?: string
    /** hls.js 的 loader 可能带响应体；只有存在 fakeStream 标记时才判假流 */
    data?: unknown
    headers?: Record<string, string>
  }
  error?: { message?: string }
  frag?: { url?: string; sn?: number | string }
}

export interface ParsedHlsError {
  code: string
  kind: PlayErrorKind
  httpCode: number
  /** 一句话结论（第一层文案），无英文 code、无内部术语 */
  human: string
  stage: PlayErrorStage
  source: PlayErrorSource
  retryable: boolean
  /** 原始 hls 细节，供复制诊断/日志使用 */
  detail: string
  /** 是"清单/子清单"层的错误，而不是视频分片层 */
  playlist: boolean
}

/** 是"清单/子清单"层的错误，而不是视频分片层 */
function isPlaylistError(details: string): boolean {
  return /manifest|levelload|levelempty|audiotrack/i.test(details)
}

function hlsDetail(data: HlsErrorShape, httpCode: number): string {
  const parts: string[] = [String(data.details || 'HLS_ERROR')]
  if (httpCode) parts.push(`HTTP ${httpCode}`)
  if (data.reason) parts.push(`reason=${data.reason}`)
  if (data.error?.message) parts.push(`error=${data.error.message}`)
  if (data.frag?.sn != null) parts.push(`sn=${data.frag.sn}`)
  return parts.join(' | ').slice(0, 1000)
}

export function parseHlsError(data: HlsErrorShape): ParsedHlsError {
  const d = String(data.details || '')
  const httpCode = Number(data.response?.code) || 0
  const playlist = isPlaylistError(d)
  const key = /keyload|keyerror|drm/i.test(d)
  const fragParse = /fragparsing/i.test(d)
  const manifestParse = /manifestparsing/i.test(d)
  const incompatibleCodecs = /incompatiblecodecs/i.test(d)
  const levelEmpty = /levelempty/i.test(d)
  const audioTrack = /audiotrack/i.test(d)
  const codec = incompatibleCodecs || /bufferaddcodec|codec/i.test(d)
  const append = /append|decode|remux|buffer/i.test(d)
  const stall = /stall/i.test(d)
  const timeout = /timeout|time\s?out/i.test(d)

  // kind：保留既有换线/转码决策语义。只有真正的媒体解码类才归 media。
  let kind: PlayErrorKind = 'network'
  if (httpCode >= 400 && httpCode < 500) kind = 'http'
  else if (httpCode >= 500) kind = 'network'
  else if (stall) kind = 'stall'
  else if (append || codec) kind = 'media'
  else if (timeout) kind = 'network'
  else if (manifestParse || fragParse) kind = 'network'

  let code = 'PLAY_NETWORK_FAILED'
  let human: string

  if (httpCode === 451) {
    /*
     * 451 = 我方代理的"本机拦截"（SSRF 防线挡了这个地址）。
     *
     * <p>2026-12-15：这些地址以前回 403，于是被当成"源站拒绝"，用户看到的
     * 提示指向完全错误的方向（咕噜 4K 案例：原生播放器能播，网页播放页说源站
     * 拒绝）。后端已改回 451 + `X-Meow-Block`，这里必须单独说人话。
     */
    code = playlist ? 'PLAY_HTTP_451_MANIFEST' : 'PLAY_HTTP_451_FRAGMENT'
    human = playlist
      ? '本机代理拦截了这个地址（安全策略），不是源站拒绝'
      : '分片被本机代理拦下了（安全策略），不是源站防盗链'
  } else if (key) {
    code = 'PLAY_HLS_KEY_LOAD'
    human = '解密密钥拿不到，该线路可能已失效'
  } else if (httpCode === 401) {
    code = 'PLAY_HTTP_401'
    human = '这条线路需要登录或授权（401），换一条线路或检查账号状态'
  } else if (httpCode === 408) {
    code = 'PLAY_HTTP_408'
    human = '源站响应超时（408），稍后重试或换一条线路'
  } else if (httpCode === 429) {
    code = 'PLAY_HTTP_429'
    human = '源站限流了（429），稍后再试或换一条线路'
  } else if (httpCode === 403 || httpCode === 418) {
    code = playlist ? 'PLAY_HTTP_403_MANIFEST' : 'PLAY_HTTP_403_FRAGMENT'
    human = playlist
      ? `这条线路已被源站拒绝（${httpCode}），大概率已失效`
      : '清单能打开，但视频分片被源站拒绝（防盗链）'
  } else if (httpCode === 404 || httpCode === 410) {
    code = playlist ? 'PLAY_HTTP_404_MANIFEST' : 'PLAY_HTTP_404_FRAGMENT'
    human = playlist
      ? `这条线路的资源已下架（${httpCode}）`
      : '清单能打开，但视频分片已不存在（404）'
  } else if (httpCode >= 400 && httpCode < 500) {
    code = `PLAY_HTTP_${httpCode}`
    human = `源站返回 ${httpCode}，这条线路可能已失效`
  } else if (httpCode >= 500) {
    code = `PLAY_HTTP_${httpCode}`
    human = httpCode === 502
      ? '线路返回 502（上游或代理暂时异常），稍后再试或换一条线路'
      : `源站开小差（${httpCode}），稍后再试或换一条线路`
  } else if (manifestParse) {
    code = 'PLAY_HLS_MANIFEST_PARSE'
    human = '播放清单解析失败（源站返回的不是有效 m3u8）'
  } else if (levelEmpty) {
    code = 'PLAY_HLS_LEVEL_EMPTY'
    human = '清单里没有可播放的视频流，换一条线路试试'
  } else if (codec) {
    code = 'PLAY_HLS_CODEC'
    human = '这条线路的编码当前播放器不支持'
  } else if (fragParse) {
    code = 'PLAY_HLS_FRAG_PARSE'
    human = '视频分片解析失败（源文件可能损坏或返回了错误内容）'
  } else if (audioTrack) {
    code = 'PLAY_HLS_AUDIO_TRACK'
    human = '音轨加载失败，换一条线路试试'
  } else if (httpCode === 0 && timeout) {
    code = 'PLAY_NET_TIMEOUT'
    human = '这条线路连不上（超时）'
  } else if (stall) {
    code = 'PLAY_STALL'
    human = '画面长时间无进展（源站供流不稳）'
  } else if (append) {
    code = 'PLAY_MEDIA_CODEC'
    human = '浏览器解不了这条流的编码，换一条线路试试'
  } else {
    code = append ? 'PLAY_MEDIA_CODEC' : 'PLAY_NETWORK_FAILED'
    human = '连接源站失败（网络错误）'
  }

  const stage: PlayErrorStage = playlist ? 'hls_manifest' : 'hls_fragment'
  const source: PlayErrorSource = httpCode === 451 || httpCode === 502
    ? 'proxy'
    : httpCode
      ? 'origin'
      : kind === 'media'
        ? 'browser'
        : 'origin'
  const retryable = defaultRetryable(kind, httpCode)
  return {
    code,
    kind,
    httpCode,
    human,
    stage,
    source,
    retryable,
    detail: hlsDetail(data, httpCode),
    playlist,
  }
}

/** 后端代理的假流响应标记：不能只看 502 状态码，否则普通上游 502 会被误判。 */
export function isFakeStreamResponse(data: HlsErrorShape): boolean {
  const headers = data.response?.headers || {}
  for (const k of Object.keys(headers)) {
    if (k.toLowerCase() === 'x-meow-fake-stream' && String(headers[k]) === '1') return true
  }
  const raw = data.response?.data
  if (raw && typeof raw === 'object') {
    if ((raw as { fakeStream?: unknown }).fakeStream === true) return true
  }
  if (typeof raw === 'string') {
    if (/"fakeStream"\s*:\s*true/i.test(raw)) return true
    try {
      const j = JSON.parse(raw) as { fakeStream?: unknown }
      return j?.fakeStream === true
    } catch {
      return false
    }
  }
  return false
}

/** hls.js 错误 → 统一失败对象（保持 kind/HTTP 码分类语义）。 */
export function hlsFailure(data: HlsErrorShape): PlayFailure {
  const p = parseHlsError(data)
  return createPlayFailure({
    code: p.code,
    kind: p.kind,
    stage: p.stage,
    source: p.source,
    httpStatus: p.httpCode || undefined,
    retryable: p.retryable,
    userMessage: p.human,
    detail: p.detail,
  })
}

/** 代理返回 fakeStream 标记的假流失败。 */
export function fakeStreamFailure(
  userMessage = '这条线路是假的（源站把视频换成了占位图），换一条线路',
  detail = 'fakeStream=true',
): PlayFailure {
  return createPlayFailure({
    code: 'PLAY_PROXY_FAKE',
    kind: 'fake',
    stage: 'hls_fragment',
    source: 'proxy',
    httpStatus: 502,
    retryable: false,
    userMessage,
    detail,
    actions: ['switch_line'],
  })
}

/**
 * 浏览器 MediaError → 统一失败对象。
 * 额外字段只在诊断里使用；主文案仍保持一句人话。
 */
export function mediaErrorFailure(
  error: { code?: number | null; message?: string | null },
  extra: { message?: string; networkState?: number; readyState?: number; host?: string } = {},
): PlayFailure {
  const code = Number(error?.code) || 0
  let userMessage = `媒体错误 ${code || '未知'}`
  let kind: PlayErrorKind = 'unknown'
  let failureCode = 'PLAY_MEDIA_UNKNOWN'
  if (code === 1) {
    userMessage = '加载被中断'
    failureCode = 'PLAY_MEDIA_ABORTED'
  } else if (code === 2) {
    userMessage = '网络错误'
    kind = 'network'
    failureCode = 'PLAY_MEDIA_NETWORK'
  } else if (code === 3) {
    userMessage = '解码失败'
    kind = 'media'
    failureCode = 'PLAY_MEDIA_DECODE'
  } else if (code === 4) {
    userMessage = '格式不支持或地址已失效'
    kind = 'src'
    failureCode = 'PLAY_MEDIA_SRC'
  }
  const detailParts = [
    `MediaError.code=${code || 'unknown'}`,
    error?.message ? `error.message=${error.message}` : '',
    extra.message ? `message=${extra.message}` : '',
    extra.networkState != null ? `networkState=${extra.networkState}` : '',
    extra.readyState != null ? `readyState=${extra.readyState}` : '',
    extra.host ? `host=${extra.host}` : '',
  ].filter(Boolean)
  return createPlayFailure({
    code: failureCode,
    kind,
    stage: 'media',
    source: 'browser',
    retryable: kind === 'network',
    userMessage,
    detail: detailParts.join(' | ').slice(0, 1000),
  })
}

/** 从任意错误对象提取可展示/可诊断文本。 */
export function errorDetail(e: unknown): string {
  if (e instanceof Error) return `${e.name}: ${e.message}`
  if (typeof e === 'string') return e
  try {
    return JSON.stringify(e)
  } catch {
    return String(e)
  }
}
