/** 后端统一以 application/problem+json 返回错误；这里只保留前端需要读取的字段。 */
export interface ProblemDetail {
  detail?: string
  code?: string
  documentId?: number
  documentStatus?: string
  processingVersion?: number
  errors?: { field?: string; message?: string }[]
  [key: string]: unknown
}

export class ApiError extends Error {
  /** 服务端业务错误码，例如 REFRESH_INVALID、CSRF_INVALID；无业务码时为 undefined。 */
  code?: string
  /** 知识文档冲突时服务端返回的既有文档 ID。 */
  documentId?: number
  /** 完整的 ProblemDetail，便于读取 errors、documentStatus、processingVersion 等扩展字段。 */
  problem?: ProblemDetail

  constructor(status: number, detail: string, readonly retryAfter: string | null,
    documentId?: number, code?: string, problem?: ProblemDetail) {
    super(detail)
    this.name = 'ApiError'
    this.status = status
    this.documentId = documentId
    this.code = code
    this.problem = problem
  }

  readonly status: number
}

/** 只负责底层传输：同源 Cookie、禁止缓存、把错误响应转换为 ApiError。 */
export async function request(path: string, options: RequestInit = {}, token?: string) {
  const headers = new Headers(options.headers)
  if (typeof options.body === 'string') headers.set('Content-Type', 'application/json')
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const response = await fetch('/api' + path, { ...options, headers, credentials: 'same-origin', cache: 'no-store' })
  if (!response.ok) {
    const problem = await response.json().catch(() => null) as ProblemDetail | null
    throw new ApiError(response.status, problem?.detail || '请求失败', response.headers.get('Retry-After'),
      problem?.documentId, problem?.code, problem ?? undefined)
  }
  return response
}
