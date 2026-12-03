"""Verify lost-receipt recovery in Chromium. Each run creates one real demo ticket."""
import os
from datetime import datetime
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def run():
    base = os.environ.get("WEEK8_FRONTEND_URL", "http://127.0.0.1:5173").rstrip("/")
    title = "建单回执核对 " + datetime.now().strftime("%m%d-%H%M%S") + "-" + uuid4().hex[:4]
    description = "请核对标题、提交时间和这条描述。\n这张工单已在演示库创建。"
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page()
        page.goto(base + "/login")
        page.get_by_label("用户名").fill(os.environ["WEEK8_CUSTOMER_USERNAME"])
        page.get_by_label("密码").fill(os.environ["WEEK8_CUSTOMER_PASSWORD"])
        page.get_by_role("button", name="登录", exact=True).click()
        tickets = page.get_by_role("navigation").get_by_role("link", name="我的工单")
        list_url = base + "/api/tickets?page=1&size=20"
        with page.expect_response(list_url) as initial:
            tickets.click()
        before = initial.value.json()["total"]
        page.get_by_role("button", name="新建工单").click()
        page.get_by_label("产品", exact=True).fill("知枢智能服务")
        page.get_by_label("分类", exact=True).select_option("USAGE_QUESTION")
        page.get_by_label("标题", exact=True).fill(title)
        page.get_by_label("问题描述").fill(description)

        attempts = []
        def lose_receipt(route):
            assert route.request.method == "POST"
            attempts.append(route.request.method)
            if len(attempts) == 1:
                response = route.fetch()
                assert response.status == 201, response.status
                attempts[0] = response.json()["ticketNo"]
            route.abort("connectionreset")

        # The server commits the first POST. Only the browser-facing response is lost.
        page.route(base + "/api/tickets", lose_receipt)
        page.get_by_role("button", name="确认提交").dblclick()
        expect(page.get_by_role("heading", name="提交结果待核对")).to_be_visible()
        expect(page.get_by_label("问题描述")).to_have_value(description)
        page.get_by_role("link", name="查看我的工单").click()
        with page.expect_response(list_url) as refreshed:
            page.get_by_role("button", name="刷新列表").click()
        assert refreshed.value.json()["total"] == before + 1
        page.get_by_role("link", name=title).click()
        expect(page.locator(".ticket-detail .answer")).to_have_text(description)
        page.get_by_role("button", name="确认是这张，使用已有工单").click()
        expect(page.get_by_role("heading", name="核对本次提交")).to_have_count(0)
        expect(page.locator(".ticket-detail")).to_contain_text(attempts[0])
        assert len(attempts) == 1, "Unexpected duplicate POST"
        print(f"PASS {attempts[0]}: server 201, receipt lost, detail verified, one POST")
        browser.close()


if __name__ == "__main__":
    run()
