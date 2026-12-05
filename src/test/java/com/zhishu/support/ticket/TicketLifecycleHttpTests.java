package com.zhishu.support.ticket;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.profiles.active=test", "server.address=127.0.0.1", "app.ticket.auto-close.enabled=false",
                "app.auth.allowed-origins=http://localhost:5173"})
@Testcontainers(disabledWithoutDocker = true)
class TicketLifecycleHttpTests {

    private static final String TICKETS = "/api/tickets";
    private static final String ADMIN = "acceptance_admin";
    private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseAndCredentials(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.admin-init.enabled", () -> true);
        registry.add("app.admin-init.username", () -> ADMIN);
        registry.add("app.admin-init.password", () -> ADMIN_PASSWORD);
    }

    @LocalServerPort private int port;
    @Autowired private ObjectMapper json;

    @Test
    void fullLifecycleUsesRealHttpLoginsAndKeepsMessagesAndHistoryConsistent() throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL).build()) {
            var swagger = client.send(HttpRequest.newBuilder(uri("/swagger-ui/index.html")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(swagger.statusCode()).isEqualTo(200);
            assertThat(swagger.body()).contains("Swagger UI", "swagger-ui-bundle.js");
            JsonNode paths = call(client, "GET", "/v3/api-docs", null, null, 200).path("paths");
            for (String suffix : List.of("assign", "start", "messages", "confirm", "reopen", "close")) {
                assertThat(paths.path(TICKETS + "/{id}/" + suffix).has("post")).isTrue();
            }
            assertThat(paths.path(TICKETS + "/{id}/history").has("get")).isTrue();

            String admin = login(client, ADMIN, ADMIN_PASSWORD);
            Actor owner = createActor(client, admin, "customer_a", "CUSTOMER");
            Actor otherCustomer = createActor(client, admin, "customer_b", "CUSTOMER");
            Actor agent = createActor(client, admin, "agent_a", "AGENT");
            Actor otherAgent = createActor(client, admin, "agent_b", "AGENT");
            long adminId = call(client, "GET", "/api/users/me", admin, null, 200).path("id").asLong();

            JsonNode created = call(client, "POST", TICKETS, owner.token(), Map.of(
                    "product", "验收产品", "category", "ACCOUNT_LOGIN", "title", "工单闭环验收",
                    "description", "验收初始描述", "priority", "MEDIUM"), 201);
            long id = created.path("id").asLong();
            assertThat(id).isPositive();
            assertThat(created.path("ticketNo").asString()).matches("TK-[0-9]{8}-[0-9]{4,}");
            String ticket = TICKETS + "/" + id;
            expectDetail(created, "PENDING_ASSIGNMENT", owner.id(), null);
            assertVisible(client, owner.token(), id, true);
            assertVisible(client, admin, id, true);
            assertVisible(client, agent.token(), id, false);
            assertProblem(client, "GET", ticket, null, null, 401);
            assertProblem(client, "POST", ticket + "/assign", owner.token(), Map.of("assigneeId", agent.id()), 403);
            assertProblem(client, "POST", ticket + "/confirm", owner.token(), null, 409);

            expectDetail(call(client, "POST", ticket + "/assign", admin, Map.of("assigneeId", agent.id()), 200),
                    "PENDING", owner.id(), agent.id());
            assertVisible(client, agent.token(), id, true);
            assertVisible(client, otherCustomer.token(), id, false);
            assertVisible(client, otherAgent.token(), id, false);
            for (Actor outsider : List.of(otherCustomer, otherAgent)) {
                for (String suffix : List.of("", "/messages", "/history")) {
                    assertProblem(client, "GET", ticket + suffix, outsider.token(), null, 404);
                }
                assertProblem(client, "POST", ticket + "/messages", outsider.token(), Map.of("content", "越权"), 404);
            }
            assertProblem(client, "POST", ticket + "/start", otherAgent.token(), null, 404);
            expectDetail(call(client, "POST", ticket + "/start", agent.token(), null, 200),
                    "IN_PROGRESS", owner.id(), agent.id());

            sendMessage(client, ticket, agent, "第一次回复");
            expectStatus(client, ticket, owner, "WAITING_CUSTOMER");
            assertProblem(client, "POST", ticket + "/close", admin, null, 409);
            sendMessage(client, ticket, owner, "第一次补充");
            expectStatus(client, ticket, owner, "IN_PROGRESS");
            sendMessage(client, ticket, agent, "第二次回复");
            expectStatus(client, ticket, owner, "WAITING_CUSTOMER");
            expectDetail(call(client, "POST", ticket + "/confirm", owner.token(), null, 200),
                    "RESOLVED", owner.id(), agent.id());
            assertProblem(client, "POST", ticket + "/reopen", owner.token(), null, 400);
            expectDetail(call(client, "POST", ticket + "/reopen", owner.token(), Map.of("content", "问题复发"), 200),
                    "IN_PROGRESS", owner.id(), agent.id());
            sendMessage(client, ticket, agent, "重开后回复");
            expectDetail(call(client, "POST", ticket + "/confirm", owner.token(), null, 200),
                    "RESOLVED", owner.id(), agent.id());
            expectDetail(call(client, "POST", ticket + "/close", agent.token(), null, 200),
                    "CLOSED", owner.id(), agent.id());
            assertProblem(client, "POST", ticket + "/reopen", owner.token(), Map.of("content", "已经终结"), 409);
            for (String viewer : List.of(owner.token(), agent.token(), admin)) {
                expectDetail(call(client, "GET", ticket, viewer, null, 200), "CLOSED", owner.id(), agent.id());
            }

            JsonNode messages = call(client, "GET", ticket + "/messages", owner.token(), null, 200);
            assertThat(elements(messages)).extracting(item -> item.path("senderId").asLong(),
                            item -> item.path("senderType").asString(), item -> item.path("content").asString())
                    .containsExactly(tuple(agent.id(), "AGENT", "第一次回复"), tuple(owner.id(), "CUSTOMER", "第一次补充"),
                            tuple(agent.id(), "AGENT", "第二次回复"), tuple(owner.id(), "CUSTOMER", "问题复发"),
                            tuple(agent.id(), "AGENT", "重开后回复"));
            JsonNode history = call(client, "GET", ticket + "/history", admin, null, 200);
            assertThat(elements(history)).allSatisfy(item -> {
                assertThat(item.path("operatorSource").asString()).isEqualTo("USER");
                assertThat(item.path("createdAt").asString()).isNotBlank();
            }).extracting(item -> item.path("changeType").asString(), item -> item.path("operatorId").asLong(),
                            item -> item.path("beforeValue").isNull() ? null : item.path("beforeValue").asString(),
                            item -> item.path("afterValue").asString())
                    .containsExactly(tuple("ASSIGNEE", adminId, null, Long.toString(agent.id())),
                            tuple("STATUS", adminId, "PENDING_ASSIGNMENT", "PENDING"),
                            tuple("STATUS", agent.id(), "PENDING", "IN_PROGRESS"),
                            tuple("STATUS", agent.id(), "IN_PROGRESS", "WAITING_CUSTOMER"),
                            tuple("STATUS", owner.id(), "WAITING_CUSTOMER", "IN_PROGRESS"),
                            tuple("STATUS", agent.id(), "IN_PROGRESS", "WAITING_CUSTOMER"),
                            tuple("STATUS", owner.id(), "WAITING_CUSTOMER", "RESOLVED"),
                            tuple("STATUS", owner.id(), "RESOLVED", "IN_PROGRESS"),
                            tuple("STATUS", agent.id(), "IN_PROGRESS", "WAITING_CUSTOMER"),
                            tuple("STATUS", owner.id(), "WAITING_CUSTOMER", "RESOLVED"),
                            tuple("STATUS", agent.id(), "RESOLVED", "CLOSED"));
        }
    }

    private Actor createActor(HttpClient client, String admin, String username, String role) throws Exception {
        String password = UUID.randomUUID().toString();
        long id = call(client, "POST", "/api/users", admin, Map.of("username", username, "password", password), 201)
                .path("id").asLong();
        if (!"CUSTOMER".equals(role)) {
            call(client, "PUT", "/api/users/" + id + "/roles", admin, Map.of("roles", List.of(role)), 200);
        }
        return new Actor(id, login(client, username, password), role);
    }

    private String login(HttpClient client, String username, String password) throws Exception {
        JsonNode csrf = call(client, "GET", "/api/auth/csrf", null, null, 200);
        // Each actor gets an independent login; never forward another actor's refresh cookie.
        HttpRequest request = HttpRequest.newBuilder(uri("/api/auth/login"))
                .timeout(Duration.ofSeconds(10))
                .header("Origin", "http://localhost:5173")
                .header("Cookie", "XSRF-TOKEN=" + csrf.path("token").asString())
                .header(csrf.path("headerName").asString(), csrf.path("token").asString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("POST /api/auth/login").isEqualTo(200);
        return json.readTree(response.body()).path("accessToken").asString();
    }

    private void assertVisible(HttpClient client, String token, long id, boolean visible) throws Exception {
        JsonNode page = call(client, "GET", TICKETS + "?page=1&size=2", token, null, 200);
        assertThat(page.path("total").asLong()).isEqualTo(visible ? 1 : 0);
        assertThat(elements(page.path("items"))).extracting(item -> item.path("id").asLong())
                .containsExactlyElementsOf(visible ? List.of(id) : List.of());
    }

    private void expectStatus(HttpClient client, String ticket, Actor owner, String status) throws Exception {
        assertThat(call(client, "GET", ticket, owner.token(), null, 200).path("status").asString()).isEqualTo(status);
    }

    private void sendMessage(HttpClient client, String ticket, Actor sender, String content) throws Exception {
        JsonNode message = call(client, "POST", ticket + "/messages", sender.token(), Map.of("content", content), 201);
        assertThat(message.path("senderId").asLong()).isEqualTo(sender.id());
        assertThat(message.path("senderType").asString()).isEqualTo(sender.role());
    }

    private static void expectDetail(JsonNode detail, String status, long ownerId, Long assigneeId) {
        assertThat(detail.path("status").asString()).isEqualTo(status);
        assertThat(detail.path("customerId").asLong()).isEqualTo(ownerId);
        if (assigneeId == null) {
            assertThat(detail.path("assigneeId").isNull()).isTrue();
        } else {
            assertThat(detail.path("assigneeId").asLong()).isEqualTo(assigneeId);
        }
    }

    private void assertProblem(HttpClient client, String verb, String path, String token, Object body, int status) throws Exception {
        assertThat(call(client, verb, path, token, body, status).path("status").asInt()).isEqualTo(status);
    }

    private JsonNode call(HttpClient client, String verb, String path, String token, Object body, int status) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(verb, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s", verb, path).isEqualTo(status);
        if (status >= 400) {
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    contentType -> assertThat(contentType).startsWith("application/problem+json"));
        }
        return json.readTree(response.body());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static List<JsonNode> elements(JsonNode array) {
        assertThat(array.isArray()).isTrue();
        List<JsonNode> elements = new ArrayList<>();
        array.forEach(elements::add);
        return elements;
    }

    private record Actor(long id, String token, String role) {
    }
}
