"""Week 8 Chromium acceptance on an isolated demo database. See README before running."""
import argparse
from io import BytesIO
import os
import secrets
from datetime import datetime
from pathlib import Path

import requests
from playwright.sync_api import expect, sync_playwright
from week8_three_roles import BASE, action, agent_option, login, open_ticket, state
from week8_reply_suggestion import button, customer_messages, preview

DOCS = BASE + "/api/knowledge/documents"
LIST = DOCS + "?page=1&size=20"
ASK = BASE + "/api/customer-assistant/conversations/messages"
INTERNAL = "客服内部手册-月结对账单.md"
QUESTION = "月结对账单显示「归档处理中」时，多久可以下载？在哪里刷新归档状态？"
OUT = Path("target/week8-demo/final")


def screenshot(page, name):
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), name
    OUT.mkdir(parents=True, exist_ok=True)
    page.screenshot(path=OUT / (name + ".png"), full_page=True)


def admin_api():
    res = requests.post(BASE + "/api/auth/login", timeout=15, json={
        "username": os.environ["WEEK8_ADMIN_USERNAME"], "password": os.environ["WEEK8_ADMIN_PASSWORD"]})
    res.raise_for_status()
    client = requests.Session()
    client.headers["Authorization"] = "Bearer " + res.json()["accessToken"]
    return client


def ask(page, question, cid=None):
    page.locator("#question").fill(question)
    with page.expect_response(ASK, timeout=65000) as event:
        button(page, "发送").click()
    response = event.value
    assert response.status == 200, ("ask", response.status)
    assert response.request.post_data_json == ({"question": question, "conversationId": cid} if cid else {"question": question})
    result = response.json()
    if cid:
        assert result["conversationId"] == cid
    turn = page.locator(".turn").last
    expect(turn.locator(".question")).to_have_text(question)
    if result["result"] == "ANSWERED":
        expect(turn.locator(".answer")).to_have_text(result["answer"])
        assert result["sources"]
        for source in result["sources"]:
            expect(turn.locator(".sources")).to_contain_text(source["documentName"])
    else:
        assert result["result"] == "NO_MATCH" and not result["sources"]
        expect(turn.locator(".sources")).to_have_count(0)
    return result


def end(page, cid):
    with page.expect_response("**/conversations/" + cid) as event:
        button(page, "结束会话").click()
    assert event.value.status == 204
    expect(page.locator(".turn")).to_have_count(0)


def change_visibility(admin, row, doc_id, version=None, expected=200):
    if version is None:
        control = button(row, "撤回")
        payload = {"published": False}
    else:
        button(row, "发布").click()
        control = button(admin, "确认发布")
        expect(control.locator("..")).to_contain_text(f"处理版本 {version}")
        payload = {"published": True, "processingVersion": version}
    with admin.expect_response(DOCS + f"/{doc_id}/visibility") as event:
        control.press("Enter")
    assert event.value.status == expected and event.value.request.post_data_json == payload
    return event.value.json()


def public_guide(admin, customer):
    stamp = datetime.now().strftime("%m%d-%H%M%S")
    name = f"蓝鹭样片归柜指南-{stamp}.md"
    question = "蓝鹭样片归柜时要使用哪个封签码？"
    content = (f"# 蓝鹭样片归柜指南\n\n## 封签与复核\n\n{question}\n"
               f"蓝鹭样片归柜使用封签码 BL-{stamp}。归柜后等待 23 分钟再复核。")
    data = {"name": name, "mimeType": "text/markdown", "buffer": content.encode()}
    with admin.expect_response(LIST):
        admin.get_by_role("link", name="知识文档").click()
    field = admin.get_by_label("选择文件", exact=False)
    field.set_input_files(data)
    with admin.expect_response(LIST) as listed, admin.expect_response(DOCS, timeout=120000) as created:
        button(admin, "上传").press("Enter")
    assert created.value.status == 201 and listed.value.status == 200
    assert "multipart/form-data; boundary=" in created.value.request.headers["content-type"]
    did = created.value.json()["id"]
    doc = next(d for d in listed.value.json()["items"] if d["id"] == did)
    assert doc["status"] == "READY" and doc["processingVersion"] == 0 and doc.get("customerPublishedVersion") is None
    row = admin.get_by_role("row").filter(has=admin.get_by_role("rowheader", name=name, exact=True))
    expect(row).to_be_focused()
    field.set_input_files(data)
    with admin.expect_response(DOCS) as duplicate:
        button(admin, "上传").click()
    assert duplicate.value.status == 409 and duplicate.value.json()["documentId"] == did
    with admin.expect_response(LIST):
        button(admin, "查看已有记录").click()
    expect(row).to_be_focused()
    assert change_visibility(admin, row, did, 0)["customerPublishedVersion"] == 0
    expect(row).to_contain_text("已发布")
    screenshot(admin, "published-v0")
    print("published", did, name, "v0; duplicate 409 located same ID", flush=True)
    first = ask(customer, question)
    cid = first["conversationId"]
    assert f"BL-{stamp}" in first["answer"] and name in [s["documentName"] for s in first["sources"]]
    follow = ask(customer, "那蓝鹭样片归柜后，等多少分钟再复核？", cid)
    assert "23" in follow["answer"] and name in [s["documentName"] for s in follow["sources"]]
    assert change_visibility(admin, row, did).get("customerPublishedVersion") is None
    expect(row).to_contain_text("仅内部")
    latest = ask(customer, question, cid)
    assert name not in [s["documentName"] for s in latest["sources"]]
    for i in (0, 1):
        expect(customer.locator(".turn").nth(i).locator(".sources")).to_contain_text(name)
    screenshot(customer, "withdrawal-375")
    print("same conversation: first + follow sourced; withdrawn:", latest["result"], latest["sources"], flush=True)
    end(customer, cid)
    # Reprocess only this newly created acceptance document, while the admin has its old review open.
    button(row, "发布").click()
    reprocessed = admin_api().post(DOCS + f"/{did}/reprocess", timeout=120)
    assert reprocessed.status_code == 200
    with admin.expect_response(DOCS + f"/{did}/visibility") as stale:
        button(admin, "确认发布").click()
    assert stale.value.status == 409 and stale.value.request.post_data_json["processingVersion"] == 0
    expect(admin.get_by_role("alert")).to_contain_text("重新审核")
    expect(button(row, "发布")).to_be_disabled()
    screenshot(admin, "stale-review")
    with admin.expect_response(LIST):
        button(admin, "刷新列表").click()
    assert change_visibility(admin, row, did, 1)["customerPublishedVersion"] == 1
    change_visibility(admin, row, did)
    print("real 409 -> refresh -> review v1 -> publish -> withdrawn", flush=True)


def nav(page, name):
    page.get_by_role("navigation").get_by_role("link", name=name, exact=True).click()


def handoff(admin, agent, aid, customer):
    calls = []
    customer.on("request", lambda req: calls.append(req.url) if req.method == "POST" else None)
    expect(customer.get_by_role("link", name="知识文档")).to_have_count(0)
    result = ask(customer, QUESTION)
    assert result["result"] == "NO_MATCH"
    turns = customer.locator(".turn").count()
    handoff_button = button(customer.locator(".turn").last, "提交工单")
    handoff_button.press("Enter")
    expect(customer.get_by_label("问题描述")).to_have_value(QUESTION)
    button(customer, "返回").press("Enter")
    expect(customer.locator(".turn")).to_have_count(turns)
    expect(customer.locator(".turn").last.locator(".question")).to_have_text(QUESTION)
    handoff_button.press("Enter")
    submit = button(customer, "确认提交")
    submit.press("Enter")
    product = customer.get_by_label("产品")
    expect(product).to_be_focused()
    assert product.evaluate("el => el.validity.valueMissing && !!el.validationMessage")
    product.press_sequentially("Week 8")
    product.press("Tab")
    category = customer.get_by_label("分类", exact=True)
    expect(category).to_be_focused()
    category.press("End")
    category.press("Tab")
    expect(customer.get_by_label("自定义分类名称")).to_be_focused()
    submit.press("Enter")
    expect(customer.get_by_label("自定义分类名称")).to_be_focused()
    category.select_option("USAGE_QUESTION")
    customer.get_by_label("标题", exact=True).fill("月结对账单归档处理与下载")
    assert calls.count(BASE + "/api/tickets") == 0
    screenshot(customer, "ticket-form-375")
    with customer.expect_response(BASE + "/api/tickets") as created:
        submit.press("Enter")
    assert created.value.status == 201 and calls.count(BASE + "/api/tickets") == 1
    ticket = created.value.json()
    tid, number = ticket["id"], ticket["ticketNo"]
    state(customer, "PENDING_ASSIGNMENT")
    nav(admin, "工单管理")
    row = admin.locator(".ticket-list > li").filter(has_text=number)
    button(row, "指派").press("Enter")
    option = agent_option(row, aid)
    option.press("Space")
    expect(option).to_be_checked()
    assert option.evaluate("el => el.matches(':focus-visible')")
    screenshot(admin, "assign-1440")
    action(admin, tid, "确认指派", "assign", {"assigneeId": aid})
    expect(row.locator(".status")).to_have_text("待处理")
    open_ticket(agent, "我的待办", number)
    action(agent, tid, "开始处理", "start", None)
    state(agent, "IN_PROGRESS")
    suggestion = preview(agent, tid, INTERNAL)
    button(agent, "使用建议").press("Enter")
    assert customer_messages(customer, tid) == []
    edited = "请在归档开始 12 分钟后进入账务中心，刷新月结对账单的归档状态，显示归档完成后即可下载。"
    assert edited != suggestion["content"]
    agent.get_by_label("编辑建议回复").fill(edited)
    screenshot(agent, "reply-1440")
    left, right = [agent.locator(selector).bounding_box() for selector in (".ticket-detail", ".reply-editor")]
    assert right["x"] >= left["x"] + left["width"]
    payload = {"content": edited, "suggestionId": suggestion["id"]}
    action(agent, tid, "发送回复", "messages", payload, 201)
    state(agent, "WAITING_CUSTOMER")
    thread = customer_messages(customer, tid)
    assert len(thread) == 1 and thread[0]["content"] == edited
    assert "suggestionId" not in thread[0] and "citations" not in thread[0]
    expect(customer.locator(".ticket-messages li .answer")).to_have_text([edited])
    expect(customer.locator(".reply-suggestion")).to_have_count(0)
    expect(customer.get_by_text(INTERNAL)).to_have_count(0)
    action(customer, tid, "确认解决", "confirm", None)
    state(customer, "RESOLVED")
    screenshot(customer, "customer-resolved")
    print("resolved", number, "internal id", tid, "suggestion", suggestion["id"], "message", thread[0]["id"], flush=True)
    return ticket


def failures(customer):
    q = "请帮我核对库存差异。"
    issued = []
    customer.on("request", lambda req: issued.append(req.post_data_json) if req.url == ASK else None)
    customer.locator("#question").fill(q)
    customer.route(ASK, lambda r: r.fulfill(status=429, headers={"Retry-After": "2"}, json={}), times=1)
    button(customer, "发送").press("Enter")
    retry = button(customer, "重试发送")
    expect(customer.locator(".wait")).to_contain_text("2 秒")
    expect(retry).to_be_disabled()
    button(customer, "提交工单").press("Enter")
    expect(customer.get_by_label("问题描述")).to_have_value(q)
    button(customer, "返回").press("Enter")
    expect(retry).to_be_enabled(timeout=5000)
    assert issued == [{"question": q}]
    customer.route(ASK, lambda r: r.fulfill(status=504, json={}), times=1)
    retry.press("Enter")
    expect(customer.get_by_role("alert")).to_contain_text("504")
    expect(customer.locator("#question")).to_have_value(q)
    expect(customer.locator(".turn")).to_have_count(1)
    screenshot(customer, "timeout-375")
    button(customer, "提交工单").press("Enter")
    expect(customer.get_by_label("问题描述")).to_have_value(q)
    customer.get_by_label("产品").fill("知枢演示")
    customer.get_by_label("分类").select_option("USAGE_QUESTION")
    customer.get_by_label("标题").fill("请求超时后转人工核对库存差异")
    with customer.expect_response(BASE + "/api/tickets") as created:
        button(customer, "确认提交").press("Enter")
    assert created.value.status == 201 and created.value.json()["description"] == q
    state(customer, "PENDING_ASSIGNMENT")
    print("injected 429 (2s), manual retry -> 504 -> 201", created.value.json()["ticketNo"], flush=True)


def formats_and_pages(admin):
    from reportlab.pdfgen.canvas import Canvas
    nav(admin, "知识文档")
    stamp = datetime.now().strftime("%Y%m%d%H%M%S")
    stream = BytesIO()
    pdf = Canvas(stream)
    pdf.drawString(44, 720, "Ceramic glaze sample reference " + stamp)
    pdf.save()
    for extension, mime, data in (("pdf", "application/pdf", stream.getvalue()),
                                  ("txt", "text/plain", ("陶釉留样架标签记录 " + stamp).encode())):
        name = f"陶釉留样-{stamp}.{extension}"
        admin.get_by_label("选择文件", exact=False).set_input_files({"name": name, "mimeType": mime, "buffer": data})
        with admin.expect_response(LIST) as listed, admin.expect_response(DOCS, timeout=120000) as saved:
            button(admin, "上传").click()
        assert saved.value.status == 201
        doc = next(item for item in listed.value.json()["items"] if item["id"] == saved.value.json()["id"])
        assert doc["status"] == "READY" and doc.get("customerPublishedVersion") is None
        expect(admin.get_by_role("rowheader", name=name)).to_be_visible()
    # Exercise the UI page boundaries without populating the live knowledge base with 21 files.
    rows = [dict(id=i, name=f"分页样本-{i}", status={1: "PROCESSING", 2: "FAILED", 3: "DISABLED"}.get(i, "READY"),
                 processingVersion=0, customerPublishedVersion=None) for i in range(1, 22)]
    def serve_page(route):
        number = 1 if route.request.url == LIST else 2
        items = rows[(number - 1) * 20:number * 20]
        route.fulfill(json=dict(items=items, page=number, size=20, total=21))

    for number in (1, 2):
        admin.route(DOCS + f"?page={number}&size=20", serve_page)
    button(admin, "刷新列表").click()
    for i in range(1, 4):
        scope = admin.get_by_role("rowheader", name=f"分页样本-{i}", exact=True).locator("..")
        expect(scope).to_be_visible()
        expect(button(scope, "发布")).to_have_count(0)
    expect(button(admin, "上一页")).to_be_disabled()
    button(admin, "下一页").press("Enter")
    expect(admin.get_by_role("rowheader", name="分页样本-21", exact=True)).to_be_visible()
    expect(button(admin, "下一页")).to_be_disabled()
    button(admin, "上一页").press("Enter")
    expect(admin.get_by_role("rowheader", name="分页样本-1", exact=True)).to_be_visible()
    for number in (1, 2):
        admin.unroute(DOCS + f"?page={number}&size=20")
    print("real browser upload PDF/TXT READY internal; controlled 21 rows, both page boundaries and 3 non-READY states", flush=True)


def sign_in(page, name, password):
    page.get_by_label("用户名").fill(name)
    page.get_by_label("密码").fill(password)
    with page.expect_response(BASE + "/api/users/me") as me:
        button(page, "登录").press("Enter")
    assert me.value.status == 200
    return me.value.json()


def identity(customer, ticket):
    client = admin_api()
    username = "week8_check_" + secrets.token_hex(4)
    password = secrets.token_urlsafe(20)
    user = client.post(BASE + "/api/users", json={"username": username, "password": password}, timeout=15)
    assert user.status_code == 201
    uid = user.json()["id"]
    tid = ticket["id"]
    try:
        button(customer, "退出").click()
        customer.goto(BASE + f"/tickets/{tid}")
        with customer.expect_response(BASE + f"/api/tickets/{tid}") as denied, customer.expect_response(BASE + f"/api/tickets/{tid}/messages") as msgs:
            assert sign_in(customer, username, password)["roles"] == ["CUSTOMER"]
        assert denied.value.status == msgs.value.status == 404
        expect(customer.get_by_role("alert")).to_contain_text("不可见")
        expect(customer.locator(".ticket-detail,.ticket-messages,.reply-suggestion")).to_have_count(0)
        screenshot(customer, "other-customer-404")
        nav(customer, "在线客服")
        expect(customer.locator(".turn")).to_have_count(0)
        expect(customer.locator("#question")).to_be_empty()
        assert client.put(BASE + f"/api/users/{uid}/roles", json={"roles": ["CUSTOMER", "AGENT"]}, timeout=15).status_code == 200
        button(customer, "退出").click()
        assert set(sign_in(customer, username, password)["roles"]) == {"CUSTOMER", "AGENT"}
        links = customer.get_by_role("navigation").get_by_role("link")
        expect(links).to_have_text(["在线客服", "我的工单", "我的待办"])
        nav(customer, "我的待办")
        expect(customer.get_by_role("heading", name="我的待办")).to_be_visible()
        button(customer, "退出").click()
        print("other customer GET detail/messages 404; no stale content; multi-role navigation and logout passed", flush=True)
    finally:
        assert client.put(BASE + f"/api/users/{uid}/status", json={"status": "DISABLED"}, timeout=15).status_code == 200


def run(parts):
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        admin, _ = login(browser, "ADMIN")
        customer, _ = login(browser, "CUSTOMER")
        agent, aid = login(browser, "AGENT")
        for page, width in ((customer, 375), (admin, 1440), (agent, 1440)):
            page.set_viewport_size({"width": width, "height": 900})
        private = []
        customer.on("request", lambda req: private.append(req.url)
                    if "/ai-suggestions" in req.url or "/knowledge/documents" in req.url else None)
        if "guide" in parts:
            public_guide(admin, customer)
        if "errors" in parts:
            failures(customer)
            nav(customer, "在线客服")
        if "ticket" in parts:
            ticket = handoff(admin, agent, aid, customer)
            identity(customer, ticket)
        if "formats" in parts:
            formats_and_pages(admin)
        assert not private, "customer requested internal data"
        browser.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("parts", nargs="*", help="guide, errors, ticket, formats (default: all)")
    run(parser.parse_args().parts or ("guide", "errors", "ticket", "formats"))
