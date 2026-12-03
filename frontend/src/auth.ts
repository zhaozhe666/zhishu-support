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
const tokenKey = 'zhishu.accessToken'
let identityController = new AbortController()

export const restoreState = shallowRef<'idle' | 'checking' | 'unavailable' | 'ready'>('idle')
let resolveStartup!: () => void
export const initialSessionReady = new Promise<void>(resolve => { resolveStartup = resolve })

function finishStartup() {
  restoreState.value = 'ready'
  resolveStartup()
}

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

async function startVerifiedSession(token: string, signal: AbortSignal) {
  const me = await request('/users/me', { signal }, token)
  const user: CurrentUser = await me.json()
  signal.throwIfAborted()
  if (!entries.some(entry => user.roles.includes(entry.role))) {
    throw new ApiError(403, '该账号暂无可用的角色入口。', null)
  }
  try {
    sessionStorage.setItem(tokenKey, token)
  } catch {
    // Storage may be disabled. The verified session still works in memory.
  }
  session.value = shallowReactive({ token, user, controller: new AbortController() })
  loginNotice.value = ''
}

export async function login(username: string, password: string, pageSignal: AbortSignal) {
  identityController.abort()
  identityController = new AbortController()
  const signal = AbortSignal.any([identityController.signal, pageSignal])
  const response = await request('/auth/login', {
    method: 'POST', body: JSON.stringify({ username, password }), signal,
  })
  const { accessToken } = await response.json()
  await startVerifiedSession(accessToken, signal)
}

export async function restoreSession() {
  if (restoreState.value === 'checking' || restoreState.value === 'ready') return
  restoreState.value = 'checking'
  let token: string | null
  try {
    token = sessionStorage.getItem(tokenKey)
  } catch {
    token = null
  }
  if (!token) {
    finishStartup()
    return
  }
  const { signal } = identityController
  try {
    await startVerifiedSession(token, AbortSignal.any([signal, AbortSignal.timeout(15_000)]))
    finishStartup()
  } catch (error) {
    if (signal.aborted) return
    if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
      logout(error.status === 401 ? '登录已失效，请重新登录。' : '当前账号没有可用入口，请重新登录。')
    } else {
      restoreState.value = 'unavailable'
    }
  }
}

export function clearPageSession() {
  identityController.abort()
  session.value?.controller.abort()
  session.value = null
}

export function logout(notice = '') {
  clearPageSession()
  try {
    sessionStorage.removeItem(tokenKey)
  } catch {
    // Storage may be disabled for this tab.
  }
  loginNotice.value = notice
  finishStartup()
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
