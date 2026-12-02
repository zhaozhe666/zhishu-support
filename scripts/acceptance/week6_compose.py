"""Run week-six deployment checks in new Compose projects. Only synthetic data is used."""
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
MAIN_YAML = ROOT / "docker-compose.yml"
PREFLIGHT = ROOT / "scripts/sql/v10-suggestion-preflight.sql"
FILE_BYTES = "# 合成知识\n无法登录时，先用注册邮箱接收验证码，再重设密码。\n".encode()
FILE_SHA = hashlib.sha256(FILE_BYTES).hexdigest()
PASSWORD_REPLY = "请在登录页使用注册邮箱接收验证码，再重设密码。"
EDITED_REPLY = PASSWORD_REPLY + "若未收到验证码，请检查垃圾邮件。"


def run(args, *, env=None, data=None, stdout=subprocess.PIPE, check=True, timeout=180):
    result = subprocess.run(args, cwd=ROOT, env=env, input=data, stdout=stdout, stderr=subprocess.PIPE, timeout=timeout)
    if check and result.returncode != 0:
        raise RuntimeError(f"{args[0]} command failed ({result.returncode}): " + result.stderr.decode(errors="replace"))
    return result


def event(label, **facts):
    print(label + " " + json.dumps(facts, ensure_ascii=False, sort_keys=True), flush=True)


def free_ports(count):
    # Avoid the Windows dynamic/Hyper-V range; a host socket can bind there even
    # when Docker Desktop's forwarding process is not allowed to.
    sockets = []
    try:
        for _ in range(500):
            sock = socket.socket()
            try:
                sock.bind(("127.0.0.1", 20000 + secrets.randbelow(15000)))
            except OSError:
                sock.close()
                continue
            sockets.append(sock)
            if len(sockets) == count:
                return [reserved.getsockname()[1] for reserved in sockets]
        raise RuntimeError("could not find enough independent loopback ports")
    finally:
        for sock in sockets:
            sock.close()


def write_fixture(work, openssl, stub_image):
    fixture = work / "tls"
    fixture.mkdir()
    config = fixture / "cert.cnf"
    config.write_text("""[req]
prompt=no
distinguished_name=dn
x509_extensions=extensions
[dn]
CN=model-stub
[extensions]
subjectAltName=DNS:model-stub
basicConstraints=critical,CA:TRUE
keyUsage=critical,digitalSignature,keyCertSign
extendedKeyUsage=serverAuth
""", encoding="ascii")
    run([openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-config", str(config),
         "-keyout", str(fixture / "key.pem"), "-out", str(fixture / "cert.pem")])
    truststore = work / "fixture-trust.p12"
    run(["keytool", "-importcert", "-noprompt", "-alias", "week6-fixture", "-file", str(fixture / "cert.pem"),
         "-keystore", str(truststore), "-storetype", "PKCS12", "-storepass", "changeit"])
    shutil.copyfile(Path(__file__).with_name("week6_model_stub.py"), fixture / "model.py")
    overlay = work / "acceptance.compose.yaml"
    overlay.write_text(f"""services:
  app:
    depends_on:
      model-stub:
        condition: service_started
    environment:
      JAVA_TOOL_OPTIONS: '-Djavax.net.ssl.trustStore=/fixture-trust.p12 -Djavax.net.ssl.trustStorePassword=changeit'
      SPRING_FLYWAY_TARGET: ${{WEEK6_FLYWAY_TARGET:-latest}}
      APP_TICKET_AUTO_CLOSE_ENABLED: 'false'
    volumes:
      - type: bind
        source: {json.dumps(truststore.as_posix())}
        target: /fixture-trust.p12
        read_only: true
  model-stub:
    image: {json.dumps(stub_image)}
    command: ['python', '/fixture/model.py']
    volumes:
      - type: bind
        source: {json.dumps(fixture.as_posix())}
        target: /fixture
        read_only: true
""", encoding="utf-8")
    return overlay


class Project:
    def __init__(self, name, work, overlay, ports, *, init):
        if not re.fullmatch(r"week6-[a-f0-9]{8}-(main|legacy|restore)", name):
            raise ValueError("not a dedicated acceptance project")
        self.name = name
        self.work = work
        self.db_port, self.app_port = ports
        self.db = name.rsplit("-", 1)[-1].replace("main", "demo")
        self.password = secrets.token_hex(20)
        envfile = work / f"{name}.env"
        values = dict(DB_NAME=self.db, DB_USERNAME="fixture_user", DB_PASSWORD=secrets.token_hex(24),
                      DB_PORT=self.db_port, APP_PORT=self.app_port, JWT_SECRET=secrets.token_hex(32),
                      ADMIN_INIT_ENABLED=str(init).lower(), ADMIN_INIT_USERNAME="fixture-admin",
                      ADMIN_INIT_PASSWORD=self.password, ZHISHU_APP_IMAGE=name.rsplit("-", 1)[0] + ":verify",
                      KNOWLEDGE_EMBEDDING_ENDPOINT="https://model-stub:8443/v1/embeddings",
                      KNOWLEDGE_EMBEDDING_API_KEY="offline-fixture", TICKET_AI_SUGGESTIONS_CHAT_MODEL="synthetic-chat",
                      TICKET_AI_SUGGESTIONS_CHAT_ENDPOINT="https://model-stub:8443/v1/chat/completions",
                      TICKET_AI_SUGGESTIONS_CHAT_API_KEY="offline-fixture")
        # Environment variables take precedence over --env-file: don't inherit any app/DB settings.
        self.env = {k: v for k, v in os.environ.items() if not k.upper().startswith(
            ("DB_", "APP_", "ADMIN_INIT_", "SPRING_", "JWT_", "KNOWLEDGE_", "TICKET_AI_", "ZHISHU_", "COMPOSE_", "WEEK6_"))}
        envfile.write_text("\n".join(f"{k}={v}" for k, v in values.items()) + "\n", encoding="ascii")
        self.cli = ["docker", "compose", "--env-file", str(envfile), "-p", name, "-f", str(MAIN_YAML),
                    "-f", str(overlay), "--profile", "app"]
        event("PROJECT", name=name, db=self.db, db_port=self.db_port, http_port=self.app_port)

    def compose(self, *args, target=None, **kw):
        env = dict(self.env)
        if target:
            env["WEEK6_FLYWAY_TARGET"] = target
        return run([*self.cli, *args], env=env, **kw)

    def sql(self, query, db=None):
        return self.compose("exec", "-T", "postgres", "psql", "-X", "-U", "fixture_user", "-d", db or self.db,
                            "-v", "ON_ERROR_STOP=1", "-Aqt", data=query.encode()).stdout.decode().strip()

    def health(self, stage):
        evidence = {}
        for service in ("postgres", "app"):
            cid = self.compose("ps", "-q", service).stdout.decode().strip()
            assert cid, service
            raw = run(["docker", "inspect", "--format", "{{.State.Health.Status}} {{range .Mounts}}{{if eq .Type \"volume\"}}{{.Name}} {{end}}{{end}}", cid]).stdout.decode().split()
            assert raw[0] == "healthy" and len(raw) == 2 and raw[1].startswith(self.name + "_"), (service, raw)
            evidence[service] = {"id": cid[:12], "health": raw[0], "volume": raw[1]}
        event("HEALTH", stage=stage, project=self.name, **evidence)
        return evidence

    def up(self, *extra, target=None):
        try:
            self.compose("up", "-d", "--no-build", "--wait", "--wait-timeout", "100", *extra, target=target)
        except RuntimeError:
            diagnostics = self.compose("logs", "--no-color", check=False)
            (self.work / f"{self.name}-startup.log").write_bytes(diagnostics.stdout + diagnostics.stderr)
            raise

    def request(self, method, path, expected, *, token=None, body=None, content_type="application/json", label=None):
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        headers = {"Content-Type": content_type}
        if token:
            headers["Authorization"] = "Bearer " + token
        request = urllib.request.Request(f"http://127.0.0.1:{self.app_port}{path}", data=body, headers=headers, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=30)
        except urllib.error.HTTPError as exc:
            response = exc
        with response:
            assert response.status == expected, (method, path.split("?")[0], expected, response.status)
            result = json.loads(response.read())
        if label:
            event("HTTP", stage=label, method=method, status=expected)
        return result


def version(p, db=None):
    return p.sql("SELECT max(version::int) FROM flyway_schema_history WHERE success;", db)


def startup(p, stage, expected):
    evidence = p.health(stage)
    assert p.request("GET", "/api/health", 200, label=stage + "-health")["status"] == "UP"
    assert version(p) == str(expected)
    assert p.sql("SELECT count(*) FROM pg_extension WHERE extname='vector';") == "1"
    event("FLYWAY", project=p.name, stage=stage, version=expected, pgvector=True)
    return evidence


def login(p, username, password, label):
    return p.request("POST", "/api/auth/login", 200, body={"username": username, "password": password}, label=label)["accessToken"]


def demo(p):
    request = p.request
    user_password = secrets.token_hex(18)
    earliest = dt.datetime.now(dt.timezone.utc) - dt.timedelta(seconds=5)
    admin = login(p, "fixture-admin", p.password, "admin-login")
    admin_id = request("GET", "/api/users/me", 200, token=admin, label="admin-identity")["id"]
    customer_id = request("POST", "/api/users", 201, token=admin,
                          body={"username": "fixture-customer", "password": user_password}, label="create-customer")["id"]
    agent_id = request("POST", "/api/users", 201, token=admin,
                       body={"username": "fixture-agent", "password": user_password}, label="create-agent-user")["id"]
    request("PUT", f"/api/users/{agent_id}/roles", 200, token=admin, body={"roles": ["AGENT"]}, label="grant-agent-role")
    customer = login(p, "fixture-customer", user_password, "customer-login")
    agent = login(p, "fixture-agent", user_password, "agent-login")
    ticket = request("POST", "/api/tickets", 201, token=customer, label="customer-create-ticket", body={
        "product": "合成服务", "category": "ACCOUNT_LOGIN", "title": "合成：无法登录", "description": "忘记登录口令，怎样重设？",
        "priority": "MEDIUM",
    })
    ticket_id = ticket["id"]
    assert ticket["status"] == "PENDING_ASSIGNMENT"
    path = f"/api/tickets/{ticket_id}"
    assigned = request("POST", path + "/assign", 200, token=admin, body={"assigneeId": agent_id}, label="admin-assign")
    assert assigned["status"] == "PENDING" and assigned["assigneeId"] == agent_id
    assert request("POST", path + "/start", 200, token=agent, label="agent-start")["status"] == "IN_PROGRESS"

    boundary = "week6-synthetic-fixture"
    multipart = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.md\"\r\n"
                 "Content-Type: text/markdown\r\n\r\n").encode() + FILE_BYTES + f"\r\n--{boundary}--\r\n".encode()
    doc = request("POST", "/api/knowledge/documents", 201, token=admin, body=multipart,
                  content_type="multipart/form-data; boundary=" + boundary, label="admin-upload")
    assert doc["status"] == "READY" and doc["chunkCount"] >= 1
    generated = request("POST", path + "/ai-suggestions", 201, token=agent, label="agent-generate-suggestion")
    assert generated["result"] == "GENERATED" and generated["content"] == PASSWORD_REPLY
    assert generated["citations"][0]["documentId"] == doc["id"]
    assert generated["citations"][0]["excerpt"]
    reply = request("POST", path + "/messages", 201, token=agent,
                    body={"suggestionId": generated["id"], "content": EDITED_REPLY}, label="agent-edit-and-send")
    assert reply["suggestionId"] == generated["id"]
    assert request("GET", path, 200, token=customer, label="waiting-customer")["status"] == "WAITING_CUSTOMER"
    assert request("POST", path + "/confirm", 200, token=customer, label="customer-confirm")["status"] == "RESOLVED"

    query = urllib.parse.urlencode(dict(actorId=admin_id, action="ASSIGN_TICKET", targetType="TICKET", targetId=ticket_id,
                                        timeFrom=earliest.isoformat(), timeTo=(dt.datetime.now(dt.timezone.utc) + dt.timedelta(seconds=5)).isoformat(),
                                        page=1, size=5))
    audit_path = "/api/audit-logs?" + query
    audits = request("GET", audit_path, 200, token=admin, label="admin-filtered-audit")
    assert audits["total"] == 1 and len(audits["items"]) == 1
    row = audits["items"][0]
    assert (row["actorId"], row["action"], row["targetType"], row["targetId"], row["outcome"]) == (
        admin_id, "ASSIGN_TICKET", "TICKET", ticket_id, "SUCCESS")
    assert row["detail"] == {"ticketNo": ticket["ticketNo"], "assigneeId": agent_id, "fromStatus": "PENDING_ASSIGNMENT", "toStatus": "PENDING"}
    request("GET", audit_path, 403, token=agent, label="agent-audit-denied")
    request("GET", audit_path, 403, token=customer, label="customer-audit-denied")
    request("GET", audit_path, 401, label="anonymous-audit-denied")
    event("DEMO", model="offline HTTPS", ticket_id=ticket_id, ticket_no=ticket["ticketNo"], doc_id=doc["id"],
          customer_id=customer_id, user_status="RESOLVED", audit_id=row["id"], audit_total=audits["total"],
          suggestion_id=generated["id"], message_id=reply["id"], citations=len(generated["citations"]))
    return {"ticket_id": ticket_id, "ticket_no": ticket["ticketNo"], "doc_id": doc["id"],
            "reply_id": reply["id"], "suggestion_id": generated["id"], "citations": generated["citations"],
            "user_password": user_password}


def snapshot(p, reference, stage):
    token = login(p, "fixture-agent", reference["user_password"], stage + "-agent-login")
    path = f"/api/tickets/{reference['ticket_id']}"
    ticket = p.request("GET", path, 200, token=token, label=stage + "-ticket-read")
    assert ticket["status"] == "RESOLVED" and ticket["ticketNo"] == reference["ticket_no"]
    messages = p.request("GET", path + "/messages", 200, token=token, label=stage + "-reply-read")
    reply = next(message for message in messages if message["id"] == reference["reply_id"])
    assert reply["suggestionId"] == reference["suggestion_id"] and reply["content"] == EDITED_REPLY
    suggestions = p.request("GET", path + "/ai-suggestions", 200, token=token, label=stage + "-citation-trace")
    suggestion = next(item for item in suggestions["items"] if item["id"] == reply["suggestionId"])
    assert suggestion["feedback"] == "MODIFIED" and suggestion["citations"] == reference["citations"]
    doc_id = int(reference["doc_id"])
    key, db_hash = p.sql(f"SELECT storage_key, content_sha256 FROM knowledge_document WHERE id = {doc_id};").split("|")
    assert re.fullmatch(r"[A-Za-z0-9._/-]+", key) and not key.startswith("/") and ".." not in key.split("/")
    storage_hash = p.compose("exec", "-T", "app", "sha256sum", "/data/uploads/" + key).stdout.decode().split()[0]
    assert storage_hash == db_hash == FILE_SHA
    event("SNAPSHOT", stage=stage, ticket=reference["ticket_no"], status="RESOLVED", reply=reply["id"],
          suggestion=suggestion["id"], feedback=suggestion["feedback"], source_doc=doc_id,
          citations=len(suggestion["citations"]), sha256=storage_hash)


def backup_restore(main, restore, work, reference):
    dump, files = work / "database.dump", work / "uploads.tar"
    main.compose("stop", "app")  # quiesce application writers for a consistent pair
    with dump.open("wb") as dest:
        main.compose("exec", "-T", "postgres", "pg_dump", "-U", "fixture_user", "-Fc", main.db, stdout=dest)
    with files.open("wb") as dest:
        main.compose("run", "--rm", "--no-deps", "-T", "--user", "0:0", "--entrypoint", "tar", "app",
                     "-C", "/data/uploads", "-cf", "-", ".", stdout=dest)
    assert dump.read_bytes().startswith(b"PGDMP")
    with tarfile.open(files) as archive:
        assert FILE_SHA in [hashlib.sha256(archive.extractfile(member).read()).hexdigest()
                            for member in archive.getmembers() if member.isfile()]
    event("BACKUP", database_bytes=dump.stat().st_size, upload_archive_bytes=files.stat().st_size, external_to_repo=True)

    restore.up("postgres")
    assert restore.sql("SELECT to_regclass('public.flyway_schema_history') IS NULL;") == "t"
    restore.compose("exec", "-T", "postgres", "pg_restore", "-U", "fixture_user", "-d", restore.db,
                    "--exit-on-error", "--single-transaction", "--no-owner", "--no-privileges", data=dump.read_bytes())
    restore.compose("run", "--rm", "--no-deps", "-T", "--user", "0:0", "--entrypoint", "tar", "app",
                    "--numeric-owner", "-C", "/data/uploads", "-xf", "-", data=files.read_bytes())
    restore.up()
    startup(restore, "restore-new-volumes", 11)
    snapshot(restore, reference, "after-restore")


def legacy_upgrade(p, work):
    p.up(target="9")
    startup(p, "legacy-before-upgrade", 9)
    p.compose("stop", "app")
    # Synthetic historical records intentionally inserted only for migration tests, never for the HTTP demo.
    p.sql("""
    INSERT INTO app_user(id, username, password_hash) VALUES(201, 'legacy-customer', repeat('x', 60)), (202, 'legacy-agent', repeat('y', 60));
    INSERT INTO ticket(id, product, category, title, description, priority, customer_id) VALUES
        (301, 'fixture', 'ACCOUNT_LOGIN', 'legacy 1', 'fixture', 'MEDIUM', 201),
        (302, 'fixture', 'ACCOUNT_LOGIN', 'legacy 2', 'fixture', 'MEDIUM', 201);
    INSERT INTO ai_suggestion(id,ticket_id,generator_id,query_text,content,embedding_model,chat_model,top_k,threshold,result)
        VALUES (401,301,202,'legacy query','legacy draft','fixture','fixture',3,0.68,'GENERATED');
    INSERT INTO ticket_message(id,ticket_id,sender_id,sender_type,content,suggestion_id)
        VALUES (501,301,202,'AGENT','legacy reply',401);
    """)
    check_sql = PREFLIGHT.read_text(encoding="utf-8")

    def preflight(db):
        return {name: int(count) for name, count in (line.split("|") for line in p.sql(check_sql, db).splitlines())}

    stats = preflight(p.db)
    assert stats == dict(non_agent=0, cross_ticket=0, duplicate=0, orphan=0)
    event("PREFLIGHT", dataset="clean-v9", **stats)
    cases = {
        "non_agent": ("UPDATE ticket_message SET sender_type='CUSTOMER', sender_id=201 WHERE id=501;", "ck_ticket_message_suggestion_sender"),
        "cross_ticket": ("UPDATE ticket_message SET ticket_id=302 WHERE id=501;", "fk_ticket_message_suggestion"),
        "duplicate": ("INSERT INTO ticket_message(ticket_id,sender_id,sender_type,content,suggestion_id) VALUES(301,202,'AGENT','duplicate link',401);", "uk_ticket_message_suggestion"),
        "orphan": ("UPDATE ticket_message SET suggestion_id=99999 WHERE id=501;", "fk_ticket_message_suggestion"),
    }
    for name, (mutation, constraint) in cases.items():
        db = "case_" + name
        p.sql(f"CREATE DATABASE {db} TEMPLATE {p.db};", "postgres")
        p.sql(mutation, db)
        counts = preflight(db)
        assert counts == {key: int(key == name) for key in cases}, counts
        result = p.compose("run", "--rm", "--no-deps", "-T", "-e", "DB_NAME=" + db, "app", check=False)
        output = (result.stdout + result.stderr).decode(errors="replace")
        (work / f"migration-{name}.log").write_text(output, encoding="utf-8")
        assert result.returncode != 0 and constraint in output and version(p, db) == "9", (name, result.returncode)
        assert preflight(db) == counts
        assert p.sql("SELECT count(*) FROM information_schema.columns WHERE table_name='ai_suggestion' AND column_name='feedback';", db) == "0"
        event("PREFLIGHT_BLOCKED", dataset=name, constraint=constraint, findings=counts, exit=result.returncode, remaining_version=9)

    p.up("--force-recreate", "app", target="latest")
    startup(p, "legacy-after-upgrade", 11)
    assert p.sql("SELECT string_agg(version, ',' ORDER BY version::int) FROM flyway_schema_history WHERE version::int >= 9 AND success;") == "9,10,11"
    assert p.sql("SELECT m.ticket_id, m.suggestion_id FROM ticket_message m JOIN ai_suggestion s ON (m.ticket_id,m.suggestion_id)=(s.ticket_id,s.id) WHERE m.id=501;") == "301|401"
    assert p.sql("SELECT count(*) FROM ticket WHERE id IN (301, 302);") == "2"
    event("LEGACY_UPGRADE", from_version=9, to_version=11, applied=[10, 11], preserved_tickets=2,
          preserved_link={"ticket": 301, "message": 501, "suggestion": 401})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--stub-image", default="python:3.12-alpine")
    args = parser.parse_args()
    work = Path(tempfile.mkdtemp(prefix="zhishu-week6-")).resolve()
    if work.is_relative_to(ROOT):
        raise RuntimeError("test credentials and archives must stay outside the repository")
    prefix = "week6-" + secrets.token_hex(4)
    stub = write_fixture(work, args.openssl, args.stub_image)
    ports = free_ports(6)
    active = [Project(prefix + "-" + name, work, stub, ports[i:i + 2], init=name == "main")
              for i, name in zip((0, 2, 4), ("main", "restore", "legacy"))]
    event("ACCEPTANCE_START", project_prefix=prefix, backup_location="external temporary directory", model="offline HTTPS")
    primary, restore, legacy = active
    try:
        primary.compose("config", "--quiet")
        primary.compose("build", "app", timeout=300)
        primary.up()
        before = startup(primary, "empty-to-current", 11)
        assert primary.sql("SELECT count(*) FROM flyway_schema_history WHERE success;") == "11"
        reference = demo(primary)
        snapshot(primary, reference, "before-recreate")
        primary.up("--force-recreate")
        after = startup(primary, "recreated-containers", 11)
        for service in before:
            assert before[service]["id"] != after[service]["id"] and before[service]["volume"] == after[service]["volume"]
        snapshot(primary, reference, "after-recreate")
        backup_restore(primary, restore, work, reference)
        legacy_upgrade(legacy, work)
        event("ACCEPTANCE_PASS", scenarios=["health", "http", "recreate", "backup-restore", "v9-upgrade", "v10-guards"])
    except Exception:
        for p in active:
            diagnostics = p.compose("logs", "--no-color", check=False)
            (work / f"{p.name}-diagnostics.log").write_bytes(diagnostics.stdout + diagnostics.stderr)
        raise
    finally:
        # Only our isolated project containers/networks. Keep named volumes for review; never use down -v.
        for p in reversed(active):
            result = p.compose("down", "--remove-orphans", check=False)
            event("STOP_PROJECT", name=p.name, exit=result.returncode, volumes_retained=True)


if __name__ == "__main__":
    main()
