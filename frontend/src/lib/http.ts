import { authenticatedRequest } from '@/auth'

/** 各类请求的服务端处理时长差异很大，超时只用于避免界面无限等待。 */
export const TIMEOUT = {
  normal: 30_000,
  suggestion: 60_000,
  knowledge: 120_000,
} as const

export function withDeadline(signal: AbortSignal | undefined, timeout: number): AbortSignal {
  const deadline = AbortSignal.timeout(timeout)
  return signal ? AbortSignal.any([signal, deadline]) : deadline
}

/** 统一走带会话的请求；调用方负责在失败时保留用户输入并给出恢复路径。 */
export function call(path: string, options: RequestInit = {}, timeout: number = TIMEOUT.normal): Promise<Response> {
  return authenticatedRequest(path, { ...options, signal: withDeadline(options.signal ?? undefined, timeout) })
}

export async function json<T>(response: Response): Promise<T> {
  return await response.json() as T
}

/** 回执与预期不符时抛出，由调用方按“结果待核对”处理。 */
export function receiptError(message: string): Error {
  return new Error(message)
}

export function query(params: Record<string, string | number | undefined | null>): string {
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === '') continue
    search.set(key, String(value))
  }
  const text = search.toString()
  return text ? `?${text}` : ''
}
