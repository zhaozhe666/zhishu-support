package com.zhishu.support.assistant;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.chat.ChatCompletionsClient;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.knowledge.embedding.CustomerVectorMetrics;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingProperties;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddings;
import com.zhishu.support.knowledge.embedding.QueryEmbeddingHttpStub;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCache;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCacheProperties;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorIdentity;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCodec;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** No local database/credentials: real HTTP, disposable pgvector and authenticated Redis containers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=query-cache-acceptance", "app.admin-init.enabled=false",
        "app.ticket.auto-close.enabled=false", "app.knowledge.embedding.api-key=synthetic-test-only",
        "app.customer-assistant.chat.model=synthetic-chat", "app.customer-assistant.top-k=2",
        "app.customer-assistant.min-score=0.1", "app.customer-assistant.max-concurrent=2",
        "app.customer-assistant.quota-requests=10000", "app.customer-assistant.quota-window=24h",
        "app.customer-assistant.request-timeout=4s", "app.customer-assistant.conversation.max-active=20",
        "app.customer-assistant.conversation.idle-timeout=1s", "spring.datasource.hikari.maximum-pool-size=3",
        "app.knowledge.query-cache.enabled=true", "app.knowledge.query-cache.environment=isolated-acceptance",
        "app.knowledge.query-cache.provider=loopback-https", "app.knowledge.query-cache.redis-host=127.0.0.1",
        "app.knowledge.query-cache.redis-password=synthetic-redis-only",
        "app.knowledge.query-cache.hmac-secret=synthetic-independent-cache-key-at-least-32-bytes",
        "app.knowledge.query-cache.space-version=acceptance-1",
        "app.knowledge.query-cache.read-timeout=100ms", "app.knowledge.query-cache.command-timeout=50ms",
        "app.knowledge.query-cache.write-timeout=100ms"
})
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(OutputCaptureExtension.class)
class QueryVectorCacheAcceptanceTests {
    private static final String MODEL = "Qwen/Qwen3-Embedding-8B";
    private static final String PASSWORD = "synthetic-redis-only";
    private static final String ASK = "/api/customer-assistant/ask";
    private static final String MESSAGES = "/api/customer-assistant/conversations/messages";
    private static final String ANSWER = "{\"status\":\"ANSWERED\",\"answer\":\"合成答案\",\"sourceNumbers\":[1]}";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();
    private static final QueryEmbeddingHttpStub MODEL_SERVER = new QueryEmbeddingHttpStub();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final int REDIS_LOOPBACK_PORT = freeLoopbackPort();
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("isolated_query_cache")
            .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(
                    new com.github.dockerjava.api.model.PortBinding(
                            com.github.dockerjava.api.model.Ports.Binding.bindIpAndPort("127.0.0.1", 0),
                            new com.github.dockerjava.api.model.ExposedPort(5432))));
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse(System.getProperty("query-cache.test.redis-image", "redis:8-alpine")))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", PASSWORD, "--save", "", "--appendonly", "no",
                    "--maxmemory", "256mb", "--maxmemory-policy", "allkeys-lfu")
            .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(
                    new com.github.dockerjava.api.model.PortBinding(
                            com.github.dockerjava.api.model.Ports.Binding.bindIpAndPort("127.0.0.1", REDIS_LOOPBACK_PORT),
                            new com.github.dockerjava.api.model.ExposedPort(6379))));
    @TempDir static Path files;

    @DynamicPropertySource static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("app.jwt.secret", () -> "synthetic-jwt-key-" + UUID.randomUUID() + UUID.randomUUID());
        registry.add("app.knowledge.import.storage-root", () -> files.toString());
        registry.add("app.knowledge.embedding.endpoint", MODEL_SERVER::endpoint);
        registry.add("app.knowledge.query-cache.redis-port", () -> REDIS.getMappedPort(6379));
    }

    @TestConfiguration static class FixtureConfig {
        @Bean @Primary KnowledgeEmbeddingClient isolatedEmbedding(KnowledgeEmbeddingProperties config, CustomerVectorMetrics metrics) {
            return MODEL_SERVER.client(config, metrics);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService tokens;
    @Autowired QueryVectorCache cache;
    @Autowired QueryVectorCacheProperties cacheConfig;
    @Autowired KnowledgeEmbeddingProperties modelConfig;
    @Autowired CustomerVectorMetrics metrics;
    @Autowired CustomerAssistantAdmission admission;
    @MockitoSpyBean KnowledgeEmbeddings embeddings;
    @MockitoBean ChatCompletionsClient chat;
    private final AtomicBoolean bypass = new AtomicBoolean();
    private final AtomicReference<List<Long>> vectorTimes = new AtomicReference<>();

    @BeforeEach void prepare() throws Exception {
        MODEL_SERVER.resetBehavior();
        redis("FLUSHDB"); // This container was created by this test class and is never a daily instance.
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_document");
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenReturn(ANSWER);
        var disabled = new QueryVectorCacheProperties(false, "", "", "", 0, "", "", "", "", "",
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Duration.ZERO);
        var baseline = new KnowledgeEmbeddings(modelConfig, MODEL_SERVER.client(modelConfig, metrics), new QueryVectorCache(disabled, modelConfig));
        doAnswer(call -> {
            long start = System.nanoTime();
            try {
                if (bypass.get()) return baseline.customerQueryVector(call.getArgument(0), call.<Supplier<Duration>>getArgument(1));
                return call.callRealMethod();
            } finally {
                var times = vectorTimes.get();
                if (times != null) times.add(System.nanoTime() - start);
            }
        }).when(embeddings).customerQueryVector(anyString(), org.mockito.ArgumentMatchers.<Supplier<Duration>>any());
    }

    @AfterEach void restore() { MODEL_SERVER.resetBehavior(); bypass.set(false); vectorTimes.set(null); }
    @AfterAll static void report() throws Exception {
        MODEL_SERVER.close();
        Files.writeString(Path.of("target/query-cache-acceptance.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(REPORT));
    }

    @Test @Order(1) void fixedSerialBaselineColdWarmAndUniqueLatency() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("isolated_query_cache");
        var account = user("CUSTOMER");
        var inputs = new ArrayList<String>();
        for (int repetition = 0; repetition < 5; repetition++) for (int id = 0; id < 200; id++) inputs.add("合成固定查询-" + id);
        Collections.shuffle(inputs, new Random(18002048));
        // Warm JVM, TLS and authentication/SQL paths before collecting either baseline or cache figures.
        bypass.set(true);
        for (int i = 0; i < 12; i++) read(send(ask(account, "预备样本-" + i)), 200);
        var baseline = runSeries(account, inputs, true);
        var cold = runSeries(account, inputs, false);
        var warm = runSeries(account, inputs, false);
        REPORT.put("redisAfter200", memory("合成固定查询-0"));
        var unique = java.util.stream.IntStream.range(0, 200).mapToObj(i -> "合成全唯一查询-" + i).toList();
        var uniqueBaseline = runSeries(account, unique, true);
        var uniqueCache = runSeries(account, unique, false);
        REPORT.put("fixture", Map.of("dimensions", 2048, "seed", 18002048, "uniqueTexts", 200, "queries", 1000,
                "repeatRatio", 0.8, "concurrency", 2, "sessionCapacity", 20, "modelDelayMs", 2,
                "documentCount", 0, "serial", true));
        REPORT.put("series", List.of(baseline.report("disabled-baseline"), cold.report("empty-cache"), warm.report("warm-replay"),
                uniqueBaseline.report("all-unique-disabled"), uniqueCache.report("all-unique-cache")));
        REPORT.put("timeoutsMs", Map.of("read", 100, "command", 50, "write", 100));
        System.out.printf(Locale.ROOT, "QUERY_CACHE_FIXED baselineHttp=%d coldHttp=%d coldHits=%d warmHttp=%d warmHits=%d%n",
                baseline.http(), cold.http(), cold.hits(), warm.http(), warm.hits());
        assertThat(baseline.http()).isEqualTo(1000);
        assertThat(cold.http()).isEqualTo(200);
        assertThat(cold.hits()).isEqualTo(800);
        assertThat(warm.http()).isZero();
        assertThat(warm.hits()).isEqualTo(1000);
    }

    @Test @Order(2) void cachedVectorsRespectCurrentDocumentsAndRecheckSourcesAfterChat() throws Exception {
        var customer = user("CUSTOMER");
        String question = "合成知识时效查询";
        long id = document(question);
        var before = ticketSnapshot();
        int http = MODEL_SERVER.received();
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("ANSWERED");
        jdbc.update("UPDATE knowledge_document SET customer_published_version=NULL WHERE id=?", id);
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("NO_MATCH");
        jdbc.update("UPDATE knowledge_document SET customer_published_version=processing_version WHERE id=?", id);
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("ANSWERED");
        jdbc.update("UPDATE knowledge_document SET status='DISABLED',processing_version=processing_version+1,customer_published_version=NULL WHERE id=?", id);
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("NO_MATCH");
        jdbc.update("UPDATE knowledge_document SET status='READY',processing_version=processing_version+1 WHERE id=?", id);
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("NO_MATCH");
        jdbc.update("UPDATE knowledge_document SET customer_published_version=processing_version WHERE id=?", id);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            entered.countDown(); assertThat(release.await(2, TimeUnit.SECONDS)).isTrue(); return ANSWER;
        });
        var pending = HTTP.sendAsync(ask(customer, question), HttpResponse.BodyHandlers.ofString());
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        jdbc.update("UPDATE knowledge_document SET customer_published_version=NULL,processing_version=processing_version+1 WHERE id=?", id);
        release.countDown();
        assertThat(read(pending.get(3, TimeUnit.SECONDS), 200).path("result").asString()).isEqualTo("NO_MATCH");
        assertThat(MODEL_SERVER.received() - http).isEqualTo(1);
        assertThat(ticketSnapshot()).isEqualTo(before);
        REPORT.put("currentKnowledge", Map.of("queries", 6, "embeddingHttp", 1, "oldAnswersBlocked", true, "ticketWrites", 0));
        // A successful vector remains reusable even when the subsequent Chat call fails.
        String chatFailure = "合成Chat失败后查询向量仍可复用"; document(chatFailure);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenThrow(
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY, "合成安全错误"));
        http = MODEL_SERVER.received(); read(send(ask(customer, chatFailure)), 502);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenReturn(ANSWER);
        read(send(ask(customer, chatFailure)), 200);
        assertThat(MODEL_SERVER.received() - http).isEqualTo(1);
        REPORT.put("chatFailure", Map.of("requests", 2, "embeddingHttp", 1, "successfulVectorReusable", true));
    }

    @Test @Order(3) void warmedHitStillRequiresAuthenticationQuotaConcurrencyAndConversationOwnership() throws Exception {
        var customer = user("CUSTOMER"); var other = user("CUSTOMER"); var agent = user("AGENT");
        String question = "合成保护查询";
        read(send(ask(customer, question)), 200);
        int http = MODEL_SERVER.received();
        read(send(request("POST", ASK, null, Map.of("question", question))), 401);
        read(send(ask(agent, question)), 403);
        for (int i = 1; i < 10000; i++) try (var ignored = admission.acquire(customer.user().getId())) { }
        read(send(ask(customer, question)), 429);
        try (var first = admission.acquire(other.user().getId()); var second = admission.acquire(other.user().getId())) {
            read(send(ask(other, question)), 503);
        }
        var opening = read(send(message(other, question, null)), 200);
        String id = opening.path("conversationId").asString();
        read(send(message(user("CUSTOMER"), question, id)), 404);
        send(request("DELETE", "/api/customer-assistant/conversations/" + id, other, null));
        assertThat(MODEL_SERVER.received()).isEqualTo(http);
        REPORT.put("hitGuards", Map.of("unauthorized", 401, "wrongRole", 403, "quota", 429, "capacity", 503, "wrongOwner", 404,
                "embeddingHttpAfterWarm", 0));
    }

    @Test @Order(4) void sameShortFollowUpUsesFinalTopicAndClosedReplacedExpiredTurnsDiscardLateResults() throws Exception {
        String refund = "怎么申请退款？"; String password = "怎么重置密码？"; String follow = "那要等多久？";
        var first = user("CUSTOMER"); var second = user("CUSTOMER");
        int before = MODEL_SERVER.received();
        String refundId = read(send(message(first, refund, null)), 200).path("conversationId").asString();
        String passwordId = read(send(message(second, password, null)), 200).path("conversationId").asString();
        read(send(message(first, follow, refundId)), 200);
        read(send(message(second, follow, passwordId)), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(4);
        String refundKey = new QueryVectorIdentity(cacheConfig, modelConfig).key(refund + "\n" + follow);
        String passwordKey = new QueryVectorIdentity(cacheConfig, modelConfig).key(password + "\n" + follow);
        assertThat(refundKey).isNotEqualTo(passwordKey);
        assertThat(cache.get(refund + "\n" + follow, Duration.ofSeconds(1))).containsExactly(QueryEmbeddingHttpStub.vector(refund + "\n" + follow));
        assertThat(cache.get(password + "\n" + follow, Duration.ofSeconds(1))).containsExactly(QueryEmbeddingHttpStub.vector(password + "\n" + follow));
        read(send(message(first, follow, refundId)), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(4);
        send(request("DELETE", "/api/customer-assistant/conversations/" + refundId, first, null));
        send(request("DELETE", "/api/customer-assistant/conversations/" + passwordId, second, null));

        String question = "合成迟到会话"; document(question);
        for (String ending : List.of("closed", "replaced", "expired")) {
            var account = user("CUSTOMER");
            when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenReturn(ANSWER);
            String id = read(send(message(account, question, null)), 200).path("conversationId").asString();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
                entered.countDown(); assertThat(release.await(3, TimeUnit.SECONDS)).isTrue(); return ANSWER;
            });
            var pending = HTTP.sendAsync(message(account, question, id), HttpResponse.BodyHandlers.ofString());
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            if (ending.equals("closed")) send(request("DELETE", "/api/customer-assistant/conversations/" + id, account, null));
            if (ending.equals("replaced")) {
                // A replacement opening with no matching published documents completes without Chat.
                jdbc.update("UPDATE knowledge_document SET customer_published_version=NULL");
                read(send(message(account, "合成替换主题", null)), 200);
            }
            if (ending.equals("expired")) Thread.sleep(1100);
            release.countDown();
            read(pending.get(3, TimeUnit.SECONDS), 404);
            jdbc.update("UPDATE knowledge_document SET customer_published_version=processing_version");
        }
        REPORT.put("conversationIsolation", Map.of("differentTopicsHttp", 4, "repeatedFinalTextExtraHttp", 0,
                "closedLate", 404, "replacedLate", 404, "expiredLate", 404));
    }

    @Test @Order(5) void redisTimeoutAndWriteFailureFallbackOnceAndExpiryDoesNotRenew() throws Exception {
        var customer = user("CUSTOMER");
        int before = MODEL_SERVER.received();
        redis("CLIENT", "PAUSE", "250", "ALL");
        read(send(ask(customer, "合成Redis暂停")), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(1);
        Thread.sleep(280);
        redis("ACL", "SETUSER", "default", "-set");
        before = MODEL_SERVER.received();
        try {
            read(send(ask(customer, "合成写入失败")), 200);
            assertThat(MODEL_SERVER.received() - before).isEqualTo(1);
        } finally { redis("ACL", "SETUSER", "default", "+set"); }
        String question = "合成过期查询";
        read(send(ask(customer, question)), 200);
        String key = new QueryVectorIdentity(cacheConfig, modelConfig).key(question);
        long initialTtl = Long.parseLong(redis("PTTL", key));
        assertThat(initialTtl).isBetween(77_759_000L, 86_400_000L);
        redis("PEXPIRE", key, "700");
        long ttlBefore = Long.parseLong(redis("PTTL", key));
        before = MODEL_SERVER.received();
        read(send(ask(customer, question)), 200);
        assertThat(MODEL_SERVER.received()).isEqualTo(before);
        assertThat(Long.parseLong(redis("PTTL", key))).isLessThan(ttlBefore);
        Thread.sleep(750);
        read(send(ask(customer, question)), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(1);
        REPORT.put("redisFailures", Map.of("pausedReadFallbackHttp", 1, "failedWriteHttp", 1, "ttlReloadHttp", 1,
                "hitRenewsTtl", false, "stats", cache.stats()));
    }

    @Test @Order(6) void coldRequestsKeepOriginalConcurrencyAndNeverMergeOrDuplicateHttp() throws Exception {
        var a = user("CUSTOMER"); var b = user("CUSTOMER"); var c = user("CUSTOMER");
        for (boolean sameKey : List.of(true, false)) {
            var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
            MODEL_SERVER.pause(entered, release);
            int before = MODEL_SERVER.received();
            String question = "合成并发" + sameKey;
            var first = HTTP.sendAsync(ask(a, question), HttpResponse.BodyHandlers.ofString());
            var second = HTTP.sendAsync(ask(b, sameKey ? question : question + "另一键"), HttpResponse.BodyHandlers.ofString());
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            read(send(ask(c, question)), 503);
            release.countDown();
            read(first.get(3, TimeUnit.SECONDS), 200); read(second.get(3, TimeUnit.SECONDS), 200);
            MODEL_SERVER.resetBehavior();
            assertThat(MODEL_SERVER.received() - before).isEqualTo(2);
            read(send(ask(c, question)), 200);
        }
        assertThat(cache.stats().coalescedWaits()).isZero();
        REPORT.put("concurrency", Map.of("sameKeyAdmitted", 2, "sameKeyEmbeddingHttp", 2, "overflowStatus", 503,
                "differentKeysInModelSimultaneously", 2, "coalescedWaits", 0));
    }

    @Test @Order(7) void failedEmbeddingIsNeverCachedAndLaterRequestsCanReusePermit() throws Exception {
        var customer = user("CUSTOMER"); String question = "合成模型失败";
        int before = MODEL_SERVER.received();
        MODEL_SERVER.status(500);
        read(send(ask(customer, question)), 502); read(send(ask(customer, question)), 502);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(2);
        MODEL_SERVER.resetBehavior(); read(send(ask(customer, question)), 200); read(send(ask(customer, question)), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(3);
        REPORT.put("failedEmbedding", Map.of("failedRequests", 2, "failedHttp", 2, "successfulReloadHttp", 1, "nextHitHttp", 0));
    }

    @Test @Order(8) void corruptAndOversizedRedisValuesReloadOnceWithoutLeakingInput(CapturedOutput output) throws Exception {
        var customer = user("CUSTOMER"); String question = "SYNTHETIC_QUESTION_MUST_NEVER_APPEAR_IN_PRODUCTION_LOGS";
        var identity = new QueryVectorIdentity(cacheConfig, modelConfig); String key = identity.key(question);
        read(send(ask(customer, question)), 200);
        int before = MODEL_SERVER.received(); long corruptBefore = cache.stats().corrupt();
        for (String mutation : List.of("truncated", "oversized", "checksum", "version", "dimension", "nonfinite", "zero")) {
            // Mutation occurs solely inside this test's disposable Redis, never in application diagnostics.
            byte[] payload = new QueryVectorCodec(2048, identity.fingerprint()).encode(QueryEmbeddingHttpStub.vector(question));
            switch (mutation) {
                case "truncated" -> payload = Arrays.copyOf(payload, 20);
                case "oversized" -> { redis("EVAL", "redis.call('SET',KEYS[1],string.rep('x',1000000),'EX',60) return 1", "1", key); }
                case "checksum" -> payload[payload.length - 1] ^= 1;
                case "version" -> ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).putInt(4, 99);
                case "dimension" -> ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).putInt(8, 1024);
                case "nonfinite" -> ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).putFloat(44, Float.NaN);
                case "zero" -> Arrays.fill(payload, 44, payload.length - 32, (byte)0);
            }
            if (Set.of("version", "dimension", "nonfinite", "zero").contains(mutation)) {
                byte[] checksum = MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(payload, payload.length - 32));
                System.arraycopy(checksum, 0, payload, payload.length - 32, 32);
            }
            if (!mutation.equals("oversized")) {
                redis("EVAL", "local h=ARGV[1]; local b={}; for i=1,string.len(h),2 do b[#b+1]=string.char(tonumber(string.sub(h,i,i+1),16)) end " +
                        "redis.call('SET',KEYS[1],table.concat(b),'EX',60) return 1", "1", key, HexFormat.of().formatHex(payload));
            }
            read(send(ask(customer, question)), 200);
        }
        assertThat(MODEL_SERVER.received() - before).isEqualTo(7);
        assertThat(cache.stats().corrupt() - corruptBefore).isEqualTo(7);
        assertThat(output.getAll()).doesNotContain(question, key, cacheConfig.hmacSecret(), PASSWORD,
                "Authorization:", "Bearer synthetic-test-only", QueryEmbeddingHttpStub.literal(question));
        REPORT.put("corruption", Map.of("requests", 7, "embeddingHttp", 7, "safeLogCheck", true,
                "validChecksumsForSemanticMutations", true));
    }

    @Test @Order(9) void unavailableRestartedRedisAndSlowCancelledModelDoNotDuplicateHttp() throws Exception {
        var customer = user("CUSTOMER"); int before = MODEL_SERVER.received();
        var docker = org.testcontainers.DockerClientFactory.instance().client();
        docker.stopContainerCmd(REDIS.getContainerId()).withTimeout(1).exec();
        try {
            var failureInputs = java.util.stream.IntStream.range(0, 20).mapToObj(i -> "合成Redis停止-" + i).toList();
            var failed = runSeries(customer, failureInputs, false);
            REPORT.put("unavailableRedisSeries", failed.report("redis-stopped-fallback"));
            assertThat(failed.http()).isEqualTo(20);
        }
        finally { docker.startContainerCmd(REDIS.getContainerId()).exec(); }
        assertThat(MODEL_SERVER.received() - before).isEqualTo(20);
        // Restart restores an empty non-persistent cache. Probe readiness with a bounded test watchdog.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            try { if (redis("PING").equals("PONG")) break; } catch (Exception ignored) { }
            assertThat(System.nanoTime()).isLessThan(deadline); Thread.sleep(25);
        }
        before = MODEL_SERVER.received();
        read(send(ask(customer, "合成Redis重启恢复")), 200); read(send(ask(customer, "合成Redis重启恢复")), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(1);
        MODEL_SERVER.delay(Duration.ofMillis(4500));
        before = MODEL_SERVER.received(); long cancellations = metrics.snapshot().httpCancelled(); int disconnects = MODEL_SERVER.disconnected();
        read(send(ask(customer, "合成慢模型取消")), 504);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(1);
        assertThat(metrics.snapshot().httpCancelled() - cancellations).isEqualTo(1);
        Thread.sleep(700);
        assertThat(MODEL_SERVER.disconnected() - disconnects).isEqualTo(1);
        MODEL_SERVER.resetBehavior();
        read(send(ask(customer, "合成慢模型取消")), 200); read(send(ask(customer, "合成慢模型取消")), 200);
        assertThat(MODEL_SERVER.received() - before).isEqualTo(2);
        REPORT.put("restartAndCancellation", Map.of("stoppedRedisRequests", 20, "stoppedRedisHttp", 20, "restartColdWarmHttp", 1,
                "timedOutRequestHttp", 1, "cancelledHttpExchanges", 1, "serverObservedDisconnects", 1,
                "lateResultCached", false, "permitReusable", true));
    }

    @Test @Order(10) void documentUploadReprocessAndInternalVectorEntryNeverReadOrWriteCustomerCache() throws Exception {
        var admin = user("ADMIN"); String text = "合成文档与内部入口隔离 " + UUID.randomUUID();
        // Prepopulate the customer key to make an accidental reuse observable as a missing wire request.
        cache.put(text, QueryEmbeddingHttpStub.vector(text), Duration.ofSeconds(1));
        var snapshot = cache.stats(); int before = MODEL_SERVER.received();
        String boundary = "query-cache-isolation-boundary";
        String multipart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"synthetic-cache.txt\"\r\n" +
                "Content-Type: text/plain\r\n\r\n" + text + "\r\n--" + boundary + "--\r\n";
        var upload = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/knowledge/documents"))
                .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + admin.token())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(multipart)).build();
        long id = read(send(upload), 201).path("id").asLong();
        read(send(request("POST", "/api/knowledge/documents/" + id + "/reprocess", admin, null)), 200);
        assertThat(embeddings.queryVector(text)).isEqualTo(QueryEmbeddingHttpStub.literal(text));
        assertThat(MODEL_SERVER.received() - before).isEqualTo(3);
        assertThat(cache.stats().reads()).isEqualTo(snapshot.reads());
        assertThat(cache.stats().writes()).isEqualTo(snapshot.writes());
        REPORT.put("excludedPaths", Map.of("uploadHttp", 1, "reprocessHttp", 1, "internalQueryVectorHttp", 1,
                "customerCacheReads", 0, "customerCacheWrites", 0));
    }

    @Test @Order(11) void memoryMeasurementsAtRepresentativeScalesAndEvictionRemainDisposable() throws Exception {
        String question = "合成容量测量";
        read(send(ask(user("CUSTOMER"), question)), 200);
        String key = new QueryVectorIdentity(cacheConfig, modelConfig).key(question);
        var sizes = new ArrayList<Map<String, Object>>();
        sizes.add(memory(question));
        // Same actual binary payload, equivalent key byte length and an expiry on every isolated fixture entry.
        String script = "local v=redis.call('GET',KEYS[1]); for i=1,tonumber(ARGV[1]) do " +
                "redis.call('SET',string.rep('x',string.len(KEYS[1])-10)..string.format('%010d',i),v,'EX',3600) end return 1";
        for (int count : List.of(500, 2000, 10000, 40000)) {
            // Re-read original before eviction can remove it, avoiding reliance on a key surviving LFU pressure.
            if (redis("EXISTS", key).equals("0")) cache.put(question, QueryEmbeddingHttpStub.vector(question), Duration.ofSeconds(1));
            redis("EVAL", script, "1", key, Integer.toString(count));
            var measure = memory(question); measure.put("targetEntries", count + 1); sizes.add(measure);
        }
        REPORT.put("memoryScales", sizes);
        assertThat(Long.parseLong(redis("INFO", "stats").lines().filter(s -> s.startsWith("evicted_keys:"))
                .findFirst().orElseThrow().split(":")[1].strip())).isPositive();
        REPORT.put("modelFixtureTotals", Map.of("received", MODEL_SERVER.received(), "completed", MODEL_SERVER.completed(),
                "disconnected", MODEL_SERVER.disconnected()));
    }

    @Test @Order(12) void syntheticChatBaselineAndWarmHitReportCompleteAnswerPath() throws Exception {
        var customer = user("CUSTOMER"); String question = "合成完整回答延迟样本"; document(question);
        var inputs = Collections.nCopies(20, question);
        var disabled = runSeries(customer, inputs, true);
        bypass.set(false); read(send(ask(customer, question)), 200);
        var warm = runSeries(customer, inputs, false);
        assertThat(disabled.http()).isEqualTo(20); assertThat(warm.http()).isZero(); assertThat(warm.hits()).isEqualTo(20);
        assertThat(read(send(ask(customer, question)), 200).path("result").asString()).isEqualTo("ANSWERED");
        REPORT.put("syntheticChatSeries", List.of(disabled.report("fixed-chat-disabled"), warm.report("fixed-chat-warm")));
    }

    @Test @Order(13) void warmConcurrentHitsKeepOriginalPermitsAndSendNoEmbeddingHttp() throws Exception {
        var a = user("CUSTOMER"); var b = user("CUSTOMER"); var overflow = user("CUSTOMER");
        String question = "合成热点并发许可"; document(question); read(send(ask(a, question)), 200);
        var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
        when(chat.complete(any(), anyString(), anyMap(), eq("客户问答"))).thenAnswer(call -> {
            entered.countDown(); assertThat(release.await(2, TimeUnit.SECONDS)).isTrue(); return ANSWER;
        });
        int before = MODEL_SERVER.received(); long hits = cache.stats().hits();
        var first = HTTP.sendAsync(ask(a, question), HttpResponse.BodyHandlers.ofString());
        var second = HTTP.sendAsync(ask(b, question), HttpResponse.BodyHandlers.ofString());
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue(); read(send(ask(overflow, question)), 503);
        release.countDown(); read(first.get(3, TimeUnit.SECONDS), 200); read(second.get(3, TimeUnit.SECONDS), 200);
        assertThat(MODEL_SERVER.received() - before).isZero(); assertThat(cache.stats().hits() - hits).isEqualTo(2);
        REPORT.put("hotConcurrency", Map.of("admitted", 2, "embeddingHttp", 0, "directHits", 2, "overflowStatus", 503));
    }

    private Series runSeries(Account account, List<String> inputs, boolean disabled) throws Exception {
        bypass.set(disabled); var vector = new ArrayList<Long>(); vectorTimes.set(vector);
        var elapsed = new ArrayList<Long>(); var statuses = new TreeMap<Integer, Integer>();
        int before = MODEL_SERVER.received(); long hitsBefore = cache.stats().hits(); long sentBefore = metrics.snapshot().httpSent();
        for (String input : inputs) {
            long start = System.nanoTime(); var response = send(ask(account, input)); elapsed.add(System.nanoTime() - start);
            statuses.merge(response.statusCode(), 1, Integer::sum);
            read(response, 200);
        }
        vectorTimes.set(null);
        assertThat(metrics.snapshot().httpSent() - sentBefore).as("real transport sends match loopback server receives")
                .isEqualTo(MODEL_SERVER.received() - before);
        return new Series(inputs.size(), MODEL_SERVER.received() - before, cache.stats().hits() - hitsBefore,
                percentile(vector, 0.5), percentile(vector, 0.95), percentile(elapsed, 0.5), percentile(elapsed, 0.95), statuses);
    }

    private static double percentile(List<Long> nanos, double q) {
        var ordered = nanos.stream().sorted().toList(); return ordered.get(Math.max(0, (int)Math.ceil(q * ordered.size()) - 1)) / 1_000_000d;
    }
    private record Series(int requests, int http, long hits, double vectorP50, double vectorP95,
                          double endToEndP50, double endToEndP95, Map<Integer,Integer> statuses) {
        Map<String, Object> report(String name) {
            return Map.of("name", name, "requests", requests, "embeddingHttp", http, "directHits", hits,
                    "vectorP50Ms", vectorP50, "vectorP95Ms", vectorP95, "endToEndP50Ms", endToEndP50,
                    "endToEndP95Ms", endToEndP95, "httpStatuses", statuses);
        }
    }

    private Map<String, Object> memory(String question) throws Exception {
        String key = new QueryVectorIdentity(cacheConfig, modelConfig).key(question);
        var values = new LinkedHashMap<String, Object>();
        values.put("keyBytes", key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        values.put("payloadBytes", redis("STRLEN", key)); values.put("entryMemoryBytes", redis("MEMORY", "USAGE", key));
        values.put("dbSize", redis("DBSIZE"));
        for (String line : redis("INFO", "memory").lines().toList()) if (line.contains(":")) {
            var pair = line.split(":", 2);
            if (Set.of("used_memory", "used_memory_rss", "used_memory_peak", "maxmemory", "maxmemory_policy").contains(pair[0])) values.put(pair[0], pair[1].strip());
        }
        for (String line : redis("INFO", "stats").lines().toList()) if (line.startsWith("evicted_keys:")) values.put("evicted_keys", line.split(":")[1].strip());
        return values;
    }
    private static String redis(String... command) throws Exception {
        var args = new ArrayList<>(List.of("redis-cli", "--no-auth-warning", "-a", PASSWORD, "--raw")); args.addAll(List.of(command));
        var result = REDIS.execInContainer(args.toArray(String[]::new));
        assertThat(result.getExitCode()).isZero();
        assertThat(result.getStdout()).doesNotStartWith("ERR ").doesNotStartWith("WRONGTYPE ")
                .doesNotStartWith("NOAUTH ").doesNotStartWith("NOPERM ");
        return result.getStdout().strip();
    }
    private static int freeLoopbackPort() {
        try (var server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) { return server.getLocalPort(); }
        catch (java.io.IOException failure) { throw new IllegalStateException("No isolated loopback port available", failure); }
    }
    private long document(String question) {
        var admin = user("ADMIN");
        long id = jdbc.queryForObject("""
                INSERT INTO knowledge_document(name,file_type,storage_key,file_size,status,uploader_id,embedding_model,customer_published_version)
                VALUES ('合成指南','TXT',?,1,'READY',?,?,0) RETURNING id
                """, Long.class, UUID.randomUUID().toString(), admin.user().getId(), MODEL);
        jdbc.update("""
                INSERT INTO knowledge_chunk(document_id,chunk_index,content,heading_path,embedding)
                VALUES (?,0,'合成事实：这是合成回答依据。','[]',CAST(? AS vector))
                """, id, QueryEmbeddingHttpStub.literal(question)); return id;
    }
    private Account user(String role) {
        var account = new AppUser(); account.setUsername("cache-test-" + UUID.randomUUID());
        account.setId(jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                Long.class, account.getUsername(), "x".repeat(60)));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code=?", account.getId(), role);
        return new Account(account, SessionJwtFixtures.issue(jdbc, tokens, account, List.of(role)));
    }
    private record Account(AppUser user, String token) { }
    private HttpRequest ask(Account account, String question) { return request("POST", ASK, account, Map.of("question", question)); }
    private HttpRequest message(Account account, String question, String id) {
        return request("POST", MESSAGES, account, id == null ? Map.of("question", question) : Map.of("question", question, "conversationId", id));
    }
    private HttpRequest request(String method, String path, Account account, Map<String, String> body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8));
        if (account != null) request.header("Authorization", "Bearer " + account.token());
        if (body != null) request.header("Content-Type", "application/json");
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
    }
    private HttpResponse<String> send(HttpRequest request) throws Exception { return HTTP.send(request, HttpResponse.BodyHandlers.ofString()); }
    private JsonNode read(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as("isolated HTTP status; safe body %s", response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }
    private List<List<String>> ticketSnapshot() {
        return List.of("ticket", "ticket_message", "ticket_history", "ai_suggestion").stream()
                .map(table -> jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY id", String.class)).toList();
    }
}
