import assert from 'node:assert/strict'
import test from 'node:test'
import { AuthClient, AUTH_LOGOUT_INTENT_KEY, AUTH_LOGOUT_ACK_KEY,
  AUTH_RECOVERY_INTENT_KEY, AUTH_RECOVERY_ACK_KEY, AUTH_LOCAL_CLEAR_KEY, AUTH_LOCAL_LOGIN_ACK_KEY,
  AUTH_LOCAL_CLEAR_INTENT_KEY } from '../src/auth-client.ts'
import { ApiError } from '../src/api.ts'
import { cookieRecoveryStorage } from '../src/auth-recovery-storage.ts'

const stateKey = 'zhishu.auth.state.v1'
const uncertainIntentKey = 'zhishu.auth.uncertain-intent.v1'
const testOptions = { timeout: 5_000 }

function deferred() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function problem(status, code) {
  const error = new ApiError(status, code, null)
  error.code = code
  return error
}

function memoryStorage() {
  const entries = new Map()
  return {
    get length() { return entries.size },
    key: index => Array.from(entries.keys())[index] ?? null,
    getItem: key => entries.get(key) ?? null,
    setItem: (key, value) => entries.set(key, String(value)),
    removeItem: key => entries.delete(key),
    clear: () => entries.clear(),
    values: () => [...entries.values()],
  }
}

function queuedLocks() {
  let tail = Promise.resolve()
  let active = 0
  let maxActive = 0
  return {
    get maxActive() { return maxActive },
    request(name, options, callback) {
      const pending = tail.then(async () => {
        options.signal?.throwIfAborted()
        active++
        maxActive = Math.max(maxActive, active)
        try { return await callback({ name, mode: 'exclusive' }) }
        finally { active-- }
      })
      tail = pending.catch(() => {})
      return pending
    },
  }
}

function world({ locks = queuedLocks(), storage = memoryStorage(), recoveryStorage } = {}) {
  let now = Date.now()
  let sequence = 0
  let cookieUser = null
  let cookieSid = null
  const calls = []
  const clients = []
  const users = {
    alice: { id: 1, username: 'alice', roles: ['CUSTOMER'] },
    bob: { id: 2, username: 'bob', roles: ['CUSTOMER'] },
  }
  const result = {
    calls, storage, recoveryStorage, locks,
    hook: null,
    notify: null,
    advance(ms) { now += ms },
    get cookieSid() { return cookieSid },
    count(path) { return calls.filter(call => call.path === path).length },
    token(user = cookieUser, sid = cookieSid) {
      const claims = { uid: user.id, sub: user.username, sid, iat: Math.floor(now / 1000),
        exp: Math.floor(now / 1000) + 28_800, token_use: 'access', roles: user.roles,
        aud: 'zhishu-api', iss: 'zhishu-support' }
      return [Buffer.from('{}').toString('base64url'), Buffer.from(JSON.stringify(claims)).toString('base64url'), 'signature'].join('.')
    },
    newClient() {
      const client = new AuthClient({
        storage, recoveryStorage, locks,
        request: async (path, options = {}, token) => {
          const call = { path, options, token }
          calls.push(call)
          options.signal?.throwIfAborted()
          const respond = async () => {
            if (path === '/auth/csrf') return json({ token: 'csrf-token', headerName: 'X-XSRF-TOKEN', parameterName: '_csrf' })
            if (path === '/auth/login') {
              cookieUser = users[JSON.parse(options.body).username]
              if (!cookieUser) throw problem(401, 'INVALID_CREDENTIALS')
              cookieSid = '00000000-0000-4000-8000-' + String(++sequence).padStart(12, '0')
              return json({ accessToken: result.token(), tokenType: 'Bearer', expiresInSeconds: 28_800 })
            }
            if (path === '/auth/refresh') {
              if (!cookieUser) throw problem(401, 'REFRESH_INVALID')
              return json({ accessToken: result.token(), tokenType: 'Bearer', expiresInSeconds: 28_800 })
            }
            if (path === '/auth/logout') {
              const confirmed = !!cookieSid
              cookieUser = cookieSid = null
              return new Response(null, { status: 204, headers: { 'X-Auth-Session-Revoked': String(confirmed) } })
            }
            if (path === '/auth/forget-local') {
              cookieUser = cookieSid = null
              return json({ localCredentialsCleared: true, serverRevocationConfirmed: false })
            }
            if (path === '/users/me') {
              const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString())
              return json(users[claims.sub])
            }
            return json({ ok: true })
          }
          return result.hook ? result.hook(call, respond) : respond()
        },
        changed() {},
        broadcast() { result.notify?.(client) },
        now: () => now,
        id: () => 'operation-' + (++sequence),
      })
      clients.push(client)
      return client
    },
    async signedIn() {
      const client = result.newClient()
      await client.login('alice', 'test-password', new AbortController().signal)
      return client
    },
  }
  return result
}

test('password login fetches CSRF and checks identity, without persisting either credential', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  assert.equal(client.session.user.username, 'alice')
  assert.equal(w.count('/auth/csrf'), 1)
  assert.equal(w.count('/users/me'), 1)
  assert.equal(new Headers(w.calls.find(call => call.path === '/auth/login').options.headers).get('X-XSRF-TOKEN'), 'csrf-token')
  assert.ok(w.storage.values().every(value => !value.includes(client.session.token) && !value.includes('test-password')))
})

test('unconfirmed server logout never acknowledges the pending logout guard', testOptions, async () => {
  const w = world({ recoveryStorage: memoryStorage() })
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    return next()
  }
  await client.logout()
  assert.equal(client.session, null)
  assert.equal(client.logoutPhase, 'unconfirmed')
  const pending = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
  assert.ok(pending)
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), pending)
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
  w.hook = null
  await reloaded.logout()
  assert.equal(reloaded.logoutPhase, 'idle')
  assert.equal(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), pending)
})

test('a fresh tab restores via refresh and users/me instead of stored JWT', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const second = w.newClient()
  await second.restore()
  assert.equal(second.session.user.id, first.session.user.id)
  assert.equal(second.session.sid, first.session.sid)
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/users/me'), 2)
})

test('same-tab concurrent requests share renewal and preserve the existing Session object', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const original = client.session
  w.advance(28_770_000)
  await Promise.all(Array.from({ length: 5 }, () => client.authenticatedRequest('/tickets')))
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/tickets'), 5)
  assert.equal(client.session, original)
  assert.equal(original.controller.signal.aborted, false)
})

test('cancelling one refresh waiter leaves the shared renewal available to another request', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.advance(28_770_000)
  const entered = deferred(), release = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') { entered.resolve(); await release.promise }
    return next()
  }
  const controller = new AbortController()
  const cancelled = client.authenticatedRequest('/cancelled', { signal: controller.signal })
  const cancellation = assert.rejects(cancelled)
  await entered.promise
  const survives = client.authenticatedRequest('/survives')
  controller.abort()
  await cancellation
  release.resolve()
  assert.equal((await survives).status, 200)
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/cancelled'), 0)
  assert.equal(w.count('/survives'), 1)
})

for (const [status, code] of [[403, 'ACCESS_DENIED'], [503, 'AUTH_TEMPORARY_FAILURE'], [401, 'SESSION_REVOKED'], [401, 'ACCESS_TOKEN_INVALID']]) {
  test(`business ${status} ${code} does not trigger refresh or replay`, testOptions, async () => {
    const w = world()
    const client = await w.signedIn()
    w.hook = async (call, next) => {
      if (call.path === '/tickets') throw problem(status, code)
      return next()
    }
    await assert.rejects(client.authenticatedRequest('/tickets'))
    assert.equal(w.count('/tickets'), 1)
    assert.equal(w.count('/auth/refresh'), 0)
  })
}

test('explicit expired GET is refreshed and replayed once', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/tickets' && w.count('/tickets') === 1) throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    return next()
  }
  assert.equal((await client.authenticatedRequest('/tickets')).status, 200)
  assert.equal(w.count('/tickets'), 2)
  assert.equal(w.count('/auth/refresh'), 1)
})

test('a second expired response is returned without another refresh loop', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/tickets') throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    return next()
  }
  await assert.rejects(client.authenticatedRequest('/tickets'))
  assert.equal(w.count('/tickets'), 2)
  assert.equal(w.count('/auth/refresh'), 1)
})

test('expired write requests are never automatically replayed', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/tickets') throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    return next()
  }
  await assert.rejects(client.authenticatedRequest('/tickets', { method: 'POST', body: '{"title":"only once"}' }))
  assert.equal(w.count('/tickets'), 1)
  assert.equal(w.count('/auth/refresh'), 0)
})

test('an aborted original deadline prevents replay after renewal', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const entered = deferred(), release = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/tickets') throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    if (call.path === '/auth/refresh') { entered.resolve(); await release.promise }
    return next()
  }
  const controller = new AbortController()
  const pending = client.authenticatedRequest('/tickets', { signal: controller.signal })
  const rejection = assert.rejects(pending)
  await entered.promise
  controller.abort(new DOMException('original deadline', 'TimeoutError'))
  await rejection
  release.resolve()
  assert.equal(w.count('/tickets'), 1)
})

test('failed logout leaves a durable tombstone and a reloaded page cannot restore', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await client.logout()
  assert.equal(client.session, null)
  assert.equal(client.logoutPhase, 'unconfirmed')
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'logout')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
  w.hook = null
  await reloaded.logout()
  assert.equal(reloaded.logoutPhase, 'idle')
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'anonymous')
})

test('logout intent wins over a delayed refresh and serially revokes its current cookie', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.advance(28_770_000)
  const entered = deferred(), release = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') { entered.resolve(); await release.promise }
    return next()
  }
  const request = client.authenticatedRequest('/tickets')
  const rejected = assert.rejects(request)
  await entered.promise
  const logout = client.logout()
  assert.equal(client.session, null)
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'logout')
  release.resolve()
  await Promise.all([logout, rejected])
  assert.equal(client.session, null)
  assert.equal(w.cookieSid, null)
  assert.equal(w.count('/tickets'), 0)
  assert.equal(w.locks.maxActive, 1)
})

test('two tabs serialize refresh and retain their own in-memory access tokens', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const second = w.newClient()
  await second.restore()
  w.advance(28_770_000)
  const before = w.count('/auth/refresh')
  await Promise.all([first.authenticatedRequest('/first'), second.authenticatedRequest('/second')])
  assert.equal(w.count('/auth/refresh') - before, 2)
  assert.equal(w.locks.maxActive, 1)
  assert.equal(first.session.sid, second.session.sid)
  assert.equal(first.session.user.id, second.session.user.id)
})

test('logout also defeats a delayed password-login response', testOptions, async () => {
  const w = world()
  const client = w.newClient()
  const entered = deferred(), release = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/login') { entered.resolve(); await release.promise }
    return next()
  }
  const login = client.login('alice', 'test-password', new AbortController().signal)
  const rejected = assert.rejects(login)
  await entered.promise
  const logout = client.logout()
  release.resolve()
  await Promise.all([logout, rejected])
  assert.equal(client.session, null)
  assert.equal(w.cookieSid, null)
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'anonymous')
})

test('switching account during a delayed refresh cannot apply or replay the previous identity', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const second = w.newClient()
  const entered = deferred(), release = deferred()
  w.advance(28_770_000)
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') { entered.resolve(); await release.promise }
    return next()
  }
  const business = first.authenticatedRequest('/previous-account')
  const rejected = assert.rejects(business)
  await entered.promise
  const change = second.login('bob', 'test-password', new AbortController().signal)
  release.resolve()
  await Promise.all([change, rejected])
  await first.synchronize()
  assert.equal(second.session.user.username, 'bob')
  assert.notEqual(first.session?.user.username, 'alice')
  assert.equal(w.count('/previous-account'), 0)
})

test('a lost refresh response body is not automatically retried', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.advance(28_770_000)
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') {
      await next() // The server may already have consumed the old refresh credential.
      return new Response('incomplete-json')
    }
    return next()
  }
  await assert.rejects(client.authenticatedRequest('/tickets'))
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/tickets'), 0)
})

test('cross-tab account change invalidates the old identity before it can send business work', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const old = first.session
  const second = w.newClient()
  await second.login('bob', 'test-password', new AbortController().signal)
  await first.synchronize()
  assert.equal(old.controller.signal.aborted, true)
  assert.notEqual(first.session?.sid, old.sid)
  assert.notEqual(first.session?.user.id, 1)
})

test('without Web Locks, password login works but reload and expiry do not silently refresh', testOptions, async () => {
  const w = world({ locks: null })
  const client = await w.signedIn()
  assert.ok(client.warning)
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  w.advance(28_801_000)
  await assert.rejects(client.authenticatedRequest('/tickets'))
  assert.equal(w.count('/auth/refresh'), 0)
})

test('unavailable shared storage disables restoration after an unconfirmed logout', testOptions, async () => {
  const w = world({ storage: null })
  const client = await w.signedIn()
  assert.ok(client.warning)
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await client.logout()
  assert.equal(client.logoutPhase, 'unconfirmed')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.ok(reloaded.warning)
  assert.equal(w.count('/auth/refresh'), 0)
})

test('shared storage read errors fail closed rather than reuse an active marker', testOptions, async () => {
  const durable = memoryStorage()
  durable.setItem(stateKey, JSON.stringify({ revision: 'old', status: 'active', sid: 'old-sid' }))
  const w = world({ storage: {
    getItem() { throw new DOMException('Blocked', 'SecurityError') },
    setItem() { throw new DOMException('Blocked', 'SecurityError') },
  } })
  const client = w.newClient()
  await client.restore()
  assert.equal(client.session, null)
  assert.ok(client.warning)
  assert.equal(w.count('/auth/refresh'), 0)
})

test('a lost standalone login response leaves logout confirmation required and blocks reload recovery', testOptions, async () => {
  const w = world()
  const client = w.newClient()
  w.hook = async (call, next) => {
    if (call.path === '/auth/login') {
      await next() // Simulate Set-Cookie reaching the browser while JSON is truncated.
      return new Response('{"accessToken":')
    }
    return next()
  }
  await assert.rejects(client.login('alice', 'test-password', new AbortController().signal))
  assert.ok(w.cookieSid)
  assert.equal(client.session, null)
  assert.equal(client.logoutPhase, 'unconfirmed')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
  await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal))
  w.hook = null
  await reloaded.logout()
  assert.equal(w.cookieSid, null)
})

test('late expiry from the previous access token does not rotate again after a peer request renewed', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const lateEntered = deferred(), releaseLate = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/late' && w.count('/late') === 1) {
      lateEntered.resolve()
      await releaseLate.promise
      throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    }
    if (call.path === '/early' && w.count('/early') === 1) {
      await lateEntered.promise
      throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    }
    if (call.path === '/auth/refresh') w.advance(1_000)
    return next()
  }
  const late = client.authenticatedRequest('/late')
  const early = client.authenticatedRequest('/early')
  await early
  releaseLate.resolve()
  await late
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/early'), 2)
  assert.equal(w.count('/late'), 2)
})

test('simultaneous startup and cross-tab notifications settle without recurring refresh storms', testOptions, async () => {
  const w = world()
  await w.signedIn()
  w.storage.clear() // Existing cookie, first visit with no shared metadata.
  const first = w.newClient(), second = w.newClient()
  w.notify = source => {
    for (const peer of [first, second]) if (peer !== source) queueMicrotask(() => peer.synchronize())
  }
  await Promise.all([first.restore(), second.restore()])
  for (let i = 0; i < 10; i++) await new Promise(resolve => setImmediate(resolve))
  assert.ok(first.session)
  assert.ok(second.session)
  assert.equal(first.session.sid, second.session.sid)
  assert.ok(w.count('/auth/refresh') <= 3)
  const rotations = w.count('/auth/refresh')
  first.synchronize()
  second.synchronize()
  await Promise.all([first.restore(), second.restore()])
  assert.equal(w.count('/auth/refresh'), rotations)
})

test('malformed authentication or mismatched identity is never adopted', testOptions, async () => {
  for (const scenario of ['wrong token type', 'malformed JWT', 'wrong user', 'no usable role']) {
    const w = world()
    const client = w.newClient()
    w.hook = async (call, next) => {
      const response = await next()
      if (call.path === '/auth/login' && scenario === 'wrong token type') {
        const body = await response.json()
        return json({ ...body, tokenType: 'Refresh' })
      }
      if (call.path === '/auth/login' && scenario === 'malformed JWT') {
        return json({ tokenType: 'Bearer', accessToken: 'not-a-jwt' })
      }
      if (call.path === '/users/me' && scenario === 'wrong user') {
        return json({ id: 999, username: 'different', roles: ['CUSTOMER'] })
      }
      if (call.path === '/users/me' && scenario === 'no usable role') {
        return json({ id: 1, username: 'alice', roles: [] })
      }
      return response
    }
    await assert.rejects(client.login('alice', 'test-password', new AbortController().signal), scenario)
    assert.equal(client.session, null, scenario)
    assert.equal(client.logoutPhase, scenario === 'no usable role' ? 'idle' : 'unconfirmed', scenario)
  }
})

test('read retry keeps the exact original cancellation signal and request options', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const signals = [], headers = []
  const controller = new AbortController()
  w.hook = async (call, next) => {
    if (call.path === '/tickets?page=2') {
      signals.push(call.options.signal)
      headers.push(call.options.headers)
      if (signals.length === 1) throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    }
    return next()
  }
  const options = { signal: controller.signal, headers: { 'Accept': 'application/json' } }
  await client.authenticatedRequest('/tickets?page=2', options)
  assert.equal(signals.length, 2)
  assert.equal(signals[0], signals[1])
  assert.equal(headers[0], headers[1])
  controller.abort()
  assert.equal(signals[1].aborted, true)
})

test('logout while a business response body is delayed prevents returning stale data', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const entered = deferred()
  let body
  w.hook = async (call, next) => {
    if (call.path === '/delayed-body') {
      const stream = new ReadableStream({ start(controller) { body = controller } })
      entered.resolve()
      return new Response(stream)
    }
    return next()
  }
  const response = client.authenticatedRequest('/delayed-body')
  const rejected = assert.rejects(response)
  await entered.promise
  await client.logout()
  body.enqueue(new TextEncoder().encode('{"previousAccountData":true}'))
  body.close()
  await rejected
  assert.equal(client.session, null)
})

test('storage becoming unwritable after login prevents a new page from restoring its stale active marker', testOptions, async () => {
  const saved = memoryStorage()
  let writesAllowed = true
  const storage = {
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (!writesAllowed) throw new DOMException('quota exhausted', 'QuotaExceededError')
      saved.setItem(key, value)
    },
  }
  const w = world({ storage })
  const client = await w.signedIn()
  writesAllowed = false
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await client.logout()
  assert.equal(client.logoutPhase, 'unconfirmed')
  assert.equal(JSON.parse(saved.getItem(stateKey)).status, 'active')
  const newPage = w.newClient()
  await newPage.restore()
  assert.equal(newPage.session, null)
  assert.ok(newPage.warning)
  assert.equal(w.count('/auth/refresh'), 0)
})

test('a storage capability probe cannot overwrite a concurrent logout marker', testOptions, async () => {
  const saved = memoryStorage()
  saved.setItem(stateKey, JSON.stringify({ revision: 'active-old', status: 'active', sid: 'old-sid' }))
  let firstRead = true
  const storage = {
    getItem(key) {
      const before = saved.getItem(key)
      if (key === stateKey && firstRead) {
        firstRead = false
        // Other tabs run independently, including between our read and capability probe.
        saved.setItem(stateKey, JSON.stringify({ revision: 'logout-new', status: 'logout' }))
      }
      return before
    },
    setItem: (key, value) => saved.setItem(key, value),
  }
  const w = world({ storage })
  const newPage = w.newClient()
  assert.equal(JSON.parse(saved.getItem(stateKey)).status, 'logout')
  await newPage.restore()
  assert.equal(newPage.session, null)
  assert.equal(newPage.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
})

for (const lostResult of ['network', 'JSON body']) {
  test(`unknown refresh result (${lostResult}) blocks ordinary and reload retry until explicit recovery`, testOptions, async () => {
    const w = world()
    const client = await w.signedIn()
    w.advance(28_770_000)
    w.hook = async (call, next) => {
      if (call.path === '/auth/refresh') {
        await next()
        if (lostResult === 'network') throw new TypeError('response lost after possible commit')
        return new Response('incomplete-refresh-json')
      }
      return next()
    }
    await assert.rejects(client.authenticatedRequest('/initial'))
    assert.equal(client.session, null)
    assert.equal(client.phase, 'unavailable')
    assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'uncertain')
    await assert.rejects(client.authenticatedRequest('/ordinary-retry'))
    const reloaded = w.newClient()
    await reloaded.restore()
    assert.equal(reloaded.session, null)
    assert.equal(reloaded.phase, 'unavailable')
    assert.equal(w.count('/auth/refresh'), 1)
    assert.equal(w.count('/ordinary-retry'), 0)

    w.hook = null
    await reloaded.restore(true)
    assert.equal(w.count('/auth/refresh'), 2)
    assert.equal(reloaded.session.user.username, 'alice')
    assert.equal(reloaded.phase, 'ready')
  })
}

test('uncertain refresh propagates to another tab without silently issuing another rotation', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const second = w.newClient()
  await second.restore()
  w.notify = source => {
    for (const peer of [first, second]) if (peer !== source) queueMicrotask(() => peer.synchronize())
  }
  const before = w.count('/auth/refresh')
  w.advance(28_770_000)
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') throw new TypeError('connection lost')
    return next()
  }
  await assert.rejects(first.authenticatedRequest('/first'))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(second.session, null)
  assert.equal(second.phase, 'unavailable')
  await assert.rejects(second.authenticatedRequest('/second'))
  assert.equal(w.count('/auth/refresh') - before, 1)
  assert.equal(w.count('/second'), 0)
})

test('a concurrent logout published between a login check and its intent write cannot be overwritten', testOptions, async () => {
  const saved = memoryStorage()
  let onNextLoginIntent = null
  const storage = {
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (key === stateKey && JSON.parse(value).status === 'login' && onNextLoginIntent) {
        const interrupt = onNextLoginIntent
        onNextLoginIntent = null
        interrupt() // The other tab publishes its logout while this tab is paused before setItem.
      }
      saved.setItem(key, value)
    },
    removeItem: key => saved.removeItem(key),
  }
  const w = world({ storage })
  const original = await w.signedIn()
  const loginTab = w.newClient()
  let logout
  onNextLoginIntent = () => { logout = original.logout() }
  const login = loginTab.login('bob', 'test-password', new AbortController().signal)
    .then(() => 'logged-in', () => 'rejected')
  assert.ok(logout)
  await logout
  assert.equal(await login, 'rejected')
  assert.equal(w.count('/auth/logout'), 1)
  assert.equal(w.cookieSid, null)
  assert.equal(loginTab.session, null)
})

test('an older logout acknowledgement cannot clear a newer pending logout intent', testOptions, async () => {
  const saved = memoryStorage()
  let beforeAcknowledge = null
  const storage = {
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (key === AUTH_LOGOUT_ACK_KEY && beforeAcknowledge) {
        const interrupt = beforeAcknowledge
        beforeAcknowledge = null
        interrupt()
      }
      saved.setItem(key, value)
    },
    removeItem: key => saved.removeItem(key),
  }
  const w = world({ storage })
  const original = await w.signedIn()
  beforeAcknowledge = () => {
    saved.setItem(AUTH_LOGOUT_INTENT_KEY, 'newer-logout-operation')
    saved.setItem(stateKey, JSON.stringify({ revision: 'newer-logout-operation', status: 'logout' }))
  }
  await original.logout()
  assert.equal(saved.getItem(AUTH_LOGOUT_INTENT_KEY), 'newer-logout-operation')
  assert.notEqual(saved.getItem(AUTH_LOGOUT_ACK_KEY), 'newer-logout-operation')

  original.synchronize()
  assert.equal(original.logoutPhase, 'unconfirmed')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)

  await reloaded.logout()
  assert.notEqual(saved.getItem(AUTH_LOGOUT_ACK_KEY), 'newer-logout-operation')
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  await reloaded.forgetLocalCredentials()
  assert.equal(reloaded.logoutPhase, 'idle')
})

for (const status of [500, 502, 503, 504]) {
  for (const flow of ['renewal', 'startup restore']) {
    for (const committed of [false, true]) {
      test(`refresh ${status} during ${flow}, commit=${committed}, blocks implicit and reload retry`, testOptions, async () => {
        const w = world()
        const signedIn = await w.signedIn()
        const client = flow === 'renewal' ? signedIn : w.newClient()
        if (flow === 'renewal') w.advance(28_770_000)
        w.hook = async (call, next) => {
          if (call.path === '/auth/refresh') {
            // A proxy may replace a response even after the origin consumed the old RT.
            if (committed) await next()
            throw problem(status, status === 503 ? 'AUTH_TEMPORARY_FAILURE' : undefined)
          }
          return next()
        }
        if (flow === 'renewal') await assert.rejects(client.authenticatedRequest('/initial-5xx'))
        else await client.restore()

        assert.equal(client.session, null)
        assert.equal(client.phase, 'unavailable')
        assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'uncertain')
        await assert.rejects(client.authenticatedRequest('/ordinary-after-5xx'))
        const reloaded = w.newClient()
        await reloaded.restore()
        assert.equal(reloaded.session, null)
        assert.equal(reloaded.phase, 'unavailable')
        assert.equal(w.count('/auth/refresh'), 1)
        assert.equal(w.count('/ordinary-after-5xx'), 0)

        w.hook = null
        await reloaded.restore(true)
        assert.equal(w.count('/auth/refresh'), 2)
        assert.equal(reloaded.session.user.username, 'alice')
      })
    }
  }
}

test('a proxy refresh 502 pauses another active tab without consuming another generation', testOptions, async () => {
  const w = world()
  const first = await w.signedIn()
  const second = w.newClient()
  await second.restore()
  w.notify = source => {
    for (const peer of [first, second]) if (peer !== source) queueMicrotask(() => peer.synchronize())
  }
  const before = w.count('/auth/refresh')
  w.advance(28_770_000)
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') {
      await next()
      throw problem(502, undefined)
    }
    return next()
  }
  await assert.rejects(first.authenticatedRequest('/first-after-proxy'))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(second.session, null)
  assert.equal(second.phase, 'unavailable')
  await assert.rejects(second.authenticatedRequest('/second-after-proxy'))
  assert.equal(w.count('/auth/refresh') - before, 1)
  assert.equal(w.count('/second-after-proxy'), 0)
})

for (const [status, code] of [[403, 'CSRF_INVALID'], [429, 'AUTH_RATE_LIMITED']]) {
  test(`definitive refresh ${status} ${code} is not retried within the request and does not mark an unknown result`, testOptions, async () => {
    const w = world()
    const client = await w.signedIn()
    const active = client.session
    w.advance(28_770_000)
    w.hook = async (call, next) => {
      if (call.path === '/auth/refresh') throw problem(status, code)
      return next()
    }
    await assert.rejects(client.authenticatedRequest('/definitive-rejection'), error => error.status === status)
    assert.equal(w.count('/auth/refresh'), 1)
    assert.equal(w.count('/definitive-rejection'), 0)
    assert.equal(client.session, active)
    assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'active')
  })
}

test('logout intent survives a temporary primary-storage write failure after storage becomes writable again', testOptions, async () => {
  const saved = memoryStorage()
  const recovery = memoryStorage()
  let writesAllowed = true
  const storage = {
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (!writesAllowed) throw new DOMException('temporary quota failure', 'QuotaExceededError')
      saved.setItem(key, value)
    },
    removeItem: key => saved.removeItem(key),
  }
  const w = world({ storage, recoveryStorage: recovery })
  const original = await w.signedIn()
  const oldToken = original.session.token
  writesAllowed = false
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await original.logout()
  assert.equal(original.logoutPhase, 'unconfirmed')
  assert.equal(JSON.parse(saved.getItem(stateKey)).status, 'active')
  const pending = JSON.parse(recovery.getItem(AUTH_RECOVERY_INTENT_KEY))
  assert.equal(pending.status, 'logout')
  assert.ok(recovery.values().every(value => !value.includes(oldToken) && !value.includes('test-password')))

  writesAllowed = true
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
  original.synchronize()
  assert.equal(original.session, null)
  assert.equal(original.logoutPhase, 'unconfirmed')
  await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal))

  w.hook = null
  await reloaded.logout()
  assert.equal(recovery.getItem(AUTH_RECOVERY_ACK_KEY), pending.revision)
  assert.equal(reloaded.logoutPhase, 'idle')
  const afterConfirmedLogout = w.newClient()
  await afterConfirmedLogout.restore()
  assert.equal(afterConfirmedLogout.session, null)
  assert.equal(afterConfirmedLogout.logoutPhase, 'idle')
  assert.equal(w.count('/auth/refresh'), 0)
  original.synchronize()
  assert.equal(original.logoutPhase, 'idle')
})

test('a failed logout with no primary store still survives restoring the primary store on a new page', testOptions, async () => {
  const recovery = memoryStorage()
  const saved = memoryStorage()
  let readable = true
  const storage = {
    getItem(key) {
      if (!readable) throw new DOMException('temporarily unavailable', 'SecurityError')
      return saved.getItem(key)
    },
    setItem: (key, value) => saved.setItem(key, value),
    removeItem: key => saved.removeItem(key),
  }
  const w = world({ storage, recoveryStorage: recovery })
  const original = await w.signedIn()
  readable = false
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await original.logout()
  assert.equal(original.logoutPhase, 'unconfirmed')
  readable = true
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
})

test('unknown refresh outcome survives primary-storage recovery through the independent marker', testOptions, async () => {
  const recovery = memoryStorage()
  const saved = memoryStorage()
  let writesAllowed = true
  const storage = {
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (!writesAllowed) throw new DOMException('temporary quota failure', 'QuotaExceededError')
      saved.setItem(key, value)
    },
    removeItem: key => saved.removeItem(key),
  }
  const w = world({ storage, recoveryStorage: recovery })
  const original = await w.signedIn()
  w.advance(28_770_000)
  writesAllowed = false
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') {
      await next()
      throw problem(503, 'AUTH_TEMPORARY_FAILURE')
    }
    return next()
  }
  await assert.rejects(original.authenticatedRequest('/unknown-refresh'))
  assert.equal(original.phase, 'unavailable')
  assert.equal(JSON.parse(recovery.getItem(uncertainIntentKey)).status, 'uncertain')
  writesAllowed = true
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.phase, 'unavailable')
  assert.equal(w.count('/auth/refresh'), 1)
  w.hook = null
  await reloaded.restore(true)
  assert.equal(reloaded.session.user.username, 'alice')
  assert.equal(w.count('/auth/refresh'), 2)
})

test('an older recovery acknowledgement cannot erase a newer independent logout intent', testOptions, async () => {
  const saved = memoryStorage()
  const recoverySaved = memoryStorage()
  let beforeRecoveryAcknowledge = null
  const recoveryStorage = {
    getItem: key => recoverySaved.getItem(key),
    setItem(key, value) {
      if (key === AUTH_RECOVERY_ACK_KEY && beforeRecoveryAcknowledge) {
        const interrupt = beforeRecoveryAcknowledge
        beforeRecoveryAcknowledge = null
        interrupt()
      }
      recoverySaved.setItem(key, value)
    },
    removeItem: key => recoverySaved.removeItem(key),
  }
  const w = world({ storage: saved, recoveryStorage })
  const original = await w.signedIn()
  beforeRecoveryAcknowledge = () => {
    recoverySaved.setItem(AUTH_RECOVERY_INTENT_KEY,
      JSON.stringify({ revision: 'newer-independent-logout', status: 'logout' }))
  }
  await original.logout()
  assert.notEqual(recoverySaved.getItem(AUTH_RECOVERY_ACK_KEY), 'newer-independent-logout')
  original.synchronize()
  assert.equal(original.logoutPhase, 'unconfirmed')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
  await reloaded.logout()
  assert.notEqual(recoverySaved.getItem(AUTH_RECOVERY_ACK_KEY), 'newer-independent-logout')
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  await reloaded.forgetLocalCredentials()
  assert.equal(reloaded.logoutPhase, 'idle')
})

test('a late uncertain-refresh marker cannot replace a concurrent logout when primary writes fail', testOptions, async () => {
  const primarySaved = memoryStorage()
  const recoverySaved = memoryStorage()
  let writesAllowed = true
  const storage = {
    getItem: key => primarySaved.getItem(key),
    setItem(key, value) {
      if (!writesAllowed) throw new DOMException('quota full', 'QuotaExceededError')
      primarySaved.setItem(key, value)
    },
    removeItem: key => primarySaved.removeItem(key),
  }
  let onUncertainWrite = null
  const recoveryStorage = {
    getItem: key => recoverySaved.getItem(key),
    setItem(key, value) {
      if ((key === uncertainIntentKey || key === AUTH_RECOVERY_INTENT_KEY)
          && JSON.parse(value).status === 'uncertain' && onUncertainWrite) {
        const interrupt = onUncertainWrite
        onUncertainWrite = null
        interrupt()
      }
      recoverySaved.setItem(key, value)
    },
    removeItem: key => recoverySaved.removeItem(key),
  }
  const w = world({ storage, recoveryStorage })
  const first = await w.signedIn()
  const second = w.newClient()
  await second.restore()
  const before = w.count('/auth/refresh')
  writesAllowed = false
  w.advance(28_770_000)
  let pendingLogout
  onUncertainWrite = () => { pendingLogout = second.logout() }
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') {
      await next()
      throw problem(502, undefined)
    }
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await assert.rejects(first.authenticatedRequest('/late-unknown'))
  assert.ok(pendingLogout, 'the logout must interleave with the unknown-result publication')
  await pendingLogout
  assert.equal(second.logoutPhase, 'unconfirmed')
  writesAllowed = true

  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  await reloaded.restore(true)
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh') - before, 1)
  first.synchronize()
  assert.equal(first.logoutPhase, 'unconfirmed')
})

test('confirmed logout acknowledges the uncertain refresh marker before a later page can restore', testOptions, async () => {
  const recoveryStorage = memoryStorage()
  const w = world({ recoveryStorage })
  const original = await w.signedIn()
  w.advance(28_770_000)
  w.hook = async (call, next) => {
    if (call.path === '/auth/refresh') {
      await next()
      throw problem(503, 'AUTH_TEMPORARY_FAILURE')
    }
    return next()
  }
  await assert.rejects(original.authenticatedRequest('/uncertain-before-logout'))
  const uncertain = JSON.parse(recoveryStorage.getItem(uncertainIntentKey))
  assert.equal(uncertain.status, 'uncertain')
  assert.equal(original.phase, 'unavailable')
  w.hook = null
  await original.logout()
  assert.equal(original.logoutPhase, 'idle')
  assert.equal(recoveryStorage.getItem('zhishu.auth.uncertain-ack.v1'), uncertain.revision)
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.phase, 'ready')
  assert.equal(reloaded.logoutPhase, 'idle')
  assert.equal(w.count('/auth/refresh'), 1)
})

test('simultaneous primary and fallback write failure never claims that a logout guard was persisted', testOptions, async () => {
  const primarySaved = memoryStorage()
  const recoverySaved = memoryStorage()
  let writesAllowed = true
  const limited = saved => ({
    getItem: key => saved.getItem(key),
    setItem(key, value) {
      if (!writesAllowed) throw new DOMException('all persistence unavailable', 'QuotaExceededError')
      saved.setItem(key, value)
    },
    removeItem: key => saved.removeItem(key),
  })
  const w = world({ storage: limited(primarySaved), recoveryStorage: limited(recoverySaved) })
  const original = await w.signedIn()
  writesAllowed = false
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw new TypeError('offline')
    return next()
  }
  await original.logout()
  assert.equal(original.session, null)
  assert.equal(original.logoutPhase, 'unconfirmed')
  assert.equal(original.guardPersisted, false)
  assert.match(original.warning, /无法|不能/)
  await assert.rejects(original.authenticatedRequest('/must-not-send'))
  assert.equal(w.count('/must-not-send'), 0)
  assert.equal(w.count('/auth/refresh'), 0)
  // No durable storage succeeded: this test deliberately makes no promise about a fresh process.
})

test('a queued automatic restore honors a newly uncertain shared state before notifications arrive', testOptions, async () => {
  const w = world()
  await w.signedIn()
  const reloaded = w.newClient()
  const held = deferred(), entered = deferred()
  const blocker = w.locks.request('zhishu.auth.session.v1', { mode: 'exclusive' }, async () => {
    entered.resolve()
    await held.promise
  })
  await entered.promise
  const restoring = reloaded.restore()
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'peer-unknown', status: 'uncertain' }))
  held.resolve()
  await Promise.all([blocker, restoring])
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.phase, 'unavailable')
  assert.equal(w.count('/auth/refresh'), 0)
  await reloaded.restore(true)
  assert.equal(reloaded.session.user.username, 'alice')
  assert.equal(w.count('/auth/refresh'), 1)
})

test('queued manual recovery cannot acknowledge a different later uncertain operation', testOptions, async () => {
  const w = world()
  await w.signedIn()
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'unknown-before-click', status: 'uncertain' }))
  const reloaded = w.newClient()
  const held = deferred(), entered = deferred()
  const blocker = w.locks.request('zhishu.auth.session.v1', { mode: 'exclusive' }, async () => {
    entered.resolve()
    await held.promise
  })
  await entered.promise
  const restoring = reloaded.restore(true)
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'unknown-after-click', status: 'uncertain' }))
  held.resolve()
  await Promise.all([blocker, restoring])
  assert.equal(reloaded.session, null)
  assert.equal(reloaded.phase, 'unavailable')
  assert.equal(w.count('/auth/refresh'), 0)
})

test('queued active renewal cannot consume a credential after an unnotified uncertain peer result', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.advance(28_770_000)
  const held = deferred(), entered = deferred()
  const blocker = w.locks.request('zhishu.auth.session.v1', { mode: 'exclusive' }, async () => {
    entered.resolve()
    await held.promise
  })
  await entered.promise
  const pending = client.authenticatedRequest('/queued')
  const rejected = assert.rejects(pending)
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'peer-unknown', status: 'uncertain' }))
  held.resolve()
  await Promise.all([blocker, rejected])
  assert.equal(client.session, null)
  assert.equal(client.phase, 'unavailable')
  assert.equal(w.count('/auth/refresh'), 0)
  assert.equal(w.count('/queued'), 0)
})

for (const shortenedBy of [0, 1000]) {
  test(`final-minute sequential requests do not repeatedly rotate a non-extending expiry (${shortenedBy}ms shorter)`, testOptions, async () => {
    const w = world()
    const client = await w.signedIn()
    const active = client.session
    const deadline = active.expiresAt
    w.advance(28_770_000)
    w.hook = async (call, next) => {
      if (call.path === '/auth/refresh') {
        const claims = JSON.parse(Buffer.from(w.token().split('.')[1], 'base64url').toString())
        claims.exp = (deadline - shortenedBy) / 1000
        const accessToken = [Buffer.from('{}').toString('base64url'), Buffer.from(JSON.stringify(claims)).toString('base64url'), 'signature'].join('.')
        return json({ tokenType: 'Bearer', accessToken })
      }
      return next()
    }
    for (let attempt = 0; attempt < 10; attempt++) {
      assert.equal((await client.authenticatedRequest('/sequential')).status, 200)
    }
    assert.equal(w.count('/auth/refresh'), 1)
    assert.equal(w.count('/sequential'), 10)
    assert.equal(client.session, active)
    assert.equal(active.expiresAt, deadline - shortenedBy)
    assert.equal(active.controller.signal.aborted, false)

    w.advance(31_000)
    w.hook = async (call, next) => {
      if (call.path === '/sequential') throw problem(401, 'ACCESS_TOKEN_EXPIRED')
      if (call.path === '/auth/refresh') throw problem(401, 'REFRESH_INVALID')
      return next()
    }
    await assert.rejects(client.authenticatedRequest('/sequential'))
    assert.equal(w.count('/auth/refresh'), 2)
    assert.equal(client.session, null)
    await assert.rejects(client.authenticatedRequest('/sequential'))
    assert.equal(w.count('/auth/refresh'), 2)
  })
}


test('leftover login marker pauses recovery until explicit logout without claiming revocation', testOptions, async () => {
  const w = world({ recoveryStorage: memoryStorage() })
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'closed-login-tab', status: 'login' }))
  const client = w.newClient()
  await client.restore()
  assert.equal(client.phase, 'unavailable')
  assert.equal(client.logoutPhase, 'idle')
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'login')
  assert.equal(w.count('/auth/refresh'), 0)
  await client.restore(true)
  assert.equal(w.count('/auth/refresh'), 0)
  await client.logout()
  assert.equal(client.logoutPhase, 'unconfirmed')
  await client.forgetLocalCredentials()
  assert.equal(client.logoutPhase, 'idle')
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'local-cleared')
})

test('a live login queued after restore is not cancelled by observing its login marker', testOptions, async () => {
  const w = world()
  const waiting = w.newClient(), loggingIn = w.newClient()
  const entered = deferred(), held = deferred()
  const blocker = w.locks.request('zhishu.auth.session.v1', { mode: 'exclusive' }, async () => {
    entered.resolve(); await held.promise
  })
  await entered.promise
  const restoring = waiting.restore()
  const login = loggingIn.login('alice', 'test-password', new AbortController().signal)
  held.resolve()
  await Promise.all([blocker, restoring, login])
  assert.equal(loggingIn.session.user.username, 'alice')
  assert.equal(w.count('/auth/login'), 1)
  assert.equal(w.count('/auth/logout'), 0)
  assert.equal(w.count('/auth/refresh'), 0)
  waiting.synchronize()
  await waiting.restore()
  assert.equal(waiting.session.sid, loggingIn.session.sid)
})

test('explicit local credential disposal permits password login without claiming server logout confirmation', testOptions, async () => {
  const cookies = new Map()
  const cookieDocument = {
    get cookie() { return [...cookies].map(([key, value]) => `${key}=${value}`).join('; ') },
    set cookie(value) {
      const pair = value.split(';')[0]
      const index = pair.indexOf('=')
      if (value.includes('Max-Age=0;')) cookies.delete(pair.slice(0, index))
      else cookies.set(pair.slice(0, index), pair.slice(index + 1))
    },
  }
  const w = world({ recoveryStorage: cookieRecoveryStorage(cookieDocument, { protocol: 'https:', port: '5443' }) })
  const first = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    return next()
  }
  await first.logout()
  const pending = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
  await first.forgetLocalCredentials()
  assert.equal(first.session, null)
  assert.equal(first.logoutPhase, 'idle')
  assert.match(first.notice, /服务端撤销仍未确认/)
  assert.equal(w.storage.getItem(AUTH_LOCAL_CLEAR_KEY), pending)
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), pending)
  assert.notEqual(w.recoveryStorage.getItem(AUTH_RECOVERY_ACK_KEY), pending)
  assert.equal(w.storage.getItem(AUTH_LOCAL_LOGIN_ACK_KEY), null)
  const reloaded = w.newClient()
  await reloaded.restore()
  await reloaded.restore(true)
  assert.equal(w.count('/auth/refresh'), 0)
  assert.match(reloaded.notice, /服务端撤销仍未确认/)
  await reloaded.login('bob', 'test-password', new AbortController().signal)
  assert.equal(reloaded.session.user.username, 'bob')
  assert.equal(w.storage.getItem(AUTH_LOCAL_LOGIN_ACK_KEY), pending)
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), pending)
  const other = w.newClient()
  await other.restore()
  assert.equal(other.session.user.username, 'bob')
  assert.equal(w.count('/auth/refresh'), 1)
})

for (const failure of ['network', 'false-confirmation', 'unexpected-status']) {
  test(`local disposal ${failure} does not clear the pending guard`, testOptions, async () => {
    const w = world({ recoveryStorage: memoryStorage() })
    const client = await w.signedIn()
    w.hook = async (call, next) => {
      if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
      if (call.path === '/auth/forget-local') {
        if (failure === 'network') throw new TypeError('offline')
        return json({ localCredentialsCleared: true, serverRevocationConfirmed: failure === 'false-confirmation' },
          failure === 'unexpected-status' ? 202 : 200)
      }
      return next()
    }
    await client.logout()
    await client.forgetLocalCredentials()
    assert.equal(client.logoutPhase, 'unconfirmed')
    assert.equal(w.storage.getItem(AUTH_LOCAL_CLEAR_KEY), null)
    const reloaded = w.newClient()
    await reloaded.restore()
    await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal))
    assert.equal(w.count('/auth/refresh'), 0)
  })
}

test('a new logout intent wins over an older in-flight local disposal response', testOptions, async () => {
  const w = world({ recoveryStorage: memoryStorage() })
  const first = await w.signedIn(), second = w.newClient()
  const entered = deferred(), held = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    if (call.path === '/auth/forget-local') { entered.resolve(); await held.promise }
    return next()
  }
  await first.logout()
  const disposal = first.forgetLocalCredentials()
  await entered.promise
  // A different explicit intent must not be acknowledged by the stale response.
  w.storage.setItem(AUTH_LOGOUT_INTENT_KEY, 'newer-logout')
  w.recoveryStorage.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'newer-logout', status: 'logout' }))
  second.synchronize()
  held.resolve()
  await disposal
  const reload = w.newClient()
  await reload.restore()
  assert.equal(reload.logoutPhase, 'unconfirmed')
  assert.equal(w.storage.getItem(AUTH_LOCAL_CLEAR_KEY), null)
  assert.equal(w.count('/auth/refresh'), 0)
})

for (const method of ['POST', 'PUT']) {
  test(`first ${method} after non-extending expiry refreshes before send and is never replayed`, testOptions, async () => {
    const w = world()
    const client = await w.signedIn()
    const deadline = client.session.expiresAt
    w.advance(28_770_000)
    w.hook = async (call, next) => {
      if (call.path === '/auth/refresh') {
        const claims = JSON.parse(Buffer.from(w.token().split('.')[1], 'base64url').toString())
        claims.exp = deadline / 1000
        return json({ tokenType: 'Bearer', accessToken: ['e30', Buffer.from(JSON.stringify(claims)).toString('base64url'), 'signature'].join('.') })
      }
      return next()
    }
    await client.authenticatedRequest('/near-deadline')
    assert.equal(w.count('/auth/refresh'), 1)
    w.advance(31_000)
    w.hook = async (call, next) => {
      if (call.path === '/auth/refresh') throw problem(401, 'REFRESH_INVALID')
      return next()
    }
    await assert.rejects(client.authenticatedRequest('/write', { method, body: '{"content":"preserve"}' }))
    assert.equal(w.count('/auth/refresh'), 2)
    assert.equal(w.count('/write'), 0)
    assert.equal(client.session, null)
    await assert.rejects(client.authenticatedRequest('/write', { method, body: '{}' }))
    assert.equal(w.count('/auth/refresh'), 2)
    assert.equal(w.count('/write'), 0)
  })
}

test('expired-token preflight can obtain a new token before sending a write exactly once', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.advance(28_801_000)
  await client.authenticatedRequest('/write', { method: 'POST', body: 'original' })
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal(w.count('/write'), 1)
  assert.equal(w.calls.findLast(c => c.path === '/write').options.body, 'original')
  const claims = JSON.parse(Buffer.from(w.calls.findLast(c => c.path === '/write').token.split('.')[1], 'base64url').toString())
  assert.equal(claims.exp * 1000, client.session.expiresAt)
})

test('server-expired write is not retried and cannot leave an unusable logged-in identity', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/write') throw problem(401, 'ACCESS_TOKEN_EXPIRED')
    return next()
  }
  await assert.rejects(client.authenticatedRequest('/write', { method: 'POST', body: 'preserve' }))
  assert.equal(w.count('/write'), 1)
  assert.equal(w.count('/auth/refresh'), 0)
  assert.equal(client.session, null)
})

test('a primary-only new logout cannot be hidden by an old local-clear recovery marker', testOptions, async () => {
  const fallback = memoryStorage()
  let blocked = false
  const recoveryStorage = {
    getItem: key => fallback.getItem(key),
    setItem(key, value) { if (blocked) throw new Error('temporary cookie denial'); fallback.setItem(key, value) },
    removeItem: key => fallback.removeItem(key),
  }
  const w = world({ recoveryStorage })
  const first = await w.signedIn()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    return next()
  }
  await first.logout()
  await first.forgetLocalCredentials()
  blocked = true
  const second = w.newClient()
  // Model a newer operation persisting its logout intent while the Cookie store rejects writes.
  w.storage.setItem(AUTH_LOGOUT_INTENT_KEY, 'primary-new-logout')
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'primary-new-logout', status: 'logout' }))
  second.synchronize()
  assert.equal(second.logoutPhase, 'unconfirmed')
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_INTENT_KEY), fallback.getItem(AUTH_LOCAL_CLEAR_KEY))
  blocked = false
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal))
  assert.equal(w.count('/auth/refresh'), 0)
})

test('logout queued behind local disposal cannot use anonymous 204 to confirm the discarded server chain', testOptions, async () => {
  const w = world({ recoveryStorage: memoryStorage() })
  const first = await w.signedIn(), second = w.newClient()
  const entered = deferred(), held = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/logout' && w.cookieSid) throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    if (call.path === '/auth/forget-local') { entered.resolve(); await held.promise }
    return next()
  }
  await first.logout()
  const revision = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
  const disposal = first.forgetLocalCredentials()
  await entered.promise
  const queuedLogout = second.logout()
  held.resolve()
  await Promise.all([disposal, queuedLogout])
  assert.equal(w.count('/auth/logout'), 1)
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), revision)
  assert.match(second.notice, /服务端撤销仍未确认/)
  assert.equal(second.logoutPhase, 'idle')
  await second.logout()
  assert.equal(w.count('/auth/logout'), 1)
})

for (const bodyFailure of ['network', 'json']) {
  test(`local-clear ${bodyFailure} receipt loss after Cookie deletion never acknowledges server revocation`, testOptions, async () => {
    const w = world({ recoveryStorage: memoryStorage() })
    const client = await w.signedIn()
    w.hook = async (call, next) => {
      if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
      if (call.path === '/auth/forget-local') {
        const intent = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
        assert.equal(w.storage.getItem(AUTH_LOCAL_CLEAR_INTENT_KEY), intent)
        assert.equal(w.recoveryStorage.getItem(AUTH_LOCAL_CLEAR_INTENT_KEY), intent)
        await next() // Browser has already applied the cookie deletion header.
        if (bodyFailure === 'network') throw new TypeError('response lost')
        return new Response('{', { status: 200 })
      }
      return next()
    }
    await client.logout()
    const intent = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
    await client.forgetLocalCredentials()
    assert.equal(w.cookieSid, null)
    assert.equal(client.logoutPhase, 'unconfirmed')
    assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), intent)
    w.hook = null
    const reloaded = w.newClient()
    await reloaded.restore()
    assert.equal(reloaded.logoutPhase, 'unconfirmed')
    await reloaded.logout() // Must retry the local clear, never convert anonymous 204 into confirmation.
    assert.equal(w.count('/auth/logout'), 1)
    assert.equal(w.count('/auth/forget-local'), 2)
    assert.equal(reloaded.logoutPhase, 'idle')
    assert.match(reloaded.notice, /服务端撤销仍未确认/)
    assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), intent)
    assert.notEqual(w.recoveryStorage.getItem(AUTH_RECOVERY_ACK_KEY), intent)
  })
}

test('anonymous logout without a local-clear intent still cannot acknowledge a server session', testOptions, async () => {
  const w = world({ recoveryStorage: memoryStorage() })
  const client = w.newClient()
  await client.logout()
  const intent = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
  assert.equal(client.logoutPhase, 'unconfirmed')
  assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), intent)
})

test('local clear is not sent when neither independent store can retain its intent', testOptions, async () => {
  const saved = memoryStorage(), fallback = memoryStorage()
  let rejectIntent = false
  const wrapped = store => ({ getItem: key => store.getItem(key), removeItem: key => store.removeItem(key),
    setItem(key, value) { if (rejectIntent && key === AUTH_LOCAL_CLEAR_INTENT_KEY) throw new Error('unwritable'); store.setItem(key, value) } })
  const w = world({ storage: wrapped(saved), recoveryStorage: wrapped(fallback) })
  const client = await w.signedIn()
  w.hook = async (call, next) => { if (call.path === '/auth/logout') throw new TypeError('offline'); return next() }
  await client.logout()
  rejectIntent = true
  await client.forgetLocalCredentials()
  assert.equal(w.count('/auth/forget-local'), 0)
  assert.equal(client.logoutPhase, 'unconfirmed')
})

test('late expired write response returns the original error without deleting a newer JWT or replaying', testOptions, async () => {
  const w = world()
  const client = await w.signedIn()
  const active = client.session, rejectedToken = active.token
  const entered = deferred(), held = deferred()
  const originalError = problem(401, 'ACCESS_TOKEN_EXPIRED')
  w.hook = async (call, next) => {
    if (call.path === '/late-write') { entered.resolve(); await held.promise; throw originalError }
    return next()
  }
  const pending = client.authenticatedRequest('/late-write', { method: 'POST', body: 'keep the original content' })
  const rejection = assert.rejects(pending, error => error === originalError)
  await entered.promise
  w.advance(28_770_000)
  await client.authenticatedRequest('/other-read')
  const renewedToken = active.token
  assert.notEqual(renewedToken, rejectedToken)
  held.resolve()
  await rejection
  assert.equal(client.session, active)
  assert.equal(active.token, renewedToken)
  assert.equal(active.controller.signal.aborted, false)
  assert.equal(w.count('/late-write'), 1)
  assert.equal(w.count('/auth/refresh'), 1)
  assert.equal((await client.authenticatedRequest('/after-late-write')).status, 200)
})

test('local-cleared recovery-only browser rejects login before creating any server session', testOptions, async () => {
  const saved = memoryStorage(), fallback = memoryStorage()
  let primaryWritable = true
  const storage = { getItem: key => saved.getItem(key), removeItem: key => saved.removeItem(key),
    setItem(key, value) { if (!primaryWritable) throw new Error('blocked primary storage'); saved.setItem(key, value) } }
  const w = world({ storage, recoveryStorage: fallback })
  const first = await w.signedIn()
  w.hook = async (call, next) => { if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED'); return next() }
  await first.logout()
  primaryWritable = false
  const reloaded = w.newClient()
  await reloaded.restore()
  await reloaded.forgetLocalCredentials()
  assert.equal(reloaded.logoutPhase, 'idle')
  const loginCount = w.count('/auth/login'), meCount = w.count('/users/me')
  await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal), error => error.code === 'AUTH_STORAGE_UNAVAILABLE')
  assert.equal(w.count('/auth/login'), loginCount)
  assert.equal(w.count('/users/me'), meCount)
  assert.equal(w.cookieSid, null)
  assert.match(reloaded.notice, /尚未发送密码请求/)
  assert.equal(reloaded.logoutPhase, 'idle')
  primaryWritable = true
  const writableAgain = w.newClient()
  await writableAgain.login('bob', 'test-password', new AbortController().signal)
  assert.equal(writableAgain.session.user.username, 'bob')
})

test('primary writes denied after local clear are detected before password or identity requests', testOptions, async () => {
  const saved = memoryStorage(), fallback = memoryStorage()
  let writable = true
  const storage = { getItem: key => saved.getItem(key), removeItem: key => saved.removeItem(key),
    setItem(key, value) { if (!writable) throw new Error('denied after clear'); saved.setItem(key, value) } }
  const w = world({ storage, recoveryStorage: fallback })
  const client = await w.signedIn()
  w.hook = async (call, next) => { if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED'); return next() }
  await client.logout()
  await client.forgetLocalCredentials()
  writable = false
  const before = w.count('/auth/login'), csrfBefore = w.count('/auth/csrf')
  await assert.rejects(client.login('bob', 'test-password', new AbortController().signal), error => error.code === 'AUTH_STORAGE_UNAVAILABLE')
  assert.equal(w.count('/auth/login'), before)
  assert.equal(w.count('/auth/csrf'), csrfBefore)
  assert.equal(client.logoutPhase, 'idle')
  assert.equal(w.cookieSid, null)
})

test('local-login intent publication failure is rechecked before password request under the lock', testOptions, async () => {
  const saved = memoryStorage(), fallback = memoryStorage()
  let failLoginMarker = false
  const storage = { getItem: key => saved.getItem(key), removeItem: key => saved.removeItem(key),
    setItem(key, value) {
      if (failLoginMarker && key === stateKey && JSON.parse(value).status === 'login') throw new Error('lost primary write capability');
      saved.setItem(key, value)
    } }
  const w = world({ storage, recoveryStorage: fallback })
  const client = await w.signedIn()
  w.hook = async (call, next) => { if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED'); return next() }
  await client.logout()
  await client.forgetLocalCredentials()
  failLoginMarker = true
  const countBefore = w.count('/auth/login')
  await assert.rejects(client.login('bob', 'test-password', new AbortController().signal), error => error.code === 'AUTH_STORAGE_UNAVAILABLE')
  assert.equal(w.count('/auth/login'), countBefore)
  assert.equal(client.logoutPhase, 'idle')
  assert.equal(w.cookieSid, null)
})

async function locallyClearedWorld(options = {}) {
  const w = world({ recoveryStorage: memoryStorage(), ...options })
  const first = await w.signedIn()
  w.hook = async (call, next) => { if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED'); return next() }
  await first.logout()
  await first.forgetLocalCredentials()
  w.hook = null
  return { w, first }
}

test('two unnotified tabs logging in from the same local clear use distinct attempts and a queued failure cannot overwrite success', testOptions, async () => {
  const { w, first } = await locallyClearedWorld()
  const clearRevision = w.storage.getItem(AUTH_LOCAL_CLEAR_KEY)
  const second = w.newClient()
  const entered = deferred(), held = deferred()
  let secondPasswordRequests = 0
  w.hook = async (call, next) => {
    if (call.path === '/auth/login') {
      if (JSON.parse(call.options.body).username === 'bad') { secondPasswordRequests++; throw problem(401, 'INVALID_CREDENTIALS') }
      entered.resolve(); await held.promise
    }
    return next()
  }
  const firstLogin = first.login('alice', 'test-password', new AbortController().signal)
  await entered.promise
  const rawAttempt = JSON.parse(w.storage.getItem(stateKey))
  assert.equal(rawAttempt.status, 'login')
  assert.notEqual(rawAttempt.revision, clearRevision)
  const secondLogin = second.login('bad', 'bad-password', new AbortController().signal)
  const secondRejected = assert.rejects(secondLogin, error => error.name === 'AbortError')
  held.resolve()
  await Promise.all([firstLogin, secondRejected])
  assert.equal(secondPasswordRequests, 0)
  const active = first.session
  const shared = JSON.parse(w.storage.getItem(stateKey))
  assert.equal(shared.status, 'active')
  assert.equal(shared.revision, active.id)
  assert.notEqual(active.id, clearRevision)
  assert.equal(w.storage.getItem(AUTH_LOCAL_LOGIN_ACK_KEY), clearRevision)
  assert.equal(w.count('/users/me'), 2)
  assert.equal((await first.authenticatedRequest('/after-queued-failure')).status, 200)
  assert.equal(first.session, active)
  assert.equal(active.controller.signal.aborted, false)
})

test('a late failed local login cannot overwrite a newer logout intent', testOptions, async () => {
  const { w, first } = await locallyClearedWorld()
  const other = w.newClient()
  const entered = deferred(), held = deferred()
  w.hook = async (call, next) => {
    if (call.path === '/auth/login') { entered.resolve(); await held.promise; throw problem(401, 'INVALID_CREDENTIALS') }
    if (call.path === '/auth/logout') throw problem(409, 'AUTH_LOGOUT_UNCONFIRMED')
    return next()
  }
  const login = first.login('bad', 'bad-password', new AbortController().signal)
  const rejected = assert.rejects(login)
  await entered.promise
  // Simulate a new explicit logout in another execution context, before any notification.
  w.storage.setItem(AUTH_LOGOUT_INTENT_KEY, 'newer-explicit-logout')
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'newer-explicit-logout', status: 'logout' }))
  w.recoveryStorage.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'newer-explicit-logout', status: 'logout' }))
  held.resolve()
  await rejected
  assert.equal(w.storage.getItem(AUTH_LOGOUT_INTENT_KEY), 'newer-explicit-logout')
  assert.equal(JSON.parse(w.storage.getItem(stateKey)).status, 'logout')
  other.synchronize()
  assert.equal(other.logoutPhase, 'unconfirmed')
  assert.equal(first.session, null)
})

test('new logout during local login CSRF fetch prevents the password POST before notifications arrive', testOptions, async () => {
  const { w, first } = await locallyClearedWorld()
  const entered = deferred(), held = deferred()
  const before = w.count('/auth/login')
  w.hook = async (call, next) => {
    if (call.path === '/auth/csrf') { entered.resolve(); await held.promise }
    return next()
  }
  const pending = first.login('bob', 'test-password', new AbortController().signal)
  const rejected = assert.rejects(pending, error => error.name === 'AbortError')
  await entered.promise
  w.storage.setItem(AUTH_LOGOUT_INTENT_KEY, 'csrf-stage-logout')
  w.storage.setItem(stateKey, JSON.stringify({ revision: 'csrf-stage-logout', status: 'logout' }))
  held.resolve()
  await rejected
  assert.equal(w.count('/auth/login'), before)
  assert.equal(w.storage.getItem(AUTH_LOGOUT_INTENT_KEY), 'csrf-stage-logout')
})

for (const blockedChannel of ['recovery', 'primary']) {
  test(`local clear completes and survives reload with ${blockedChannel} writes rejected and same-nonce old markers`, testOptions, async () => {
    const primary = memoryStorage(), recovery = memoryStorage()
    let block = false
    const wrap = (saved, kind) => ({ getItem: key => saved.getItem(key), removeItem: key => saved.removeItem(key),
      setItem(key, value) { if (block && blockedChannel === kind) throw new Error('channel blocked'); saved.setItem(key, value) } })
    const { w, first } = await locallyClearedWorld({ storage: wrap(primary, 'primary'), recoveryStorage: wrap(recovery, 'recovery') })
    // Start a new pending logout so each channel contains a realistic stale marker.
    primary.setItem(AUTH_LOGOUT_INTENT_KEY, 'channel-test-logout')
    primary.setItem(stateKey, JSON.stringify({ revision: 'channel-test-logout', status: 'logout' }))
    recovery.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'channel-test-logout', status: 'logout' }))
    first.synchronize()
    block = true
    const before = w.count('/auth/forget-local')
    await first.forgetLocalCredentials()
    assert.equal(first.logoutPhase, 'idle')
    assert.match(first.notice, /服务端撤销仍未确认/)
    assert.equal(w.count('/auth/forget-local'), before + 1)
    assert.notEqual(primary.getItem(AUTH_LOGOUT_ACK_KEY), 'channel-test-logout')
    assert.notEqual(recovery.getItem(AUTH_RECOVERY_ACK_KEY), 'channel-test-logout')
    const reloaded = w.newClient()
    await reloaded.restore()
    assert.equal(reloaded.logoutPhase, 'idle')
    assert.match(reloaded.notice, /服务端撤销仍未确认/)
    assert.equal(w.count('/auth/refresh'), 0)
    const loginBefore = w.count('/auth/login')
    if (blockedChannel === 'primary') {
      await assert.rejects(reloaded.login('bob', 'test-password', new AbortController().signal), error => error.code === 'AUTH_STORAGE_UNAVAILABLE')
      assert.equal(w.count('/auth/login'), loginBefore)
    } else {
      await reloaded.login('bob', 'test-password', new AbortController().signal)
      const active = reloaded.session
      assert.equal(active.user.username, 'bob')
      assert.equal((await reloaded.authenticatedRequest('/after-cookie-denial')).status, 200)
      assert.equal(reloaded.session, active)
      const fresh = w.newClient()
      await fresh.restore()
      assert.equal(fresh.logoutPhase, 'idle')
      assert.equal(w.count('/auth/refresh'), 0) // Cookie safety channel unavailable: automatic mode remains disabled.
    }
  })
}

test('a new recovery-only logout written during primary completion keeps precedence over that older clear', testOptions, async () => {
  const primary = memoryStorage(), recovery = memoryStorage()
  let interrupt = false
  const storage = { getItem: key => primary.getItem(key), removeItem: key => primary.removeItem(key), setItem(key, value) {
    if (interrupt && key === AUTH_LOCAL_CLEAR_KEY) {
      interrupt = false
      recovery.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'new-recovery-only-logout', status: 'logout' }))
    }
    primary.setItem(key, value)
  } }
  const { w, first } = await locallyClearedWorld({ storage, recoveryStorage: recovery })
  primary.setItem(AUTH_LOGOUT_INTENT_KEY, 'old-clear')
  recovery.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'old-clear', status: 'logout' }))
  first.synchronize()
  interrupt = true
  await first.forgetLocalCredentials()
  const reload = w.newClient()
  await reload.restore()
  assert.equal(reload.logoutPhase, 'unconfirmed')
  assert.notEqual(recovery.getItem(AUTH_RECOVERY_ACK_KEY), 'new-recovery-only-logout')
  assert.equal(w.count('/auth/refresh'), 0)
})

test('new logout interleaved with successful local-login completion is preserved and late login is not adopted', testOptions, async () => {
  const primary = memoryStorage(), recovery = memoryStorage()
  let onLoginCompletion = false
  const storage = { getItem: key => primary.getItem(key), removeItem: key => primary.removeItem(key), setItem(key, value) {
    if (onLoginCompletion && key === AUTH_LOCAL_LOGIN_ACK_KEY) {
      onLoginCompletion = false
      primary.setItem(AUTH_LOGOUT_INTENT_KEY, 'logout-during-login-completion')
      primary.setItem(stateKey, JSON.stringify({ revision: 'logout-during-login-completion', status: 'logout' }))
      recovery.setItem(AUTH_RECOVERY_INTENT_KEY, JSON.stringify({ revision: 'logout-during-login-completion', status: 'logout' }))
    }
    primary.setItem(key, value)
  } }
  const { w, first } = await locallyClearedWorld({ storage, recoveryStorage: recovery })
  onLoginCompletion = true
  await assert.rejects(first.login('bob', 'test-password', new AbortController().signal), error => error.name === 'AbortError')
  assert.equal(first.session, null)
  assert.equal(primary.getItem(AUTH_LOGOUT_INTENT_KEY), 'logout-during-login-completion')
  assert.equal(JSON.parse(primary.getItem(stateKey)).status, 'logout')
  const reloaded = w.newClient()
  await reloaded.restore()
  assert.equal(reloaded.logoutPhase, 'unconfirmed')
  assert.equal(w.count('/auth/refresh'), 0)
})

for (const confirmation of [null, 'false']) {
  test(`logout ${confirmation === null ? 'missing' : 'anonymous false'} confirmation cannot register server success`, testOptions, async () => {
    const w = world({ recoveryStorage: memoryStorage() })
    const client = await w.signedIn()
    w.hook = async (call, next) => {
      if (call.path === '/auth/logout') return new Response(null, { status: 204,
        headers: confirmation === null ? {} : { 'X-Auth-Session-Revoked': confirmation } })
      return next()
    }
    await client.logout()
    const intent = w.storage.getItem(AUTH_LOGOUT_INTENT_KEY)
    assert.equal(client.logoutPhase, 'unconfirmed')
    assert.notEqual(w.storage.getItem(AUTH_LOGOUT_ACK_KEY), intent)
    assert.notEqual(w.recoveryStorage.getItem(AUTH_RECOVERY_ACK_KEY), intent)
    const reload = w.newClient()
    await reload.restore()
    assert.equal(reload.logoutPhase, 'unconfirmed')
    assert.equal(w.count('/auth/refresh'), 0)
  })
}
