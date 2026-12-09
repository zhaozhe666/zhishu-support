import { ApiError } from '@/api'

export function isAbortError(error: unknown): boolean {
  return error instanceof DOMException && error.name === 'AbortError'
}

export function isTimeoutError(error: unknown): boolean {
  return error instanceof DOMException && error.name === 'TimeoutError'
}

/** fetch 在网络不可达、连接被重置时以 TypeError 拒绝。 */
export function isNetworkError(error: unknown): boolean {
  return error instanceof TypeError
}

/**
 * 结果是否可能已经在服务端生效。
 * 超时、断网和 5xx 都可能发生在服务端提交之后，因此写操作不能自动重试，只能让用户核对。
 */
export function isUncertainOutcome(error: unknown): boolean {
  if (isAbortError(error)) return false
  if (isTimeoutError(error) || isNetworkError(error)) return true
  if (!(error instanceof ApiError)) return true
  return error.status >= 500 || error.status === 408
}

export function retryAfterSeconds(error: unknown): number | null {
  if (!(error instanceof ApiError) || error.status !== 429) return null
  const header = error.retryAfter
  if (!header) return null
  if (/^\d+$/.test(header)) return Number(header)
  const until = Date.parse(header)
  if (Number.isNaN(until)) return null
  return Math.max(0, Math.ceil((until - Date.now()) / 1000))
}

export function fieldErrors(error: unknown): Record<string, string> {
  if (!(error instanceof ApiError)) return {}
  const list = error.problem?.errors
  if (!Array.isArray(list)) return {}
  const result: Record<string, string> = {}
  for (const item of list) {
    if (item && typeof item.field === 'string' && typeof item.message === 'string' && item.message) {
      result[item.field] = item.message
    }
  }
  return result
}

/** 把服务端错误转换为面向用户的中文说明；服务端 detail 本身即为中文业务提示时优先展示。 */
export function describeError(error: unknown, fallback = '请求失败，请稍后重试。'): string {
  if (isAbortError(error)) return '操作已取消。'
  if (isTimeoutError(error)) return '请求超时，请检查连接后重试。'
  if (isNetworkError(error)) return '网络连接失败，请检查连接后重试。'
  if (!(error instanceof ApiError)) return fallback
  const detail = error.message
  switch (error.status) {
    case 400:
      return detail || '请求参数有误，请检查后重试。'
    case 401:
      return detail && detail !== '请求失败' ? detail : '登录已失效，请重新登录。'
    case 403:
      if (error.code === 'CSRF_INVALID') return '安全校验未通过，请刷新页面后重试。'
      return detail || '当前账号无权执行此操作。'
    case 404:
      return detail || '请求的内容不存在或当前账号不可见。'
    case 409:
      return detail || '数据已发生变化，请刷新后重试。'
    case 413:
      return detail || '文件大小超出限制。'
    case 415:
      return detail || '文件格式不受支持。'
    case 422:
      return detail || '文件内容无法解析。'
    case 429:
      return '请求过于频繁，请稍后重试。'
    default:
      if (error.status >= 500) return '服务暂时不可用，请稍后重试。'
      return detail || fallback
  }
}
