import { ApiError } from '@/api'

/** 构造后端响应；与真实请求层一致，非 2xx 会被转换为 ApiError 抛出。 */
export function respond(status: number, body?: unknown, headers: Record<string, string> = {}): Response {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status, headers: { 'Content-Type': 'application/json', ...headers },
  })
}

export async function checked(response: Response): Promise<Response> {
  if (!response.ok) {
    const problem = await response.json().catch(() => null) as Record<string, unknown> | null
    throw new ApiError(response.status, String(problem?.detail ?? '请求失败'), response.headers.get('Retry-After'),
      problem?.documentId as number | undefined, problem?.code as string | undefined, problem ?? undefined)
  }
  return response
}

export function session(userId: number, roles: string[]) {
  return { id: 'session-1', user: { id: userId, username: 'tester', roles } }
}
