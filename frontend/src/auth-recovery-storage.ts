import { AUTH_RECOVERY_ACK_KEY, AUTH_RECOVERY_INTENT_KEY, AUTH_UNCERTAIN_ACK_KEY, AUTH_UNCERTAIN_INTENT_KEY,
  AUTH_LOCAL_CLEAR_KEY, AUTH_LOCAL_LOGIN_ACK_KEY, AUTH_LOCAL_CLEAR_INTENT_KEY } from './auth-client'

/** Noncredential safety markers, independent of localStorage quota. Never stores a JWT or RT. */
export function cookieRecoveryStorage(cookieDocument: Pick<Document, 'cookie'>,
  origin: Pick<Location, 'protocol' | 'port'>) {
  const secure = origin.protocol === 'https:'
  const scope = `${secure ? 'https' : 'http'}_${origin.port || (secure ? '443' : '80')}`
  const prefix = `${secure ? '__Host-' : ''}zhishu_auth_${scope}_`
  const names = new Map([
    [AUTH_RECOVERY_INTENT_KEY, prefix + 'recovery_intent'],
    [AUTH_RECOVERY_ACK_KEY, prefix + 'recovery_ack'],
    [AUTH_UNCERTAIN_INTENT_KEY, prefix + 'uncertain_intent'],
    [AUTH_UNCERTAIN_ACK_KEY, prefix + 'uncertain_ack'],
    [AUTH_LOCAL_CLEAR_KEY, prefix + 'local_clear'],
    [AUTH_LOCAL_CLEAR_INTENT_KEY, prefix + 'local_clear_intent'],
    [AUTH_LOCAL_LOGIN_ACK_KEY, prefix + 'local_login_ack'],
    ['zhishu.auth.storage-check', prefix + 'probe'],
  ])
  const suffix = `; Path=/; SameSite=Lax${secure ? '; Secure' : ''}`
  function nameOf(key: string) {
    const name = names.get(key)
    if (!name) throw new Error('Unsupported recovery storage key')
    return name
  }
  function getItem(key: string): string | null {
    const name = nameOf(key) + '='
    const entry = cookieDocument.cookie.split(';').map(value => value.trim()).find(value => value.startsWith(name))
    return entry ? decodeURIComponent(entry.slice(name.length)) : null
  }
  return {
    getItem,
    setItem(key: string, value: string) {
      cookieDocument.cookie = `${nameOf(key)}=${encodeURIComponent(value)}; Max-Age=5184000${suffix}`
      // document.cookie writes can fail silently (privacy policy, quota, blocked cookies).
      if (getItem(key) !== value) throw new Error('Recovery marker could not be persisted')
    },
    removeItem(key: string) {
      cookieDocument.cookie = `${nameOf(key)}=; Max-Age=0${suffix}`
    },
  }
}
