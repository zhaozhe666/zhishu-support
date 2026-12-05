"""Built-frontend HTTPS/auth acceptance against this run's disposable fixture only.

The browser pins only the generated leaf SPKI. Python also validates that leaf against
the generated CA. No system trust store or broad HTTPS error bypass is changed.
"""
import argparse
import asyncio
import base64
from http.cookiejar import CookieJar
import json
import os
import re
import ssl
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

from playwright.async_api import async_playwright, expect

ROOT = Path(__file__).resolve().parents[2]
ARGS = argparse.ArgumentParser()
ARGS.add_argument('--fixture', type=Path, default=ROOT / 'target/step5/fixture.json')
ARGS.add_argument('--tls', type=Path, default=ROOT / 'target/step5/tls-public.json')
ARGS.add_argument('--artifacts', type=Path, default=ROOT / 'target/step5')
ARGS.add_argument('--review', action='store_true', help='Include auth review boundary scenarios')
ARGS.add_argument('--round2', action='store_true', help='Include restored-cookie and expired-write review cases')
ARGS.add_argument('--round3', action='store_true', help='Include local-clear lost receipt and recovery-only storage cases')
ARGS.add_argument('--closeout', action='store_true', help='Include final local-login ownership and independent storage checks')
OPTIONS = ARGS.parse_args()
FIXTURE = json.loads(OPTIONS.fixture.read_text(encoding='utf-8'))
TLS = json.loads(OPTIONS.tls.read_text(encoding='utf-8'))
os.environ['NODE_EXTRA_CA_CERTS'] = TLS['caFile']
os.environ.pop('SSLKEYLOGFILE', None)
BASE = TLS['origin'].rstrip('/')
ARTIFACTS = OPTIONS.artifacts
ARTIFACTS.mkdir(parents=True, exist_ok=True)
RESULTS = []
EVIDENCE = {}
assert urllib.parse.urlparse(BASE).scheme == 'https'
assert urllib.parse.urlparse(BASE).hostname in ('localhost', '127.0.0.1')
assert urllib.parse.urlparse(FIXTURE['control']).hostname == '127.0.0.1'


def redact(value):
    result = str(value)
    for user in FIXTURE['users']:
        result = result.replace(user['password'], '<test-password>')
    result = result.replace(FIXTURE['controlKey'], '<control-key>')
    result = re.sub(r'(__Host-zhishu_refresh=)[^;\s]+', r'\1<refresh-cookie>', result)
    return re.sub(r'eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+', '<JWT>', result)


def manage(path, **values):
    query = urllib.parse.urlencode({k: str(v).lower() if isinstance(v, bool) else v for k, v in values.items()})
    request = urllib.request.Request(FIXTURE['control'] + path + ('?' + query if query else ''),
        data=None if path == '/state' else b'', headers={'X-Acceptance-Key': FIXTURE['controlKey']})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)


def count(path, method='POST'):
    return manage('/state')['requests'].get(method + ' ' + path, 0)


def user(role='CUSTOMER', index=0):
    choices = [u for u in FIXTURE['users'] if u.get('role', 'CUSTOMER') == role]
    return choices[index]


def trusted_http():
    jar = CookieJar()
    context = ssl.create_default_context(cafile=TLS['caFile'])
    opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=context), urllib.request.HTTPCookieProcessor(jar))
    return opener, jar


def http(opener, method, path, headers=None, data=None):
    request = urllib.request.Request(BASE + path, method=method, headers=headers or {},
        data=None if data is None else json.dumps(data).encode())
    try:
        response = opener.open(request, timeout=15)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        return response.status, json.loads(raw) if raw else None, response.headers


async def ready(page, expected=None):
    await expect(page.locator('.account')).to_contain_text(expected or user()['username'])


async def login(page, account=None):
    account = account or user()
    await page.goto(BASE + '/login')
    await expect(page.get_by_label('用户名')).to_be_visible()
    await page.get_by_label('用户名').fill(account['username'])
    await page.get_by_label('密码', exact=True).fill(account['password'])
    async with page.expect_response(lambda response: response.url == BASE + '/api/auth/login') as response:
        await page.get_by_role('button', name='登录', exact=True).click()
    login_response = await response.value
    assert login_response.status == 200
    payload = await login_response.json()
    await ready(page, account['username'])
    return {'expiresInSeconds': payload['expiresInSeconds'], 'headers': login_response.headers}


async def create_ticket(page, suffix='normal'):
    await page.get_by_role('navigation').get_by_role('link', name='我的工单', exact=True).click()
    await page.get_by_role('button', name='新建工单').click()
    await page.get_by_label('产品', exact=True).fill('HTTPS 认证验收')
    await page.get_by_label('分类', exact=True).select_option('USAGE_QUESTION')
    await page.get_by_label('标题', exact=True).fill('隔离验收 ' + suffix)
    await page.get_by_label('问题描述').fill('仅用于隔离环境，不得自动重复提交')
    async with page.expect_response(lambda response: response.url == BASE + '/api/tickets'
                                    and response.request.method == 'POST') as pending:
        await page.get_by_role('button', name='确认提交').click()
    response = await pending.value
    assert response.status == 201
    ticket = await response.json()
    await expect(page.locator('.ticket-detail')).to_contain_text(ticket['ticketNo'])
    return ticket


async def advance_before_read(page, seconds):
    # The production bundle captures this wrapper at startup; no production test hook is added.
    await page.evaluate('(seconds) => {window.authClockOffset=seconds*1000}', seconds)


async def main():
    trusted, _ = trusted_http()
    assert http(trusted, 'GET', '/api/health')[0] == 200
    async with async_playwright() as playwright:
        browser = await playwright.chromium.launch(args=[
            '--ignore-certificate-errors-spki-list=' + TLS['leafSpkiSha256'],
        ])
        browser_version = browser.version

        async def scenario(name, work):
            manage('/control', resetCounters='', failLogout=False, failRefresh=False,
                   refreshDelayMs=0, loginDelayMs=0, logoutDelayMs=0, clockOffsetSeconds=0)
            context = await browser.new_context()
            await context.add_init_script('''window.authClockOffset=0;
                const originalNow=Date.now.bind(Date);Date.now=()=>originalNow()+window.authClockOffset;
                window.authNotifications=[];
                const BC=window.BroadcastChannel;
                if(BC)window.BroadcastChannel=class extends BC {
                  postMessage(value){window.authNotifications.push(value);return super.postMessage(value)}
                };''')
            page = await context.new_page()
            errors = []
            page.on('pageerror', lambda error: errors.append(redact(error)))
            try:
                await work(context, page)
                assert not errors, errors
                RESULTS.append({'name': name, 'status': 'passed'})
                print('PASS', name, flush=True)
            except Exception as error:
                detail = redact(error)[:700]
                RESULTS.append({'name': name, 'status': 'failed', 'error': detail})
                try:
                    await page.screenshot(path=str(ARTIFACTS / ('browser-failure-' + str(len(RESULTS)) + '.png')))
                except Exception:
                    pass
                print('FAIL', name, type(error).__name__, detail[:300], flush=True)
            finally:
                await context.close()

        async def secure_cookie(context, page):
            response = await login(page)
            cookie = next(c for c in await context.cookies() if c['name'] == '__Host-zhishu_refresh')
            assert cookie['secure'] and cookie['httpOnly'] and cookie['sameSite'] == 'Lax'
            assert cookie['path'] == '/' and cookie['domain'] == 'localhost'
            checks = await page.evaluate('''() => ({secure:isSecureContext,readable:document.cookie,
                local:Object.fromEntries(Object.entries(localStorage)),session:Object.fromEntries(Object.entries(sessionStorage)),
                notifications:window.authNotifications})''')
            assert checks['secure'] and '__Host-zhishu_refresh' not in checks['readable']
            assert 'zhishu.accessToken' not in checks['local'] and not checks['session']
            assert all(item == {'type': 'session-changed'} for item in checks['notifications'])
            assert response['headers'].get('cache-control') == 'no-store'
            assert response['expiresInSeconds'] == FIXTURE['jwtExpirationMinutes'] * 60
            manage('/control', resetCounters='')
            await page.reload()
            await ready(page)
            assert count('/api/auth/refresh') == 1 and count('/api/users/me', 'GET') >= 1
            await page.screenshot(path=str(ARTIFACTS / 'https-restored.png'))

        await scenario('HTTPS proxy login sets host-only secure HttpOnly cookie and restores built frontend', secure_cookie)

        async def csrf_boundaries(context, page):
            await login(page)
            manage('/control', resetCounters='')
            result = await page.evaluate('''async()=>{
              const missing=await fetch('/api/auth/refresh',{method:'POST'});
              const wrong=await fetch('/api/auth/refresh',{method:'POST',headers:{'X-XSRF-TOKEN':'wrong'}});
              return [missing.status,(await missing.json()).code,wrong.status,(await wrong.json()).code];
            }''')
            assert result == [403, 'CSRF_INVALID', 403, 'CSRF_INVALID']
            opener, _ = trusted_http()
            status, csrf, _ = http(opener, 'GET', '/api/auth/csrf')
            assert status == 200
            status, body, _ = http(opener, 'POST', '/api/auth/refresh',
                {'Origin': 'https://untrusted.example', csrf['headerName']: csrf['token']})
            assert status == 403 and body['code'] == 'CSRF_INVALID'
            await ready(page)

        await scenario('real HTTPS CSRF missing/wrong headers and forbidden Origin are rejected', csrf_boundaries)

        async def legacy_cutover(context, page):
            old = manage('/legacy-access', account=user()['username'])
            token = old['accessToken']
            claims = json.loads(base64.urlsafe_b64decode(token.split('.')[1] + '==='))
            assert 'sid' not in claims
            assert old['expirationMinutes'] == FIXTURE['jwtExpirationMinutes']
            assert claims['exp'] - claims['iat'] == old['expirationMinutes'] * 60
            observed_cutover = datetime.now(timezone.utc)
            EVIDENCE['legacyJwt'] = {
                'configurationSource': 'running isolated fixture JwtService.expirationMinutes',
                'expirationMinutes': old['expirationMinutes'],
                'sampleIssuedAtUtc': datetime.fromtimestamp(claims['iat'], timezone.utc).isoformat(),
                'sampleExpiresAtUtc': datetime.fromtimestamp(claims['exp'], timezone.utc).isoformat(),
                'cutoverObservedAtUtc': observed_cutover.isoformat(),
                'latestExpiryIfIssuerStopsAtCutoverUtc': (observed_cutover + timedelta(minutes=old['expirationMinutes'])).isoformat(),
                'deploymentScope': 'isolated test only; no production configuration read',
            }
            opener, _ = trusted_http()
            status, body, _ = http(opener, 'GET', '/api/users/me', {'Authorization': 'Bearer ' + token})
            assert status == 401 and body['code'] == 'ACCESS_TOKEN_INVALID'
            status, csrf, _ = http(opener, 'GET', '/api/auth/csrf')
            status, body, _ = http(opener, 'POST', '/api/auth/refresh', {
                'Origin': BASE, csrf['headerName']: csrf['token'], 'Authorization': 'Bearer ' + token})
            assert status == 401 and body['code'] == 'REFRESH_INVALID'
            # Browser migration discards the old stored JWT; no refresh Cookie means password login.
            await page.add_init_script('sessionStorage.setItem("zhishu.accessToken",' + json.dumps(token) + ')')
            await page.goto(BASE + '/tickets')
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert await page.evaluate('sessionStorage.getItem("zhishu.accessToken")') is None
            del token, old

        await scenario('old JWT has actual configured lifetime but cannot authenticate or mint refresh credentials', legacy_cutover)

        async def concurrent_refresh(context, page):
            await login(page)
            ticket = await create_ticket(page, 'same-tab-refresh')
            manage('/control', resetCounters='', refreshDelayMs=300)
            async def reset_clock(route):
                await page.evaluate('window.authClockOffset=0')
                await route.continue_()
            await page.route('**/api/auth/refresh', reset_clock)
            await advance_before_read(page, FIXTURE['jwtExpirationMinutes'] * 60 - 30)
            await page.get_by_role('button', name='刷新状态和消息').click()
            await expect(page.locator('.ticket-detail')).to_contain_text(ticket['ticketNo'])
            await expect(page.get_by_role('button', name='刷新状态和消息')).to_be_enabled()
            assert count('/api/auth/refresh') == 1
            assert count('/api/tickets/' + str(ticket['id']), 'GET') == 1
            assert count('/api/tickets/' + str(ticket['id']) + '/messages', 'GET') == 1

        await scenario('built bundle concurrent detail reads share one real refresh', concurrent_refresh)

        async def tabs(context, page):
            await login(page)
            ticket = await create_ticket(page, 'two-tabs-refresh')
            second = await context.new_page()
            await second.goto(BASE + '/tickets/' + str(ticket['id']))
            await ready(second)
            await expect(second.get_by_role('button', name='刷新状态和消息')).to_be_enabled()
            async def reset_clock(route):
                await route.request.frame.page.evaluate('window.authClockOffset=0')
                await route.continue_()
            await context.route('**/api/auth/refresh', reset_clock)
            manage('/control', resetCounters='', refreshDelayMs=250)
            for tab in [page, second]:
                await advance_before_read(tab, FIXTURE['jwtExpirationMinutes'] * 60 - 30)
            await asyncio.gather(*(tab.get_by_role('button', name='刷新状态和消息').click() for tab in [page, second]))
            for tab in [page, second]:
                await expect(tab.get_by_role('button', name='刷新状态和消息')).to_be_enabled()
            assert count('/api/auth/refresh') == 2
            await page.get_by_role('button', name='退出', exact=True).click()
            await expect(second.get_by_label('用户名')).to_be_visible()
            await second.reload()
            await expect(second.get_by_label('用户名')).to_be_visible()

        await scenario('HTTPS two-tab refreshes serialize and confirmed logout reaches both tabs', tabs)

        async def account_switch(context, page):
            await login(page)
            second = await context.new_page()
            await second.goto(BASE + '/tickets')
            await ready(second)
            await page.get_by_role('button', name='退出', exact=True).click()
            await expect(second.get_by_label('用户名')).to_be_visible()
            await login(second, user(index=1))
            await ready(page, user(index=1)['username'])
            await page.get_by_role('navigation').get_by_role('link', name='我的工单', exact=True).click()
            await expect(page.locator('.account')).to_contain_text(user(index=1)['username'])

        await scenario('HTTPS account switch restores only the new identity across tabs', account_switch)

        async def offline_logout(context, page):
            await login(page)
            manage('/control', resetCounters='')
            async def disconnect(route):
                await route.abort('internetdisconnected')
            await page.route('**/api/auth/logout', disconnect)
            await page.get_by_role('button', name='退出', exact=True).click()
            await expect(page.get_by_role('heading', name='退出尚未确认')).to_be_visible()
            await page.unroute('**/api/auth/logout', disconnect)
            await page.reload()
            await expect(page.get_by_role('heading', name='退出尚未确认')).to_be_visible()
            assert count('/api/auth/refresh') == 0
            await page.screenshot(path=str(ARTIFACTS / 'https-logout-pending.png'))
            await page.get_by_role('button', name='重试退出').click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert not any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())

        await scenario('HTTPS network-lost logout blocks reload until explicit successful retry', offline_logout)

        async def create_receipt(context, page):
            await login(page)
            await page.get_by_role('navigation').get_by_role('link', name='我的工单', exact=True).click()
            await page.get_by_role('button', name='新建工单').click()
            await page.get_by_label('产品', exact=True).fill('HTTPS 回执验收')
            await page.get_by_label('分类', exact=True).select_option('USAGE_QUESTION')
            await page.get_by_label('标题', exact=True).fill('丢失建单回执只写一次')
            await page.get_by_label('问题描述').fill('保留待核对，不能自动重复写入')
            manage('/control', resetCounters='')
            committed = []
            forwarding_errors = []
            async def lose(route):
                if route.request.method != 'POST':
                    await route.continue_()
                    return
                try:
                    response = await route.fetch()
                except Exception as error:
                    forwarding_errors.append(type(error).__name__)
                    await route.abort('connectionfailed')
                    return
                assert response.status == 201
                committed.append((await response.json())['id'])
                await route.abort('connectionreset')
            await page.route(BASE + '/api/tickets', lose)
            await page.get_by_role('button', name='确认提交').click()
            await expect(page.get_by_role('heading', name='提交结果待核对')).to_be_visible()
            assert not forwarding_errors, 'trusted HTTPS forwarding failed'
            assert len(committed) == 1 and count('/api/tickets') == 1
            await expect(page.get_by_label('问题描述')).to_have_value('保留待核对，不能自动重复写入')

        await scenario('real HTTPS ticket create commit plus lost receipt never replays the POST', create_receipt)

        async def formal_reply(context, page):
            await login(page)
            ticket = await create_ticket(page, 'formal-reply')
            admin_context = await browser.new_context()
            agent_context = await browser.new_context()
            try:
                admin = await admin_context.new_page()
                agent = await agent_context.new_page()
                await login(admin, user('ADMIN'))
                await admin.goto(BASE + '/admin/' + str(ticket['id']))
                await admin.get_by_role('button', name='指派', exact=True).click()
                await admin.get_by_role('radio', name=re.compile(re.escape(user('AGENT')['username']))).check()
                await admin.get_by_role('button', name='确认指派', exact=True).click()
                await expect(admin.locator('.ticket-detail .status')).to_have_text('待处理')
                await login(agent, user('AGENT'))
                await agent.goto(BASE + '/agent/' + str(ticket['id']))
                await agent.get_by_role('button', name='开始处理', exact=True).click()
                await expect(agent.get_by_label('手写回复')).to_be_visible()
                reply = '正式回复回执丢失时只发送一次，由后续消息核对结果。'
                await agent.get_by_label('手写回复').fill(reply)
                manage('/control', resetCounters='')
                committed = []
                attempts = []
                forwarding_errors = []
                async def lose(route):
                    if route.request.method != 'POST':
                        await route.continue_()
                        return
                    attempts.append(route.request.method)
                    if len(attempts) == 1:
                        # Explicitly inject an authentication-stage expiry response to exercise
                        # the built client's no-write-replay branch before a user-confirmed retry.
                        await route.fulfill(status=401, content_type='application/problem+json', body=json.dumps({
                            'code': 'ACCESS_TOKEN_EXPIRED', 'detail': '验收过期拒绝，正文尚未发送'}))
                        return
                    try:
                        response = await route.fetch()
                    except Exception as error:
                        forwarding_errors.append(type(error).__name__)
                        await route.abort('connectionfailed')
                        return
                    assert response.status == 201
                    committed.append((await response.json())['id'])
                    await route.abort('connectionreset')
                await agent.route(BASE + '/api/tickets/' + str(ticket['id']) + '/messages', lose)
                await agent.get_by_role('button', name='发送回复', exact=True).click()
                await expect(agent.get_by_label('用户名')).to_be_visible()
                assert len(attempts) == 1 and count('/api/auth/refresh') == 0
                # The rejected JWT is unusable: explicit password login is now required.
                # Re-entering the reply is a deliberate new user action, never an automatic replay.
                await login(agent, user('AGENT'))
                await agent.goto(BASE + '/agent/' + str(ticket['id']))
                await agent.get_by_label('手写回复').fill(reply)
                await agent.get_by_role('button', name='发送回复', exact=True).click()
                await expect(agent.locator('.ticket-messages .answer')).to_have_text(reply)
                assert not forwarding_errors, 'trusted HTTPS forwarding failed'
                assert len(attempts) == 2 and len(committed) == 1
                assert count('/api/tickets/' + str(ticket['id']) + '/messages') == 1
                await expect(agent.locator('.ticket-detail .status')).to_have_text('待客户确认')
                await agent.screenshot(path=str(ARTIFACTS / 'https-formal-reply.png'))
            finally:
                await admin_context.close()
                await agent_context.close()

        await scenario('real HTTPS formal reply commit plus lost receipt is reconciled without a second POST', formal_reply)

        if OPTIONS.review:
            async def lost_cookie_logout(context, page):
                await login(page)
                original = [c for c in await context.cookies() if c['name'] == '__Host-zhishu_refresh']
                successor = {}
                async def lose(route):
                    response = await route.fetch()
                    assert response.status == 200
                    successor['jwt'] = (await response.json())['accessToken']
                    await context.add_cookies(original)
                    await route.abort('connectionreset')
                await page.route('**/api/auth/refresh', lose)
                await page.reload()  # Memory JWT gone; refresh commits but browser retains ancestor Cookie.
                await expect(page.get_by_role('button', name='退出当前会话', exact=True)).to_be_visible()
                await page.unroute('**/api/auth/refresh', lose)
                before = manage('/state')
                await page.get_by_role('button', name='退出当前会话', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                after = manage('/state')
                uid = user()['id']
                active = lambda state: next((s['unrevoked'] for s in state['sessions'] if s['user_id'] == uid), 0)
                assert active(after) == active(before) - 1
                result = await page.evaluate('''async token => {
                    const r=await fetch('/api/users/me',{headers:{Authorization:'Bearer '+token}});
                    return {status:r.status,code:(await r.json()).code};
                }''', successor['jwt'])
                assert result == {'status': 401, 'code': 'SESSION_REVOKED'}
                assert not any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())
                await page.reload()
                await expect(page.get_by_label('用户名')).to_be_visible()
            await scenario('lost successor Cookie logout revokes database chain and rejects successor JWT', lost_cookie_logout)

            async def queued_unknown(context, page):
                await login(page)
                await page.evaluate('''() => {
                    window.releaseAuthLock=null;
                    window.authLockHeld=new Promise(resolve => {
                      navigator.locks.request('zhishu.auth.session.v1', async()=>{
                        resolve(); await new Promise(done=>window.releaseAuthLock=done);
                      });
                    }); return window.authLockHeld;
                }''')
                await context.add_init_script('''
                    Object.defineProperty(window,'BroadcastChannel',{value:undefined});
                    window.addEventListener('storage',e=>e.stopImmediatePropagation(),true);
                ''')
                waiting = await context.new_page()
                manage('/control', resetCounters='')
                await waiting.goto(BASE + '/login')
                await expect(waiting.get_by_text('正在验证登录状态…', exact=True)).to_be_visible()
                await page.evaluate('''() => {
                  localStorage.setItem('zhishu.auth.state.v1',JSON.stringify({revision:'browser-unnotified',status:'uncertain'}));
                  window.releaseAuthLock();
                }''')
                await expect(waiting.get_by_role('button', name='重新验证登录状态', exact=True)).to_be_visible()
                assert count('/api/auth/refresh') == 0, 'queued recovery must not send a refresh'
                # Close the peer so a later successful explicit recovery cannot trigger its own
                # legitimate active-session synchronization and add a second refresh to this count.
                await page.close()
                await waiting.get_by_role('button', name='重新验证登录状态', exact=True).click()
                await ready(waiting)
                assert count('/api/auth/refresh') == 1, 'explicit recovery must send exactly one refresh'
            await scenario('queued tab rereads unknown result before any refresh without notifications', queued_unknown)

            async def leftover_login(context, page):
                await login(page)
                await page.evaluate('''() => localStorage.setItem('zhishu.auth.state.v1',
                    JSON.stringify({revision:'closed-login-page',status:'login'}))''')
                manage('/control', resetCounters='')
                await page.reload()
                await expect(page.get_by_role('button', name='退出当前会话', exact=True)).to_be_visible()
                assert count('/api/auth/refresh') == 0
                before = manage('/state')
                await page.get_by_role('button', name='退出当前会话', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                after = manage('/state')
                uid = user()['id']
                active = lambda state: next((s['unrevoked'] for s in state['sessions'] if s['user_id'] == uid), 0)
                assert active(after) == active(before) - 1
                assert count('/api/auth/refresh') == 0
            await scenario('abandoned login marker pauses recovery and explicit logout revokes its chain', leftover_login)

        if OPTIONS.round2:
            async def unknown_cookie_recovery(context, page):
                await page.goto(BASE + '/login')
                await expect(page.get_by_label('用户名')).to_be_visible()
                await context.add_cookies([{'name': '__Host-zhishu_refresh',
                    'value': base64.urlsafe_b64encode(os.urandom(48)).decode().rstrip('='),
                    'url': BASE, 'secure': True, 'httpOnly': True, 'sameSite': 'Lax'}])
                await page.evaluate('''() => {
                    localStorage.setItem('zhishu.auth.logout-intent.v1','post-backup-cookie');
                    localStorage.setItem('zhishu.auth.state.v1',JSON.stringify({revision:'post-backup-cookie',status:'logout'}));
                }''')
                await page.reload()
                async with page.expect_response('**/api/auth/logout') as denied:
                    await page.get_by_role('button', name='重试退出', exact=True).click()
                assert (await denied.value).status == 409
                assert (await (await denied.value).json())['code'] == 'AUTH_LOGOUT_UNCONFIRMED'
                assert any(c['name'] == '__Host-zhishu_refresh' for c in await context.cookies())
                before = manage('/state')['sessions']
                async with page.expect_response('**/api/auth/forget-local') as cleared:
                    await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                assert await (await cleared.value).json() == {'localCredentialsCleared': True, 'serverRevocationConfirmed': False}
                await expect(page.get_by_label('用户名')).to_be_visible()
                await expect(page.get_by_role('alert')).to_contain_text('服务端撤销仍未确认')
                assert not any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())
                assert manage('/state')['sessions'] == before
                manage('/control', resetCounters='')
                await page.reload()
                await expect(page.get_by_role('alert')).to_contain_text('服务端撤销仍未确认')
                assert count('/api/auth/refresh') == 0
                await login(page, user(index=1))
                await page.reload()
                await ready(page, user(index=1)['username'])
            await scenario('unknown post-backup Cookie permits explicit local disposal and new password login without false revocation', unknown_cookie_recovery)

            async def expired_first_write(context, page):
                manage('/control', nextAccessLifetimeSeconds=20)
                async with page.expect_response('**/api/auth/login') as pending:
                    await login(page)
                access = (await (await pending.value).json())['accessToken']
                claims = json.loads(base64.urlsafe_b64decode(access.split('.')[1] + '==='))
                manage('/control', resetCounters='')  # Exclude initial anonymous page restoration.
                async def keep_exp(route):
                    response = await route.fetch()
                    assert response.status == 200
                    body = await response.json()
                    body['accessToken'] = access
                    await route.fulfill(response=response, json=body)
                await page.route('**/api/auth/refresh', keep_exp)
                await page.get_by_role('navigation').get_by_role('link', name='我的工单', exact=True).click()
                await page.get_by_role('button', name='新建工单', exact=True).click()
                await page.get_by_label('产品', exact=True).fill('过期首次写入验收')
                await page.get_by_label('分类', exact=True).select_option('USAGE_QUESTION')
                await page.get_by_label('标题', exact=True).fill('过期后不得发送旧JWT写入')
                await page.get_by_label('问题描述').fill('此表单不应被自动重放。')
                assert count('/api/auth/refresh') == 1, f'non-extending preflight rotations={count("/api/auth/refresh")}'
                await page.unroute('**/api/auth/refresh', keep_exp)
                # Real signed short token expires; only the non-extending response is test-injected.
                remaining = claims['exp'] - datetime.now(timezone.utc).timestamp() + .2
                if remaining > 0:
                    await asyncio.sleep(remaining)
                actual = await page.evaluate('''async token => {
                    const r=await fetch('/api/users/me',{headers:{Authorization:'Bearer '+token}});
                    return {status:r.status,code:(await r.json()).code};
                }''', access)
                assert actual == {'status': 401, 'code': 'ACCESS_TOKEN_EXPIRED'}, f'real expired JWT rejection={actual}'
                async def expired_session(route):
                    intercepted.append(True)
                    await route.fulfill(status=401, content_type='application/problem+json',
                        json={'status':401,'code':'REFRESH_INVALID','detail':'Isolated expiry boundary'})
                await page.route('**/api/auth/refresh', expired_session)
                intercepted = []
                manage('/control', resetCounters='')
                await page.get_by_role('button', name='确认提交', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                assert count('/api/tickets') == 0, 'expired first write must not reach backend'
                assert len(intercepted) == 1, f'expired preflight attempts={len(intercepted)}'
                assert count('/api/auth/refresh') == 0  # boundary rejection handled by the browser harness
            await scenario('first submit after real access expiry checks refresh before sending and never replays a write', expired_first_write)

        if OPTIONS.round3:
            async def lost_local_clear(context, page):
                async with page.expect_response('**/api/auth/login') as signed_in:
                    await login(page)
                access = (await (await signed_in.value).json())['accessToken']
                manage('/control', failLogout=True)
                await page.get_by_role('button', name='退出', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', failLogout=False)
                async def lose_body(route):
                    response = await route.fetch()
                    assert response.status == 200
                    await route.fulfill(response=response, body='{')
                await page.route('**/api/auth/forget-local', lose_body)
                await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                assert not any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())
                intent = await page.evaluate("localStorage.getItem('zhishu.auth.logout-intent.v1')")
                assert await page.evaluate("localStorage.getItem('zhishu.auth.local-clear-intent.v1')") == intent
                await page.unroute('**/api/auth/forget-local', lose_body)
                await page.reload()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', resetCounters='')
                await page.get_by_role('button', name='重试退出', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                await expect(page.get_by_role('alert')).to_contain_text('服务端撤销仍未确认')
                assert count('/api/auth/logout') == 0
                assert count('/api/auth/forget-local') == 1
                assert await page.evaluate("localStorage.getItem('zhishu.auth.logout-ack.v1')") != intent
                # The actual old chain is still active: local disposal must not claim revocation.
                status = await page.evaluate('''async token => (await fetch('/api/users/me',
                    {headers:{Authorization:'Bearer '+token}})).status''', access)
                assert status == 200
            await scenario('local clear headers applied but JSON lost never turns anonymous retry into confirmed revocation', lost_local_clear)

            async def recovery_only_login(context, page):
                await login(page)
                manage('/control', failLogout=True)
                await page.get_by_role('button', name='退出', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', failLogout=False)
                await context.add_init_script('''const originalSet=Storage.prototype.setItem;
                    Storage.prototype.setItem=function(key,value){
                      if(!document.cookie.includes('round3_storage_enabled=1'))throw new Error('isolated localStorage denial');
                      return originalSet.call(this,key,value);
                    };''')
                await page.reload()
                await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                await page.get_by_label('用户名').fill(user(index=1)['username'])
                await page.get_by_label('密码', exact=True).fill(user(index=1)['password'])
                manage('/control', resetCounters='')
                await page.get_by_role('button', name='登录', exact=True).click()
                await expect(page.get_by_role('alert')).to_contain_text('尚未发送密码请求')
                assert count('/api/auth/login') == 0 and count('/api/users/me', 'GET') == 0
                assert not any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())
                await page.evaluate("document.cookie='round3_storage_enabled=1; Path=/; Secure; SameSite=Lax'")
                await page.reload()
                await login(page, user(index=1))
            await scenario('recovery-only browser blocks password request before session creation and recovers after storage returns', recovery_only_login)

        if OPTIONS.closeout:
            async def clear_for_closeout(page):
                await login(page)
                manage('/control', failLogout=True)
                await page.get_by_role('button', name='退出', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', failLogout=False)
                await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                await expect(page.get_by_role('alert')).to_contain_text('服务端撤销仍未确认')

            async def no_notification_login_queue(context, page):
                await context.add_init_script('''Object.defineProperty(window,'BroadcastChannel',{value:undefined});
                    window.addEventListener('storage',event=>event.stopImmediatePropagation(),true);''')
                await clear_for_closeout(page)
                other = await context.new_page()
                await other.goto(BASE + '/login')
                await expect(other.get_by_label('用户名')).to_be_visible()
                await page.get_by_label('用户名').fill(user()['username'])
                await page.get_by_label('密码', exact=True).fill(user()['password'])
                await other.get_by_label('用户名').fill(user()['username'])
                await other.get_by_label('密码', exact=True).fill('isolated-invalid-password')
                entered, release = asyncio.Event(), asyncio.Event()
                async def hold(route):
                    entered.set()
                    await release.wait()
                    await route.continue_()
                await page.route('**/api/auth/login', hold)
                manage('/control', resetCounters='')
                before_sessions = manage('/state')['sessions']
                await page.get_by_role('button', name='登录', exact=True).click()
                await entered.wait()
                async with page.expect_response('**/api/auth/login') as first_response:
                    await other.get_by_role('button', name='登录', exact=True).click()
                    await expect(other.get_by_role('button', name='正在登录…', exact=True)).to_be_disabled()
                    release.set()
                response = await first_response.value
                assert response.status == 200
                access = (await response.json())['accessToken']
                await ready(page)
                await expect(other.get_by_role('button', name='登录', exact=True)).to_be_enabled()
                assert count('/api/auth/login') == 1
                shared = await page.evaluate("JSON.parse(localStorage.getItem('zhishu.auth.state.v1'))")
                clear_revision = await page.evaluate("localStorage.getItem('zhishu.auth.local-clear.v1')")
                assert shared['status'] == 'active' and shared['revision'] != clear_revision
                after_sessions = manage('/state')['sessions']
                assert sum(s['total'] for s in after_sessions) == sum(s['total'] for s in before_sessions) + 1
                status = await page.evaluate('''async token => (await fetch('/api/users/me',
                    {headers:{Authorization:'Bearer '+token}})).status''', access)
                assert status == 200
                async with page.expect_response(lambda r: '/api/tickets?' in r.url) as tickets:
                    await page.get_by_role('navigation').get_by_role('link', name='我的工单', exact=True).click()
                assert (await tickets.value).status == 200
                assert (await page.evaluate("JSON.parse(localStorage.getItem('zhishu.auth.state.v1'))"))['status'] == 'active'
            await scenario('unnotified queued password attempt after local clear is cancelled without overwriting the first login', no_notification_login_queue)

            cookie_write_guard = '''
                const cookieDescriptor=Object.getOwnPropertyDescriptor(Document.prototype,'cookie');
                Object.defineProperty(document,'cookie',{
                  get(){return cookieDescriptor.get.call(document)},
                  set(value){if(window.closeoutBlockRecovery && value.includes('zhishu_auth_'))return;
                    return cookieDescriptor.set.call(document,value)}
                });
                const set=Storage.prototype.setItem;
                Storage.prototype.setItem=function(key,value){
                  if(window.closeoutBlockPrimary)throw new Error('isolated primary write denial');
                  return set.call(this,key,value)
                };
            '''

            async def primary_only_clear(context, page):
                await context.add_init_script(cookie_write_guard)
                await login(page)
                manage('/control', failLogout=True)
                await page.get_by_role('button', name='退出', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', failLogout=False, resetCounters='')
                await page.evaluate('window.closeoutBlockRecovery=true')
                await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                await expect(page.get_by_label('用户名')).to_be_visible()
                assert count('/api/auth/forget-local') == 1
                assert await page.evaluate("localStorage.getItem('zhishu.auth.logout-ack.v1')") is None
                await page.reload()
                await expect(page.get_by_label('用户名')).to_be_visible()
                await expect(page.get_by_role('alert')).to_contain_text('服务端撤销仍未确认')
                assert count('/api/auth/refresh') == 0
                await page.evaluate('window.closeoutBlockRecovery=true')
                await login(page, user(index=1))
                await ready(page, user(index=1)['username'])
                await page.reload()
                await ready(page, user(index=1)['username'])
            await scenario('primary completion survives rejected recovery Cookie writes, reload and password login', primary_only_clear)

            async def both_stores_deny(context, page):
                await context.add_init_script(cookie_write_guard)
                await login(page)
                manage('/control', failLogout=True)
                await page.get_by_role('button', name='退出', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                manage('/control', failLogout=False, resetCounters='')
                intent = await page.evaluate("localStorage.getItem('zhishu.auth.logout-intent.v1')")
                await page.evaluate('window.closeoutBlockRecovery=true;window.closeoutBlockPrimary=true')
                await page.get_by_role('button', name='清除本机凭证并重新登录', exact=True).click()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                assert count('/api/auth/forget-local') == 0
                assert any(c['name'] == '__Host-zhishu_refresh' and c['value'] for c in await context.cookies())
                await page.reload()
                await expect(page.get_by_role('button', name='重试退出', exact=True)).to_be_visible()
                assert await page.evaluate("localStorage.getItem('zhishu.auth.logout-ack.v1')") != intent
                assert count('/api/auth/refresh') == 0
            await scenario('both persistence channels rejecting local-clear intent prevents its request and retains reload guard', both_stores_deny)

        await browser.close()

    report = {'browser': 'Chromium ' + browser_version, 'origin': BASE,
        'tlsMode': 'exact generated leaf SPKI exception; separate generated-CA validation passed',
        'passed': sum(r['status'] == 'passed' for r in RESULTS),
        'failed': sum(r['status'] == 'failed' for r in RESULTS), 'skipped': 0, 'scenarios': RESULTS,
        'evidence': EVIDENCE}
    (ARTIFACTS / 'browser-results.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({k: v for k, v in report.items() if k not in ('scenarios', 'evidence')}, ensure_ascii=False), flush=True)
    if report['failed']:
        raise SystemExit(1)


if __name__ == '__main__':
    asyncio.run(main())
