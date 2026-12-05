package com.zhishu.support.user;

import com.zhishu.support.auth.PostgresTestTarget;
import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=test", "app.admin-init.enabled=false", "app.ticket.auto-close.enabled=false"
})
@EnabledIf(value = "postgresAvailable", disabledReason = "No explicit local PostgreSQL target and Docker is unavailable")
class LastEnabledAdminTests {
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String CONFLICT_DETAIL = "必须保留至少一名启用的管理员";

    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    static boolean postgresAvailable() {
        return PostgresTestTarget.available();
    }

    @AfterAll
    static void stopPostgres() {
        PostgresTestTarget.stop(postgres);
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        PostgresTestTarget.configure(registry, postgres);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private ObjectMapper json;
    @Autowired private JwtService jwt;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void clearFixtures() {
        // Only the dedicated container or explicitly selected isolated auth_ test schema is cleared.
        if (PostgresTestTarget.localConfigured()) {
            assertThat(jdbc.queryForObject("SELECT current_schema()", String.class))
                    .isEqualTo(System.getProperty("auth.test.schema"));
        }
        jdbc.update("DELETE FROM ticket_history");
        jdbc.update("DELETE FROM ticket_message");
        jdbc.update("DELETE FROM ticket");
        jdbc.update("DELETE FROM audit_log");
        // user_role, auth_session and auth_refresh_token use cascading foreign keys.
        jdbc.update("DELETE FROM app_user");
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void rejectsRemovalOfLastEnabledAdminEvenWithDisabledAdmin(Operation operation) throws Exception {
        var last = user("ENABLED", "ADMIN", "CUSTOMER");
        var disabled = user("DISABLED", "ADMIN");
        assertThat(enabledAdmins()).containsExactly(last.id());

        var response = http.send(removal(last, operation), HttpResponse.BodyHandlers.ofString());
        assertConflict(response, last, operation);
        assertUnchanged(last, operation);
        assertThat(enabledAdmins()).containsExactly(last.id());
        assertThat(status(disabled)).isEqualTo("DISABLED");
        assertThat(roles(disabled)).containsExactly("ADMIN");
        assertThat(auditCount(last, operation)).isZero();
        System.out.printf("WEEK6_LAST_ADMIN_SINGLE operation=%s http=%d remaining=%s%n",
                operation, response.statusCode(), enabledAdmins());
    }

    @ParameterizedTest
    @EnumSource(Race.class)
    void concurrentRemovalsOfDifferentAdminsCommitExactlyOne(Race race) throws Exception {
        var first = user("ENABLED", "ADMIN", "CUSTOMER");
        var second = user("ENABLED", "ADMIN", "CUSTOMER");
        assertThat(enabledAdmins()).containsExactly(first.id(), second.id());

        HttpResponse<String> resultA;
        HttpResponse<String> resultB;
        // 第三个独立连接持有共享锁，直到 pg_stat_activity 证明两笔 HTTP 各自的事务都在等锁。
        // 两个请求在两个管理员都有效时通过鉴权，而且目标不是同一用户行。
        try (var gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            try {
                try (var sql = gate.createStatement();
                     var row = sql.executeQuery("SELECT id FROM role WHERE code = 'ADMIN' FOR NO KEY UPDATE")) {
                    assertThat(row.next()).isTrue();
                }
                var pendingA = http.sendAsync(removal(first, race.a), HttpResponse.BodyHandlers.ofString());
                var pendingB = http.sendAsync(removal(second, race.b), HttpResponse.BodyHandlers.ofString());
                awaitTwoBlockedTransactions();
                assertThat(pendingA.isDone()).isFalse();
                assertThat(pendingB.isDone()).isFalse();
                assertThat(enabledAdmins()).containsExactly(first.id(), second.id());
                gate.commit();
                resultA = pendingA.get(10, TimeUnit.SECONDS);
                resultB = pendingB.get(10, TimeUnit.SECONDS);
            } finally {
                gate.rollback();
            }
        }

        assertThat(List.of(resultA.statusCode(), resultB.statusCode())).containsExactlyInAnyOrder(200, 409);
        verifyOutcome(resultA, first, race.a);
        verifyOutcome(resultB, second, race.b);
        var survivors = enabledAdmins();
        assertThat(survivors).containsExactly(resultA.statusCode() == 409 ? first.id() : second.id());
        System.out.printf("WEEK6_LAST_ADMIN_RACE scenario=%s a=%s:%d b=%s:%d remaining=%s%n",
                race, race.a, resultA.statusCode(), race.b, resultB.statusCode(), survivors);
    }

    @Test
    void ordinaryChangesAndAdminChangesWithAnotherEnabledAdminStillWork() throws Exception {
        var admin = user("ENABLED", "ADMIN");
        var regular = user("ENABLED", "CUSTOMER");
        var disabledAdmin = user("DISABLED", "ADMIN");
        assertThat(enabledAdmins()).containsExactly(admin.id());

        expectOk(edit(admin, regular, "roles", "{\"roles\":[\"AGENT\"]}"));
        expectOk(edit(admin, regular, "status", "{\"status\":\"DISABLED\"}"));
        assertThat(status(regular)).isEqualTo("DISABLED");
        assertThat(roles(regular)).containsExactly("AGENT");
        // 从禁用账号移除 ADMIN 不会减少启用管理员；只剩一个管理员时也允许保留 ADMIN 的角色调整。
        expectOk(edit(admin, disabledAdmin, "roles", "{\"roles\":[\"CUSTOMER\"]}"));
        assertThat(roles(disabledAdmin)).containsExactly("CUSTOMER");
        expectOk(edit(admin, admin, "roles", "{\"roles\":[\"ADMIN\",\"AGENT\"]}"));
        assertThat(enabledAdmins()).containsExactly(admin.id());
        // A real self-role change revokes the acting session as well.
        admin = withNewSession(admin);

        var other = user("ENABLED", "ADMIN", "CUSTOMER");
        expectOk(edit(admin, other, "status", "{\"status\":\"DISABLED\"}"));
        assertThat(enabledAdmins()).containsExactly(admin.id());
        expectOk(edit(admin, other, "status", "{\"status\":\"ENABLED\"}"));
        expectOk(edit(admin, other, "roles", "{\"roles\":[\"CUSTOMER\"]}"));
        assertThat(roles(other)).containsExactly("CUSTOMER");
        assertThat(enabledAdmins()).containsExactly(admin.id());
    }

    private void awaitTwoBlockedTransactions() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        int blocked = 0;
        while (System.nanoTime() < deadline) {
            blocked = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND pid <> pg_backend_pid()
                      AND wait_event_type = 'Lock' AND cardinality(pg_blocking_pids(pid)) > 0
                      AND query LIKE '%FROM role WHERE code = ''ADMIN'' FOR NO KEY UPDATE%'
                    """, Integer.class);
            if (blocked == 2) return;
            Thread.sleep(20);
        }
        assertThat(blocked).as("distinct database sessions waiting at the common ADMIN row").isEqualTo(2);
    }

    private void verifyOutcome(HttpResponse<String> response, Actor target, Operation operation) {
        if (response.statusCode() == 409) {
            assertConflict(response, target, operation);
            assertUnchanged(target, operation);
            assertThat(auditCount(target, operation)).isZero();
            return;
        }
        var body = json.readTree(response.body());
        assertThat(body.path("id").asLong()).isEqualTo(target.id());
        assertThat(status(target)).isEqualTo(operation == Operation.DISABLE ? "DISABLED" : "ENABLED");
        assertThat(roles(target)).isEqualTo(operation == Operation.DISABLE ? target.initialRoles() : List.of("CUSTOMER"));
        assertThat(auditCount(target, operation)).isEqualTo(1);
    }

    private void assertConflict(HttpResponse<String> response, Actor target, Operation operation) {
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        var body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(409);
        assertThat(body.path("detail").asText()).isEqualTo(CONFLICT_DETAIL);
        assertThat(body.path("instance").asText()).isEqualTo(path(target, operation.endpoint));
    }

    private void assertUnchanged(Actor target, Operation operation) {
        assertThat(status(target)).as("status after rejected %s", operation).isEqualTo("ENABLED");
        assertThat(roles(target)).as("roles after rejected %s", operation).isEqualTo(target.initialRoles());
    }

    private Long auditCount(Actor target, Operation operation) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE target_type = 'USER' AND target_id = ?
                  AND action = ? AND outcome = 'SUCCESS'
                """, Long.class, target.id(), operation.auditAction);
    }

    private List<Long> enabledAdmins() {
        return jdbc.queryForList("""
                SELECT u.id FROM app_user u JOIN user_role ur ON u.id = ur.user_id
                JOIN role r ON r.id = ur.role_id WHERE u.status = 'ENABLED' AND r.code = 'ADMIN' ORDER BY u.id
                """, Long.class);
    }

    private String status(Actor target) {
        return jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, target.id());
    }

    private List<String> roles(Actor target) {
        return jdbc.queryForList("""
                SELECT r.code FROM role r JOIN user_role ur ON r.id = ur.role_id WHERE ur.user_id = ? ORDER BY r.code
                """, String.class, target.id());
    }

    private Actor user(String status, String... roles) {
        var user = new AppUser();
        user.setUsername("last-admin-" + UUID.randomUUID());
        user.setId(jdbc.queryForObject("INSERT INTO app_user(username, password_hash, status) VALUES (?, ?, ?) RETURNING id",
                Long.class, user.getUsername(), "$2a$10$" + "a".repeat(53), status));
        for (String role : roles) {
            assertThat(jdbc.update("INSERT INTO user_role(user_id, role_id) SELECT ?, id FROM role WHERE code = ?",
                    user.getId(), role)).isEqualTo(1);
        }
        return new Actor(user.getId(), SessionJwtFixtures.issue(jdbc, jwt, user, List.of()), List.of(roles).stream().sorted().toList());
    }

    private Actor withNewSession(Actor actor) {
        var user = new AppUser();
        user.setId(actor.id());
        user.setUsername(jdbc.queryForObject("SELECT username FROM app_user WHERE id = ?", String.class, actor.id()));
        return new Actor(actor.id(), SessionJwtFixtures.issue(jdbc, jwt, user, List.of()), roles(actor));
    }

    private void expectOk(HttpRequest request) throws Exception {
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s: %s", request.uri().getPath(), response.body()).isEqualTo(200);
    }

    private HttpRequest removal(Actor target, Operation operation) {
        return edit(target, target, operation.endpoint, operation.payload);
    }

    private HttpRequest edit(Actor admin, Actor target, String endpoint, String payload) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path(target, endpoint)))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + admin.token())
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(payload)).build();
    }

    private static String path(Actor target, String endpoint) {
        return "/api/users/" + target.id() + "/" + endpoint;
    }

    private enum Operation {
        DISABLE("status", "{\"status\":\"DISABLED\"}", "CHANGE_USER_STATUS"),
        REMOVE_ADMIN("roles", "{\"roles\":[\"CUSTOMER\"]}", "CHANGE_USER_ROLES");

        private final String endpoint;
        private final String payload;
        private final String auditAction;

        Operation(String endpoint, String payload, String auditAction) {
            this.endpoint = endpoint;
            this.payload = payload;
            this.auditAction = auditAction;
        }
    }

    private enum Race {
        STATUS_STATUS(Operation.DISABLE, Operation.DISABLE),
        ROLES_ROLES(Operation.REMOVE_ADMIN, Operation.REMOVE_ADMIN),
        STATUS_ROLES(Operation.DISABLE, Operation.REMOVE_ADMIN);

        private final Operation a;
        private final Operation b;

        Race(Operation a, Operation b) {
            this.a = a;
            this.b = b;
        }
    }

    private record Actor(long id, String token, List<String> initialRoles) {}
}
