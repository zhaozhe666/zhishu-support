package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Reproducible role-by-role demo with real HTTP and a disposable pgvector DB; model clients are replaced. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=week5-business-demo", "spring.config.location=classpath:/application.yaml",
        "server.address=127.0.0.1", "app.admin-init.enabled=true", "app.ticket.auto-close.enabled=false",
        "app.knowledge.embedding.api-key=", "app.knowledge.embedding.endpoint=https://example.invalid/embeddings",
        "app.ticket.ai-suggestions.chat.api-key=", "app.ticket.ai-suggestions.chat.endpoint=https://example.invalid/chat/completions",
        "app.ticket.ai-suggestions.chat.model=demo-chat-stub",
        "app.ticket.ai-suggestions.retrieval.top-k=3", "app.ticket.ai-suggestions.retrieval.min-score=0.68"
})
@Testcontainers
class TicketAiBusinessDemoManualIT {
    private static final String ADMIN = "demo_admin";
    private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
    private static final String SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String DOCUMENT = "synthetic-account-guide.md";
    private static final String EXCERPT = "在登录页选择忘记密码，用注册邮箱接收一次性验证码，再设置新密码。";
    private static final String DRAFT = "请在登录页选择忘记密码，使用注册邮箱的验证码设置新密码。";
    private static final String EDITED = "您好，请在登录页点击忘记密码，输入注册邮箱收到的一次性验证码，然后设置新密码。";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("week5_ticket_demo");
    @TempDir
    static Path uploads;

    @DynamicPropertySource
    static void isolatedSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> SECRET);
        registry.add("app.admin-init.username", () -> ADMIN);
        registry.add("app.admin-init.password", () -> ADMIN_PASSWORD);
        registry.add("app.knowledge.import.storage-root", uploads::toString);
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @MockitoBean private KnowledgeEmbeddingClient embedding;
    @MockitoBean private TicketAiChatClient chat;

    @Test
    void demonstrateFullRoleWorkflowAndFailureBranches() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("week5_ticket_demo");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket", Long.class)).isZero();
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenAnswer(invocation ->
                invocation.<List<String>>getArgument(1).stream().map(this::vector).toList());
        when(chat.draft(anyString(), anyList())).thenReturn(DRAFT);
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            String admin = login(http, ADMIN, ADMIN_PASSWORD);
            Actor customer = createActor(http, admin, "demo_customer", "CUSTOMER");
            Actor agent = createActor(http, admin, "demo_agent", "AGENT");
            Actor other = createActor(http, admin, "demo_other_agent", "AGENT");

            long documentId = upload(http, admin);
            pass("01 ADMIN upload 201 READY; 1 synthetic fragment");
            String ticket = createTicket(http, customer, "忘记登录密码", "怎样用邮箱验证码重设登录密码？");
            pass("02 CUSTOMER create 201 PENDING_ASSIGNMENT");
            assign(http, ticket, admin, agent);
            pass("03 ADMIN assign 200 PENDING; assignee verified");
            start(http, ticket, agent);
            pass("04 AGENT start 200 IN_PROGRESS");
            var generated = call(http, "POST", ticket + "/ai-suggestions", agent.token(), null, 201);
            assertThat(generated.path("result").asString()).isEqualTo("GENERATED");
            assertThat(generated.path("content").asString()).isEqualTo(DRAFT);
            var citations = generated.path("citations");
            assertThat(citations.size()).isOne();
            var citation = citations.path(0);
            assertThat(citation.path("documentId").asLong()).isEqualTo(documentId);
            assertThat(citation.path("documentName").asString()).isEqualTo(DOCUMENT);
            assertThat(citation.path("headingPath").path(1).asString()).isEqualTo("找回密码");
            assertThat(citation.path("pageNumber").isNull()).isTrue();
            assertThat(citation.path("excerpt").asString()).isEqualTo(EXCERPT);
            long suggestionId = generated.path("id").asLong();
            assertThat(suggestionId).isPositive();
            var unsent = call(http, "GET", ticket + "/messages", agent.token(), null, 200);
            assertThat(unsent.size()).isZero();
            verify(chat).draft(anyString(), anyList());
            pass("05 AGENT generate 201 GENERATED; original citation stored; no message sent");

            var reply = call(http, "POST", ticket + "/messages", agent.token(),
                    Map.of("content", EDITED, "suggestionId", suggestionId), 201);
            assertThat(reply.path("content").asString()).isEqualTo(EDITED);
            assertThat(reply.path("suggestionId").asLong()).isEqualTo(suggestionId);
            assertThat(call(http, "GET", ticket, agent.token(), null, 200).path("status").asString())
                    .isEqualTo("WAITING_CUSTOMER");
            pass("06 AGENT edited manual send 201; linked suggestion; WAITING_CUSTOMER");

            var message = call(http, "GET", ticket + "/messages", agent.token(), null, 200).path(0);
            assertThat(message.path("id").asLong()).isEqualTo(reply.path("id").asLong());
            long linkedId = message.path("suggestionId").asLong();
            var original = original(http, ticket, agent, linkedId, citations);
            assertThat(original.path("feedbackBy").asLong()).isEqualTo(agent.id());
            call(http, "GET", ticket + "/ai-suggestions", customer.token(), null, 403);
            var visible = call(http, "GET", ticket + "/messages", customer.token(), null, 200).path(0);
            assertThat(visible.path("content").asString()).isEqualTo(EDITED);
            assertThat(visible.has("suggestionId")).isFalse();
            pass("07 AGENT history 200 original draft + MODIFIED + same citation; CUSTOMER cannot read it");

            expectStatus(call(http, "POST", ticket + "/confirm", customer.token(), null, 200), "RESOLVED");
            pass("08 CUSTOMER confirm 200 RESOLVED");

            clearInvocations(embedding, chat);
            String noMatch = startTicket(http, admin, customer, agent, "植物样本问题", "盆栽薄荷应该怎样浇水？");
            var unmatched = call(http, "POST", noMatch + "/ai-suggestions", agent.token(), null, 201);
            assertThat(unmatched.path("result").asString()).isEqualTo("NO_MATCH");
            assertThat(unmatched.path("citations").size()).isZero();
            verify(embedding).embed(anyString(), anyList(), any(Duration.class));
            verifyNoInteractions(chat);
            pass("09 NO_MATCH 201; Embedding stub called once, Chat stub called zero times");

            clearInvocations(embedding, chat);
            String fallback = startTicket(http, admin, customer, agent, "登录密码恢复", "注册邮箱收到验证码后如何设置新密码？");
            call(http, "POST", fallback + "/ai-suggestions", other.token(), null, 404);
            verifyNoInteractions(embedding, chat);
            pass("10 Unassigned AGENT 404; neither model stub called");

            when(chat.draft(anyString(), anyList())).thenThrow(
                    new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "合成演示：Chat 超时"));
            call(http, "POST", fallback + "/ai-suggestions", agent.token(), null, 504);
            verify(chat).draft(anyString(), anyList());
            assertThat(call(http, "GET", fallback + "/ai-suggestions", agent.token(), null, 200).path("total").asLong())
                    .isZero();
            expectStatus(call(http, "GET", fallback, agent.token(), null, 200), "IN_PROGRESS");
            clearInvocations(embedding, chat);
            var plain = call(http, "POST", fallback + "/messages", agent.token(), Map.of("content", "请先完成邮箱核对。"), 201);
            assertThat(plain.has("suggestionId")).isFalse();
            expectStatus(call(http, "GET", fallback, agent.token(), null, 200), "WAITING_CUSTOMER");
            verifyNoInteractions(embedding, chat);
            pass("11 Chat timeout 504, no suggestion saved; plain reply 201, no model calls");

            long oldChunkId = citation.path("chunkId").asLong();
            assertThat(oldChunkId).isPositive();
            var replaced = call(http, "POST", "/api/knowledge/documents/" + documentId + "/reprocess", admin, null, 200);
            assertThat(replaced.path("status").asString()).isEqualTo("READY");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE id=?", Long.class, oldChunkId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE document_id=?", Long.class, documentId))
                    .isOne();
            original(http, ticket, agent, linkedId, citations);
            verifyNoInteractions(chat);
            pass("12 Document reprocess 200 replaces chunk; original citation still readable");
        }
    }

    private JsonNode original(HttpClient http, String ticket, Actor agent, long linkedId, JsonNode citations) throws Exception {
        var saved = call(http, "GET", ticket + "/ai-suggestions", agent.token(), null, 200).path("items").path(0);
        assertThat(saved.path("id").asLong()).isEqualTo(linkedId);
        assertThat(saved.path("content").asString()).isEqualTo(DRAFT);
        assertThat(saved.path("feedback").asString()).isEqualTo("MODIFIED");
        assertThat(saved.path("citations")).isEqualTo(citations);
        return saved;
    }

    private float[] vector(String text) {
        float[] result = new float[2048];
        result[text.contains("盆栽薄荷") ? 1 : 0] = 1;
        return result;
    }

    private long upload(HttpClient http, String admin) throws Exception {
        String boundary = "demo-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + DOCUMENT
                + "\"\r\nContent-Type: text/markdown; charset=UTF-8\r\n\r\n# 账号自助指南\n## 找回密码\n"
                + EXCERPT + "\r\n--" + boundary + "--\r\n";
        var data = send(http, request("/api/knowledge/documents", admin)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), 201);
        assertThat(data.path("status").asString()).isEqualTo("READY");
        assertThat(data.path("chunkCount").asInt()).isOne();
        long id = data.path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private Actor createActor(HttpClient http, String admin, String username, String role) throws Exception {
        String password = UUID.randomUUID().toString();
        long id = call(http, "POST", "/api/users", admin, Map.of("username", username, "password", password), 201)
                .path("id").asLong();
        if ("AGENT".equals(role)) {
            call(http, "PUT", "/api/users/" + id + "/roles", admin, Map.of("roles", List.of(role)), 200);
        }
        return new Actor(id, login(http, username, password));
    }

    private String login(HttpClient http, String username, String password) throws Exception {
        String token = call(http, "POST", "/api/auth/login", null, Map.of("username", username, "password", password), 200)
                .path("accessToken").asString();
        assertThat(token.isBlank()).isFalse();
        return token;
    }

    private String createTicket(HttpClient http, Actor customer, String title, String description) throws Exception {
        var created = call(http, "POST", "/api/tickets", customer.token(), Map.of(
                "product", "合成演示服务", "category", "ACCOUNT_LOGIN", "title", title, "description", description,
                "priority", "MEDIUM"), 201);
        expectStatus(created, "PENDING_ASSIGNMENT");
        return "/api/tickets/" + created.path("id").asLong();
    }

    private String startTicket(HttpClient http, String admin, Actor customer, Actor agent, String title, String description)
            throws Exception {
        String ticket = createTicket(http, customer, title, description);
        assign(http, ticket, admin, agent);
        start(http, ticket, agent);
        return ticket;
    }

    private void assign(HttpClient http, String ticket, String admin, Actor agent) throws Exception {
        var assigned = call(http, "POST", ticket + "/assign", admin, Map.of("assigneeId", agent.id()), 200);
        expectStatus(assigned, "PENDING");
        assertThat(assigned.path("assigneeId").asLong()).isEqualTo(agent.id());
    }

    private void start(HttpClient http, String ticket, Actor agent) throws Exception {
        expectStatus(call(http, "POST", ticket + "/start", agent.token(), null, 200), "IN_PROGRESS");
    }

    private void expectStatus(JsonNode ticket, String status) {
        assertThat(ticket.path("status").asString()).isEqualTo(status);
    }

    private JsonNode call(HttpClient http, String method, String path, String token, Object body, int status) throws Exception {
        var request = request(path, token);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return send(http, request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(), status);
    }

    private HttpRequest.Builder request(String path, String token) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private JsonNode send(HttpClient http, HttpRequest request, int status) throws Exception {
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s", request.method(), request.uri().getPath()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private static void pass(String event) {
        System.out.println("WEEK5_BUSINESS_DEMO " + event);
    }

    private record Actor(long id, String token) {}
}
