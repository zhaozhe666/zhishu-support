package com.zhishu.support.assistant;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.chat.ChatCompletionsClient;
import com.zhishu.support.common.chat.ChatTransportTestSupport;
import com.zhishu.support.common.http.ModelBodyTestStub;
import com.zhishu.support.knowledge.CustomerKnowledgeQuery;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=test", "app.ticket.auto-close.enabled=false", "app.customer-assistant.top-k=2",
        "app.customer-assistant.min-score=0.8", "app.ticket.ai-suggestions.retrieval.top-k=1",
        "app.ticket.ai-suggestions.retrieval.min-score=0.2", "app.customer-assistant.chat.model=customer-test-model",
        "app.customer-assistant.max-question-length=200", "app.customer-assistant.max-concurrent=2",
        "app.customer-assistant.quota-requests=10", "app.customer-assistant.request-timeout=4s",
        "app.customer-assistant.conversation.max-active=2",
        "spring.datasource.hikari.maximum-pool-size=2"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class CustomerAssistantTests {
    private static final String ASK = "/api/customer-assistant/ask";
    private static final String CONVERSATIONS = "/api/customer-assistant/conversations";
    private static final String MESSAGES = CONVERSATIONS + "/messages";
    private static final String DOCUMENTS = "/api/knowledge/documents";
    private static final String MODEL = "Qwen/Qwen3-Embedding-8B";
    private static final String QUESTION = "忘记密码怎么重置？";
    private static final String FOLLOW_UP = "那要等多久？";
    private static final String REFUND = "那怎么申请退款？";
    private static final String PUBLIC_TEXT = "请在登录页用已登记的邮箱发起重置。";
    private static final String INTERNAL = "INTERNAL_RESET_PRIVATE_PROCEDURE";
    private static final String TICKET_TEXT = "UNRELATED_TICKET_SHOULD_NOT_REACH_CHAT";
    private static final String ANSWER = "请在登录页使用登记邮箱重置密码。";
    private static final String MODEL_ANSWER = "{\"status\":\"ANSWERED\",\"answer\":\"" + ANSWER + "\",\"sourceNumbers\":[1]}";
    private static final String PUBLISH_0 = "{\"published\":true,\"processingVersion\":0}";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final AtomicReference<LockProbe> LOCK_PROBE = new AtomicReference<>();
    private static final String SET_STATEMENT_TIMEOUT = "SELECT set_config('statement_timeout', ?, true)";
    private static final long HTTP_WATCHDOG_SECONDS = 25;

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withCommand("postgres", "-c", "fsync=off", "-c", "log_lock_waits=on", "-c", "deadlock_timeout=10ms",
                    "-c", "log_error_verbosity=verbose", "-c", "log_min_error_statement=panic", "-c", "log_line_prefix=%m [%p] ")
            .withLogConsumer(frame -> frame.getUtf8String().lines().forEach(CustomerAssistantTests::observeDatabaseLog));
    @TempDir static Path files;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        String testSecret = UUID.randomUUID() + "-" + UUID.randomUUID();
        registry.add("app.jwt.secret", () -> testSecret);
        registry.add("app.knowledge.import.storage-root", () -> files.toString());
    }

    @LocalServerPort private int port;
    @MockitoSpyBean private JdbcTemplate jdbc;
    @Autowired private JwtService tokens;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mvc;
    @Autowired private ScheduledTaskHolder scheduledTasks;
    @Autowired private CustomerAssistantAdmission admission;
    @MockitoSpyBean private CustomerKnowledgeQuery customerQuery;
    @MockitoBean private KnowledgeEmbeddingClient embedding;
    @MockitoBean private ChatCompletionsClient chat;
    private final Map<AppUser, String> openConversations = new HashMap<>();

    @BeforeEach
    void resetDocuments() {
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_document");
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(call.<Duration>getArgument(2)).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(4));
            return List.of(vector(1, 0));
        });
    }

    @AfterEach
    void closeTestConversations() throws Exception {
        for (var entry : openConversations.entrySet()) {
            send(endConversation(entry.getKey(), entry.getValue()));
        }
    }

    @Test
    void week7HttpAcceptancePublishesAnswersWithdrawsAndPreservesInternalSuggestionAndReply() throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER");
        var agent = user("AGENT");
        var apis = read(send(request("GET", "/v3/api-docs", null, null)), 200).path("paths");
        assertThat(apis.path(ASK).path("post").isObject()).isTrue();
        assertThat(apis.path(DOCUMENTS + "/{id}/visibility").path("put").isObject()).isTrue();
        String internalText = "仅供客服：合成账户重置由客服核对编号后转交。";
        var publicDoc = uploadHttp(admin, "合成客户指南.txt", PUBLIC_TEXT, vector(4, 1));
        var internalDoc = uploadHttp(admin, "合成内部手册.txt", internalText, vector(1, 0));
        assertThat(publicDoc.path("status").asString()).isEqualTo("READY");
        assertThat(internalDoc.path("status").asString()).isEqualTo("READY");
        long publicId = publicDoc.path("id").asLong();
        long internalId = internalDoc.path("id").asLong();
        var published = publish(admin, publicId, PUBLISH_0);
        assertThat(published.path("customerPublishedVersion").isIntegralNumber()).isTrue();
        assertThat(published.path("customerPublishedVersion").asLong()).isZero();

        var ticket = read(send(request("POST", "/api/tickets", customer, """
                {"product":"合成服务","category":"ACCOUNT_LOGIN","title":"合成：无法登录",
                 "description":"怎样重设账户密码？","priority":"MEDIUM"}
                """)), 201);
        String ticketPath = "/api/tickets/" + ticket.path("id").asLong();
        read(send(request("POST", ticketPath + "/assign", admin,
                json.writeValueAsString(Map.of("assigneeId", agent.getId())))), 200);
        assertThat(read(send(request("POST", ticketPath + "/start", agent, null)), 200).path("status").asString())
                .isEqualTo("IN_PROGRESS");
        var before = ticketSnapshot();
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            Map<String, ?> data = call.getArgument(2);
            assertThat(data.get("knowledge")).isEqualTo(List.of(Map.of("number", 1, "text", PUBLIC_TEXT)));
            return MODEL_ANSWER;
        });
        var answered = read(send(ask(customer, QUESTION)), 200);
        assertThat(answered.path("result").asString()).isEqualTo("ANSWERED");
        assertThat(answered.path("answer").asString()).isEqualTo(ANSWER);
        assertThat(answered.path("sources")).isEqualTo(json.readTree("""
                [{"documentName":"合成客户指南.txt","headingPath":[],"pageNumber":null}]
                """));
        assertThat(ticketSnapshot()).isEqualTo(before);
        System.out.printf("WEEK7_DEMO_A HTTP upload=201/201 publish=200 ask=200 %s; no ticket writes%n", answered);

        var withdrawn = publish(admin, publicId, "{\"published\":false}");
        assertThat(withdrawn.path("status").asString()).isEqualTo("READY");
        assertThat(withdrawn.path("customerPublishedVersion").isNull()).isTrue();
        var noMatch = read(send(ask(customer, QUESTION)), 200);
        assertNoMatch(noMatch);
        verify(chat, times(1)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        assertThat(ticketSnapshot()).isEqualTo(before);
        System.out.printf("WEEK7_DEMO_B HTTP withdraw=200 ask=200 %s; Chat calls for second ask=0; no ticket writes%n", noMatch);

        assertThat(jdbc.queryForObject("SELECT customer_published_version FROM knowledge_document WHERE id=?", Long.class,
                internalId)).isNull();
        when(embedding.embed(eq(MODEL), any(), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        when(chat.complete(any(), anyString(), anyMap(), eq("工单 AI 建议"))).thenAnswer(call -> {
            Map<String, ?> data = call.getArgument(2);
            assertThat(data.get("knowledge")).isEqualTo(List.of(internalText));
            return "合成草稿：请核对编号后联系支持。";
        });
        var suggestion = read(send(request("POST", ticketPath + "/ai-suggestions", agent, null)), 201);
        assertThat(suggestion.path("result").asString()).isEqualTo("GENERATED");
        assertThat(suggestion.path("citations").size()).isEqualTo(1);
        assertThat(suggestion.path("citations").path(0).path("documentId").asLong()).isEqualTo(internalId);
        var reply = read(send(request("POST", ticketPath + "/messages", agent,
                json.writeValueAsString(Map.of("suggestionId", suggestion.path("id").asLong(), "content", "合成人工回复：请联系支持。")))), 201);
        assertThat(reply.path("suggestionId").asLong()).isEqualTo(suggestion.path("id").asLong());
        assertThat(read(send(request("GET", ticketPath, customer, null)), 200).path("status").asString())
                .isEqualTo("WAITING_CUSTOMER");
        System.out.printf("WEEK7_DEMO_INTERNAL OpenAPI paths=2; unpublished source=%d; suggestion=201 GENERATED; linked formal reply=201; ticket=WAITING_CUSTOMER%n", internalId);
    }

    private JsonNode uploadHttp(AppUser admin, String name, String text, float[] vector) throws Exception {
        when(embedding.embed(eq(MODEL), eq(List.of(text)), any(Duration.class))).thenReturn(List.of(vector));
        String boundary = "week7-synthetic-demo";
        String multipart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name
                + "\"\r\nContent-Type: text/plain\r\n\r\n" + text + "\r\n--" + boundary + "--\r\n";
        var upload = HttpRequest.newBuilder(URI.create("http://localhost:" + port + DOCUMENTS))
                .timeout(Duration.ofSeconds(25)).header("Authorization", bearer(admin))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(multipart)).build();
        return read(send(upload), 201);
    }

    @Test
    void answerUsesOnlyPublishedQualifiedContextAndBackendCitationsAndDoesNotWriteTickets() throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER", "AGENT");
        var ticket = jdbc.queryForObject("""
                INSERT INTO ticket(product, category, title, description, priority, customer_id)
                VALUES ('synthetic', 'ACCOUNT_LOGIN', '合成既有工单', ?, 'MEDIUM', ?) RETURNING id
                """, Long.class, TICKET_TEXT, customer.getId());
        jdbc.update("INSERT INTO ticket_message(ticket_id,sender_id,sender_type,content) VALUES (?,?,'CUSTOMER',?)",
                ticket, customer.getId(), "synthetic prior ticket message");
        var before = ticketSnapshot();
        long internalId = document(admin, "内部手册.txt", INTERNAL, 1, 0);
        long publicId = document(admin, "客户指南.pdf", PUBLIC_TEXT, 4, 1);
        long secondId = document(admin, "客户辅助指南.pdf", "可在账户安全页查看绑定邮箱。", 3, 1);
        long belowTopK = document(admin, "不应进入上下文.pdf", "PUBLISHED_BUT_OUTSIDE_CUSTOMER_TOP_K", 2, 1);
        publish(admin, publicId, PUBLISH_0);
        publish(admin, secondId, PUBLISH_0);
        publish(admin, belowTopK, PUBLISH_0);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            ChatCompletionsClient.Settings settings = call.getArgument(0);
            assertThat(settings.model()).isEqualTo("customer-test-model");
            assertThat(settings.readTimeout()).isPositive().isLessThan(Duration.ofSeconds(4));
            assertThat(call.<String>getArgument(1)).contains("只使用本次 knowledge", "NO_MATCH", "sourceNumbers");
            Map<String, ?> data = call.getArgument(2);
            assertThat(data.keySet()).containsExactlyInAnyOrder("question", "knowledge");
            assertThat(data.get("question")).isEqualTo(QUESTION);
            assertThat(data.get("knowledge")).isEqualTo(List.of(Map.of("number", 1, "text", PUBLIC_TEXT),
                    Map.of("number", 2, "text", "可在账户安全页查看绑定邮箱。")));
            return MODEL_ANSWER;
        });
        var response = read(send(ask(customer, "  " + QUESTION + "  ")), 200);
        assertThat(response).isEqualTo(json.readTree("""
                {"result":"ANSWERED","answer":"请在登录页使用登记邮箱重置密码。",
                 "sources":[{"documentName":"客户指南.pdf","headingPath":["账户","密码"],"pageNumber":7}],"message":null}
                """));
        verify(chat, times(1)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        assertThat(ticketSnapshot()).isEqualTo(before);
        System.out.printf("WEEK7_ASK_ANSWERED HTTP 200 %s; Chat sent candidate 1/2 from %d/%d; excluded internal=%d; ticket rows unchanged%n",
                response, publicId, secondId, internalId);
    }

    @Test
    void emptyAndLowScoreDoNotCallChat() throws Exception {
        var customer = user("CUSTOMER");
        assertNoMatch(read(send(ask(customer, QUESTION)), 200));
        var admin = user("ADMIN");
        publish(admin, document(admin, "低分.pdf", "不相关的内容。", 0, 1), PUBLISH_0);
        assertNoMatch(read(send(ask(customer, QUESTION)), 200));
        verifyNoInteractions(chat);
        verify(embedding, times(2)).embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class));
        System.out.println("WEEK7_ASK_NO_RETRIEVAL_MATCH empty=200 NO_MATCH; score 0 < 0.8=200 NO_MATCH; Chat calls=0");
    }

    @Test
    void securityAndInputValidationRunBeforeModels() throws Exception {
        read(send(request("POST", ASK, null, "{")), 401);
        read(send(request("POST", ASK, user("ADMIN"), "{")), 403);
        read(send(request("POST", ASK, user("AGENT"), "{")), 403);
        var customer = user("CUSTOMER");
        for (String body : List.of("{}", "{", "{\"question\":\"\"}", "{\"question\":\" \\t \"}",
                "{\"question\":42}", "{\"question\":true}", "{\"question\":[]}", "{\"question\":null}",
                json.writeValueAsString(Map.of("question", "x".repeat(201))), "{\"question\":\"你好\\u0000\"}")) {
            read(send(request("POST", ASK, customer, body)), 400);
        }
        verifyNoInteractions(embedding, chat);
        System.out.println("WEEK7_ASK_SECURITY anonymous=401 ADMIN=403 AGENT=403 bad/missing/blank/long/NUL/non-string=400; model calls=0");
    }

    @Test
    void distinguishesModelAbstentionFromInvalidResultsAndGatewayErrors() throws Exception {
        var admin = user("ADMIN");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        var customer = user("CUSTOMER");
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答")))
                .thenReturn("{\"status\":\"NO_MATCH\"}", "```json {\"status\":\"NO_MATCH\"} ```",
                        "{\"status\":\"ANSWERED\",\"answer\":\"test\",\"sourceNumbers\":[2]}",
                        "{\"status\":\"ANSWERED\",\"answer\":\"test\",\"sourceNumbers\":[1],\"sources\":[{\"documentName\":\"fake\"}]}",
                        "{\"status\":\"NO_MATCH\"}{\"status\":\"NO_MATCH\"}",
                        "{\"status\":\"ANSWERED\",\"status\":\"NO_MATCH\"}")
                .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "合成 Chat 超时"))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成 Chat 不可用"));
        assertNoMatch(read(send(ask(customer, QUESTION)), 200));
        for (int i = 0; i < 5; i++) {
            var invalid = read(send(ask(customer, QUESTION)), 502);
            assertThat(invalid.path("detail").asString()).isEqualTo("客户问答模型响应无效，请稍后重试");
        }
        read(send(ask(customer, QUESTION)), 504);
        read(send(ask(customer, QUESTION)), 503);
        System.out.println("WEEK7_ASK_MODEL exact abstention=200 NO_MATCH; malformed/forged responses=502 x 5; timeout=504; unavailable=503 (mock)");
    }

    @Test
    void quotaUsesAuthenticatedAccountAndRejectsBeforeModels() throws Exception {
        var alice = user("CUSTOMER");
        var bob = user("CUSTOMER");
        read(send(ask(alice, "x".repeat(201))), 400);
        for (int i = 0; i < 10; i++) {
            assertNoMatch(read(send(ask(alice, QUESTION)), 200));
        }
        var rejected = send(request("POST", ASK, alice,
                json.writeValueAsString(Map.of("question", QUESTION, "accountId", bob.getId()))));
        read(rejected, 429);
        assertThat(rejected.headers().firstValue("Retry-After")).hasValueSatisfying(seconds ->
                assertThat(Long.parseLong(seconds)).isBetween(1L, 60L));
        assertNoMatch(read(send(ask(bob, QUESTION)), 200));
        verify(embedding, times(11)).embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class));
        verifyNoInteractions(chat);
        System.out.println("WEEK7_GUARD_QUOTA valid alice=10; invalid=400 (not charged); alice over quota=429; bob=200; Embedding calls=11");
    }

    @Test
    void fullInstanceDoesNotQueueOrChargeAndPermitReturnsAfterSuccess() throws Exception {
        var admin = user("ADMIN");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        var alice = user("CUSTOMER");
        var bob = user("CUSTOMER");
        var started = new CountDownLatch(2);
        var resume = new CountDownLatch(1);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            started.countDown();
            assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            return MODEL_ANSWER;
        });
        var pending = HTTP.sendAsync(ask(alice, QUESTION), HttpResponse.BodyHandlers.ofString());
        var conversationalCustomer = user("CUSTOMER");
        var pendingConversation = HTTP.sendAsync(message(conversationalCustomer, QUESTION, null), HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            read(send(ask(bob, QUESTION)), 503);
            read(send(message(bob, QUESTION, null)), 503);
            verify(embedding, times(2)).embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class));
            verify(chat, times(2)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        } finally {
            resume.countDown();
        }
        assertThat(read(pending.get(8, TimeUnit.SECONDS), 200).path("result").asString()).isEqualTo("ANSWERED");
        assertThat(rememberOpening(conversationalCustomer, pendingConversation.get(8, TimeUnit.SECONDS)).path("result").asString())
                .isEqualTo("ANSWERED");
        for (int i = 0; i < 10; i++) {
            assertThat(read(send(ask(bob, QUESTION)), 200).path("result").asString()).isEqualTo("ANSWERED");
        }
        read(send(ask(bob, QUESTION)), 429);
        System.out.println("WEEK7_GUARD_CONCURRENCY slots=2; single and conversational Chat paused; both routes reject bob=503; bob still got all 10 calls");
    }

    @Test
    void embeddingAndChatFailuresStayDistinctAndPermitIsReusable() throws Exception {
        var admin = user("ADMIN");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        var customer = user("CUSTOMER");
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class)))
                .thenReturn(List.of(new float[2048])) // 无效向量由真实 KnowledgeEmbeddings 映射为 502
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成 Embedding 不可用"))
                .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "合成 Embedding 超时"))
                .thenReturn(List.of(vector(1, 0)));
        for (int code : List.of(502, 503, 504)) {
            var error = read(send(ask(customer, QUESTION)), code);
            assertThat(error.path("result").isMissingNode()).isTrue();
        }
        verifyNoInteractions(chat);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答")))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "合成 Chat 网关错误"))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成 Chat 不可用"))
                .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "合成 Chat 超时"))
                .thenReturn(MODEL_ANSWER);
        for (int code : List.of(502, 503, 504)) {
            var error = read(send(ask(customer, QUESTION)), code);
            assertThat(error.path("result").isMissingNode()).isTrue();
        }
        assertThat(read(send(ask(customer, QUESTION)), 200).path("result").asString()).isEqualTo("ANSWERED");
        verify(chat, times(4)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        System.out.println("WEEK7_GUARD_FAILURES Embedding 502/503/504, Chat 502/503/504, next request HTTP 200 ANSWERED");
    }

    @Test
    void oversizedChatBodyReleasesOnlyPermitForNextAnswer() throws Exception {
        var admin = user("ADMIN");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        var customer = user("CUSTOMER");
        var client = ChatTransportTestSupport.withHttpClient(json, ModelBodyTestStub.oversizedBody());
        Answer<String> oversized = call -> {
            ChatCompletionsClient.Settings settings = call.getArgument(0);
            var testSettings = new ChatCompletionsClient.Settings("https://chat.invalid/v1/chat/completions",
                    settings.model(), "synthetic-key", settings.connectTimeout(), settings.readTimeout());
            return client.complete(testSettings, call.getArgument(1), call.getArgument(2), call.getArgument(3));
        };
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(oversized).thenAnswer(oversized)
                .thenReturn(MODEL_ANSWER);
        for (int i = 0; i < 2; i++) {
            var failure = read(send(ask(customer, QUESTION)), 502);
            assertThat(failure.path("result").isMissingNode()).isTrue();
            assertThat(failure.toString()).doesNotContain(ModelBodyTestStub.PRIVATE_BODY);
        }
        assertThat(read(send(ask(customer, QUESTION)), 200).path("result").asString()).isEqualTo("ANSWERED");
        System.out.println("WEEK7_BODY_PERMIT maxConcurrent=2; real handler rejects oversize twice -> HTTP 502; next request HTTP 200 ANSWERED");
    }

    @Test
    void retrievalLockWaitTimesOutInPostgresBeforeChatAndReleasesPermit() throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        // 工单回归保留两条连接；仅锁等待用例借走一条，确保验证同一个 PostgreSQL 会话。
        try (var reserved = jdbc.getDataSource().getConnection()) {
            var before = pooledConnectionSettings();
            try (var locker = independentDatabaseConnection(); var observer = independentDatabaseConnection()) {
                var lock = holdExclusiveLock(locker, "knowledge_chunk");
                try (var probe = observeLock("retrieval", lock)) {
                    observeEmbeddingStart(probe, QUESTION);
                    assertSqlTimeoutWhileLocked(observer, probe, sendObserved(ask(customer, QUESTION), probe));
                    assertThat(probe.backendPid).isEqualTo(before.get("pid"));
                    verifyNoInteractions(chat);
                }
                locker.rollback();
            }
            assertAllPermitsAvailable(customer.getId());
            assertNextAnswerAndSamePooledSettings(before);
            System.out.println("WEEK7_DB_TIMEOUT_RETRIEVAL PostgreSQL lock wait and SQLSTATE 57014 confirmed; HTTP 504 while held; Chat=0; both permits free; next HTTP 200, same PID/timeout");
        }
    }

    @Test
    void recheckLockWaitUsesOnlyRemainingBudgetAndDoesNotSendGeneratedAnswer() throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER");
        publish(admin, document(admin, "客户指南.pdf", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        // 工单回归保留两条连接；仅锁等待用例借走一条，确保验证同一个 PostgreSQL 会话。
        try (var reserved = jdbc.getDataSource().getConnection()) {
            var before = pooledConnectionSettings();
            var chatStarted = new CountDownLatch(1);
            var finishChat = new CountDownLatch(1);
            when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(TransactionSynchronizationManager.hasResource(jdbc.getDataSource())).isFalse();
                chatStarted.countDown();
                assertThat(finishChat.await(5, TimeUnit.SECONDS)).isTrue();
                return MODEL_ANSWER;
            });
            try (var locker = independentDatabaseConnection(); var observer = independentDatabaseConnection()) {
                var sentAt = Instant.now();
                var pending = HTTP.sendAsync(ask(customer, QUESTION), HttpResponse.BodyHandlers.ofString());
                try {
                    assertThat(chatStarted.await(3, TimeUnit.SECONDS)).isTrue();
                    // 召回已经结束；拿到排他锁也证明上一阶段未把事务带进 Chat。
                    var lock = holdExclusiveLock(locker, "knowledge_document");
                    Thread.sleep(1800); // 让模型阶段消耗同一 4 秒预算，而非为复核重新计时。
                    try (var probe = observeLock("source_recheck", lock)) {
                        probe.log("http_sent", sentAt.toString());
                        finishChat.countDown();
                        var response = assertSqlTimeoutWhileLocked(observer, probe, pending);
                        assertThat(probe.backendPid).isEqualTo(before.get("pid"));
                        assertThat(probe.timeoutMillis).isPositive().isLessThanOrEqualTo(2200);
                        assertThat(response.toString()).doesNotContain(ANSWER, PUBLIC_TEXT);
                    }
                    locker.rollback();
                } finally {
                    finishChat.countDown();
                }
            }
            assertNextAnswerAndSamePooledSettings(before);
            System.out.println("WEEK7_DB_TIMEOUT_RECHECK Chat consumed 1.8s; PostgreSQL canceled on remaining budget; HTTP 504 while held; next HTTP 200, same PID/timeout");
        }
    }

    private Connection independentDatabaseConnection() throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private HeldLock holdExclusiveLock(Connection connection, String table) throws Exception {
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.execute("SET LOCAL lock_timeout = '3s'");
            statement.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
        }
        try (var statement = connection.prepareStatement("SELECT pg_backend_pid(), ?::regclass::oid")) {
            statement.setString(1, table);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                return new HeldLock(row.getInt(1), row.getLong(2));
            }
        }
    }

    private LockProbe observeLock(String scenario, HeldLock lock) {
        var probe = new LockProbe(scenario, lock);
        doAnswer(call -> {
            if (LOCK_PROBE.get() != probe) {
                return call.callRealMethod();
            }
            probe.log("sql_transaction_enter", "");
            try {
                return call.callRealMethod();
            } catch (ResponseStatusException failure) {
                probe.log("sql_transaction_exit", "status=" + failure.getStatusCode().value());
                throw failure;
            }
        }).when(customerQuery).execute(any(), any());
        doAnswer(call -> {
            if (LOCK_PROBE.get() != probe) {
                return call.callRealMethod();
            }
            var dataSource = jdbc.getDataSource();
            var connection = DataSourceUtils.getConnection(dataSource);
            try {
                probe.backendPid = connection.unwrap(PGConnection.class).getBackendPID();
                probe.log("connection_ready", "pid=" + probe.backendPid);
            } finally {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
            var setting = (String) call.callRealMethod();
            probe.timeoutMillis = Long.parseLong(setting.substring(0, setting.length() - 2));
            probe.log("statement_timeout_set", "ms=" + probe.timeoutMillis);
            return setting;
        }).when(jdbc).queryForObject(eq(SET_STATEMENT_TIMEOUT), eq(String.class), anyString());
        assertThat(LOCK_PROBE.compareAndSet(null, probe)).isTrue();
        return probe;
    }

    private static void observeDatabaseLog(String line) {
        var probe = LOCK_PROBE.get();
        if (probe != null) {
            probe.observe(line);
        }
    }

    private void observeEmbeddingStart(LockProbe probe, String question) {
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(call.<Duration>getArgument(2)).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(4));
            if (LOCK_PROBE.get() == probe) {
                probe.log("app_embedding_start", "");
            }
            return List.of(vector(1, 0));
        }).when(embedding).embedForCustomer(eq(MODEL), eq(List.of(question)), any(Duration.class));
    }

    private static CompletableFuture<HttpResponse<String>> sendObserved(HttpRequest request, LockProbe probe) {
        probe.log("http_sent", "");
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode assertSqlTimeoutWhileLocked(Connection observer, LockProbe probe,
                                                   CompletableFuture<HttpResponse<String>> pending) throws Exception {
        // PostgreSQL 记录事件，测试线程即使晚被调度也不会漏掉已结束的锁等待。
        var received = pending.whenComplete((response, failure) -> {
            if (response != null) {
                probe.log("http_received", "status=" + response.statusCode());
            }
        });
        assertThat(probe.waiting.await(HTTP_WATCHDOG_SECONDS, TimeUnit.SECONDS)).as("PostgreSQL recorded the lock wait").isTrue();
        var http = received.get(HTTP_WATCHDOG_SECONDS, TimeUnit.SECONDS);
        assertThat(http.statusCode()).as("locked request HTTP status").isEqualTo(504);
        var response = read(http, 504);
        assertThat(probe.canceled.await(HTTP_WATCHDOG_SECONDS, TimeUnit.SECONDS)).as("PostgreSQL statement_timeout SQLSTATE 57014").isTrue();
        assertThat(response.path("detail").asString()).isEqualTo("客户问答调用超时，请稍后重试");
        assertThat(response.has("answer")).isFalse();
        try (var statement = observer.prepareStatement("""
                SELECT EXISTS (SELECT FROM pg_locks WHERE pid=? AND relation=?::oid
                  AND mode='AccessExclusiveLock' AND granted)
                """)) {
            statement.setInt(1, probe.lock.holderPid());
            statement.setLong(2, probe.lock.relationOid());
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next() && rows.getBoolean(1)).as("exclusive lock still held after HTTP 504").isTrue();
            }
        }
        probe.log("lock_still_held", "holderPid=" + probe.lock.holderPid());
        return response;
    }

    private void assertAllPermitsAvailable(long accountId) {
        try (var first = admission.acquire(accountId); var second = admission.acquire(accountId)) {
            // 测试实例配置为两张许可，两张同时可用才证明超时请求释放了自己的许可。
        }
    }

    private Map<String, Object> pooledConnectionSettings() {
        return jdbc.queryForMap("SELECT pg_backend_pid() AS pid, current_setting('statement_timeout') AS timeout");
    }

    private void assertNextAnswerAndSamePooledSettings(Map<String, Object> before) throws Exception {
        assertThat(pooledConnectionSettings()).isEqualTo(before);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenReturn(MODEL_ANSWER);
        assertThat(read(send(ask(user("CUSTOMER"), QUESTION)), 200).path("result").asString()).isEqualTo("ANSWERED");
        assertThat(pooledConnectionSettings()).isEqualTo(before);
        System.out.printf("WEEK7_LOCK_RECOVERY nextHttp=200 pid=%s statementTimeout=%s%n", before.get("pid"), before.get("timeout"));
    }

    private record HeldLock(int holderPid, long relationOid) { }

    private static final class LockProbe implements AutoCloseable {
        private static final Pattern LOG_PREFIX = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2} [0-9:.]+ UTC) \\[(\\d+)] +(.+)$");
        final String scenario;
        final HeldLock lock;
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch canceled = new CountDownLatch(1);
        volatile int backendPid;
        volatile long timeoutMillis;

        LockProbe(String scenario, HeldLock lock) {
            this.scenario = scenario;
            this.lock = lock;
        }

        void observe(String line) {
            var match = LOG_PREFIX.matcher(line);
            if (!match.matches() || Integer.parseInt(match.group(2)) != backendPid) {
                return;
            }
            var message = match.group(3);
            if (message.contains("still waiting for AccessShareLock on relation " + lock.relationOid() + " ")) {
                log("postgres_lock_wait", "serverAt=" + match.group(1) + " pid=" + backendPid);
                waiting.countDown();
            }
            if (message.contains("57014: canceling statement due to statement timeout")) {
                log("postgres_cancel", "serverAt=" + match.group(1) + " sqlState=57014");
                canceled.countDown();
            }
        }

        void log(String event, String detail) {
            System.out.printf("WEEK7_LOCK_TRACE scenario=%s event=%s observedAt=%s %s%n", scenario, event, Instant.now(), detail);
        }

        @Override
        public void close() {
            LOCK_PROBE.compareAndSet(this, null);
        }
    }

    @Test
    void withdrawalWhileChatWaitsSuppressesAnswer() throws Exception {
        var admin = user("ADMIN");
        long id = document(admin, "将撤回的客户指南.pdf", PUBLIC_TEXT, 1, 0);
        publish(admin, id, PUBLISH_0);
        assertSuppressedWhenChatPauses(() -> {
            var withdrawn = read(send(request("PUT", DOCUMENTS + "/" + id + "/visibility", admin, "{\"published\":false}")), 200);
            assertThat(withdrawn.path("customerPublishedVersion").isNull()).isTrue();
        });
        System.out.println("WEEK7_ASK_WITHDRAW Chat paused -> HTTP withdrawal 200 -> model ANSWERED -> HTTP 200 NO_MATCH");
    }

    @Test
    void replacingAndRepublishingWhileChatWaitsStillSuppressesOldAnswer() throws Exception {
        var admin = user("ADMIN");
        when(embedding.embed(eq(MODEL), eq(List.of(PUBLIC_TEXT)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        var uploaded = mvc.perform(multipart(DOCUMENTS).file(new MockMultipartFile("file", "provided.txt", "text/plain",
                        PUBLIC_TEXT.getBytes(StandardCharsets.UTF_8))).header("Authorization", bearer(admin)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = json.readTree(uploaded.getContentAsByteArray()).path("id").asLong();
        publish(admin, id, PUBLISH_0);
        assertSuppressedWhenChatPauses(() -> {
            read(send(request("POST", DOCUMENTS + "/" + id + "/reprocess", admin, null)), 200);
            var republished = publish(admin, id, "{\"published\":true,\"processingVersion\":1}");
            assertThat(republished.path("customerPublishedVersion").asLong()).isEqualTo(1L);
        });
        System.out.println("WEEK7_ASK_NEW_VERSION Chat paused with v0 -> HTTP reprocess and publish v1 200 -> model ANSWERED -> HTTP 200 NO_MATCH");
    }

    @Test
    void conversationCleanupHasItsOwnScheduleWithTicketAutoCloseDisabled() {
        assertThat(scheduledTasks.getScheduledTasks())
                .extracting(Object::toString)
                .containsOnlyOnce(CaffeineCustomerConversationStore.class.getName() + ".cleanUp");
    }

    @Test
    void conversationHttpEnforcesRolesOwnershipAndValidation() throws Exception {
        var admin = user("ADMIN");
        var alice = user("CUSTOMER");
        var bob = user("CUSTOMER");
        String missing = UUID.randomUUID().toString();
        read(send(message(null, QUESTION, null)), 401);
        read(send(endConversation(null, missing)), 401);
        read(send(message(admin, QUESTION, null)), 403);
        read(send(endConversation(admin, missing)), 403);
        read(send(message(alice, QUESTION, "1-2-3-4-5")), 400);
        read(send(endConversation(alice, "1-2-3-4-5")), 400);
        read(send(request("POST", MESSAGES, alice, "{\"question\":\"问题\",\"conversationId\":25}")), 400);
        read(send(request("POST", MESSAGES, alice, "{\"question\":\"问题\",\"conversationId\":null}")), 400);
        read(send(message(alice, "甲".repeat(201), null)), 400);
        verifyNoInteractions(embedding, chat);

        var first = open(alice, QUESTION);
        assertNoMatch(first);
        String id = conversationId(first);
        var absent = read(send(message(bob, QUESTION, missing)), 404);
        var foreign = read(send(request("POST", MESSAGES, bob,
                json.writeValueAsString(Map.of("question", QUESTION, "conversationId", id, "accountId", alice.getId())))), 404);
        assertThat(foreign.path("detail")).isEqualTo(absent.path("detail"));
        assertThat(read(send(endConversation(bob, id)), 404).path("detail")).isEqualTo(absent.path("detail"));
        read(send(message(alice, "   ", id)), 400);
        var closed = send(endConversation(alice, id));
        assertThat(closed.statusCode()).isEqualTo(204);
        assertThat(closed.body()).isEmpty();
        assertThat(read(send(endConversation(alice, id)), 404).path("detail")).isEqualTo(absent.path("detail"));
        assertThat(read(send(message(alice, QUESTION, id)), 404).path("detail")).isEqualTo(absent.path("detail"));
        verify(embedding, times(1)).embedForCustomer(eq(MODEL), any(), any());
        var paths = read(send(request("GET", "/v3/api-docs", null, null)), 200).path("paths");
        assertThat(paths.path(MESSAGES).path("post").isObject()).isTrue();
        assertThat(paths.path(CONVERSATIONS + "/{id}").path("delete").isObject()).isTrue();
        System.out.println("WEEK7_CONVERSATION_SECURITY 401/403 on both routes; invalid UUID/body=400; cross-account and missing=404; owner DELETE=204 then 404");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conversationHttpDiscardsPendingAnswerAfterCloseOrReplacement(boolean replace) throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER");
        publish(admin, document(admin, "密码.txt", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(QUESTION + "\n" + FOLLOW_UP)), any(Duration.class)))
                .thenReturn(List.of(vector(1, 0)));
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(REFUND)), any(Duration.class))).thenReturn(List.of(vector(0, 1)));
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(REFUND + "\n" + FOLLOW_UP)), any(Duration.class)))
                .thenReturn(List.of(vector(0, 1)));
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (FOLLOW_UP.equals(call.<Map<String, Object>>getArgument(2).get("question"))) {
                started.countDown();
                assertThat(resume.await(6, TimeUnit.SECONDS)).isTrue();
            }
            return MODEL_ANSWER;
        });
        String oldId = conversationId(open(customer, QUESTION));
        var pending = HTTP.sendAsync(message(customer, FOLLOW_UP, oldId), HttpResponse.BodyHandlers.ofString());
        String newId = null;
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            read(send(message(customer, QUESTION, oldId)), 409);
            if (replace) {
                newId = conversationId(open(customer, REFUND));
                assertThat(newId).isNotEqualTo(oldId);
            } else {
                assertThat(send(endConversation(customer, oldId)).statusCode()).isEqualTo(204);
            }
        } finally {
            resume.countDown();
        }
        var discarded = read(pending.get(8, TimeUnit.SECONDS), 404);
        assertThat(discarded.has("answer")).isFalse();
        assertThat(discarded.toString()).doesNotContain(ANSWER);
        read(send(message(customer, QUESTION, oldId)), 404);
        read(send(endConversation(customer, oldId)), 404);
        if (replace) {
            assertNoMatch(read(send(message(customer, FOLLOW_UP, newId)), 200));
            verify(embedding).embedForCustomer(eq(MODEL), eq(List.of(REFUND + "\n" + FOLLOW_UP)), any(Duration.class));
        }
        verify(embedding).embedForCustomer(eq(MODEL), eq(List.of(QUESTION + "\n" + FOLLOW_UP)), any(Duration.class));
        verify(chat, times(2)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        System.out.printf("WEEK7_CONVERSATION_RACE replace=%s; concurrent=409; late answer=404; old ID remains unavailable%n", replace);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conversationHttpResolvesTopicAndOnlyUsesCurrentlyPublishedKnowledge(boolean reprocess) throws Exception {
        var admin = user("ADMIN");
        var customer = user("CUSTOMER");
        String passwordText = PUBLIC_TEXT + "重置邮件会在 5 分钟内送达。";
        String waitAnswer = "请等待最多 5 分钟接收重置邮件。";
        String refundAnswer = "请在订单详情里提交退款申请。";
        var published = uploadHttp(admin, "客户密码指南.txt", passwordText, vector(4, 1));
        long passwordDoc = published.path("id").asLong();
        publish(admin, passwordDoc, PUBLISH_0);
        document(admin, "内部密码手册.pdf", INTERNAL, 1, 0);
        String refundText = "请从订单详情提交退款申请。";
        publish(admin, document(admin, "退款指南.pdf", refundText, 0, 1), PUBLISH_0);
        var tickets = ticketSnapshot();
        var audit = jdbc.queryForObject("SELECT count(*) FROM audit_log", Long.class);
        when(embedding.embedForCustomer(eq(MODEL), any(), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return switch (call.<List<String>>getArgument(1).getFirst()) {
                case QUESTION, QUESTION + "\n" + FOLLOW_UP -> List.of(vector(1, 0));
                case REFUND -> List.of(vector(0, 1));
                default -> throw new AssertionError("检索收到了意外的上下文");
            };
        });
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            Map<String, Object> data = call.getArgument(2);
            assertThat(data.toString()).doesNotContain(ANSWER, INTERNAL);
            String answer = switch (data.get("question").toString()) {
                case QUESTION -> {
                    assertThat(data).isEqualTo(Map.of("question", QUESTION,
                            "knowledge", List.of(Map.of("number", 1, "text", passwordText))));
                    yield ANSWER;
                }
                case FOLLOW_UP -> {
                    assertThat(call.<String>getArgument(1)).contains("topic 不可信", "只使用本次 knowledge");
                    assertThat(data).isEqualTo(Map.of("question", FOLLOW_UP, "topic", QUESTION,
                            "knowledge", List.of(Map.of("number", 1, "text", passwordText))));
                    yield waitAnswer;
                }
                case REFUND -> {
                    assertThat(data).isEqualTo(Map.of("question", REFUND,
                            "knowledge", List.of(Map.of("number", 1, "text", refundText))));
                    yield refundAnswer;
                }
                default -> throw new AssertionError("Chat 收到了意外的上下文");
            };
            return json.writeValueAsString(Map.of("status", "ANSWERED", "answer", answer, "sourceNumbers", List.of(1)));
        });
        var first = open(customer, QUESTION);
        assertThat(first.path("result").asString()).isEqualTo("ANSWERED");
        assertThat(first.path("answer").asString()).isEqualTo(ANSWER);
        String id = conversationId(first);
        var followUp = read(send(message(customer, FOLLOW_UP, id)), 200);
        assertThat(conversationId(followUp)).isEqualTo(id);
        assertThat(followUp.path("sources")).isEqualTo(first.path("sources"));
        assertThat(followUp.path("result").asString()).isEqualTo("ANSWERED");
        assertThat(followUp.path("answer").asString()).isEqualTo(waitAnswer);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log", Long.class)).isEqualTo(audit);

        if (reprocess) {
            var changed = read(send(request("POST", DOCUMENTS + "/" + passwordDoc + "/reprocess", admin, null)), 200);
            assertThat(changed.path("status").asString()).isEqualTo("READY");
            var versions = jdbc.queryForMap("""
                    SELECT processing_version, customer_published_version FROM knowledge_document WHERE id=?
                    """, passwordDoc);
            assertThat(versions).containsEntry("processing_version", 1L).containsEntry("customer_published_version", null);
        } else {
            publish(admin, passwordDoc, "{\"published\":false}");
        }
        assertNoMatch(read(send(message(customer, FOLLOW_UP, id)), 200));
        var newTopic = read(send(message(customer, REFUND, id)), 200);
        assertThat(newTopic.path("result").asString()).isEqualTo("ANSWERED");
        assertThat(newTopic.path("answer").asString()).isEqualTo(refundAnswer);
        assertThat(newTopic.path("sources").path(0).path("documentName").asString()).isEqualTo("退款指南.pdf");
        verify(chat, times(3)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        assertThat(ticketSnapshot()).isEqualTo(tickets);
        System.out.printf("WEEK7_CONVERSATION_KNOWLEDGE reprocess=%s; follow-up uses topic; old source unavailable=NO_MATCH; new topic independent; no internal Chat input or ticket writes%n", reprocess);
    }

    @Test
    void conversationHttpSharesQuotaAndFullCachePreservesSingleRoundAndExistingSessions() throws Exception {
        var alice = user("CUSTOMER");
        var bob = user("CUSTOMER");
        var carol = user("CUSTOMER");
        String aliceId = conversationId(open(alice, QUESTION));
        String bobId = conversationId(open(bob, QUESTION));
        read(send(message(carol, QUESTION, null)), 503);
        for (int i = 0; i < 5; i++) {
            var single = read(send(ask(alice, QUESTION)), 200);
            assertNoMatch(single);
            assertThat(single.has("conversationId")).isFalse();
        }
        for (int i = 0; i < 4; i++) {
            assertNoMatch(read(send(message(alice, QUESTION, aliceId)), 200));
        }
        read(send(message(alice, QUESTION, aliceId)), 429);
        read(send(ask(alice, QUESTION)), 429);
        assertNoMatch(read(send(message(bob, QUESTION, bobId)), 200));
        assertNoMatch(read(send(ask(carol, QUESTION)), 200));
        assertThat(send(endConversation(bob, bobId)).statusCode()).isEqualTo(204);
        assertNoMatch(open(carol, QUESTION));
        verify(embedding, times(14)).embedForCustomer(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class));
        verifyNoInteractions(chat);
        System.out.println("WEEK7_CONVERSATION_LIMITS quota=10 shared; both routes=429; full cache=503 for opening; existing/single still work; DELETE releases capacity");
    }

    @Test
    void conversationHttpReclaimsFailedOpeningAndRetainsOnlySuccessfulTurnsAcrossGatewayAndSqlFailures() throws Exception {
        var admin = user("ADMIN");
        var failedCustomer = user("CUSTOMER");
        var customer = user("CUSTOMER");
        var another = user("CUSTOMER");
        publish(admin, document(admin, "密码.txt", PUBLIC_TEXT, 1, 0), PUBLISH_0);
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(REFUND)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        when(embedding.embedForCustomer(eq(MODEL), eq(List.of(QUESTION + "\n" + FOLLOW_UP)), any(Duration.class)))
                .thenReturn(List.of(vector(1, 0)));
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答")))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "合成 Chat 故障"))
                .thenReturn(MODEL_ANSWER, MODEL_ANSWER)
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "合成 Chat 故障"))
                .thenReturn(MODEL_ANSWER);
        var failedOpening = read(send(message(failedCustomer, QUESTION, null)), 502);
        assertThat(failedOpening.has("conversationId")).isFalse();
        String id = conversationId(open(customer, QUESTION));
        assertThat(open(another, QUESTION).path("result").asString()).isEqualTo("ANSWERED");
        assertThat(read(send(message(customer, REFUND, id)), 502).has("result")).isFalse();
        try (var locker = independentDatabaseConnection(); var observer = independentDatabaseConnection()) {
            var lock = holdExclusiveLock(locker, "knowledge_chunk");
            try (var probe = observeLock("conversation", lock)) {
                observeEmbeddingStart(probe, REFUND);
                var timeout = assertSqlTimeoutWhileLocked(observer, probe, sendObserved(message(customer, REFUND, id), probe));
                assertThat(timeout.has("result")).isFalse();
                verify(chat, times(4)).complete(any(), anyString(), anyMap(), eq("客户问答"));
            }
            locker.rollback();
        }
        var recovered = read(send(message(customer, FOLLOW_UP, id)), 200);
        assertThat(recovered.path("result").asString()).isEqualTo("ANSWERED");
        assertThat(conversationId(recovered)).isEqualTo(id);
        verify(embedding).embedForCustomer(eq(MODEL), eq(List.of(QUESTION + "\n" + FOLLOW_UP)), any(Duration.class));
        verify(chat, times(5)).complete(any(), anyString(), anyMap(), eq("客户问答"));
        System.out.println("WEEK7_CONVERSATION_FAILURE first 502 has no ID and capacity reclaimed; follow-up 502/SQL 504 do not enter history; same ID subsequently answers");
    }

    private void assertSuppressedWhenChatPauses(CheckedAction change) throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            started.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return MODEL_ANSWER;
        });
        var customer = user("CUSTOMER");
        var before = ticketSnapshot();
        var pending = HTTP.sendAsync(ask(customer, QUESTION), HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(started.await(8, TimeUnit.SECONDS)).isTrue();
            change.run(); // 管理操作必须在模型继续前完成并提交。
        } finally {
            resume.countDown();
        }
        assertNoMatch(read(pending.get(10, TimeUnit.SECONDS), 200));
        assertThat(ticketSnapshot()).isEqualTo(before);
    }

    private void assertNoMatch(JsonNode response) {
        assertThat(response.path("result").asString()).isEqualTo("NO_MATCH");
        assertThat(response.path("answer").asString()).isEmpty();
        assertThat(response.path("sources").isArray()).isTrue();
        assertThat(response.path("sources").size()).isZero();
        assertThat(response.path("message").asString()).contains("提交工单");
        assertThat(response.toString()).doesNotContain(ANSWER);
    }

    private List<List<String>> ticketSnapshot() {
        return List.of("ticket", "ticket_message", "ticket_history", "ai_suggestion").stream()
                .map(table -> jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY id", String.class)).toList();
    }

    private JsonNode publish(AppUser admin, long id, String body) throws Exception {
        return read(send(request("PUT", DOCUMENTS + "/" + id + "/visibility", admin, body)), 200);
    }

    private long document(AppUser admin, String name, String body, int x, int y) {
        long id = jdbc.queryForObject("""
                INSERT INTO knowledge_document(name,file_type,storage_key,file_size,status,uploader_id,embedding_model)
                VALUES (?,'PDF',?,1,'READY',?,?) RETURNING id
                """, Long.class, name, UUID.randomUUID().toString(), admin.getId(), MODEL);
        String vector = "[" + x + "," + y + ",0".repeat(2046) + "]";
        jdbc.update("""
                INSERT INTO knowledge_chunk(document_id,chunk_index,content,heading_path,page_number,embedding)
                VALUES (?,0,?,CAST(? AS jsonb),7,CAST(? AS vector))
                """, id, body, "[\"账户\",\"密码\"]", vector);
        return id;
    }

    private AppUser user(String... roles) {
        var user = new AppUser();
        user.setUsername("ask-" + UUID.randomUUID());
        user.setId(jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                Long.class, user.getUsername(), "x".repeat(60)));
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role(user_id, role_id) SELECT ?, id FROM role WHERE code=?", user.getId(), role);
        }
        return user;
    }

    private HttpRequest ask(AppUser user, String question) {
        return request("POST", ASK, user, json.writeValueAsString(Map.of("question", question)));
    }

    private HttpRequest message(AppUser user, String question, String id) {
        return request("POST", MESSAGES, user, json.writeValueAsString(id == null ? Map.of("question", question)
                : Map.of("question", question, "conversationId", id)));
    }

    private HttpRequest endConversation(AppUser user, String id) {
        return request("DELETE", CONVERSATIONS + "/" + id, user, null);
    }

    private JsonNode open(AppUser customer, String question) throws Exception {
        return rememberOpening(customer, send(message(customer, question, null)));
    }

    private JsonNode rememberOpening(AppUser customer, HttpResponse<String> response) {
        var opening = read(response, 200);
        openConversations.put(customer, conversationId(opening));
        return opening;
    }

    private static String conversationId(JsonNode response) {
        String id = response.path("conversationId").asString();
        assertThat(UUID.fromString(id).toString()).isEqualTo(id);
        return id;
    }

    private HttpRequest request(String method, String path, AppUser user, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(25));
        if (user != null) {
            request.header("Authorization", bearer(user));
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private String bearer(AppUser user) {
        return "Bearer " + SessionJwtFixtures.issue(jdbc, tokens, user, List.of());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode read(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("HTTP body %s", response.body()).isEqualTo(expected);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(value ->
                assertThat(value).startsWith(expected >= 400 ? "application/problem+json" : "application/json"));
        return json.readTree(response.body());
    }

    private static float[] vector(int x, int y) {
        var vector = new float[2048];
        vector[0] = x;
        vector[1] = y;
        return vector;
    }

    @FunctionalInterface
    interface CheckedAction {
        void run() throws Exception;
    }
}
