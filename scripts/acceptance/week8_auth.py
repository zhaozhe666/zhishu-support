"""Current session-auth helpers for isolated week-eight acceptance runs."""
import requests
from playwright.sync_api import expect
from urllib.parse import urlsplit


def login_session(base, username, password, *, verify=True):
    """Keep CSRF/refresh cookies in memory and use only Bearer for business APIs."""
    client = requests.Session()
    client.verify = verify
    base = base.rstrip('/')
    parts = urlsplit(base)
    origin = parts.scheme + '://' + parts.netloc
    try:
        csrf = client.get(base + "/api/auth/csrf", timeout=15)
        csrf.raise_for_status()
        csrf = csrf.json()
        assert csrf["headerName"] == "X-XSRF-TOKEN" and csrf["token"]
        response = client.post(base + "/api/auth/login", timeout=15,
                               headers={"Origin": origin, csrf["headerName"]: csrf["token"]},
                               json={"username": username, "password": password})
        response.raise_for_status()
        body = response.json()
        assert body["tokenType"] == "Bearer" and body["accessToken"]
        client.headers["Authorization"] = "Bearer " + body["accessToken"]
        return client
    except BaseException:
        client.close()
        raise


def logout_confirmed(page, base):
    """Do not navigate or start another login before server revocation is confirmed."""
    with page.expect_response(lambda response: response.url == base + "/api/auth/logout"
                              and response.request.method == "POST") as completed:
        page.get_by_role("button", name="退出", exact=True).click()
    assert completed.value.status == 204, ("logout not confirmed", completed.value.status)
    assert completed.value.headers.get("x-auth-session-revoked") == "true", "server revocation not confirmed"
    expect(page.get_by_label("用户名", exact=True)).to_be_visible()
