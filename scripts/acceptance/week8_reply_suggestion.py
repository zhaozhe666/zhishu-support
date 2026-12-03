"""Chromium demo: two new IN_PROGRESS tickets owned by the demo agent and original customer."""
import argparse
from playwright.sync_api import expect, sync_playwright
from week8_three_roles import BASE, action, login, open_ticket, state


def button(page, label):
    return page.get_by_role("button", name=label, exact=True)


def generate(agent, tid):
    url = f"{BASE}/api/tickets/{tid}/ai-suggestions"
    with agent.expect_response(url, timeout=65000) as event:
        button(agent, "生成建议").click()
    response = event.value
    assert response.status == 201, ("generate", response.status)
    assert response.request.method == "POST" and response.request.post_data is None
    return response.json()


def customer_messages(customer, tid):
    with customer.expect_response(f"{BASE}/api/tickets/{tid}/messages") as event:
        button(customer, "刷新状态和消息").click()
    assert event.value.status == 200
    return event.value.json()


def preview(agent, tid, document):
    draft = generate(agent, tid)
    assert draft["result"] == "GENERATED" and type(draft["id"]) is int
    assert any(c["documentName"] == document for c in draft["citations"]), "internal manual missing"
    panel = agent.locator(".reply-suggestion")
    expect(panel.locator("p.answer").first).to_have_text(draft["content"])
    cites = panel.get_by_role("listitem")
    expect(cites).to_have_count(len(draft["citations"]))
    for entry, cite in zip(cites.all(), draft["citations"]):
        expect(entry).to_contain_text(cite["documentName"])
        expect(entry.locator(".answer")).to_have_text(cite["excerpt"])
        if cite["headingPath"]:
            expect(entry).to_contain_text(" / ".join(cite["headingPath"]))
        if cite["pageNumber"] is not None:
            expect(entry).to_contain_text(f"第 {cite['pageNumber']} 页")
    return draft


def run(main_number, fallback_number, document):
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        agent, _ = login(browser, "AGENT")
        customer, _ = login(browser, "CUSTOMER")
        assert agent.context != customer.context
        customer_internal, sent = [], []
        customer.on("request", lambda req: customer_internal.append(req.url) if "ai-suggestions" in req.url else None)
        agent.on("request", lambda req: sent.append(req.post_data_json)
                 if req.method == "POST" and req.url.endswith("/messages") else None)
        open_ticket(customer, "我的工单", main_number)
        open_ticket(agent, "我的待办", main_number)
        main_id = int(agent.url.rsplit("/", 1)[1])
        state(agent, "IN_PROGRESS")
        assert customer_messages(customer, main_id) == []
        original = "我先核对一下归档状态。"
        agent.get_by_label("手写回复").fill(original)
        first = preview(agent, main_id, document)
        expect(agent.get_by_label("手写回复")).to_have_value(original)
        button(agent, "使用建议").click()
        expect(agent.get_by_label("编辑建议回复")).to_have_value(first["content"])
        assert customer_messages(customer, main_id) == [] and sent == []
        state(customer, "IN_PROGRESS")
        expect(customer.get_by_text(document, exact=True)).to_have_count(0)
        expect(button(customer, "生成建议")).to_have_count(0)
        button(agent, "放弃建议，恢复手写").click()
        expect(agent.get_by_label("手写回复")).to_have_value(original)
        button(agent, "使用建议").click()
        print(main_number, "201 GENERATED, cited", document, "customer sees 0 messages; use/discard sent 0", flush=True)

        open_ticket(agent, "我的待办", fallback_number)
        fallback_id = int(agent.url.rsplit("/", 1)[1])
        state(agent, "IN_PROGRESS")
        manual = "请补充种植环境和每天的日照时长，我会进一步核实。"
        field = agent.get_by_label("手写回复")
        expect(field).to_have_value("")
        field.fill(manual)
        miss = generate(agent, fallback_id)
        assert miss["result"] == "NO_MATCH"
        expect(agent.get_by_role("status")).to_contain_text("未找到")
        expect(field).to_have_value(manual)
        endpoint = f"{BASE}/api/tickets/{fallback_id}/ai-suggestions"
        agent.route(endpoint, lambda route: route.fulfill(status=504, json={"detail": "Chat 超时"}), times=1)
        with agent.expect_response(endpoint) as failure:
            button(agent, "生成建议").click()
        assert failure.value.status == 504
        expect(agent.get_by_role("status")).to_contain_text("建议服务暂不可用")
        expect(field).to_have_value(manual)
        action(agent, fallback_id, "发送回复", "messages", {"content": manual}, 201)
        state(agent, "WAITING_CUSTOMER")
        print(fallback_number, "real NO_MATCH; injected 504; manual text preserved, sent without suggestionId", flush=True)

        open_ticket(agent, "我的待办", main_number)
        expect(agent.get_by_label("手写回复")).to_have_value("")
        draft = preview(agent, main_id, document)
        button(agent, "使用建议").click()
        # Replace the opening sentence and retain any remaining instructions.
        rest = draft["content"].partition("。")[2]
        edited = "请在归档开始 12 分钟后，到「账务中心 → 月结对账单」点击「刷新归档状态」，显示「归档完成」后下载。" + rest
        assert edited != draft["content"]
        agent.get_by_label("编辑建议回复").fill(edited)
        assert customer_messages(customer, main_id) == []
        state(customer, "IN_PROGRESS")
        payload = {"content": edited, "suggestionId": draft["id"]}
        receipt = action(agent, main_id, "发送回复", "messages", payload, 201)
        assert receipt["suggestionId"] == draft["id"] and sent == [{"content": manual}, payload]
        state(agent, "WAITING_CUSTOMER")
        thread = customer_messages(customer, main_id)
        assert len(thread) == 1 and thread[0]["content"] == edited
        assert not ({"suggestionId", "citations", "feedback"} & thread[0].keys())
        expect(customer.locator(".ticket-messages li .answer")).to_have_text([edited])
        expect(customer.locator(".reply-suggestion")).to_have_count(0)
        expect(customer.get_by_text(document, exact=True)).to_have_count(0)
        state(customer, "WAITING_CUSTOMER")
        action(customer, main_id, "确认解决", "confirm", None)
        state(customer, "RESOLVED")
        assert customer_internal == []
        print(main_number, "suggestion", draft["id"], "-> message", receipt["id"], "-> RESOLVED; customer internal calls = 0", flush=True)
        print("citation:", [(c["documentName"], c["headingPath"], c["pageNumber"]) for c in draft["citations"]], flush=True)
        print("edited reply:", edited, flush=True)
        browser.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("matched_ticket")
    parser.add_argument("unmatched_ticket")
    parser.add_argument("--document", default="客服内部手册-月结对账单.md")
    args = parser.parse_args()
    run(args.matched_ticket, args.unmatched_ticket, args.document)
