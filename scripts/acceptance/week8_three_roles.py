"""Create one demo ticket through customer Q&A, then resolve it through three real browser sessions."""
import os
import re
from datetime import datetime
from playwright.sync_api import expect, sync_playwright

BASE = os.getenv("WEEK8_FRONTEND_URL", "http://127.0.0.1:5173").rstrip("/")
STATES = {"PENDING_ASSIGNMENT": "待分配", "PENDING": "待处理", "IN_PROGRESS": "处理中",
          "WAITING_CUSTOMER": "待客户确认", "RESOLVED": "已解决"}


def login(browser, role):
    page = browser.new_page()
    page.goto(BASE + "/login")
    page.get_by_label("用户名").fill(os.environ[f"WEEK8_{role}_USERNAME"])
    page.get_by_label("密码").fill(os.environ[f"WEEK8_{role}_PASSWORD"])
    with page.expect_response(BASE + "/api/users/me") as response:
        page.get_by_role("button", name="登录", exact=True).click()
    assert response.value.status == 200
    user = response.value.json()
    assert role in user["roles"] and user["status"] == "ENABLED"
    expect(page.locator(".account")).to_contain_text(user["username"])
    return page, user["id"]


def open_ticket(page, entry, number):
    page.get_by_role("navigation").get_by_role("link", name=entry).click()
    page.get_by_role("button", name="刷新列表").click()
    link = page.get_by_role("link", name=number, exact=False)
    while not link.count():
        expect(page.get_by_role("button", name="刷新列表")).to_be_enabled()
        if link.count():
            break
        page.get_by_role("button", name="下一页").click(timeout=3000)
    link.click()
    expect(page.locator(".ticket-detail")).to_contain_text(number)


def state(page, code):
    expect(page.locator(".ticket-detail .status")).to_have_text(STATES[code])


def agent_option(scope, agent_id):
    return scope.get_by_role("radio", name=re.compile(fr"（ID {agent_id}）"))


def action(page, tid, button, suffix, payload, status=200):
    url = f"{BASE}/api/tickets/{tid}/{suffix}"
    with page.expect_response(lambda r: r.url == url and r.request.method == "POST") as event:
        page.get_by_role("button", name=button, exact=True).click()
    response = event.value
    assert response.status == status, (suffix, response.status)
    if payload is None:
        assert response.request.post_data is None
    else:
        assert response.request.post_data_json == payload
    return response.json()


def create_from_question(customer):
    question = "如何给番茄苗施肥？"
    customer.locator("#question").fill(question)
    with customer.expect_response("**/api/customer-assistant/conversations/messages", timeout=45000) as ask:
        customer.get_by_role("button", name="发送", exact=True).click()
    assert ask.value.status == 200 and ask.value.json()["result"] == "NO_MATCH"
    customer.locator(".turn").get_by_role("button", name="提交工单").click()
    expect(customer.get_by_label("问题描述")).to_have_value(question)
    customer.get_by_label("标题", exact=True).fill("指南适用范围咨询 " + datetime.now().strftime("%H%M%S"))
    customer.get_by_label("产品", exact=True).fill("知枢智能服务")
    customer.get_by_label("分类", exact=True).select_option("USAGE_QUESTION")
    with customer.expect_response(BASE + "/api/tickets") as created:
        customer.get_by_role("button", name="确认提交").click()
    assert created.value.status == 201
    state(customer, "PENDING_ASSIGNMENT")
    return created.value.json()


def run():
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        customer, customer_id = login(browser, "CUSTOMER")
        admin, _ = login(browser, "ADMIN")
        agent, agent_id = login(browser, "AGENT")
        ticket = create_from_question(customer)
        tid, number = ticket["id"], ticket["ticketNo"]
        assert ticket["customerId"] == customer_id
        print(f"{number} NO_MATCH -> 201 PENDING_ASSIGNMENT", flush=True)

        open_ticket(admin, "工单管理", number)
        admin.get_by_role("button", name="指派", exact=True).click()
        agent_option(admin, agent_id).check()
        result = action(admin, tid, "确认指派", "assign", {"assigneeId": agent_id})
        assert result["assigneeId"] == agent_id and result["status"] == "PENDING"
        state(admin, "PENDING")
        expect(admin.locator(".ticket-detail")).to_contain_text(f"客服 ID {agent_id}")
        open_ticket(agent, "我的待办", number)
        assert action(agent, tid, "开始处理", "start", None)["status"] == "IN_PROGRESS"
        state(agent, "IN_PROGRESS")

        text = "这份指南介绍演示账户的密码重置。番茄苗施肥的用量请向园艺服务方核实。"
        agent.get_by_label("手写回复").fill(text)
        message = action(agent, tid, "发送回复", "messages", {"content": text}, 201)
        assert message["senderType"] == "AGENT" and message["content"] == text
        state(agent, "WAITING_CUSTOMER")
        open_ticket(customer, "我的工单", number)
        state(customer, "WAITING_CUSTOMER")
        expect(customer.locator(".ticket-messages li .answer")).to_have_text([text])
        assert action(customer, tid, "确认解决", "confirm", None)["status"] == "RESOLVED"
        state(customer, "RESOLVED")
        expect(customer.get_by_role("button", name="确认解决")).to_have_count(0)
        print(f"PASS {number} assignee={agent_id}: PENDING -> IN_PROGRESS -> WAITING_CUSTOMER -> RESOLVED", flush=True)
        browser.close()


if __name__ == "__main__":
    run()
