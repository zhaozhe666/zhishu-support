package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in: sends only synthetic inputs to the configured live Embedding and Chat providers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=ticket-ai-cloud-smoke", "spring.config.location=classpath:/application.yaml",
        "server.address=127.0.0.1", "app.admin-init.enabled=false", "app.ticket.auto-close.enabled=false",
        "app.ticket.ai-suggestions.retrieval.top-k=3", "app.ticket.ai-suggestions.retrieval.min-score=0.68"
})
@Testcontainers
class TicketAiSuggestionCloudManualIT {
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String EXCERPT = "忘记登录密码时，在登录页选择忘记密码，填写注册邮箱，输入收到的一次性验证码，再设置新密码。";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("ticket_ai_cloud_smoke");
    @TempDir
    static Path uploads;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        if (!"true".equals(System.getenv("TICKET_AI_SUGGESTIONS_SMOKE_LIVE"))) {
            throw new IllegalStateException("Live smoke requires TICKET_AI_SUGGESTIONS_SMOKE_LIVE=true");
        }
        String embeddingKey = required("KNOWLEDGE_EMBEDDING_API_KEY");
        String chatEndpoint = required("TICKET_AI_SUGGESTIONS_CHAT_ENDPOINT");
        String chatModel = required("TICKET_AI_SUGGESTIONS_CHAT_MODEL");
        String chatKey = required("TICKET_AI_SUGGESTIONS_CHAT_API_KEY");
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.knowledge.import.storage-root", () -> uploads.toString());
        registry.add("app.knowledge.embedding.api-key", () -> embeddingKey);
        registry.add("app.ticket.ai-suggestions.chat.endpoint", () -> chatEndpoint);
        registry.add("app.ticket.ai-suggestions.chat.model", () -> chatModel);
        registry.add("app.ticket.ai-suggestions.chat.api-key", () -> chatKey);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Live smoke requires " + name);
        }
        return value;
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private JwtService jwt;

    @Test
    void realEmbeddingChatDraftAndHistoryThroughHttp() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("ticket_ai_cloud_smoke");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        var admin = actor("smoke_admin", "ADMIN");
        var customer = actor("smoke_customer", "CUSTOMER");
        var agent = actor("smoke_agent", "AGENT");
        long ticket = jdbc.queryForObject("""
                INSERT INTO ticket(product,category,title,description,priority,status,customer_id,assignee_id)
                VALUES ('合成服务','ACCOUNT_LOGIN','忘记登录密码','如何通过注册邮箱收到的验证码重设密码？',
                        'MEDIUM','IN_PROGRESS',?,?) RETURNING id
                """, Long.class, customer.id(), agent.id());
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            String boundary = "smoke-" + UUID.randomUUID();
            String upload = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"synthetic-reset.md\""
                    + "\r\nContent-Type: text/markdown; charset=UTF-8\r\n\r\n# 账号自助指南\n## 找回密码\n"
                    + EXCERPT + "\r\n--" + boundary + "--\r\n";
            var uploaded = http.send(request("/api/knowledge/documents", admin)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofString(upload)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(uploaded.statusCode()).as("synthetic document upload status").isEqualTo(201);
            assertThat(json.readTree(uploaded.body()).path("status").asString()).isEqualTo("READY");
            System.out.println("TICKET_AI_CLOUD_SMOKE uploaded synthetic document via HTTP 201");

            String path = "/api/tickets/" + ticket + "/ai-suggestions";
            var generated = http.send(request(path, agent).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(generated.statusCode()).as("suggestion generation HTTP status").isEqualTo(201);
            var draft = json.readTree(generated.body());
            assertThat(draft.path("result").asString()).isEqualTo("GENERATED");
            assertThat(!draft.path("content").asString().isBlank()).as("Chat draft returned nonblank content").isTrue();
            assertThat(draft.path("citations").size()).isOne();
            assertThat(draft.path("citations").path(0).path("excerpt").asString()).isEqualTo(EXCERPT);
            var history = http.send(request(path, agent).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(history.statusCode()).as("suggestion history HTTP status").isEqualTo(200);
            assertThat(json.readTree(history.body()).path("items").path(0).equals(draft)).as("same saved suggestion and citation").isTrue();
            var denied = http.send(request(path, customer).GET().build(), HttpResponse.BodyHandlers.discarding());
            assertThat(denied.statusCode()).as("customer history HTTP status").isEqualTo(403);
            assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticket)).isEqualTo("IN_PROGRESS");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_message WHERE ticket_id=?", Long.class, ticket)).isZero();
            System.out.println("TICKET_AI_CLOUD_SMOKE GENERATED via HTTP 201; history HTTP 200; 1 citation; 0 ticket messages");
        }
    }

    private HttpRequest.Builder request(String path, Actor actor) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofMinutes(2))
                .header("Authorization", "Bearer " + actor.token());
    }

    private Actor actor(String username, String role) {
        long id = jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                Long.class, username, "x".repeat(60));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code=?", id, role);
        AppUser user = new AppUser();
        user.setId(id);
        user.setUsername(username);
        return new Actor(id, SessionJwtFixtures.issue(jdbc, jwt, user, List.of()));
    }

    private record Actor(long id, String token) {}
}
