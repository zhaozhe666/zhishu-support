import { shallowReactive, shallowRef } from 'vue'
import { request } from './api'
import { AuthClient, type Session } from './auth-client'
import { cookieRecoveryStorage } from './auth-recovery-storage'
import type { Role } from './lib/roles'

export const session = shallowRef<Session | null>(null)
export const loginNotice = shallowRef('')
export const restoreState = shallowRef<'idle' | 'checking' | 'unavailable' | 'ready'>('idle')
export const logoutState = shallowRef<'idle' | 'pending' | 'unconfirmed'>('idle')
export const coordinationWarning = shallowRef('')
export const recoveryGuardPersisted = shallowRef(true)
/** 角色在服务端被调整后提示用户；由角色变化检测写入，路由跳转时清除。 */
export const permissionNotice = shallowRef('')

let resolveStartup!: () => void
export const initialSessionReady = new Promise<void>(resolve => { resolveStartup = resolve })

export interface NavEntry {
  role: Role
  path: string
  title: string
  description: string
}

export const navEntries: NavEntry[] = [
  { role: 'CUSTOMER', path: '/assistant', title: '在线客服', description: '从知识库查找答案，需要时转人工工单' },
  { role: 'CUSTOMER', path: '/tickets', title: '我的工单', description: '查看提交过的工单与客服正式回复' },
  { role: 'AGENT', path: '/agent', title: '我的待办', description: '处理分配给我的工单并发送正式回复' },
  { role: 'ADMIN', path: '/admin', title: '工单管理', description: '查看全部工单并指派客服' },
  { role: 'ADMIN', path: '/knowledge', title: '知识文档', description: '上传、审核、发布与撤回客户可见知识' },
  { role: 'ADMIN', path: '/admin/users', title: '账号与角色', description: '创建账号并调整角色与启用状态' },
  { role: 'ADMIN', path: '/admin/audit-logs', title: '审计日志', description: '查询系统操作记录' },
]

/** 三个角色各自的工单列表入口；列表与详情共用同一组路由。 */
export const ticketEntries = navEntries.filter(entry =>
  entry.path === '/tickets' || entry.path === '/agent' || entry.path === '/admin')

export function allowedEntries(): NavEntry[] {
  const roles = session.value?.user.roles
  return roles ? navEntries.filter(entry => roles.includes(entry.role)) : []
}

export function defaultPath(): string | undefined {
  return allowedEntries()[0]?.path
}

let storage: Storage | null = null
try {
  // 丢弃历史版本遗留的持久化访问凭证；本系统不再从任何持久化位置读取令牌。
  sessionStorage.removeItem('zhishu.accessToken')
  localStorage.removeItem('zhishu.accessToken')
  storage = localStorage
  storage.setItem('zhishu.auth.storage-check', '1')
  storage.removeItem('zhishu.auth.storage-check')
} catch { storage = null }

let channel: BroadcastChannel | null = null
try { if (typeof BroadcastChannel !== 'undefined') channel = new BroadcastChannel('zhishu.auth.changes.v1') }
catch { /* 存储事件仍可用；通知不是互斥机制。 */ }

let lastRoles = ''
function trackRoles() {
  const roles = client.session ? [...client.session.user.roles].sort().join(',') : ''
  if (!roles) permissionNotice.value = ''
  else if (lastRoles && roles !== lastRoles) permissionNotice.value = '账号角色已变化，可访问的页面已更新。'
  lastRoles = roles
}

const client = new AuthClient({
  storage,
  recoveryStorage: cookieRecoveryStorage(document, location),
  locks: navigator.locks ?? null,
  request,
  broadcast: () => {
    try { channel?.postMessage({ type: 'session-changed' }) }
    catch { /* 权威标记已写入；通知失败不影响认证。 */ }
  },
  changed: () => {
    if (client.session) client.session = shallowReactive(client.session)
    session.value = client.session
    loginNotice.value = client.notice
    restoreState.value = client.phase
    logoutState.value = client.logoutPhase
    coordinationWarning.value = client.warning
    recoveryGuardPersisted.value = client.guardPersisted
    trackRoles()
    // 认证服务不可用时也要放行路由守卫，否则会一直卡在“确认登录状态”无法跳转。
    if (client.phase === 'ready' || client.phase === 'unavailable') resolveStartup()
  },
})
coordinationWarning.value = client.warning
recoveryGuardPersisted.value = client.guardPersisted
logoutState.value = client.logoutPhase
channel?.addEventListener('message', () => client.synchronize())
window.addEventListener('storage', event => { if (event.key?.startsWith('zhishu.auth.') || event.key === null) client.synchronize() })
window.addEventListener('focus', () => client.synchronize())
document.addEventListener('visibilitychange', () => { if (!document.hidden) client.synchronize() })

export const login = (username: string, password: string, signal: AbortSignal) => client.login(username, password, signal)
export const logout = () => client.logout()
export const forgetLocalCredentials = () => client.forgetLocalCredentials()
export const restoreSession = () => client.restore()
export const retrySession = () => client.restore(true)
export const clearPageSession = () => client.clearPageSession()
export const refreshCurrentUser = () => client.refreshCurrentUser()
export const authenticatedRequest = (path: string, options: RequestInit = {}) => client.authenticatedRequest(path, options)
