"""Chromium acceptance against the disposable real backend, never the developer database.

Run step4_browser_server.ps1 and Vite on 5187 first. Only aggregate evidence is printed;
access/refresh credentials are never written into this report.
"""
import asyncio
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

from playwright.async_api import async_playwright, expect

ROOT = Path(__file__).resolve().parents[2]
ARTIFACTS = ROOT / 'target' / 'step4-browser'
FIXTURE = json.loads((ARTIFACTS / 'fixture.json').read_text(encoding='utf-8'))
BASE = FIXTURE['origin']
RESULTS = []


def control(**values):
    query = urllib.parse.urlencode({key: str(value).lower() if isinstance(value, bool) else value for key, value in values.items()})
    req = urllib.request.Request(FIXTURE['control'] + '/control?' + query, data=b'',
                                 headers={'X-Acceptance-Key': FIXTURE['controlKey']})
    with urllib.request.urlopen(req) as response:
        return json.load(response)


def state():
    req = urllib.request.Request(FIXTURE['control'] + '/state', headers={'X-Acceptance-Key': FIXTURE['controlKey']})
    with urllib.request.urlopen(req) as response:
        return json.load(response)


def count(path, method='POST'):
    return state()['requests'].get(method + ' ' + path, 0)


async def ready(page, name='browser_customer_a'):
    await expect(page.locator('.account')).to_contain_text(name)


async def login(page, index=0):
    await page.goto(BASE + '/login')
    await expect(page.get_by_label('用户名')).to_be_visible()
    user = FIXTURE['users'][index]
    await page.get_by_label('用户名').fill(user['username'])
    await page.get_by_label('密码', exact=True).fill(user['password'])
    await page.get_by_role('button', name='登录', exact=True).click()
    await ready(page, user['username'])


async def call(page, path='/tickets?page=1&size=20', method='GET'):
    return await page.evaluate('''async ({path, method}) => {
      const a = await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name);
      try { const r = await a.authenticatedRequest(path, {method}); return {status:r.status}; }
      catch(e) { return {status:e.status, code:e.code, name:e.name}; }
    }''', {'path': path, 'method': method})


async def near_expiry(page):
    await page.evaluate("async () => { const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name); a.session.value.expiresAt=Date.now()+30000; }")


async def main():
    async with async_playwright() as p:
        browser = await p.chromium.launch()
        browser_version = browser.version
        async def scenario(name, work, init=None):
            control(resetCounters='', failLogout=False, failRefresh=False, refreshDelayMs=0,
                    loginDelayMs=0, logoutDelayMs=0, clockOffsetSeconds=0)
            context = await browser.new_context()
            if init:
                await context.add_init_script(init)
            await context.add_init_script('''window.authNotifications=[];
              const BC=window.BroadcastChannel;
              if(BC) window.BroadcastChannel=class extends BC {
                postMessage(value) { window.authNotifications.push(value); return super.postMessage(value); }
              };''')
            page = await context.new_page()
            errors=[]
            page.on('pageerror', lambda error: errors.append(str(error)))
            try:
                await work(context, page)
                assert not errors, errors
                RESULTS.append({'name': name, 'status': 'passed'})
                print('PASS', name, flush=True)
            except Exception as error:
                RESULTS.append({'name': name, 'status': 'failed', 'error': type(error).__name__ + ': ' + str(error)[:600]})
                try:
                    await page.screenshot(path=str(ARTIFACTS / ('failure-' + str(len(RESULTS)) + '.png')))
                except Exception:
                    pass
                print('FAIL', name, type(error).__name__, str(error)[:300], flush=True)
            finally:
                await context.close()

        async def normal(context, page):
            await login(page)
            checks = await page.evaluate('''async () => {
              const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name);
              return {local:Object.fromEntries(Object.entries(localStorage)), session:Object.fromEntries(Object.entries(sessionStorage)),
                readable:document.cookie, notifications:window.authNotifications, sid:!!a.session.value.sid};
            }''')
            assert checks['sid']
            assert 'zhishu.accessToken' not in checks['local'] and not checks['session']
            assert 'zhishu_refresh_dev' not in checks['readable']
            assert all(message == {'type':'session-changed'} for message in checks['notifications'])
            assert all('.' not in value or key == 'zhishu.auth.state.v1' for key,value in checks['local'].items())
            cookie = next(cookie for cookie in await context.cookies() if cookie['name']=='zhishu_refresh_dev')
            assert cookie['httpOnly'] and cookie['sameSite']=='Lax' and cookie['path']=='/'
            control(resetCounters='')
            await page.reload()
            await ready(page)
            assert count('/api/auth/refresh') == 1
            assert count('/api/users/me', 'GET') >= 1
            await page.screenshot(path=str(ARTIFACTS / 'restored-session.png'))
            await page.get_by_role('button', name='退出', exact=True).click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert not any(c['name']=='zhishu_refresh_dev' and c['value'] for c in await context.cookies())

        await scenario('login, memory-only credentials, real cookie, reload restore and logout', normal)

        async def singleflight(context, page):
            await login(page)
            await page.get_by_role('link', name='我的工单', exact=True).click()
            await page.get_by_role('button', name='新建工单').click()
            await page.get_by_label('标题', exact=True).fill('续期不能清空的草稿')
            control(resetCounters='', refreshDelayMs=250)
            await near_expiry(page)
            result=await page.evaluate('''async () => {
              const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name), old=a.session.value;
              const rs=await Promise.all(Array.from({length:5},()=>a.authenticatedRequest('/tickets?page=1&size=20')));
              return {same:old===a.session.value, statuses:rs.map(r=>r.status), aborted:old.controller.signal.aborted};
            }''')
            assert result=={'same':True, 'statuses':[200]*5, 'aborted':False}
            assert count('/api/auth/refresh')==1
            await expect(page.get_by_label('标题',exact=True)).to_have_value('续期不能清空的草稿')

        await scenario('five concurrent proactive requests share refresh and preserve the draft', singleflight)

        async def multitabs(context, page):
            await login(page)
            other=await context.new_page()
            await other.goto(BASE+'/tickets')
            await ready(other)
            control(resetCounters='',refreshDelayMs=250)
            await near_expiry(page)
            await near_expiry(other)
            result=await asyncio.gather(call(page),call(other))
            assert all(r['status']==200 for r in result)
            assert count('/api/auth/refresh')==2
            assert await page.evaluate("navigator.locks !== undefined")
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            await expect(other.get_by_label('用户名')).to_be_visible()
            await other.reload()
            await expect(other.get_by_label('用户名')).to_be_visible()

        await scenario('two real tabs serialize cookie rotations and both observe logout',multitabs)

        async def expired_read(context,page):
            control(nextAccessLifetimeSeconds=2)
            await login(page)
            await asyncio.sleep(2.2)
            # Preserve the truly expired signed JWT; bypass proactive local prediction to exercise 401 recovery.
            await page.evaluate("async()=>{const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name);a.session.value.expiresAt=Date.now()+28800000}")
            control(resetCounters='')
            assert (await call(page))['status']==200
            assert count('/api/auth/refresh')==1
            assert count('/api/tickets','GET')==2

        await scenario('genuinely expired signed JWT: GET retries once after server expiry code',expired_read)

        async def expired_write(context,page):
            control(nextAccessLifetimeSeconds=2)
            await login(page)
            await asyncio.sleep(2.2)
            await page.evaluate("async()=>{const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name);a.session.value.expiresAt=Date.now()+28800000}")
            control(resetCounters='')
            result=await call(page,'/tickets','POST')
            assert result['status']==401 and result['code']=='ACCESS_TOKEN_EXPIRED'
            assert count('/api/auth/refresh')==0 and count('/api/tickets','POST')==1

        await scenario('genuinely expired signed JWT: write is sent only once',expired_write)

        async def error_classification(context,page):
            await login(page)
            control(resetCounters='')
            for status, code in [(403,'CSRF_INVALID'),(503,'AUTH_TEMPORARY_FAILURE')]:
                async def reject(route,request,status=status,code=code):
                    await route.fulfill(status=status,content_type='application/problem+json',body=json.dumps({'detail':'injected boundary','code':code}))
                await page.route('**/api/tickets?*',reject)
                assert (await call(page))['status']==status
                await page.unroute('**/api/tickets?*',reject)
            assert count('/api/auth/refresh')==0

        await scenario('injected 403 and 503 never trigger automatic renewal',error_classification)

        async def logout_failure(context,page):
            await login(page)
            control(failLogout=True,resetCounters='')
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            await page.reload()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            second=await context.new_page()
            await second.goto(BASE+'/login')
            await expect(second.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            assert count('/api/auth/refresh')==0
            await page.screenshot(path=str(ARTIFACTS/'logout-unconfirmed.png'))
            control(failLogout=False)
            await page.get_by_role('button',name='重试退出').click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            await expect(second.get_by_label('用户名')).to_be_visible()

        await scenario('failed revocation survives reload/new tab and recovers only after confirmed logout',logout_failure)

        async def logout_network_loss(context,page):
            await login(page)
            control(resetCounters='')
            async def disconnect(route):
                await route.abort('internetdisconnected')
            await page.route('**/api/auth/logout',disconnect)
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            await page.unroute('**/api/auth/logout',disconnect)
            await page.reload()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            assert count('/api/auth/refresh')==0
            await page.get_by_role('button',name='重试退出').click()
            await expect(page.get_by_label('用户名')).to_be_visible()

        await scenario('network failure during logout blocks reload restoration until successful retry',logout_network_loss)

        async def transient_storage_logout(context,page):
            await login(page)
            control(resetCounters='')
            await page.evaluate('''() => {
              window.acceptanceSetItem=Storage.prototype.setItem;
              Storage.prototype.setItem=function() {
                throw new DOMException('acceptance storage unavailable','QuotaExceededError');
              };
            }''')
            async def disconnect(route):
                await route.abort('internetdisconnected')
            await page.route('**/api/auth/logout',disconnect)
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            assert await page.evaluate("JSON.parse(localStorage.getItem('zhishu.auth.state.v1')).status")=='active'
            # Restore storage first: a new page must still honor the independent durable intent,
            # not the stale active record whose writes failed during the logout attempt.
            await page.evaluate('''() => {Storage.prototype.setItem=window.acceptanceSetItem}''')
            await page.unroute('**/api/auth/logout',disconnect)
            await page.reload()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            other=await context.new_page()
            await other.goto(BASE+'/login')
            await expect(other.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            assert count('/api/auth/refresh')==0
            await page.get_by_role('button',name='重试退出').click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            await expect(other.get_by_label('用户名')).to_be_visible()
            assert not any(c['name']=='zhishu_refresh_dev' and c['value'] for c in await context.cookies())

        await scenario('transient storage write loss and logout network failure remain blocked after storage recovery',
                       transient_storage_logout)

        async def all_marker_writes_blocked(context,page):
            await login(page)
            await page.evaluate('''() => {
              window.acceptanceSetItem=Storage.prototype.setItem;
              Storage.prototype.setItem=function(){throw new DOMException('blocked','QuotaExceededError')};
              window.acceptanceCookie=Object.getOwnPropertyDescriptor(Document.prototype,'cookie');
              Object.defineProperty(document,'cookie',{configurable:true,
                get(){return window.acceptanceCookie.get.call(document)},set(){}});
            }''')
            async def disconnect(route):
                await route.abort('internetdisconnected')
            await page.route('**/api/auth/logout',disconnect)
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_role('heading',name='退出尚未确认')).to_be_visible()
            await expect(page.get_by_text('浏览器未能保存退出标记。',exact=False)).to_be_visible()
            await expect(page.get_by_text('刷新页面也不会自动登录',exact=False)).to_have_count(0)
            # With every persistence channel denied there is no reload guarantee; keep this tab
            # open, restore the channels and complete explicit server revocation as the UI asks.
            await page.evaluate('''() => {Storage.prototype.setItem=window.acceptanceSetItem;delete document.cookie}''')
            await page.unroute('**/api/auth/logout',disconnect)
            await page.get_by_role('button',name='重试退出').click()
            await expect(page.get_by_label('用户名')).to_be_visible()

        await scenario('total marker write denial is reported without promising reload protection',all_marker_writes_blocked)

        async def delayed_refresh_logout(context,page):
            await login(page)
            control(resetCounters='',refreshDelayMs=600)
            await near_expiry(page)
            async with page.expect_request('**/api/auth/refresh'):
                pending=asyncio.create_task(call(page))
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            result=await pending
            assert result.get('name')=='AbortError'
            assert count('/api/auth/refresh')==1 and count('/api/auth/logout')==1
            await page.reload()
            await expect(page.get_by_label('用户名')).to_be_visible()

        await scenario('late refresh cannot restore an identity after logout intent',delayed_refresh_logout)

        async def switch_accounts(context,page):
            await login(page)
            other=await context.new_page()
            await other.goto(BASE+'/tickets')
            await ready(other)
            control(resetCounters='',refreshDelayMs=600)
            await near_expiry(page)
            async with page.expect_request('**/api/auth/refresh'):
                pending=asyncio.create_task(call(page))
            switched=asyncio.create_task(other.evaluate('''async user=>{const a=await import(performance.getEntriesByType('resource').find(e=>new URL(e.name).pathname==='/src/auth.ts').name);
              await a.login(user.username,user.password,new AbortController().signal)}''',FIXTURE['users'][1]))
            await switched
            await ready(other,'browser_customer_b')
            await ready(page,'browser_customer_b')
            assert (await pending).get('name')=='AbortError'
            assert count('/api/tickets','GET')==0

        await scenario('account switch rejects late old refresh and restores new account in both tabs',switch_accounts)

        async def lost_receipt(context,page):
            await login(page)
            control(resetCounters='')
            await near_expiry(page)
            async def truncate(route):
                response=await route.fetch()
                await route.fulfill(response=response,body='incomplete-json')
            await page.route('**/api/auth/refresh',truncate)
            lost=await call(page)
            assert lost.get('name') in ('SyntaxError','AbortError'), lost
            assert count('/api/auth/refresh')==1 and count('/api/tickets','GET')==0
            await page.unroute('**/api/auth/refresh',truncate)
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            await page.reload()
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            assert count('/api/auth/refresh')==1
            await page.get_by_role('button',name='重新验证登录状态').click()
            await ready(page)
            assert (await call(page))['status']==200

        await scenario('lost refresh JSON is not blindly retried; explicit next attempt uses updated cookie',lost_receipt)

        async def ambiguous_refresh_5xx(context,page,status,restoring):
            await login(page)
            original=[c for c in await context.cookies() if c['name']=='zhishu_refresh_dev']
            control(resetCounters='')
            async def proxy_error(route):
                response=await route.fetch()
                assert response.status==200
                # The real backend committed rotation. Model a proxy replacing its response before
                # the new Cookie reaches the browser; credentials remain only in harness memory.
                await context.add_cookies(original)
                await route.fulfill(status=status,content_type='application/problem+json',body=json.dumps({
                    'detail':'acceptance proxy failure after rotation',
                    'code':'AUTH_TEMPORARY_FAILURE' if status==503 else 'BAD_GATEWAY'}))
            await page.route('**/api/auth/refresh',proxy_error)
            if restoring:
                await page.reload()
            else:
                await near_expiry(page)
                await call(page)
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            assert count('/api/auth/refresh')==1
            assert (await call(page)).get('status')==401
            assert count('/api/tickets','GET')==0
            await page.unroute('**/api/auth/refresh',proxy_error)
            await page.reload()
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            other=await context.new_page()
            await other.goto(BASE+'/login')
            await expect(other.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            assert count('/api/auth/refresh')==1
            # Only an explicit recovery request may retry. The unchanged old Cookie is now USED,
            # so the backend's strict replay policy requires password login instead of recovery.
            await page.get_by_role('button',name='重新验证登录状态').click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            await expect(other.get_by_label('用户名')).to_be_visible()
            assert count('/api/auth/refresh')==2

        for proxy_status in (502,503):
            for restoring in (False,True):
                async def run_ambiguous(context,page,status=proxy_status,startup=restoring):
                    await ambiguous_refresh_5xx(context,page,status,startup)
                path='startup recovery' if restoring else 'active renewal'
                await scenario(f'proxy {proxy_status} after committed {path} pauses ordinary, reload and other-tab retries',
                               run_ambiguous)

        async def fallback(context,page):
            await login(page)
            await expect(page.get_by_text('当前浏览器无法安全协调多个标签页',exact=False)).to_be_visible()
            control(resetCounters='')
            await near_expiry(page)
            assert (await call(page))['status']==200
            assert count('/api/auth/refresh')==0
            await page.reload()
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert count('/api/auth/refresh')==0

        await scenario('no-Web-Locks fallback disables automatic renewal and restoration',fallback,
                       "Object.defineProperty(navigator,'locks',{value:undefined})")

        async def write_receipt(context,page):
            await login(page)
            await page.get_by_role('link',name='我的工单',exact=True).click()
            await page.get_by_role('button',name='新建工单').click()
            await page.get_by_label('产品',exact=True).fill('认证验收产品')
            await page.get_by_label('分类',exact=True).select_option('USAGE_QUESTION')
            await page.get_by_label('标题',exact=True).fill('认证验收丢失回执')
            await page.get_by_label('问题描述').fill('已提交的正文不得自动重发')
            control(resetCounters='')
            async def lose(route):
                response=await route.fetch()
                assert response.status==201
                await route.abort('connectionreset')
            await page.route(BASE+'/api/tickets',lose)
            await page.get_by_role('button',name='确认提交').click()
            await expect(page.get_by_role('heading',name='提交结果待核对')).to_be_visible()
            await expect(page.get_by_label('问题描述')).to_have_value('已提交的正文不得自动重发')
            assert count('/api/tickets','POST')==1
            await page.screenshot(path=str(ARTIFACTS/'write-receipt-uncertain.png'))

        await scenario('real committed ticket with lost receipt retains result-review flow without replay',write_receipt)

        async def return_route(context,page):
            await page.goto(BASE+'/login?next=/tickets/1')
            await expect(page.get_by_label('用户名')).to_be_visible()
            user=FIXTURE['users'][0]
            await page.get_by_label('用户名').fill(user['username'])
            await page.get_by_label('密码',exact=True).fill(user['password'])
            await page.get_by_role('button',name='登录',exact=True).click()
            await ready(page)
            await expect(page).to_have_url(BASE+'/tickets/1')

        await scenario('password login preserves the requested ticket return route',return_route)

        async def no_channel(context,page):
            await login(page)
            other=await context.new_page()
            await other.goto(BASE+'/tickets')
            await ready(other)
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(other.get_by_label('用户名')).to_be_visible()

        await scenario('storage notifications coordinate logout when BroadcastChannel is unavailable',no_channel,
                       "Object.defineProperty(window,'BroadcastChannel',{value:undefined})")

        async def lost_cookie(context,page):
            await login(page)
            original=[c for c in await context.cookies() if c['name']=='zhishu_refresh_dev']
            control(resetCounters='')
            await near_expiry(page)
            async def lose_cookie_response(route):
                response=await route.fetch()
                assert response.status==200
                # Privileged test harness restores the old browser Cookie, modelling no Set-Cookie delivery.
                # Neither generation is exposed to page JavaScript or written to an artifact.
                await context.add_cookies(original)
                await route.abort('connectionreset')
            await page.route('**/api/auth/refresh',lose_cookie_response)
            await call(page)
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            await page.unroute('**/api/auth/refresh',lose_cookie_response)
            await page.reload()
            await expect(page.get_by_role('button',name='重新验证登录状态')).to_be_visible()
            assert count('/api/auth/refresh')==1
            await page.get_by_role('button',name='重新验证登录状态').click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert count('/api/auth/refresh')==2

        await scenario('committed refresh with lost Cookie pauses recovery and rejects reused old credential',lost_cookie)

        async def no_old_business_after_logout(context,page):
            await login(page)
            sent=[]
            page.on('request',lambda request: sent.append((request.method,request.url)))
            async def answer(route):
                await route.fulfill(status=200,content_type='application/json',body=json.dumps({
                    'conversationId':'test-conversation','result':'NO_MATCH','answer':'','sources':[],
                    'message':'验收用无匹配答复'}))
            await page.route('**/api/customer-assistant/conversations/messages',answer)
            await page.get_by_label('您的问题').fill('验收问题')
            await page.get_by_role('button',name='发送',exact=True).click()
            await expect(page.get_by_role('button',name='结束会话',exact=True)).to_be_visible()
            await page.get_by_role('button',name='退出',exact=True).click()
            await expect(page.get_by_label('用户名')).to_be_visible()
            assert not any(method=='DELETE' and '/customer-assistant/conversations/' in url for method,url in sent)

        await scenario('logout unmount never sends conversation cleanup using the discarded access token',no_old_business_after_logout)
        await browser.close()
    report={'browser':'Chromium '+browser_version, 'backend':'isolated PostgreSQL 18.7 pgvector + Spring test profile',
            'passed':sum(x['status']=='passed' for x in RESULTS), 'failed':sum(x['status']=='failed' for x in RESULTS),
            'skipped':0,'scenarios':RESULTS}
    (ARTIFACTS/'browser-results.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({k:v for k,v in report.items() if k!='scenarios'},ensure_ascii=False),flush=True)
    if report['failed']:
        raise SystemExit(1)


if __name__=='__main__':
    asyncio.run(main())
