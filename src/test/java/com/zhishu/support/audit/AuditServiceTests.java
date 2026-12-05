package com.zhishu.support.audit;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=test", "app.ticket.auto-close.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class AuditServiceTests {
    private static final String PATH = "/api/audit-logs";
    private static final String PASSWORD = "synthetic-audit-password-42";
    private static final String BAD_PASSWORD = "synthetic-audit-wrong-password-43";
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();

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
        registry.add("app.auth.allowed-origins", () -> "http://localhost:5173");
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AppUserMapper users;
    @Autowired private UserRoleMapper roles;
    @Autowired private RoleMapper roleLookup;
    @Autowired private JwtService jwt;
    @Autowired private PasswordEncoder encoder;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void migratesRealPostgresWithVectorAndAuditTable() {
        assertThat(jdbc.queryForObject("SELECT current_setting('server_version_num')::int", Integer.class))
                .isGreaterThanOrEqualTo(180000);
        assertThat(jdbc.queryForObject("SELECT extversion FROM pg_extension WHERE extname = 'vector'", String.class))
                .isNotBlank();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success AND version = '11'", Long.class))
                .isEqualTo(1L);
        assertThat(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'audit_log'
                """, String.class)).containsExactlyInAnyOrder("id", "actor_id", "action", "target_type", "target_id",
                "outcome", "detail", "created_at");
    }

    @Test
    void loginResponsesAreUnchangedAndFailuresAreQueryableAfter401() throws Exception {
        AppUser admin = user("ADMIN", "ENABLED");
        AppUser customer = user("CUSTOMER", "ENABLED");
        AppUser disabled = user("CUSTOMER", "DISABLED");
        String adminToken = token(admin);
        var success = login(customer.getUsername(), PASSWORD);
        assertThat(success.statusCode()).isEqualTo(200);
        var successBody = json.readTree(success.body());
        assertThat(successBody.path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(successBody.path("expiresInSeconds").asLong()).isPositive();
        String issued = successBody.path("accessToken").asText();
        assertThat(issued).isNotBlank();

        assertUnauthorized(login(customer.getUsername(), BAD_PASSWORD), "用户名或密码错误");
        String unknown = "unknown-" + UUID.randomUUID();
        long previousAuditId = jdbc.queryForObject("SELECT coalesce(max(id), 0) FROM audit_log", Long.class);
        assertUnauthorized(login(unknown, BAD_PASSWORD), "用户名或密码错误");
        long unknownAuditId = jdbc.queryForObject("""
                SELECT id FROM audit_log WHERE id > ? AND action = 'LOGIN' AND outcome = 'FAILURE'
                  AND actor_id IS NULL AND target_id IS NULL
                """, Long.class, previousAuditId);
        assertUnauthorized(login(disabled.getUsername(), PASSWORD), "账号已被禁用");

        var known = query(PATH + "?actorId=" + customer.getId() + "&action=LOGIN&targetType=USER&targetId="
                + customer.getId(), adminToken);
        assertThat(known.path("total").asInt()).isEqualTo(2);
        assertThat(known.at("/items/0/outcome").asText()).isEqualTo("FAILURE");
        assertThat(known.at("/items/0/detail")).isEqualTo(json.readTree("{\"reason\":\"invalid_credentials\"}"));
        assertThat(known.at("/items/1/outcome").asText()).isEqualTo("SUCCESS");
        var successDetail = known.at("/items/1/detail");
        assertThat(successDetail.propertyNames()).containsExactly("sessionId");
        assertThat(successDetail.path("sessionId").asText()).isEqualTo(jwt.parseToken(issued).sessionId().toString());
        var disabledLog = query(PATH + "?action=LOGIN&actorId=" + disabled.getId(), adminToken).at("/items/0");
        assertThat(disabledLog.path("outcome").asText()).isEqualTo("FAILURE");
        assertThat(disabledLog.path("detail")).isEqualTo(json.readTree("{\"reason\":\"account_disabled\"}"));
        var latest = query(PATH + "?action=LOGIN&targetType=USER&size=100", adminToken).path("items");
        var unknownLog = latest.valueStream().filter(item -> item.path("id").asLong() == unknownAuditId)
                .findFirst().orElseThrow();
        assertThat(unknownLog.path("actorId").isNull()).isTrue();
        assertThat(unknownLog.path("targetId").isNull()).isTrue();
        assertThat(unknownLog.path("detail")).isEqualTo(json.readTree("{\"reason\":\"invalid_credentials\"}"));
        assertThat(jdbc.queryForList("SELECT row_to_json(audit_log)::text FROM audit_log", String.class))
                .allSatisfy(row -> assertThat(row).doesNotContain(PASSWORD, BAD_PASSWORD, JWT_SECRET, issued,
                        adminToken, customer.getPasswordHash(), unknown, customer.getUsername()));
        System.out.printf("WEEK6_AUDIT_LOGIN success=%s failure=%s unknown=%s%n",
                known.at("/items/1"), known.at("/items/0"), unknownLog);
    }

    @Test
    void permissionsAreEnforcedBeforeParameterParsing() throws Exception {
        var anonymous = get(PATH, null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        problem(anonymous, 401);
        for (String role : List.of("AGENT", "CUSTOMER")) {
            String bearer = token(user(role, "ENABLED"));
            problem(get(PATH, bearer), 403);
            problem(get(PATH + "?page=0", bearer), 403);
        }
    }

    @Test
    void headRequiresAdminAndReturnsNoBody() throws Exception {
        var anonymous = request("HEAD", PATH, null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(anonymous.body()).isEmpty();

        for (String role : List.of("AGENT", "CUSTOMER")) {
            String bearer = token(user(role, "ENABLED"));
            for (String path : List.of(PATH, PATH + "?page=0")) {
                var denied = request("HEAD", path, bearer);
                assertThat(denied.statusCode()).as("HEAD for %s", role).isEqualTo(403);
                assertThat(denied.body()).isEmpty();
            }
        }

        String admin = token(user("ADMIN", "ENABLED"));
        var allowed = request("HEAD", PATH, admin);
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(allowed.body()).isEmpty();

        var invalid = request("HEAD", PATH + "?page=0", admin);
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(invalid.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(invalid.body()).isEmpty();
    }

    @Test
    void illegalParametersReturnChineseProblemDetails() throws Exception {
        String bearer = token(user("ADMIN", "ENABLED"));
        Map<String, String> cases = Map.ofEntries(
                Map.entry("page=0", "页码必须大于或等于 1"),
                Map.entry("page=2147483648", "页码必须为整数"),
                Map.entry("size=200", "每页条数必须为 1～100"),
                Map.entry("size=0", "每页条数必须为 1～100"),
                Map.entry("action=INVALID", "审计动作代码不存在"),
                Map.entry("targetType=INVALID", "目标类型代码不存在"),
                Map.entry("actorId=0", "操作者 ID 和目标 ID 必须为正整数"),
                Map.entry("targetId=-1", "操作者 ID 和目标 ID 必须为正整数"),
                Map.entry("targetId=abc", "目标 ID 必须为正整数"),
                Map.entry("timeFrom=2026-12-02T00:00:00Z&timeTo=2026-12-01T00:00:00Z", "开始时间不能晚于结束时间"),
                Map.entry("timeTo=2026-12-01T00:00:00", "结束时间必须为包含时区偏移的 ISO 8601 时间"));
        for (var test : cases.entrySet()) {
            assertThat(problem(get(PATH + "?" + test.getKey(), bearer), 400).path("detail").asText())
                    .startsWith(test.getValue());
        }
    }

    @Test
    void combinedFiltersHaveInclusiveTimeBoundsStableSortAndAccurateTotal() throws Exception {
        AppUser admin = user("ADMIN", "ENABLED");
        long actor = admin.getId();
        String bearer = token(admin);
        String at = "2026-12-01T00:00:00Z";
        long first = fixture(actor, "ASSIGN_TICKET", "TICKET", 101, at);
        long second = fixture(actor, "ASSIGN_TICKET", "TICKET", 101, at);
        jdbc.update("UPDATE audit_log SET detail = ? WHERE id = ?", "{\"unexpected\":\"response-only-sentinel\"}", second);
        fixture(actor, "ASSIGN_TICKET", "TICKET", 101, "2026-11-30T23:59:59Z");
        fixture(actor, "ASSIGN_TICKET", "TICKET", 101, "2026-12-01T00:00:01Z");
        fixture(actor, "ASSIGN_TICKET", "TICKET", 102, at);
        fixture(actor, "ASSIGN_TICKET", "DOCUMENT", 101, at);
        fixture(actor, "CHANGE_TICKET_STATUS", "TICKET", 101, at);
        fixture(user("ADMIN", "ENABLED").getId(), "ASSIGN_TICKET", "TICKET", 101, at);
        String filter = PATH + "?actorId=" + actor + "&action=ASSIGN_TICKET&targetType=TICKET&targetId=101"
                + "&timeFrom=2026-12-01T08:00:00%2B08:00&timeTo=" + at;
        var defaults = query(filter, bearer);
        assertThat(defaults.path("page").asInt()).isEqualTo(1);
        assertThat(defaults.path("size").asInt()).isEqualTo(20);
        assertThat(defaults.path("total").asInt()).isEqualTo(2);
        assertThat(defaults.path("items").valueStream().map(row -> row.path("id").asLong())).containsExactly(second, first);
        var item = defaults.at("/items/0");
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "actorId", "action", "targetType", "targetId",
                "outcome", "detail", "createdAt");
        assertThat(item.path("detail")).isEqualTo(json.readTree("{}"));
        var page2 = query(filter + "&page=2&size=1", bearer);
        assertThat(page2.path("total").asInt()).isEqualTo(2);
        assertThat(page2.path("items").valueStream().map(row -> row.path("id").asLong())).containsExactly(first);
        var pastEnd = query(filter + "&page=2147483647&size=100", bearer);
        assertThat(pastEnd.path("total").asInt()).isEqualTo(2);
        assertThat(pastEnd.path("items").isEmpty()).isTrue();
        assertThat(query(PATH + "?actorId=" + actor + "&action=ASSIGN_TICKET&targetType=TICKET&targetId=101&timeFrom=" + at,
                bearer).path("total").asInt()).isEqualTo(3);
        assertThat(query(PATH + "?actorId=" + actor + "&action=ASSIGN_TICKET&targetType=TICKET&targetId=101&timeTo=" + at,
                bearer).path("total").asInt()).isEqualTo(3);
    }

    private long fixture(long actor, String action, String type, long target, String at) {
        return jdbc.queryForObject("""
                INSERT INTO audit_log(actor_id, action, target_type, target_id, outcome, created_at)
                VALUES (?, ?, ?, ?, 'SUCCESS', CAST(? AS timestamptz)) RETURNING id
                """, Long.class, actor, action, type, target, at);
    }

    private AppUser user(String role, String status) {
        var user = new AppUser();
        user.setUsername("audit-http-" + UUID.randomUUID());
        user.setPasswordHash(encoder.encode(PASSWORD));
        user.setStatus(status);
        users.insert(user);
        roles.bindRole(user.getId(), roleLookup.findByCode(role).getId());
        return user;
    }

    private String token(AppUser user) {
        return SessionJwtFixtures.issue(jdbc, jwt, user, List.of());
    }

    private void assertUnauthorized(HttpResponse<String> response, String detail) {
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(problem(response, 401).path("detail").asText()).isEqualTo(detail);
    }

    private JsonNode problem(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        var body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        return body;
    }

    private JsonNode query(String path, String bearer) throws Exception {
        var response = get(path, bearer);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> get(String path, String bearer) throws Exception {
        return request("GET", path, bearer);
    }

    private HttpResponse<String> request(String method, String path, String bearer) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).method(method, HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> login(String username, String password) throws Exception {
        var csrf = http.send(HttpRequest.newBuilder(uri("/api/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String csrfToken = json.readTree(csrf.body()).path("token").asText();
        String csrfCookie = csrf.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("XSRF-TOKEN="))
                .map(value -> value.substring(0, value.indexOf(';')))
                .findFirst().orElseThrow();
        var request = HttpRequest.newBuilder(uri("/api/auth/login")).header("Content-Type", "application/json")
                .header("Cookie", csrfCookie)
                .header("X-XSRF-TOKEN", csrfToken)
                .header("Origin", "http://localhost:5173")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("username", username,
                        "password", password))));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
