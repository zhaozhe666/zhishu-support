"""Real week-eight demo role changes and ticket actions. Disable the temporary account on exit."""
import os
import secrets

from playwright.sync_api import expect, sync_playwright
from week8_auth import login_session, logout_confirmed
from week8_final import BASE, DOCS, LIST, INTERNAL, QUESTION, admin_api, nav, sign_in
from week8_reply_suggestion import button, generate, preview
from week8_three_roles import action, agent_option, login, open_ticket, state

ME = BASE + "/api/users/me"


def set_roles(admin, uid, roles):
    res = admin.put(BASE + f"/api/users/{uid}/roles", json={"roles": roles}, timeout=15)
    assert res.status_code == 200 and set(res.json()["roles"]) == set(roles)


def create_ticket(name, password, title, description):
    with login_session(BASE, name, password) as client:
        res = client.post(BASE + "/api/tickets",
                          json={"product": "第八周验收", "title": title, "description": description,
                                "category": "USAGE_QUESTION", "priority": "MEDIUM"}, timeout=15)
        assert res.status_code == 201
        return res.json()


def revocation(browser, admin, uid, name, password):
    file_name = f"权限撤销验收-{uid}.txt"
    content = f"测试标本档位 R-{uid}。".encode()
    created = admin.post(DOCS, files={"file": (file_name, content, "text/plain")}, timeout=100)
    assert created.status_code == 201
    did = created.json()["id"]
    visibility = DOCS + f"/{did}/visibility"
    try:
        for operation in ("刷新列表", "上传", "确认发布", "撤回"):
            set_roles(admin, uid, ["ADMIN", "CUSTOMER"])
            page = browser.new_page()
            page.goto(BASE + "/login")
            sign_in(page, name, password)
            if operation == "撤回":
                docs = admin.get(LIST, timeout=15).json()["items"]
                version = next(d["processingVersion"] for d in docs if d["id"] == did)
                assert admin.put(visibility, json={"published": True, "processingVersion": version}, timeout=15).ok
            with page.expect_response(LIST):
                nav(page, "知识文档")
            row = page.locator(f"#document-{did}")
            expect(row).to_contain_text(file_name)
            if operation == "刷新列表":
                page.route(LIST, lambda r: r.abort("internetdisconnected"), times=1)
                button(page, operation).click()
                expect(page.get_by_role("alert")).to_contain_text("连接失败")
                with page.expect_response(LIST) as retried:
                    button(page, operation).click()
                assert retried.value.status == 200
            if operation in ("刷新列表", "确认发布"):
                button(row, "发布").click()
                expect(button(page, "确认发布")).to_be_visible()
            if operation == "上传":
                page.get_by_label("选择文件", exact=False).set_input_files(
                    {"name": file_name, "mimeType": "text/plain", "buffer": content})
            endpoint = {"刷新列表": LIST, "上传": DOCS}.get(operation, visibility)
            set_roles(admin, uid, ["CUSTOMER"])
            requests = []
            page.on("request", lambda request: requests.append((request.method, request.url)))
            control = button(row if operation == "撤回" else page, operation)
            with page.expect_response(endpoint) as denied:
                control.click()
            assert denied.value.status == 401 and denied.value.json()["code"] == "SESSION_REVOKED"
            expect(page).to_have_url(BASE + "/login")
            expect(page.get_by_label("用户名", exact=True)).to_be_visible()
            expect(page.get_by_role("alert")).to_contain_text("重新登录")
            expect(page.get_by_text(file_name, exact=True)).to_have_count(0)
            expect(page.locator("tbody tr")).to_have_count(0)
            expect(button(page, "确认发布")).to_have_count(0)
            expect(button(page, "查看已有记录")).to_have_count(0)
            expect(page.locator("input[type=file]")).to_have_count(0)
            assert sum(url == endpoint for _, url in requests) == 1
            assert not any(url in (ME, BASE + "/api/auth/refresh") for _, url in requests)
            assert sign_in(page, name, password)["roles"] == ["CUSTOMER"]
            expect(page).to_have_url(BASE + "/assistant")
            expect(page.get_by_role("link", name="知识文档")).to_have_count(0)
            expect(page.get_by_role("link", name="工单管理")).to_have_count(0)
            expect(page.get_by_text(file_name, exact=True)).to_have_count(0)
            print(operation, "real 401 SESSION_REVOKED; cleared; no replay/refresh; fresh password login CUSTOMER", flush=True)
            page.close()
    finally:
        assert admin.put(visibility, json={"published": False}, timeout=15).ok


def role_views(browser, admin, uid, name, password):
    set_roles(admin, uid, ["CUSTOMER", "ADMIN"])
    ticket = create_ticket(name, password, "月结对账单归档处理与下载", QUESTION)
    tid, number = ticket["id"], ticket["ticketNo"]
    page = browser.new_page()
    page.goto(BASE + "/login")
    sign_in(page, name, password)
    open_ticket(page, "我的工单", number)
    state(page, "PENDING_ASSIGNMENT")
    expect(button(page, "指派")).to_have_count(0)
    open_ticket(page, "工单管理", number)
    button(page, "指派").click()
    expect(page.get_by_role("radio").first).to_be_visible()
    button(page, "取消").click()
    # Make this ticket's creator eligible for assignment before selecting them.
    set_roles(admin, uid, ["ADMIN", "CUSTOMER", "AGENT"])
    logout_confirmed(page, BASE)
    assert set(sign_in(page, name, password)["roles"]) == {"ADMIN", "CUSTOMER", "AGENT"}
    open_ticket(page, "工单管理", number)
    button(page, "指派").click()
    agent_option(page, uid).check()
    assert action(page, tid, "确认指派", "assign", {"assigneeId": uid})["status"] == "PENDING"
    expect(button(page, "开始处理")).to_have_count(0)
    logout_confirmed(page, BASE)
    set_roles(admin, uid, ["AGENT", "CUSTOMER"])
    assert set(sign_in(page, name, password)["roles"]) == {"AGENT", "CUSTOMER"}
    open_ticket(page, "我的工单", number)
    expect(button(page, "开始处理")).to_have_count(0)
    open_ticket(page, "我的待办", number)
    action(page, tid, "开始处理", "start", None)
    state(page, "IN_PROGRESS")
    calls = []
    page.on("request", lambda req: calls.append(req.url) if "ai-suggestions" in req.url else None)
    open_ticket(page, "我的工单", number)
    state(page, "IN_PROGRESS")
    expect(page.locator(".reply-editor, .reply-suggestion")).to_have_count(0)
    assert not calls
    open_ticket(page, "我的待办", number)
    manual = "请在归档开始 12 分钟后刷新月结对账单。"
    page.get_by_label("手写回复").fill(manual)
    draft = preview(page, tid, INTERNAL)
    expect(page.get_by_label("手写回复")).to_have_value(manual)
    assert draft["threshold"] == 0.68
    assert action(page, tid, "发送回复", "messages", {"content": manual}, 201)["senderType"] == "AGENT"
    state(page, "WAITING_CUSTOMER")
    expect(button(page, "确认解决")).to_have_count(0)
    open_ticket(page, "我的工单", number)
    expect(page.get_by_label("补充说明")).to_be_visible()
    action(page, tid, "确认解决", "confirm", None)
    state(page, "RESOLVED")
    print(number, "owner and creator", uid, "GENERATED", draft["id"], "threshold", draft["threshold"],
          "citations", [(c["documentName"], round(c["score"], 4)) for c in draft["citations"]], flush=True)
    page.close()


def single_customer(browser, admin):
    ticket = create_ticket(os.environ["WEEK8_CUSTOMER_USERNAME"], os.environ["WEEK8_CUSTOMER_PASSWORD"],
                           "番茄幼苗日照时长", "番茄苗长出真叶后，种植盆里每天需要多少光照？")
    tid, number = ticket["id"], ticket["ticketNo"]
    agent, aid = login(browser, "AGENT")
    customer, _ = login(browser, "CUSTOMER")
    assert admin.post(BASE + f"/api/tickets/{tid}/assign", json={"assigneeId": aid}, timeout=15).ok
    open_ticket(agent, "我的待办", number)
    action(agent, tid, "开始处理", "start", None)
    draft = generate(agent, tid)
    assert draft["threshold"] == 0.68 and draft["result"] == "NO_MATCH" and draft["citations"] == []
    for i, text in enumerate(("请说明幼苗现在的光照情况。", "已记录种植环境，请联系园艺服务方进一步确认。")):
        agent.get_by_label("手写回复").fill(text)
        action(agent, tid, "发送回复", "messages", {"content": text}, 201)
        open_ticket(customer, "我的工单", number)
        state(customer, "WAITING_CUSTOMER")
        if i == 0:
            extra = "阳台上午有直射光。"
            customer.get_by_label("补充说明").fill(extra)
            assert action(customer, tid, "发送补充说明", "messages", {"content": extra}, 201)["senderType"] == "CUSTOMER"
            state(customer, "IN_PROGRESS")
            open_ticket(agent, "我的待办", number)
    action(customer, tid, "确认解决", "confirm", None)
    state(customer, "RESOLVED")
    print(number, "single customer supplemented and confirmed; NO_MATCH", draft["id"], "threshold", draft["threshold"], "citations []", flush=True)


if __name__ == "__main__":
    with sync_playwright() as pw, admin_api() as admin:
        browser = pw.chromium.launch()
        name, password = "week8_close_" + secrets.token_hex(4), secrets.token_urlsafe(24)
        created = admin.post(BASE + "/api/users", json={"username": name, "password": password}, timeout=15)
        assert created.status_code == 201
        uid = created.json()["id"]
        try:
            revocation(browser, admin, uid, name, password)
            role_views(browser, admin, uid, name, password)
        finally:
            disabled = admin.put(BASE + f"/api/users/{uid}/status", json={"status": "DISABLED"}, timeout=15)
            assert disabled.status_code == 200 and disabled.json()["status"] == "DISABLED"
            print("Temporary user disabled", uid, flush=True)
        single_customer(browser, admin)
        browser.close()
