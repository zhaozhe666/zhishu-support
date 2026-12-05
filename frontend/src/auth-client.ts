import { ApiError, request } from './api'

export interface CurrentUser { id: number; username: string; roles: string[] }
export interface Session {
  id: string
  sid: string
  token: string
  expiresAt: number
  user: CurrentUser
  controller: AbortController
}
type SharedState = { revision: string; status: 'unknown' | 'active' | 'anonymous' | 'login' | 'logout' | 'uncertain' | 'local-cleared'; sid?: string }
interface Environment {
  storage: (Pick<Storage, 'getItem' | 'setItem'> & Partial<Pick<Storage, 'removeItem'>>) | null
  recoveryStorage?: (Pick<Storage, 'getItem' | 'setItem'> & Partial<Pick<Storage, 'removeItem'>>) | null
  locks: Pick<LockManager, 'request'> | null
  request: typeof request
  changed: () => void
  broadcast: () => void
  now?: () => number
  id?: () => string
}
export const AUTH_STATE_KEY = 'zhishu.auth.state.v1'
export const AUTH_LOGOUT_INTENT_KEY = 'zhishu.auth.logout-intent.v1'
export const AUTH_LOGOUT_ACK_KEY = 'zhishu.auth.logout-ack.v1'
export const AUTH_RECOVERY_INTENT_KEY = 'zhishu.auth.recovery-intent.v1'
export const AUTH_RECOVERY_ACK_KEY = 'zhishu.auth.recovery-ack.v1'
export const AUTH_UNCERTAIN_INTENT_KEY = 'zhishu.auth.uncertain-intent.v1'
export const AUTH_UNCERTAIN_ACK_KEY = 'zhishu.auth.uncertain-ack.v1'
export const AUTH_LOCAL_CLEAR_KEY = 'zhishu.auth.local-clear.v1'
export const AUTH_LOCAL_CLEAR_INTENT_KEY = 'zhishu.auth.local-clear-intent.v1'
export const AUTH_LOCAL_LOGIN_ACK_KEY = 'zhishu.auth.local-login-ack.v1'
export const AUTH_LOCK = 'zhishu.auth.session.v1'
const DEFAULT_STATE: SharedState = { revision: 'initial', status: 'unknown' }
const terminalCodes = new Set(['REFRESH_INVALID', 'SESSION_INVALID', 'SESSION_REVOKED', 'SESSION_EXPIRED',
  'ACCOUNT_DISABLED', 'ACCESS_TOKEN_INVALID', 'AUTHENTICATION_REQUIRED'])
function cancelled() { return new DOMException('身份已变化或请求已取消', 'AbortError') }
function identityKey(state: SharedState) { return `${state.revision}:${state.status}:${state.sid ?? ''}` }
function uncertainResult(error: unknown) {
  if (!(error instanceof ApiError)) return true
  // A proxy can replace a committed response with any 5xx, even a familiar application code.
  if (error.status >= 500) return true
  if (error.status === 401 && terminalCodes.has(error.code ?? '')) return false
  return !((error.status === 403 && error.code === 'CSRF_INVALID')
    || (error.status === 429 && error.code === 'AUTH_RATE_LIMITED'))
}

/** Cancelling a waiter cannot cancel another request's shared refresh. */
function waitFor<T>(promise: Promise<T>, signal: AbortSignal): Promise<T> {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const abort = () => reject(signal.reason ?? cancelled())
    signal.addEventListener('abort', abort, { once: true })
    promise.then(resolve, reject).finally(() => signal.removeEventListener('abort', abort))
  })
}

export class AuthClient {
  session: Session | null = null
  phase: 'idle' | 'checking' | 'unavailable' | 'ready' = 'idle'
  logoutPhase: 'idle' | 'pending' | 'unconfirmed' = 'idle'
  guardPersisted = true
  notice = ''
  warning = ''
  private state: SharedState = DEFAULT_STATE
  private epoch = 0
  private restoring: Promise<void> | null = null
  private refreshing: { session: Session; promise: Promise<void> } | null = null
  private readonly nonExtendingExpiry = new WeakMap<Session, number>()
  private localQueue: Promise<unknown> = Promise.resolve()
  private readonly now: () => number
  private readonly id: () => string
  private durable: boolean
  private recoveryDurable: boolean
  private localClearIntent: string | null = null
  constructor(private readonly env: Environment) {
    this.now = env.now ?? Date.now
    this.id = env.id ?? (() => crypto.randomUUID())
    this.durable = !!env.storage
    this.recoveryDurable = !!env.recoveryStorage
    this.state = this.readState()
    if (this.durable) {
      try {
        env.storage!.setItem('zhishu.auth.storage-check', '1')
        env.storage!.removeItem?.('zhishu.auth.storage-check')
      }
      catch { this.durable = false }
    }
    if (this.recoveryDurable) {
      try {
        env.recoveryStorage!.setItem('zhishu.auth.storage-check', '1')
        env.recoveryStorage!.removeItem?.('zhishu.auth.storage-check')
      } catch { this.recoveryDurable = false }
    }
    if (this.state.status === 'logout') this.logoutPhase = 'unconfirmed'
    if (this.state.status === 'local-cleared') this.notice = '已清除本机登录凭证，原会话的服务端撤销仍未确认。请用密码重新登录。'
    if (!this.durable && !this.recoveryDurable) this.guardPersisted = false
    this.updateWarning()
  }
  private get automatic() {
    return !!this.env.locks && this.durable
      && (this.env.recoveryStorage === undefined || this.recoveryDurable)
  }
  private updateWarning() {
    if (!this.guardPersisted && ['logout', 'uncertain'].includes(this.state.status)) {
      this.warning = '浏览器拒绝保存恢复标记，无法保证重新打开页面后仍保持退出。请保持本页打开，恢复连接后重试退出。'
      return
    }
    this.warning = this.automatic ? '' : '当前浏览器无法安全协调多个标签页，请只使用一个标签页。自动恢复和续期已关闭，请用密码登录。'
  }
  private emit() { this.env.changed() }
  private storedMatch(key: string, revision: string) {
    for (const storage of [this.env.storage, this.env.recoveryStorage]) {
      try { if (storage?.getItem(key) === revision) return true }
      catch { /* The other independent channel may still contain a matching completion. */ }
    }
    return false
  }
  private readRecovery(): SharedState | null {
    if (!this.env.recoveryStorage) return null
    try {
      for (const [intentKey, ackKey, status] of [
        [AUTH_RECOVERY_INTENT_KEY, AUTH_RECOVERY_ACK_KEY, 'logout'],
        [AUTH_UNCERTAIN_INTENT_KEY, AUTH_UNCERTAIN_ACK_KEY, 'uncertain'],
      ] as const) {
        const text = this.env.recoveryStorage.getItem(intentKey)
        if (!text) continue
        const value = JSON.parse(text)
        if (typeof value.revision !== 'string' || value.status !== status) throw new Error('Invalid recovery marker')
        if (!this.storedMatch(ackKey, value.revision)) {
          if (status === 'logout' && this.storedMatch(AUTH_LOCAL_CLEAR_KEY, value.revision)) {
            if (this.storedMatch(AUTH_LOCAL_LOGIN_ACK_KEY, value.revision)) continue
            return { revision: value.revision, status: 'local-cleared' }
          }
          return value
        }
      }
      return null
    } catch {
      this.recoveryDurable = false
      this.updateWarning()
      return { revision: this.state.revision, status: 'logout' }
    }
  }
  private readState(): SharedState {
    const recovery = this.readRecovery()
    if (!this.durable) {
      if (!recovery && (this.state.status === 'logout' || this.state.status === 'uncertain')) {
        try {
          const key = this.state.status === 'logout' ? AUTH_RECOVERY_ACK_KEY : AUTH_UNCERTAIN_ACK_KEY
          if (this.env.recoveryStorage?.getItem(key) === this.state.revision) {
            return { revision: this.state.revision, status: 'anonymous' }
          }
        } catch { /* Keep the local guard when the independent store is also unavailable. */ }
      }
      return recovery ?? this.state
    }
    try {
      // Independent intent/ack registers stop a concurrent login from overwriting logout.
      // An old successful logout can acknowledge only its own nonce, never a newer intent.
      const intent = this.env.storage!.getItem(AUTH_LOGOUT_INTENT_KEY)
      if (intent && intent !== this.env.storage!.getItem(AUTH_LOGOUT_ACK_KEY)) {
        if (!this.storedMatch(AUTH_LOCAL_CLEAR_KEY, intent)) {
          return recovery?.status === 'local-cleared' && recovery.revision === intent
            ? recovery : { revision: intent, status: 'logout' }
        }
        if (!this.storedMatch(AUTH_LOCAL_LOGIN_ACK_KEY, intent)) {
          return recovery?.status === 'logout' && recovery.revision !== intent ? recovery : { revision: intent, status: 'local-cleared' }
        }
      }
      if (recovery?.status === 'logout' || recovery?.status === 'local-cleared') return recovery
      const text = this.env.storage!.getItem(AUTH_STATE_KEY)
      if (!text) return recovery ?? DEFAULT_STATE
      const value = JSON.parse(text)
      if (typeof value.revision !== 'string' || !['unknown', 'active', 'anonymous', 'login', 'logout', 'uncertain', 'local-cleared'].includes(value.status)
        || (value.sid !== undefined && typeof value.sid !== 'string')) throw new Error('Invalid auth state')
      return recovery ?? { revision: value.revision, status: value.status, ...(value.sid ? { sid: value.sid } : {}) }
    } catch {
      this.durable = false
      this.updateWarning()
      return recovery ?? this.state
    }
  }
  private publish(state: SharedState) {
    this.state = state
    const guarded = state.status === 'logout' || state.status === 'uncertain'
    this.guardPersisted = !guarded
    if (guarded) {
      // Independent of localStorage quota/temporary failures. Cookie adapter verifies the write.
      try {
        this.env.recoveryStorage?.setItem(state.status === 'logout' ? AUTH_RECOVERY_INTENT_KEY : AUTH_UNCERTAIN_INTENT_KEY,
          JSON.stringify({ revision: state.revision, status: state.status }))
        if (this.env.recoveryStorage) this.guardPersisted = true
      } catch {
        this.recoveryDurable = false
        this.updateWarning()
      }
    }
    if (this.durable) {
      try {
        if (state.status === 'logout') {
          this.env.storage!.setItem(AUTH_LOGOUT_INTENT_KEY, state.revision)
          this.guardPersisted = true
        }
        this.env.storage!.setItem(AUTH_STATE_KEY, JSON.stringify(state))
        this.guardPersisted = true
      }
      catch { this.durable = false; this.updateWarning() }
    }
    this.updateWarning()
    // A notification only; credentials and response bodies never cross the channel.
    this.env.broadcast()
    this.emit()
  }
  private acknowledgeRecovery(revision: string) {
    const recovery = this.readRecovery()
    if (recovery?.revision === revision && (recovery.status === 'logout' || recovery.status === 'uncertain')) {
      this.env.recoveryStorage!.setItem(recovery.status === 'logout' ? AUTH_RECOVERY_ACK_KEY : AUTH_UNCERTAIN_ACK_KEY, revision)
    }
  }
  private acknowledgeUncertaintyAfterLogout() {
    const text = this.env.recoveryStorage?.getItem(AUTH_UNCERTAIN_INTENT_KEY)
    if (!text) return
    const pending = JSON.parse(text)
    if (pending.status === 'uncertain' && typeof pending.revision === 'string') {
      let acknowledged = false
      for (const storage of [this.env.storage, this.env.recoveryStorage]) {
        try { storage?.setItem(AUTH_UNCERTAIN_ACK_KEY, pending.revision); if (storage) acknowledged = true }
        catch { /* The exact old nonce can be acknowledged by either independent channel. */ }
      }
      if (!acknowledged) throw new Error('无法保存未知结果确认')
    }
  }
  private clear() {
    this.epoch++
    this.session?.controller.abort(cancelled())
    this.session = null
  }
  clearPageSession() { this.clear(); this.emit() }
  synchronize() {
    const latest = this.readState()
    if (identityKey(latest) === identityKey(this.state)) return
    this.state = latest
    this.guardPersisted = this.durable || this.recoveryDurable
    this.clear()
    this.logoutPhase = latest.status === 'logout' ? 'unconfirmed' : 'idle'
    this.phase = latest.status === 'active' ? 'idle' : latest.status === 'uncertain' ? 'unavailable' : 'ready'
    this.notice = latest.status === 'logout' ? '本地已退出，服务端撤销尚未确认。'
      : latest.status === 'local-cleared' ? '已清除本机登录凭证，原会话的服务端撤销仍未确认。请用密码重新登录。' : ''
    this.emit()
    if (latest.status === 'active' && this.automatic) queueMicrotask(() => { void this.restore() })
  }
  private async exclusive<T>(work: () => Promise<T>): Promise<T> {
    if (this.env.locks) return await this.env.locks.request(AUTH_LOCK, { mode: 'exclusive' }, work)
    const result = this.localQueue.then(work)
    this.localQueue = result.catch(() => undefined)
    return result
  }
  private assertCurrent(revision: string, epoch: number) {
    if (this.epoch !== epoch || this.readState().revision !== revision) throw cancelled()
  }
  private assertSession(active: Session) {
    const latest = this.readState()
    if (this.session !== active || latest.revision !== active.id || latest.status !== 'active' || latest.sid !== active.sid) {
      this.synchronize()
      throw cancelled()
    }
  }
  private async csrfPost(path: string, signal: AbortSignal, body?: string, bearer?: string, beforeSend?: () => void) {
    const response = await this.env.request('/auth/csrf', { signal })
    const csrf = await response.json()
    signal.throwIfAborted()
    if (csrf.headerName !== 'X-XSRF-TOKEN' || typeof csrf.token !== 'string' || !csrf.token) throw new Error('CSRF 初始化响应异常')
    beforeSend?.()
    return this.env.request(path, { method: 'POST', signal, body, headers: { [csrf.headerName]: csrf.token } }, bearer)
  }
  private async verified(response: Response, signal: AbortSignal) {
    const body = await response.json()
    signal.throwIfAborted()
    if (body.tokenType !== 'Bearer' || typeof body.accessToken !== 'string') throw new Error('登录响应异常')
    const claims = JSON.parse(atob(body.accessToken.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')))
    if (claims.token_use !== 'access' || typeof claims.sid !== 'string' || !Number.isFinite(claims.exp)
      || typeof claims.uid !== 'number' || claims.exp * 1000 <= this.now()) throw new Error('访问令牌响应异常')
    const me = await this.env.request('/users/me', { signal }, body.accessToken)
    const user: CurrentUser = await me.json()
    signal.throwIfAborted()
    if (user.id !== claims.uid || typeof user.username !== 'string' || !Array.isArray(user.roles)
      || !user.roles.every(role => typeof role === 'string')) throw new Error('登录身份响应异常')
    if (!user.roles.some(role => ['CUSTOMER', 'AGENT', 'ADMIN'].includes(role))) {
      throw new ApiError(403, '该账号暂无可用的角色入口。', null)
    }
    return { token: body.accessToken, sid: claims.sid, expiresAt: claims.exp * 1000, user }
  }
  private adopt(data: Awaited<ReturnType<AuthClient['verified']>>, revision: string) {
    const current = this.session
    if (current && current.sid === data.sid && current.id === revision && current.user.id === data.user.id) {
      Object.assign(current, data)
    } else {
      this.clear()
      this.session = { ...data, id: revision, controller: new AbortController() }
    }
    this.notice = ''
    this.phase = 'ready'
    this.logoutPhase = 'idle'
    this.publish({ revision, status: 'active', sid: data.sid })
  }
  async login(username: string, password: string, pageSignal: AbortSignal) {
    pageSignal.throwIfAborted()
    const before = this.readState()
    if (before.status === 'logout' || this.logoutPhase !== 'idle') {
      throw new ApiError(409, '请先重试退出，确认撤销后再登录。', null, undefined, 'LOGOUT_UNCONFIRMED')
    }
    if (before.status === 'local-cleared') this.requireLocalLoginStorage()
    this.clear()
    // A disposal receipt identifies the old local clear, never a later login attempt.
    const clearRevision = before.status === 'local-cleared' ? before.revision : undefined
    const revision = this.id()
    if (!clearRevision) this.publish({ revision, status: 'login' })
    const epoch = this.epoch
    return this.exclusive(async () => {
      if (clearRevision) {
        // A successful peer login or a newer logout wins even if no notification arrived.
        if (this.epoch !== epoch || identityKey(this.readState()) !== identityKey(before)) throw cancelled()
        this.requireLocalLoginStorage()
        this.publish({ revision, status: 'login' })
      }
      if (clearRevision) this.requireLocalLoginStorage()
      this.assertLoginCurrent(revision, epoch, clearRevision)
      pageSignal.throwIfAborted()
      // Caller cancellation cannot release the lock before the browser receives the auth response.
      const signal = AbortSignal.timeout(20_000)
      try {
        const response = await this.csrfPost('/auth/login', signal, JSON.stringify({ username, password }), undefined,
          () => this.assertLoginCurrent(revision, epoch, clearRevision))
        this.assertLoginCurrent(revision, epoch, clearRevision)
        const data = await this.verified(response, signal)
        this.assertLoginCurrent(revision, epoch, clearRevision)
        pageSignal.throwIfAborted()
        if (clearRevision) {
          // Never lift the independent guard while an old active record could remain on disk.
          if (!this.durable) throw new Error('无法安全保存新登录状态，请恢复浏览器存储后重试。')
          this.env.storage!.setItem(AUTH_LOCAL_CLEAR_KEY, clearRevision)
          this.env.storage!.setItem(AUTH_STATE_KEY, JSON.stringify({ revision, status: 'active', sid: data.sid }))
          this.env.storage!.setItem(AUTH_LOCAL_LOGIN_ACK_KEY, clearRevision)
          try { this.env.recoveryStorage?.setItem(AUTH_LOCAL_LOGIN_ACK_KEY, clearRevision) }
          catch { this.recoveryDurable = false; this.updateWarning() }
          // The independent logout registers retain priority even during the completion writes.
          const latest = this.readState()
          if (latest.revision !== revision || latest.status !== 'active') throw cancelled()
        }
        this.adopt(data, revision)
      } catch (error) {
        if (this.ownsLogin(revision, epoch, clearRevision)) {
          this.phase = 'ready'
          if (error instanceof ApiError && error.status < 500) {
            this.notice = clearRevision ? '原会话的服务端撤销仍未确认，请重新输入密码登录。' : ''
            this.publish({ revision: clearRevision ?? revision, status: clearRevision ? 'local-cleared' : 'anonymous' })
          }
          else {
            this.logoutPhase = 'unconfirmed'
            this.notice = '登录结果未确认，请先重试退出，再重新登录。'
            this.publish({ revision: clearRevision ? this.id() : revision, status: 'logout' })
          }
        }
        throw error
      }
    })
  }
  private ownsLogin(revision: string, epoch: number, clearRevision?: string) {
    if (this.epoch !== epoch) return false
    const latest = this.readState()
    if (!clearRevision) return latest.revision === revision && latest.status === 'login'
    if (latest.revision !== clearRevision || latest.status !== 'local-cleared') return false
    try {
      const raw = JSON.parse(this.env.storage!.getItem(AUTH_STATE_KEY) ?? 'null')
      return raw?.revision === revision && raw.status === 'login'
    } catch { return false }
  }
  private assertLoginCurrent(revision: string, epoch: number, clearRevision?: string) {
    if (!this.ownsLogin(revision, epoch, clearRevision)) throw cancelled()
  }
  private requireLocalLoginStorage() {
    if (this.durable) {
      try {
        this.env.storage!.setItem('zhishu.auth.storage-check', '1')
        this.env.storage!.removeItem?.('zhishu.auth.storage-check')
      } catch { this.durable = false; this.updateWarning() }
    }
    if (this.durable) return
    this.phase = 'ready'
    this.notice = '浏览器登录存储不可用，尚未发送密码请求。请允许本站存储并重新加载，或使用独立浏览器配置文件。原会话的服务端撤销仍未确认。'
    this.emit()
    throw new ApiError(503, this.notice, null, undefined, 'AUTH_STORAGE_UNAVAILABLE')
  }
  restore(manual = false): Promise<void> {
    if (this.restoring) return this.restoring
    this.synchronize()
    const initial = this.readState()
    if (initial.status === 'uncertain' && !manual) {
      this.phase = 'unavailable'
      this.emit()
      return Promise.resolve()
    }
    if (this.session || !this.automatic || ['anonymous', 'logout', 'local-cleared'].includes(initial.status)) {
      this.phase = 'ready'
      if (initial.status === 'logout') this.logoutPhase = 'unconfirmed'
      this.emit()
      return Promise.resolve()
    }
    this.phase = 'checking'
    this.emit()
    const epoch = this.epoch
    const operation = this.exclusive(async () => {
      const state = this.readState()
      if (['logout', 'anonymous', 'local-cleared'].includes(state.status) || this.epoch !== epoch) return
      if (state.status === 'login') {
        // A tab may have closed while its login result was in flight, or a live login may
        // still be queued behind us. Do not overwrite its marker or assume revocation.
        this.state = state
        this.phase = 'unavailable'
        this.notice = '上次登录结果尚未确认，请先退出当前会话。'
        this.emit()
        return
      }
      if (state.status === 'uncertain' && (!manual || state.revision !== initial.revision)) {
        // A queued tab may not have received the notification yet. The lock-time state wins.
        this.state = state
        this.phase = 'unavailable'
        this.emit()
        return
      }
      const signal = AbortSignal.timeout(20_000)
      try {
        const response = await this.csrfPost('/auth/refresh', signal)
        const data = await this.verified(response, signal)
        this.assertCurrent(state.revision, epoch)
        if (state.sid && state.sid !== data.sid) throw cancelled()
        this.acknowledgeRecovery(state.revision)
        this.adopt(data, state.status === 'unknown' ? this.id() : state.revision)
      } catch (error) {
        if (this.epoch !== epoch || this.readState().revision !== state.revision) return
        if (error instanceof ApiError && error.status === 401 && terminalCodes.has(error.code ?? '')) {
          this.clear()
          this.notice = '登录已失效，请重新登录。'
          this.acknowledgeRecovery(state.revision)
          this.publish({ revision: this.id(), status: 'anonymous' })
          this.phase = 'ready'
        } else {
          this.phase = 'unavailable'
          if (uncertainResult(error)) this.publish({ revision: this.id(), status: 'uncertain' })
        }
        this.emit()
      }
    }).finally(() => {
      if (this.restoring === operation) this.restoring = null
      if (this.phase === 'checking') { this.phase = 'ready'; this.emit() }
      if (!this.session && this.state.status === 'active' && this.phase !== 'unavailable') {
        queueMicrotask(() => { void this.restore() })
      }
    })
    this.restoring = operation
    return operation
  }
  async logout() {
    const before = this.readState()
    if (before.status === 'logout' && this.hasLocalClearIntent(before.revision)) {
      this.logoutPhase = 'unconfirmed'
      return this.forgetLocalCredentials()
    }
    if (before.status === 'local-cleared') {
      this.synchronize()
      this.logoutPhase = 'idle'
      this.phase = 'ready'
      this.notice = '已清除本机登录凭证，原会话的服务端撤销仍未确认。请用密码重新登录。'
      this.emit()
      return
    }
    const active = this.session
    const bearer = before.status === 'active' && active?.id === before.revision && active.sid === before.sid ? active.token : undefined
    this.clear()
    const revision = before.status === 'logout' ? before.revision : this.id()
    this.logoutPhase = 'pending'
    this.phase = 'ready'
    this.notice = ''
    // Persist before waiting for the lock or network, so reload cannot auto-restore.
    this.publish({ revision, status: 'logout' })
    try {
      await this.exclusive(async () => {
        if (this.readState().revision !== revision) throw cancelled()
        if (this.readState().status !== 'logout') { this.synchronize(); return }
        const response = await this.csrfPost('/auth/logout', AbortSignal.timeout(20_000), undefined, bearer)
        await response.arrayBuffer()
        if (response.status !== 204 || response.headers.get('X-Auth-Session-Revoked') !== 'true'
          || this.hasLocalClearIntent(revision)) throw new Error('服务端撤销未确认')
        if (this.readState().revision !== revision) return
        // Logout runs after prior mutations under the same lock and revokes their current cookie.
        this.acknowledgeUncertaintyAfterLogout()
        this.acknowledgeRecovery(revision)
        if (this.durable) this.env.storage!.setItem(AUTH_LOGOUT_ACK_KEY, revision)
        this.logoutPhase = 'idle'
        this.notice = '已退出登录。'
        this.publish({ revision, status: 'anonymous' })
      })
    } catch {
      if (this.readState().revision === revision) {
        this.logoutPhase = 'unconfirmed'
        this.notice = '本地已退出，服务端撤销尚未确认。请检查连接后重试退出。'
        this.emit()
      }
    }
  }
  private hasLocalClearIntent(revision: string) {
    if (this.localClearIntent === revision) return true
    for (const storage of [this.env.storage, this.env.recoveryStorage]) {
      try { if (storage?.getItem(AUTH_LOCAL_CLEAR_INTENT_KEY) === revision) return true }
      catch { return true } // Do not turn unavailable cleanup metadata into a revocation claim.
    }
    return false
  }
  private saveLocalClearIntent(revision: string) {
    this.localClearIntent = revision
    let persisted = false
    for (const storage of [this.env.storage, this.env.recoveryStorage]) {
      if (!storage) continue
      try {
        storage.setItem(AUTH_LOCAL_CLEAR_INTENT_KEY, revision)
        if (storage.getItem(AUTH_LOCAL_CLEAR_INTENT_KEY) === revision) persisted = true
      } catch { /* Another independent store may still persist the intent. */ }
    }
    if (!persisted) throw new Error('无法保存本机清理意图，未发送清理请求')
  }
  async forgetLocalCredentials() {
    const before = this.readState()
    if (before.status !== 'logout' || this.logoutPhase !== 'unconfirmed') return
    this.clear()
    this.logoutPhase = 'pending'
    this.emit()
    try {
      await this.exclusive(async () => {
        if (this.readState().revision !== before.revision) throw cancelled()
        if (this.readState().status !== 'logout') { this.synchronize(); return }
        // Headers can delete the HttpOnly cookie before the response body arrives. Persist
        // this separate intent first, so reload/retry can never call anonymous 204 a revocation.
        this.saveLocalClearIntent(before.revision)
        const response = await this.csrfPost('/auth/forget-local', AbortSignal.timeout(20_000))
        const result = await response.json()
        if (response.status !== 200 || result.localCredentialsCleared !== true || result.serverRevocationConfirmed !== false) {
          throw new Error('本机凭证清理未确认')
        }
        if (this.readState().revision !== before.revision) return
        // Each channel gets its own attempt. One denied Cookie write cannot prevent a
        // reliable primary completion (or vice versa), and no server-revocation ACK is used.
        let persisted = false
        for (const storage of [this.env.storage, this.env.recoveryStorage]) {
          if (!storage) continue
          const latest = this.readState()
          if (latest.revision !== before.revision || !['logout', 'local-cleared'].includes(latest.status)) throw cancelled()
          try {
            storage.setItem(AUTH_LOCAL_CLEAR_KEY, before.revision)
            if (storage.getItem(AUTH_LOCAL_CLEAR_KEY) === before.revision) persisted = true
          } catch { /* Always attempt the other independent channel. */ }
        }
        if (!persisted) throw new Error('本机清理状态未保存')
        try { this.acknowledgeUncertaintyAfterLogout() }
        catch { /* A matching local-clear guard remains authoritative without this old marker ACK. */ }
        const latest = this.readState()
        if (latest.revision !== before.revision || latest.status !== 'local-cleared') throw cancelled()
        this.publish({ revision: before.revision, status: 'local-cleared' })
        if (this.readState().revision !== before.revision || this.readState().status !== 'local-cleared') throw cancelled()
        this.logoutPhase = 'idle'
        this.phase = 'ready'
        this.notice = '已清除本机登录凭证，原会话的服务端撤销仍未确认。请用密码重新登录。'
        this.emit()
        this.env.broadcast()
      })
    } catch {
      this.logoutPhase = 'unconfirmed'
      this.notice = '本机凭证清理未确认，服务端撤销仍未确认。请检查连接后重试。'
      this.emit()
    }
  }
  private renew(active: Session): Promise<void> {
    this.assertSession(active)
    if (!this.automatic) return Promise.reject(new ApiError(401, '自动续期已关闭，请退出后用密码重新登录。', null,
      undefined, 'AUTO_REFRESH_UNAVAILABLE'))
    if (this.refreshing?.session === active) return this.refreshing.promise
    const epoch = this.epoch
    const operation = this.exclusive(async () => {
      this.assertSession(active)
      const signal = AbortSignal.timeout(20_000)
      try {
        const previousExpiry = active.expiresAt
        const response = await this.csrfPost('/auth/refresh', signal)
        const data = await this.verified(response, signal)
        this.assertCurrent(active.id, epoch)
        if (data.sid !== active.sid || data.user.id !== active.user.id) throw cancelled()
        this.adopt(data, active.id)
        if (data.expiresAt <= previousExpiry) this.nonExtendingExpiry.set(active, data.expiresAt)
        else this.nonExtendingExpiry.delete(active)
      } catch (error) {
        if (this.session === active && this.readState().revision === active.id) {
          if (error instanceof ApiError && error.status === 401 && terminalCodes.has(error.code ?? '')) {
            this.clear()
            this.notice = '登录已失效，请重新登录。'
            this.publish({ revision: this.id(), status: 'anonymous' })
          } else if (uncertainResult(error)) {
            this.clear()
            this.phase = 'unavailable'
            this.publish({ revision: this.id(), status: 'uncertain' })
          }
        }
        throw error
      }
    }).finally(() => { if (this.refreshing?.promise === operation) this.refreshing = null })
    this.refreshing = { session: active, promise: operation }
    return operation
  }
  async authenticatedRequest(path: string, options: RequestInit = {}) {
    this.synchronize()
    const active = this.session
    if (!active) throw new ApiError(401, '请先登录。', null, undefined, 'AUTHENTICATION_REQUIRED')
    const signal = AbortSignal.any([active.controller.signal, options.signal ?? AbortSignal.timeout(30_000)])
    signal.throwIfAborted()
    const method = (options.method ?? 'GET').toUpperCase()
    const safe = (method === 'GET' || method === 'HEAD') && options.body == null
    if (!this.automatic && active.expiresAt <= this.now()) {
      this.clear()
      this.notice = '访问令牌已到期，请重新登录。'
      this.publish({ revision: this.id(), status: 'anonymous' })
      throw new ApiError(401, '访问令牌已到期，请退出后用密码重新登录。', null, undefined, 'ACCESS_TOKEN_EXPIRED')
    }
    let renewed = false
    if (this.automatic && active.expiresAt - this.now() <= 60_000
      && (active.expiresAt <= this.now() || this.nonExtendingExpiry.get(active) !== active.expiresAt)) {
      await waitFor(this.renew(active), signal)
      renewed = true
    }
    for (;;) {
      this.assertSession(active)
      signal.throwIfAborted()
      if (active.expiresAt <= this.now()) {
        this.clear()
        this.notice = '访问令牌已到期，请重新登录。'
        this.publish({ revision: this.id(), status: 'anonymous' })
        throw new ApiError(401, '访问令牌已到期，请重新登录。', null, undefined, 'ACCESS_TOKEN_EXPIRED')
      }
      const sentToken = active.token
      try {
        const response = await this.env.request(path, { ...options, signal }, sentToken)
        const bytes = await response.arrayBuffer()
        signal.throwIfAborted()
        this.assertSession(active)
        return new Response(response.status === 204 || response.status === 205 || method === 'HEAD' ? null : bytes,
          { status: response.status, statusText: response.statusText, headers: response.headers })
      } catch (error) {
        // An uncertain renewal clears memory deliberately; preserve its original error for the caller.
        if (this.state.status === 'uncertain') throw error
        this.assertSession(active)
        signal.throwIfAborted()
        if (!renewed && safe && error instanceof ApiError && error.status === 401
          && error.code === 'ACCESS_TOKEN_EXPIRED' && this.automatic) {
          if (active.token === sentToken) await waitFor(this.renew(active), signal)
          renewed = true
          continue
        }
        if (error instanceof ApiError && error.status === 401
          && (terminalCodes.has(error.code ?? '') || error.code === 'ACCESS_TOKEN_EXPIRED')) {
          if (error.code === 'ACCESS_TOKEN_EXPIRED' && active.token !== sentToken) throw error
          this.clear()
          this.notice = '登录已失效，请重新登录。'
          this.publish({ revision: this.id(), status: 'anonymous' })
        }
        throw error
      }
    }
  }
  async refreshCurrentUser() {
    const active = this.session
    if (!active) return
    try {
      const user: CurrentUser = await (await this.authenticatedRequest('/users/me')).json()
      if (this.session !== active) return
      if (user.id !== active.user.id) throw cancelled()
      active.user = user
      this.emit()
    } catch { /* A temporary failure must not pretend a server-side logout succeeded. */ }
  }
}
