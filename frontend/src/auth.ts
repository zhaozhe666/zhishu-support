import { shallowReactive, shallowRef } from 'vue'
import { ApiError, request } from './api'

interface CurrentUser {
  id: number
  username: string
  roles: string[]
}

interface Session {
  token: string
  user: CurrentUser
  controller: AbortController
}

export const session = shallowRef<Session | null>(null)
export const loginNotice = shallowRef('')

export const ticketEntries = [
  { role: 'CUSTOMER', path: '/tickets', title: '我的工单' },
  { role: 'AGENT', path: '/agent', title: '我的待办' },
  { role: 'ADMIN', path: '/admin', title: '工单管理' },
] as const
export type TicketEntry = typeof ticketEntries[number]
export const entries = [{ role: 'CUSTOMER', path: '/assistant', title: '在线客服' }, ...ticketEntries,
  { role: 'ADMIN', path: '/knowledge', title: '知识文档' }]

export function allowedEntries() {
  return entries.filter(entry => session.value?.user.roles.includes(entry.role))
}

export async function login(username: string, password: string, signal: AbortSignal) {
  const response = await request('/auth/login', {
    method: 'POST', body: JSON.stringify({ username, password }), signal,
  })
  const { accessToken } = await response.json()
  const me = await request('/users/me', { signal }, accessToken)
  const user: CurrentUser = await me.json()
  signal.throwIfAborted()
  if (!entries.some(entry => user.roles.includes(entry.role))) {
    throw new ApiError(403, '该账号暂无可用的角色入口。', null)
  }
  session.value = shallowReactive({ token: accessToken, user, controller: new AbortController() })
  loginNotice.value = ''
}

export function logout(notice = '') {
  session.value?.controller.abort()
  session.value = null
  loginNotice.value = notice
}

export async function refreshCurrentUser() {
  const active = session.value
  if (!active) return
  try {
    const response = await authenticatedRequest('/users/me', { signal: AbortSignal.timeout(15_000) })
    const user: CurrentUser = await response.json()
    if (session.value !== active) return
    if (user.id !== active.user.id || !entries.some(entry => user.roles.includes(entry.role))) {
      logout('当前账号没有可用入口，请重新登录。')
      return
    }
    active.user = user
  } catch {
    if (session.value === active) logout('无法核实当前权限，请重新登录。')
  }
}

export async function authenticatedRequest(path: string, options: RequestInit = {}) {
  const active = session.value!
  try {
    const signal = options.signal
      ? AbortSignal.any([active.controller.signal, options.signal])
      : active.controller.signal
    return await request(path, { ...options, signal }, active.token)
  } catch (error) {
    if (session.value === active && error instanceof ApiError && error.status === 401) {
      logout('登录已失效，请重新登录。')
    }
    throw error
  }
}
