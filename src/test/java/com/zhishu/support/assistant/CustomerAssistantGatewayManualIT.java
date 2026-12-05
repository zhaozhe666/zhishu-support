package com.zhishu.support.assistant;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.chat.ChatCompletionsClient;
import com.zhishu.support.knowledge.KnowledgeRetrievalService;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/** Explicit opt-in; not part of the offline Maven test suite. No live customer data. */
@EnabledIfEnvironmentVariable(named = "CUSTOMER_ASSISTANT_SMOKE_LIVE", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=customer-assistant-smoke", "spring.config.location=classpath:/application.yaml",
        "server.address=127.0.0.1", "app.admin-init.enabled=false", "app.ticket.auto-close.enabled=false"
})
@Testcontainers
class CustomerAssistantGatewayManualIT {
    private static final String DOCUMENTS = "/api/knowledge/documents";
    private static final String ASK = "/api/customer-assistant/ask";
    private static final String CODE = "DEMO-742";
    private static final String DB = "customer_assistant_smoke";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres")).withDatabaseName(DB);
    @TempDir static Path files;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        for (String key : List.of("KNOWLEDGE_EMBEDDING_API_KEY", "CUSTOMER_ASSISTANT_CHAT_ENDPOINT",
                "CUSTOMER_ASSISTANT_CHAT_MODEL", "CUSTOMER_ASSISTANT_CHAT_API_KEY")) {
            String value = System.getenv(key);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("Customer gateway smoke requires environment variable " + key);
            }
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        String jwtSecret = UUID.randomUUID() + "-" + UUID.randomUUID();
        registry.add("app.jwt.secret", () -> jwtSecret);
        registry.add("app.knowledge.import.storage-root", () -> files.toString());
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService tokens;
    @Autowired private ObjectMapper json;
    @Autowired private KnowledgeRetrievalService retrieval;
    @Autowired private CustomerAssistantProperties config;
    @Autowired private CustomerModelReply decoder;
    @MockitoSpyBean private ChatCompletionsClient chat;

    @Test
    void publishedSyntheticKnowledgeThroughRealEmbeddingAndChat() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(DB);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        String admin = token("ADMIN");
        String customer = token("CUSTOMER");
        var cases = List.of(
                new Probe("grounded", "演示账户重置密码时应填哪个演示校验码？", "ANSWERED"),
                new Probe("same_topic_unanswered", "演示账户重置密码后，旧密码会保留多久？", "NO_MATCH"),
                new Probe("unrelated", "如何给番茄苗施肥？", "NO_MATCH"));
        var failures = new ArrayList<String>();
        var chatTrace = new ConcurrentLinkedQueue<ChatOutcome>();
        doAnswer(call -> {
            ChatOutcome outcome = ChatOutcome.NO_VALID_REPLY;
            try {
                // 只观察真实调用，始终执行原客户端，不替换响应，也不保存或打印模型正文。
                String raw = (String) call.callRealMethod();
                Map<String, ?> userData = call.getArgument(2);
                if (userData.get("knowledge") instanceof List<?> knowledge) {
                    outcome = classify(decoder, raw, knowledge.size());
                }
                return raw;
            } finally {
                chatTrace.add(outcome);
            }
        }).when(chat).complete(any(), anyString(), anyMap(), eq("客户问答"));
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            uploadAndPublish(http, admin, "synthetic-account.txt", "合成资料：演示账户重置密码时，请在重置页输入演示校验码 " + CODE + "。");
            uploadAndPublish(http, admin, "synthetic-report.txt", "合成资料：演示报表在报表页面选择导出即可下载 CSV。");
            System.out.printf(Locale.ROOT, "WEEK7_LIVE config topK=%d minScore=%.4f%n", config.topK(), config.minScore());
            for (var sample : cases) {
                // 独立观察调用：取全部合成文档的排序，不把诊断分数暴露到客户 API。
                try {
                    long deadline = System.nanoTime() + config.requestTimeout().toNanos();
                    var hits = retrieval.searchForCustomer(sample.question(), 2, () -> {
                        var remaining = Duration.ofNanos(deadline - System.nanoTime());
                        if (remaining.toMillis() < 1) {
                            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
                        }
                        return remaining;
                    });
                    var ranking = hits.stream().map(hit -> String.format(Locale.ROOT, "%s:%.6f", hit.documentName(), hit.score())).toList();
                    System.out.printf("WEEK7_LIVE ranking case=%s full=%s%n", sample.name(), ranking);
                } catch (ResponseStatusException failure) {
                    failures.add(sample.name() + " ranking HTTP " + failure.getStatusCode().value());
                    System.out.printf("WEEK7_LIVE ranking case=%s failedStatus=%d%n", sample.name(), failure.getStatusCode().value());
                }
                // 每个 HTTP 请求顺序执行。诊断检索不提供本次请求的 Chat 证据。
                chatTrace.clear();
                var response = send(http, "POST", ASK, customer, json.writeValueAsString(Map.of("question", sample.question())), "application/json");
                var outcomes = List.copyOf(chatTrace);
                System.out.printf("WEEK7_LIVE chat case=%s called=%s calls=%d outcomes=%s%n",
                        sample.name(), !outcomes.isEmpty(), outcomes.size(), outcomes);
                if (response.statusCode() != 200) {
                    failures.add(sample.name() + " HTTP " + response.statusCode());
                    System.out.printf("WEEK7_LIVE answer case=%s http=%d%n", sample.name(), response.statusCode());
                    continue;
                }
                var body = json.readTree(response.body());
                String result = body.path("result").asString();
                boolean grounded = body.path("answer").asString("").contains(CODE) && body.path("sources").valueStream()
                        .anyMatch(source -> "synthetic-account.txt".equals(source.path("documentName").asString()));
                boolean noMatch = body.path("answer").asString("").isEmpty() && body.path("sources").isEmpty()
                        && body.path("message").asString("").contains("提交工单");
                System.out.printf("WEEK7_LIVE answer case=%s http=200 result=%s codeAndSource=%s noMatchShape=%s%n",
                        sample.name(), "ANSWERED".equals(result) || "NO_MATCH".equals(result) ? result : "UNEXPECTED", grounded, noMatch);
                if (!sample.expected().equals(result) || ("ANSWERED".equals(result) ? !grounded : !noMatch)) {
                    failures.add(sample.name() + " did not meet the expected result/shape");
                }
                if ("same_topic_unanswered".equals(sample.name()) && !verifiedAbstention(result, noMatch, outcomes)) {
                    failures.add(sample.name() + " requires a real Chat NO_MATCH; observed calls=" + outcomes.size()
                            + " outcomes=" + outcomes);
                }
            }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket", Long.class)).isZero();
        assertThat(failures).isEmpty();
    }

    static ChatOutcome classify(CustomerModelReply decoder, String raw, int candidateCount) {
        try {
            return decoder.decode(raw, candidateCount) == null ? ChatOutcome.NO_MATCH : ChatOutcome.ANSWERED;
        } catch (ResponseStatusException invalid) {
            return ChatOutcome.NO_VALID_REPLY;
        }
    }

    static boolean verifiedAbstention(String result, boolean noMatchShape, List<ChatOutcome> outcomes) {
        return "NO_MATCH".equals(result) && noMatchShape && outcomes.equals(List.of(ChatOutcome.NO_MATCH));
    }

    enum ChatOutcome { NO_MATCH, ANSWERED, NO_VALID_REPLY }

    private void uploadAndPublish(HttpClient http, String admin, String name, String text) throws Exception {
        String boundary = "week7-live-synthetic-only";
        var upload = send(http, "POST", DOCUMENTS, admin,
                "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name
                        + "\"\r\nContent-Type: text/plain\r\n\r\n" + text + "\r\n--" + boundary + "--\r\n",
                "multipart/form-data; boundary=" + boundary);
        assertThat(upload.statusCode()).as("synthetic upload status only").isEqualTo(201);
        long id = json.readTree(upload.body()).path("id").asLong();
        long version = jdbc.queryForObject("SELECT processing_version FROM knowledge_document WHERE id=?", Long.class, id);
        var published = send(http, "PUT", DOCUMENTS + "/" + id + "/visibility", admin,
                json.writeValueAsString(Map.of("published", true, "processingVersion", version)), "application/json");
        assertThat(published.statusCode()).as("synthetic publish status only").isEqualTo(200);
        JsonNode publishedVersion = json.readTree(published.body()).path("customerPublishedVersion");
        assertThat(publishedVersion.isIntegralNumber()).isTrue();
        assertThat(publishedVersion.asLong()).isEqualTo(version);
    }

    private HttpResponse<String> send(HttpClient http, String method, String path, String token, String body, String contentType)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofMinutes(6))
                .header("Authorization", "Bearer " + token).header("Content-Type", contentType)
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String token(String role) {
        var user = new AppUser();
        user.setUsername("week7-smoke-" + role.toLowerCase(Locale.ROOT));
        user.setId(jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                Long.class, user.getUsername(), "x".repeat(60)));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?, id FROM role WHERE code=?", user.getId(), role);
        return SessionJwtFixtures.issue(jdbc, tokens, user, List.of());
    }

    private record Probe(String name, String question, String expected) {
    }
}
