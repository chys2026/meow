/**
 * 搜索任务会话（模块级单例）。
 *
 * <p>搜索页进详情后会卸载，但后端聚合任务仍在跑（任务完成还会保留 60 秒）。
 * 详情页的「其他源」和返回后的搜索页都通过这里拿到同一个 taskId 重新接上快照，
 * 不再 startSearch 把上一轮任务抢占掉。
 *
 * <p>只保留最近一个会话：搜索是用户的当前注意力，不需要多会话缓存。
 */
export interface SearchSessionInfo {
  taskId: string
  wd: string
  /** 开始/最近一次被调用的时刻；用于判断会话是否已经太旧 */
  at: number
  /** 后端任务是否已收尾（完成后仍可凭 taskId 读快照，直到后端 prune） */
  final: boolean
}

const SESSION_MAX_AGE_MS = 120_000

let active: SearchSessionInfo | null = null
let recent: SearchSessionInfo | null = null

/** 搜索页启动或重新接上一个聚合任务时登记。 */
export function rememberSearchSession(taskId: string, wd: string): void {
  if (!taskId) return
  const s: SearchSessionInfo = { taskId, wd, at: Date.now(), final: false }
  active = s
  recent = s
}

/** 搜索页看到 snapshot.done 时调用：任务结束，但最近 60 秒仍可被详情页复用。 */
export function finishSearchSession(taskId: string): void {
  if (!taskId) return
  if (active && active.taskId === taskId) {
    recent = { ...active, at: Date.now(), final: true }
    active = null
  } else if (recent && recent.taskId === taskId) {
    recent = { ...recent, at: Date.now(), final: true }
  }
}

/** 用户主动停止/失败丢弃任务时调用，避免后来页面又接上一个已取消的任务。 */
export function dropSearchSession(taskId?: string): void {
  if (!taskId) {
    active = null
    recent = null
    return
  }
  if (active && active.taskId === taskId) active = null
  if (recent && recent.taskId === taskId) recent = null
}

/** 详情页/搜索页可复用的会话；太旧返回 null（后端任务可能已被 prune）。 */
export function getReusableSearchSession(): SearchSessionInfo | null {
  const now = Date.now()
  if (active) {
    if (now - active.at <= SESSION_MAX_AGE_MS) return active
    active = null
  }
  if (recent) {
    if (now - recent.at <= 60_000) return recent
    recent = null
  }
  return null
}