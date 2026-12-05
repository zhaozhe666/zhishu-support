package com.zhishu.support.audit;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=test", "app.ticket.auto-close.enabled=false",
        "app.admin-init.enabled=true", "app.admin-init.username=supplement-startup-admin",
        "app.admin-init.password=synthetic-startup-secret"
})
@Testcontainers(disabledWithoutDocker = true)
class SupplementalAuditTests {
    private static final String USERS = "/api/users";
    private static final String TICKETS = "/api/tickets";
    private static final String DOCS = "/api/knowledge/documents";
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String TITLE = "SENTINEL_SUPPLEMENT_TICKET_TITLE";
    private static final String DESCRIPTION = "SENTINEL_SUPPLEMENT_TICKET_DESCRIPTION";
    private static final String SUPPLEMENT = "SENTINEL_CUSTOMER_MESSAGE_CONTENT";
    private static final String REOPEN = "SENTINEL_REOPEN_MESSAGE_CONTENT";
    private static final String REPLY = "SENTINEL_AGENT_REPLY_CONTENT";
    private static final String DOC_CONTENT = "SENTINEL_SUPPLEMENT_DOCUMENT_CONTENT";
    private static final String DOC_NAME = "SENTINEL_SUPPLEMENT_DOCUMENT_NAME.txt";
    @TempDir static Path uploads;

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.knowledge.import.storage-root", () -> uploads.toString());
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private JwtService jwt;
    @Autowired private UserService users;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoBean private KnowledgeEmbeddingClient embedding;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void creationAndBothCustomerMessageSourcesAreVisibleWithoutCustomerText() throws Exception {
        var admin = actor("ADMIN");
        var agent = actor("AGENT");
        var customer = actor("CUSTOMER");
        var other = actor("CUSTOMER");
        var ticketRequest = Map.of("product", "Synthetic product", "category", "ACCOUNT_LOGIN", "title", TITLE,
                "description", DESCRIPTION, "priority", "MEDIUM");
        long before = auditCount("CREATE_TICKET");
        call("POST", TICKETS, agent, ticketRequest, 403);
        assertThat(auditCount("CREATE_TICKET")).isEqualTo(before);

        var created = call("POST", TICKETS, customer, ticketRequest, 201);
        long id = created.path("id").asLong();
        var stored = jdbc.queryForMap("SELECT ticket_no, status FROM ticket WHERE id = ?", id);
        assertThat(stored.get("status")).isEqualTo("PENDING_ASSIGNMENT");
        var creation = auditItem(query(admin, "CREATE_TICKET", "TICKET", id), customer, "CREATE_TICKET", "TICKET", id,
                Map.of("ticketNo", stored.get("ticket_no"), "status", stored.get("status")));
        String path = TICKETS + "/" + id;
        call("POST", path + "/assign", admin, Map.of("assigneeId", agent.id()), 200);
        call("POST", path + "/start", agent, null, 200);
        call("POST", path + "/messages", agent, Map.of("content", REPLY), 201);
        call("POST", path + "/messages", other, Map.of("content", SUPPLEMENT), 404);
        assertThat(query(admin, "ADD_CUSTOMER_MESSAGE", "TICKET", id)).isEmpty();
        long message = call("POST", path + "/messages", customer, Map.of("content", SUPPLEMENT), 201).path("id").asLong();
        call("POST", path + "/messages", agent, Map.of("content", REPLY), 201);
        call("POST", path + "/confirm", customer, null, 200);
        call("POST", path + "/reopen", customer, Map.of("content", REOPEN), 200);
        long reopenMessage = jdbc.queryForObject("""
                SELECT id FROM ticket_message WHERE ticket_id = ? AND sender_id = ? AND sender_type = 'CUSTOMER' AND content = ?
                """, Long.class, id, customer.id(), REOPEN);
        var messages = query(admin, "ADD_CUSTOMER_MESSAGE", "TICKET", id);
        assertThat(messages.size()).isEqualTo(2);
        var reopen = assertItem(messages.get(0), customer, "ADD_CUSTOMER_MESSAGE", "TICKET", id,
                Map.of("messageId", reopenMessage, "trigger", "REOPEN"));
        assertItem(messages.get(1), customer, "ADD_CUSTOMER_MESSAGE", "TICKET", id,
                Map.of("messageId", message, "trigger", "SUPPLEMENT"));
        assertThat(query(admin, "CHANGE_TICKET_STATUS", "TICKET", id).valueStream()
                .filter(item -> item.at("/detail/fromStatus").asText().equals("RESOLVED")))
                .singleElement().satisfies(item -> assertItem(item, customer, "CHANGE_TICKET_STATUS", "TICKET", id,
                        Map.of("ticketNo", stored.get("ticket_no"), "fromStatus", "RESOLVED", "toStatus", "IN_PROGRESS")));
        assertNoSensitiveData(TITLE, DESCRIPTION, SUPPLEMENT, REOPEN, REPLY, JWT_SECRET, admin.token());
        System.out.printf("WEEK6_SUPPLEMENT_TICKET create=%s reopen=%s%n", creation, reopen);
    }

    @Test
    void adminAccountCreationRolesAndStatusAreVisibleAndNoOpsDoNotAudit() throws Exception {
        var admin = actor("ADMIN");
        var otherAdmin = actor("ADMIN");
        var customer = actor("CUSTOMER");
        long startup = jdbc.queryForObject("SELECT id FROM app_user WHERE username = 'supplement-startup-admin'", Long.class);
        assertThat(query(admin, "CREATE_USER", "USER", startup)).isEmpty();

        String username = "SENTINEL-user-" + UUID.randomUUID();
        String password = "SENTINEL_SUPPLEMENT_ACCOUNT_PASSWORD";
        var accountRequest = Map.of("username", username, "password", password);
        long before = auditCount("CREATE_USER");
        call("POST", USERS, customer, accountRequest, 403);
        assertThat(auditCount("CREATE_USER")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username = ?", Long.class, username)).isZero();
        long id = call("POST", USERS, admin, accountRequest, 201).path("id").asLong();
        call("POST", USERS, admin, accountRequest, 409);
        var creation = auditItem(query(admin, "CREATE_USER", "USER", id), admin, "CREATE_USER", "USER", id,
                Map.of("roles", List.of("CUSTOMER"), "status", "ENABLED"));
        assertThat(roles(id)).containsExactly("CUSTOMER");
        assertThat(accountStatus(id)).isEqualTo("ENABLED");

        String rolePath = USERS + "/" + id + "/roles";
        var change = Map.of("roles", List.of("CUSTOMER", "AGENT"));
        call("PUT", rolePath, customer, change, 403);
        assertThat(query(admin, "CHANGE_USER_ROLES", "USER", id)).isEmpty();
        call("PUT", rolePath, admin, change, 200);
        call("PUT", rolePath, otherAdmin, Map.of("roles", List.of("AGENT", "CUSTOMER", "AGENT")), 200);
        call("PUT", rolePath, admin, change, 200);
        var role = auditItem(query(admin, "CHANGE_USER_ROLES", "USER", id), admin, "CHANGE_USER_ROLES", "USER", id,
                Map.of("fromRoles", List.of("CUSTOMER"), "toRoles", List.of("AGENT", "CUSTOMER")));
        assertThat(roles(id)).containsExactly("AGENT", "CUSTOMER");

        String statusPath = USERS + "/" + id + "/status";
        call("PUT", statusPath, customer, Map.of("status", "DISABLED"), 403);
        assertThat(query(admin, "CHANGE_USER_STATUS", "USER", id)).isEmpty();
        call("PUT", statusPath, admin, Map.of("status", "DISABLED"), 200);
        assertThat(accountStatus(id)).isEqualTo("DISABLED");
        call("PUT", statusPath, otherAdmin, Map.of("status", "DISABLED"), 200);
        call("PUT", statusPath, otherAdmin, Map.of("status", "ENABLED"), 200);
        call("PUT", statusPath, admin, Map.of("status", "ENABLED"), 200);
        assertThat(accountStatus(id)).isEqualTo("ENABLED");
        var status = query(admin, "CHANGE_USER_STATUS", "USER", id);
        assertThat(status.size()).isEqualTo(2);
        assertItem(status.get(1), admin, "CHANGE_USER_STATUS", "USER", id, Map.of("fromStatus", "ENABLED", "toStatus", "DISABLED"));
        assertItem(status.get(0), otherAdmin, "CHANGE_USER_STATUS", "USER", id, Map.of("fromStatus", "DISABLED", "toStatus", "ENABLED"));

        String hash = jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id = ?", String.class, id);
        assertNoSensitiveData(username, password, hash, "synthetic-startup-secret", admin.token());
        System.out.printf("WEEK6_SUPPLEMENT_USER create=%s roles=%s%n", creation, role);
    }

    @Test
    void documentToggleAuditsRealChangesSeparatelyFromUpload() throws Exception {
        var admin = actor("ADMIN");
        var operator = actor("ADMIN");
        var agent = actor("AGENT");
        var vector = new float[2048];
        vector[0] = 1;
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenReturn(List.of(vector));
        long id = upload(admin);
        String toggle = DOCS + "/" + id + "/status";
        call("PUT", toggle, agent, Map.of("enabled", false), 403);
        call("PUT", toggle, admin, Map.of("enabled", true), 200);
        assertThat(query(admin, "CHANGE_DOCUMENT_STATUS", "DOCUMENT", id)).isEmpty();
        call("PUT", toggle, operator, Map.of("enabled", false), 200);
        assertThat(documentStatus(id)).isEqualTo("DISABLED");
        call("PUT", toggle, admin, Map.of("enabled", false), 200);
        call("PUT", toggle, admin, Map.of("enabled", true), 200);
        call("PUT", toggle, operator, Map.of("enabled", true), 200);
        assertThat(documentStatus(id)).isEqualTo("READY");
        var events = query(admin, "CHANGE_DOCUMENT_STATUS", "DOCUMENT", id);
        assertThat(events.size()).isEqualTo(2);
        assertItem(events.get(1), operator, "CHANGE_DOCUMENT_STATUS", "DOCUMENT", id,
                Map.of("fromStatus", "READY", "toStatus", "DISABLED"));
        assertItem(events.get(0), admin, "CHANGE_DOCUMENT_STATUS", "DOCUMENT", id,
                Map.of("fromStatus", "DISABLED", "toStatus", "READY"));
        assertThat(query(admin, "UPLOAD_DOCUMENT", "DOCUMENT", id).size()).isEqualTo(1);
        assertNoSensitiveData(DOC_NAME, DOC_CONTENT);
    }

    @Test
    void writtenAccountStatusAndSuccessAuditBothRollBackBeforeCommit() throws Exception {
        var admin = actor("ADMIN");
        var customer = actor("CUSTOMER");
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.executeWithoutResult(transaction -> {
            users.setUserStatus(admin.identity(), customer.id(), new UpdateUserStatusRequest("DISABLED"));
            assertThat(accountStatus(customer.id())).isEqualTo("DISABLED");
            assertThat(jdbc.queryForList("""
                    SELECT detail FROM audit_log WHERE actor_id = ? AND action = 'CHANGE_USER_STATUS'
                        AND target_type = 'USER' AND target_id = ? AND outcome = 'SUCCESS'
                    """, String.class, admin.id(), customer.id()).stream().map(json::readTree))
                    .containsExactly(json.readTree("{\"fromStatus\":\"ENABLED\",\"toStatus\":\"DISABLED\"}"));
            throw new IllegalStateException("synthetic failure after status and success audit write");
        })).isInstanceOf(IllegalStateException.class).hasMessage("synthetic failure after status and success audit write");
        assertThat(accountStatus(customer.id())).isEqualTo("ENABLED");
        assertThat(query(admin, "CHANGE_USER_STATUS", "USER", customer.id())).isEmpty();
    }

    @Test
    void concurrentStatusChangesUsePreviousCommittedValueInAudit() throws Exception {
        var first = actor("ADMIN");
        var second = actor("ADMIN");
        var target = actor("CUSTOMER");
        var tx = new TransactionTemplate(transactions);
        var firstWritten = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var disable = executor.submit(() -> tx.executeWithoutResult(transaction -> {
                users.setUserStatus(first.identity(), target.id(), new UpdateUserStatusRequest("DISABLED"));
                firstWritten.countDown();
                await(allowCommit);
            }));
            await(firstWritten);
            var enable = executor.submit(() -> call("PUT", USERS + "/" + target.id() + "/status", second,
                    Map.of("status", "ENABLED"), 200));
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            boolean blocked = false;
            while (System.nanoTime() < deadline && !enable.isDone()) {
                blocked = jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = current_database()
                          AND pid <> pg_backend_pid() AND query LIKE '%FOR NO KEY UPDATE%'
                          AND cardinality(pg_blocking_pids(pid)) > 0)
                        """, Boolean.class);
                if (blocked) break;
                Thread.sleep(20);
            }
            assertThat(blocked).as("second writer must wait for first transaction's account lock").isTrue();
            assertThat(accountStatus(target.id())).isEqualTo("ENABLED");
            allowCommit.countDown();
            disable.get(10, TimeUnit.SECONDS);
            assertThat(enable.get(10, TimeUnit.SECONDS).path("status").asText()).isEqualTo("ENABLED");
        } finally {
            allowCommit.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }

        assertThat(accountStatus(target.id())).isEqualTo("ENABLED");
        var events = query(first, "CHANGE_USER_STATUS", "USER", target.id());
        assertThat(events.size()).isEqualTo(2);
        assertItem(events.get(1), first, "CHANGE_USER_STATUS", "USER", target.id(),
                Map.of("fromStatus", "ENABLED", "toStatus", "DISABLED"));
        assertItem(events.get(0), second, "CHANGE_USER_STATUS", "USER", target.id(),
                Map.of("fromStatus", "DISABLED", "toStatus", "ENABLED"));
        System.out.printf("WEEK6_SUPPLEMENT_STATUS first=%s second=%s%n", events.get(1), events.get(0));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for transaction", ex);
        }
    }

    private JsonNode query(Actor admin, String action, String type, long id) throws Exception {
        var result = call("GET", "/api/audit-logs?action=" + action + "&targetType=" + type + "&targetId=" + id,
                admin, null, 200);
        var items = result.path("items");
        assertThat(items.isArray()).isTrue();
        assertThat(result.path("total").asInt()).isEqualTo(items.size());
        return items;
    }

    private JsonNode auditItem(JsonNode items, Actor actor, String action, String type, long id, Map<String, ?> detail) {
        assertThat(items.size()).isEqualTo(1);
        return assertItem(items.get(0), actor, action, type, id, detail);
    }

    private JsonNode assertItem(JsonNode item, Actor actor, String action, String type, long id, Map<String, ?> detail) {
        assertThat(item.path("actorId").asLong()).isEqualTo(actor.id());
        assertThat(item.path("action").asText()).isEqualTo(action);
        assertThat(item.path("targetType").asText()).isEqualTo(type);
        assertThat(item.path("targetId").asLong()).isEqualTo(id);
        assertThat(item.path("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(item.path("detail")).isEqualTo(json.readTree(json.writeValueAsString(detail)));
        return item;
    }

    private void assertNoSensitiveData(String... values) {
        assertThat(jdbc.queryForList("SELECT row_to_json(audit_log)::text FROM audit_log", String.class))
                .allSatisfy(row -> assertThat(row).doesNotContain(values));
    }

    private long auditCount(String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ?", Long.class, action);
    }

    private String accountStatus(long id) {
        return jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, id);
    }

    private String documentStatus(long id) {
        return jdbc.queryForObject("SELECT status FROM knowledge_document WHERE id = ?", String.class, id);
    }

    private List<String> roles(long id) {
        return jdbc.queryForList("SELECT r.code FROM role r JOIN user_role u ON r.id = u.role_id WHERE u.user_id = ? ORDER BY r.code",
                String.class, id);
    }

    private Actor actor(String role) {
        var user = new AppUser();
        user.setUsername("supp-audit-" + UUID.randomUUID());
        user.setId(jdbc.queryForObject("INSERT INTO app_user(username, password_hash) VALUES (?, ?) RETURNING id",
                Long.class, user.getUsername(), "$2a$10$" + "a".repeat(53)));
        assertThat(jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code=?",
                user.getId(), role)).isEqualTo(1);
        return new Actor(new LoginUser(user.getId(), user.getUsername(), List.of(role)), SessionJwtFixtures.issue(jdbc, jwt, user, List.of()));
    }

    private JsonNode call(String method, String path, Actor actor, Map<String, ?> body, int status) throws Exception {
        return call(method, path, actor, body == null ? null : json.writeValueAsString(body), "application/json", status);
    }

    private long upload(Actor admin) throws Exception {
        String boundary = "week6-supplement-audit";
        String content = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + DOC_NAME
                + "\"\r\nContent-Type: text/plain\r\n\r\n" + DOC_CONTENT + "\r\n--" + boundary + "--\r\n";
        return call("POST", DOCS, admin, content, "multipart/form-data; boundary=" + boundary, 201).path("id").asLong();
    }

    private JsonNode call(String method, String path, Actor actor, String body, String contentType, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + actor.token())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) request.header("Content-Type", contentType);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private record Actor(LoginUser identity, String token) {
        long id() { return identity.userId(); }
    }
}
