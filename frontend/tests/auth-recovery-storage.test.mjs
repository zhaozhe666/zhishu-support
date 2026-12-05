import assert from 'node:assert/strict'
import test from 'node:test'
import { cookieRecoveryStorage } from '../src/auth-recovery-storage.ts'
import { AUTH_RECOVERY_INTENT_KEY, AUTH_RECOVERY_ACK_KEY } from '../src/auth-client.ts'

function cookieDocument() {
  const cookies = new Map()
  const writes = []
  return {
    writes,
    blocked: false,
    get cookie() { return [...cookies].map(([name, value]) => `${name}=${value}`).join('; ') },
    set cookie(value) {
      writes.push(value)
      if (this.blocked) return
      const [pair] = value.split(';')
      const index = pair.indexOf('=')
      const key = pair.slice(0, index)
      if (value.includes('Max-Age=0;')) cookies.delete(key)
      else cookies.set(key, pair.slice(index + 1))
    },
  }
}

test('independent guard persists only noncredential state and uses host-only secure cookie scope', () => {
  const document = cookieDocument()
  const store = cookieRecoveryStorage(document, { protocol: 'https:', port: '' })
  const pending = JSON.stringify({ revision: 'logout-operation', status: 'logout' })
  store.setItem(AUTH_RECOVERY_INTENT_KEY, pending)
  store.setItem(AUTH_RECOVERY_ACK_KEY, 'previous-operation')
  assert.equal(store.getItem(AUTH_RECOVERY_INTENT_KEY), pending)
  assert.equal(store.getItem(AUTH_RECOVERY_ACK_KEY), 'previous-operation')
  assert.ok(document.writes.every(value => value.startsWith('__Host-') && value.includes('; Secure')
    && value.includes('; Path=/') && value.includes('; SameSite=Lax') && !value.includes('Domain=')))
  assert.throws(() => store.setItem('accessToken', 'forbidden'), /Unsupported/)
})

test('same-host apps on different ports cannot consume each others recovery markers', () => {
  const document = cookieDocument()
  const first = cookieRecoveryStorage(document, { protocol: 'http:', port: '5187' })
  const second = cookieRecoveryStorage(document, { protocol: 'http:', port: '5188' })
  first.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'a', status: 'logout' }))
  assert.equal(second.getItem(AUTH_RECOVERY_INTENT_KEY), null)
  assert.ok(document.writes[0].includes('http_5187'))
  assert.ok(!document.writes[0].includes('; Secure'))
})

test('silent cookie rejection is detected by readback and cannot be mistaken for persistence', () => {
  const document = cookieDocument()
  const store = cookieRecoveryStorage(document, { protocol: 'https:', port: '' })
  document.blocked = true
  assert.throws(() => store.setItem(AUTH_RECOVERY_INTENT_KEY, 'pending'), /could not be persisted/)
  assert.equal(store.getItem(AUTH_RECOVERY_INTENT_KEY), null)
})
