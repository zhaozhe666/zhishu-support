"""Verify admin list assignment. Uses two available demo tickets and starts work on the second."""
from playwright.sync_api import expect, sync_playwright
from week8_three_roles import BASE, action, agent_option, login, open_ticket, state

LIST = BASE + "/api/tickets?page=1&size=20"
ROSTER = BASE + "/api/users/assignable-agents"


def button(scope, name):
    return scope.get_by_role("button", name=name, exact=True)


def row(page, ticket):
    return page.locator(".ticket-list > li").filter(has_text=ticket["ticketNo"])


def open_picker(page, scope):
    with page.expect_response(ROSTER) as response:
        button(scope, "指派").click()
    assert response.value.status == 200
    expect(button(scope, "确认指派")).to_be_disabled()
    expect(scope.get_by_role("radio", checked=True)).to_have_count(0)
    return {a["id"]: a["openTicketCount"] for a in response.value.json()}


def refresh(page):
    with page.expect_response(LIST) as response:
        button(page, "刷新列表").click()
    assert response.value.status == 200
    return response.value.json()["items"]


def run():
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        admin, _ = login(browser, "ADMIN")
        stale, _ = login(browser, "ADMIN")
        agent, agent_id = login(browser, "AGENT")
        customer, _ = login(browser, "CUSTOMER")
        items = refresh(admin)
        pending = [t for t in items if t["status"] == "PENDING_ASSIGNMENT" and t["assigneeId"] is None]
        assert len(pending) >= 2, "Prepare two unassigned tickets in the demo list"
        first, second = pending[:2]
        first_row, second_row = row(admin, first), row(admin, second)
        endpoint = BASE + f"/api/tickets/{second['id']}/assign"
        posts, visits = [], []
        admin.on("request", lambda req: posts.append(req) if req.method == "POST" else None)
        admin.on("framenavigated", lambda frame: visits.append(frame.url) if frame == admin.main_frame else None)
        open_picker(admin, first_row)
        agent_option(first_row, agent_id).check()
        button(first_row, "取消").click()
        expect(first_row.get_by_role("radio")).to_have_count(0)
        assert not posts
        after_cancel = {t["id"]: t["status"] for t in refresh(admin)}
        assert all(after_cancel[t["id"]] == "PENDING_ASSIGNMENT" for t in (first, second))
        print(f"cancel: {first['ticketNo']} and {second['ticketNo']} unassigned, zero POST", flush=True)

        other_row = row(stale, second)
        open_picker(stale, other_row)
        agent_option(other_row, agent_id).check()
        counts = open_picker(admin, second_row)
        agent_option(second_row, agent_id).check()
        held = []
        admin.route(endpoint, lambda route: held.append(route))
        with admin.expect_request(endpoint):
            button(second_row, "确认指派").evaluate("(b) => { b.click(); b.click() }")
        expect(button(second_row, "确认指派")).to_be_disabled()
        assert len(held) == 1
        assert held[0].request.post_data_json == {"assigneeId": agent_id}
        y = admin.evaluate("window.scrollY")
        with admin.expect_response(endpoint) as success:
            held[0].continue_()
        assert success.value.status == 200 and success.value.json()["id"] == second["id"]
        expect(second_row.locator(".status")).to_have_text("待处理")
        expect(second_row).to_contain_text(f"客服 ID {agent_id}")
        expect(second_row.get_by_role("radio")).to_have_count(0)
        expect(first_row.locator(".status")).to_have_text("待分配")
        assert admin.evaluate("window.scrollY") == min(y, admin.evaluate("document.documentElement.scrollHeight - innerHeight"))
        assert len(posts) == 1 and not visits and admin.url == BASE + "/admin"
        assert open_picker(admin, first_row)[agent_id] == counts[agent_id] + 1
        button(first_row, "取消").click()
        print(f"assigned {second['ticketNo']} via id={second['id']}, one POST, stayed on list; count increased by one", flush=True)

        with stale.expect_response(BASE + f"/api/tickets/{second['id']}"), stale.expect_response(endpoint) as conflict:
            button(other_row, "确认指派").click()
        assert conflict.value.status == 409
        expect(other_row.locator(".status")).to_have_text("待处理")
        expect(other_row).to_contain_text(f"客服 ID {agent_id}")
        expect(button(other_row, "指派")).to_have_count(0)
        print("stale admin: real 409 followed by GET of current ticket", flush=True)

        with customer.expect_response(LIST) as customer_list:
            customer.get_by_role("navigation").get_by_role("link", name="我的工单").click()
        assert customer_list.value.status == 200
        expect(button(customer, "指派")).to_have_count(0)
        refresh(agent)
        expect(row(agent, second)).to_be_visible()
        expect(button(agent, "指派")).to_have_count(0)
        open_ticket(agent, "我的待办", second["ticketNo"])
        action(agent, second["id"], "开始处理", "start", None)
        state(agent, "IN_PROGRESS")
        assert not visits
        print(f"PASS agent {agent_id} started {second['ticketNo']}; customer and agent have no list assignment entry", flush=True)
        browser.close()


if __name__ == "__main__":
    run()
