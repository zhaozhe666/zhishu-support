import { shallowReactive, shallowRef } from 'vue'
import { request } from './api'
import { AuthClient, type Session } from './auth-client'
import { cookieRecoveryStorage } from './auth-recovery-storage'

export const session = shallowRef<Session | null>(null)
export const loginNotice = shallowRef('')
export const restoreState = shallowRef<'idle' | 'checking' | 'unavailable' | 'ready'>('idle')
export const logoutState = shallowRef<'idle' | 'pending' | 'unconfirmed'>('idle')
export const coordinationWarning = shallowRef('')
export const recoveryGuardPersisted = shallowRef(true)
let resolveStartup!: () => void
export const initialSessionReady = new Promise<void>(resolve => { resolveStartup = resolve })

let storage: Storage | null = null
try {
  // Discard old persisted access credentials; never read or reuse them.
  sessionStorage.removeItem('zhishu.accessToken')
  localStorage.removeItem('zhishu.accessToken')
  storage = localStorage
  storage.setItem('zhishu.auth.storage-check', '1')
  storage.removeItem('zhishu.auth.storage-check')
} catch { storage = null }
let channel: BroadcastChannel | null = null
try { if (typeof BroadcastChannel !== 'undefined') channel = new BroadcastChannel('zhishu.auth.changes.v1') }
catch { /* Storage events remain available; notifications are not the mutual-exclusion mechanism. */ }
const client = new AuthClient({ storage, recoveryStorage: cookieRecoveryStorage(document, location),
  locks: navigator.locks ?? null, request,
  broadcast: () => {
    try { channel?.postMessage({ type: 'session-changed' }) }
    catch { /* The authoritative marker was already written; never fail auth on a notification. */ }
  },
  changed: () => {
    if (client.session) client.session = shallowReactive(client.session)
    session.value = client.session
    loginNotice.value = client.notice
    restoreState.value = client.phase
    logoutState.value = client.logoutPhase
    coordinationWarning.value = client.warning
    recoveryGuardPersisted.value = client.guardPersisted
    if (client.phase === 'ready') resolveStartup()
  },
})
coordinationWarning.value = client.warning
recoveryGuardPersisted.value = client.guardPersisted
logoutState.value = client.logoutPhase
channel?.addEventListener('message', () => client.synchronize())
window.addEventListener('storage', event => { if (event.key?.startsWith('zhishu.auth.') || event.key === null) client.synchronize() })
window.addEventListener('focus', () => client.synchronize())
document.addEventListener('visibilitychange', () => { if (!document.hidden) client.synchronize() })

export const ticketEntries = [
  { role: 'CUSTOMER', path: '/tickets', title: '我的工单' },
  { role: 'AGENT', path: '/agent', title: '我的待办' },
  { role: 'ADMIN', path: '/admin', title: '工单管理' },
] as const
export type TicketEntry = typeof ticketEntries[number]
export const entries = [{ role: 'CUSTOMER', path: '/assistant', title: '在线客服' }, ...ticketEntries,
  { role: 'ADMIN', path: '/knowledge', title: '知识文档' }]
export function allowedEntries() { return entries.filter(entry => session.value?.user.roles.includes(entry.role)) }
export const login = (username: string, password: string, signal: AbortSignal) => client.login(username, password, signal)
export const logout = () => client.logout()
export const forgetLocalCredentials = () => client.forgetLocalCredentials()
export const restoreSession = () => client.restore()
export const retrySession = () => client.restore(true)
export const clearPageSession = () => client.clearPageSession()
export const refreshCurrentUser = () => client.refreshCurrentUser()
export const authenticatedRequest = (path: string, options: RequestInit = {}) => client.authenticatedRequest(path, options)
