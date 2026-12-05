export class ApiError extends Error {
  constructor(readonly status: number, detail: string, readonly retryAfter: string | null, readonly documentId?: number,
    readonly code?: string) {
    super(detail)
  }
}

export async function request(path: string, options: RequestInit = {}, token?: string) {
  const headers = new Headers(options.headers)
  if (typeof options.body === 'string') headers.set('Content-Type', 'application/json')
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const response = await fetch('/api' + path, { ...options, headers, credentials: 'same-origin', cache: 'no-store' })
  if (!response.ok) {
    const problem = await response.json().catch(() => null)
    throw new ApiError(response.status, problem?.detail || '请求失败', response.headers.get('Retry-After'), problem?.documentId,
      problem?.code)
  }
  return response
}
