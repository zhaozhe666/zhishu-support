"""Focused current-auth checks for week-eight helpers on a disposable HTTPS fixture.

This does not claim the model-dependent week-eight knowledge/reply flows passed.
Only the generated fixture credentials are read; no .env or saved demo credentials.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import urllib.parse

import requests
from playwright.sync_api import expect, sync_playwright

from week8_auth import login_session, logout_confirmed


def run(fixture_path, tls_path, artifacts):
    fixture = json.loads(fixture_path.read_text(encoding="utf-8"))
    tls = json.loads(tls_path.read_text(encoding="utf-8"))
    base = tls["origin"].rstrip("/")
    assert urllib.parse.urlparse(base).scheme == "https"
    assert urllib.parse.urlparse(base).hostname in ("localhost", "127.0.0.1")
    assert urllib.parse.urlparse(fixture["control"]).hostname == "127.0.0.1"
    os.environ["WEEK8_FRONTEND_URL"] = base
    os.environ["NODE_EXTRA_CA_CERTS"] = tls["caFile"]
    os.environ.pop("SSLKEYLOGFILE", None)
    # Import the actual week-eight UI helper after its origin has been selected.
    from week8_final import sign_in

    results = []

    def passed(name):
        results.append({"name": name, "status": "passed"})
        print("PASS", name, flush=True)

    def manage(**values):
        response = requests.post(fixture["control"] + "/control", params=values,
                                 headers={"X-Acceptance-Key": fixture["controlKey"]}, timeout=15)
        response.raise_for_status()

    admin_account = next(user for user in fixture["users"] if user["role"] == "ADMIN")
    username = "week8_auth_" + secrets.token_hex(5)
    password = secrets.token_urlsafe(24)
    uid = None
    artifacts.mkdir(parents=True, exist_ok=True)
    try:
        with login_session(base, admin_account["username"], admin_account["password"],
                           verify=tls["caFile"]) as admin, sync_playwright() as playwright:
            assert admin.get(base + "/api/users/me", timeout=15).json()["id"] == admin_account["id"]
            passed("week-eight API helper completes current CSRF login with verified HTTPS")
            created = admin.post(base + "/api/users", json={"username": username, "password": password}, timeout=15)
            assert created.status_code == 201
            uid = created.json()["id"]

            def roles(values):
                response = admin.put(base + f"/api/users/{uid}/roles", json={"roles": values}, timeout=15)
                assert response.status_code == 200 and set(response.json()["roles"]) == set(values)

            roles(["ADMIN", "CUSTOMER"])
            browser = playwright.chromium.launch(args=[
                "--ignore-certificate-errors-spki-list=" + tls["leafSpkiSha256"]])
            try:
                page = browser.new_page()
                page.goto(base + "/login")
                assert set(sign_in(page, username, password)["roles"]) == {"ADMIN", "CUSTOMER"}
                calls = []
                page.on("request", lambda request: calls.append((request.method, request.url)))

                roles(["CUSTOMER"])
                calls.clear()
                documents = base + "/api/knowledge/documents?page=1&size=20"
                with page.expect_response(documents) as rejected:
                    page.get_by_role("navigation").get_by_role("link", name="知识文档", exact=True).click()
                assert rejected.value.status == 401 and rejected.value.json()["code"] == "SESSION_REVOKED"
                expect(page.get_by_label("用户名", exact=True)).to_be_visible()
                expect(page.get_by_role("link", name="知识文档", exact=True)).to_have_count(0)
                assert calls.count(("GET", documents)) == 1
                assert not any(url.endswith("/api/auth/refresh") or url.endswith("/api/users/me") for _, url in calls)
                passed("actual role revocation rejects old browser JWT with SESSION_REVOKED and no refresh/replay")

                assert sign_in(page, username, password)["roles"] == ["CUSTOMER"]
                page.get_by_role("navigation").get_by_role("link", name="我的工单", exact=True).click()
                page.get_by_role("button", name="新建工单", exact=True).click()
                page.get_by_label("产品", exact=True).fill("隔离认证复核")
                page.get_by_label("分类", exact=True).select_option("USAGE_QUESTION")
                page.get_by_label("标题", exact=True).fill("被撤销写请求不应创建工单")
                page.get_by_label("问题描述", exact=True).fill("该请求只用于隔离验收。")
                roles(["CUSTOMER", "AGENT"])
                calls.clear()
                with page.expect_response(lambda response: response.url == base + "/api/tickets"
                                          and response.request.method == "POST") as denied:
                    page.get_by_role("button", name="确认提交", exact=True).click()
                assert denied.value.status == 401 and denied.value.json()["code"] == "SESSION_REVOKED"
                expect(page.get_by_label("用户名", exact=True)).to_be_visible()
                assert calls.count(("POST", base + "/api/tickets")) == 1
                assert not any(url.endswith("/api/auth/refresh") for _, url in calls)
                with page.expect_response(base + "/api/auth/login") as refreshed:
                    assert set(sign_in(page, username, password)["roles"]) == {"CUSTOMER", "AGENT"}
                current_token = refreshed.value.json()["accessToken"]
                with login_session(base, username, password, verify=tls["caFile"]) as customer:
                    listing = customer.get(base + "/api/tickets?page=1&size=20", timeout=15)
                    assert listing.status_code == 200 and listing.json()["total"] == 0
                passed("actual role grant requires fresh login; denied ticket POST is not replayed and creates no ticket")

                manage(logoutDelayMs=300)
                logout_confirmed(page, base)
                revoked = requests.get(base + "/api/users/me", headers={"Authorization": "Bearer " + current_token},
                                       verify=tls["caFile"], timeout=15)
                assert revoked.status_code == 401 and revoked.json()["code"] == "SESSION_REVOKED"
                page.reload()
                expect(page.get_by_label("用户名", exact=True)).to_be_visible()
                passed("awaited week-eight logout revokes the browser JWT and reload stays signed out")
                manage(logoutDelayMs=0)
            finally:
                browser.close()
                if uid is not None:
                    disabled = admin.put(base + f"/api/users/{uid}/status", json={"status": "DISABLED"}, timeout=15)
                    assert disabled.status_code == 200
    finally:
        (artifacts / "week8-auth-results.json").write_text(json.dumps({
            "results": results, "passed": len(results), "failed": 0 if len(results) == 4 else 1,
            "skipped": 0, "scope": "focused auth helper/browser checks; model-dependent week-eight flows not run"
        }, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--tls", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, required=True)
    args = parser.parse_args()
    try:
        run(args.fixture, args.tls, args.artifacts)
    except Exception as failure:
        # Browser call logs can contain typed synthetic credentials. Keep failures aggregate-only.
        print("FAIL focused week-eight auth check:", type(failure).__name__, flush=True)
        raise SystemExit(1) from None
