package com.zhishu.support.knowledge;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Explicitly run with -Dtest=KnowledgeCloudSmokeManualIT and KNOWLEDGE_SMOKE_LIVE=true. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=knowledge-cloud-smoke", "spring.config.location=classpath:/application.yaml",
        "server.address=127.0.0.1", "app.ticket.auto-close.enabled=false", "app.admin-init.enabled=true",
        "app.knowledge.embedding.endpoint=https://api.siliconflow.cn/v1/embeddings",
        "app.knowledge.embedding.model=Qwen/Qwen3-Embedding-8B", "app.knowledge.embedding.dimensions=2048"
})
@Testcontainers
class KnowledgeCloudSmokeManualIT {
    private static final String ADMIN = "smoke_admin";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String JWT_SECRET = UUID.randomUUID() + "-" + UUID.randomUUID();
    private static final String ACCOUNT = "synthetic-account.md";
    private static final String REPORT = "synthetic-report.md";
    private static final int TOP_K = 4; // Collect the full ranking, including negatives.

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("knowledge_cloud_smoke");

    @TempDir
    static Path uploads;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        String key = System.getenv("KNOWLEDGE_EMBEDDING_API_KEY");
        if (!"true".equals(System.getenv("KNOWLEDGE_SMOKE_LIVE")) || key == null || key.isBlank()) {
            throw new IllegalStateException("Real smoke requires KNOWLEDGE_SMOKE_LIVE=true and an authorized KNOWLEDGE_EMBEDDING_API_KEY");
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.admin-init.username", () -> ADMIN);
        registry.add("app.admin-init.password", () -> PASSWORD);
        registry.add("app.knowledge.import.storage-root", () -> uploads.toString());
        registry.add("app.knowledge.embedding.api-key", () -> key);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private KnowledgeRetrievalService retrieval;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper json;

    @Test
    void realHttpUploadsAreEmbeddedPersistedAndRetrieved() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("knowledge_cloud_smoke");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            String token = login(http);
            long accountId = upload(http, token, ACCOUNT, """
                    # 账号自助指南
                    ## 找回密码
                    在登录页选择忘记密码，填写注册邮箱；输入收到的一次性验证码，再设置新密码。
                    ## 更换绑定邮箱
                    登录后进入个人设置，验证新邮箱后保存。旧邮箱仍可用时，应先确认旧邮箱收到的变更通知。
                    """);
            long reportId = upload(http, token, REPORT, """
                    # 用量数据报表
                    ## 下载月度汇总
                    在用量报表中选择月份，点击导出 CSV，把该月用量汇总下载为电子表格。
                    ## 核对导出范围
                    导出只包含筛选后的记录；若导出的行数偏少，请核对日期范围和部门筛选条件，再重新导出。
                    """);
            assertThat(jdbc.queryForList("""
                    SELECT d.id FROM knowledge_document d JOIN knowledge_chunk c ON c.document_id = d.id
                    WHERE d.status = 'READY' AND d.embedding_model = 'Qwen/Qwen3-Embedding-8B'
                      AND vector_dims(c.embedding) = 2048 AND vector_norm(c.embedding) > 0
                    ORDER BY d.id, c.chunk_index
                    """, Long.class)).containsExactly(accountId, accountId, reportId, reportId);
            System.out.println("KNOWLEDGE_SMOKE persisted: 2 READY documents, 4 nonzero pgvector(2048) rows");
        }

        var queries = List.of(
                new Query("Q1", "忘记登录密码后，怎样用注册邮箱里的验证码设置新密码？", ACCOUNT, "找回密码", "一次性验证码"),
                new Query("Q2", "记不起口令了，进不了系统，有没有不用找管理员的办法？", ACCOUNT, "找回密码", "一次性验证码"),
                new Query("Q3", "能把上一个月的用量汇总下载成表格吗？", REPORT, "下载月度汇总", "导出 CSV"),
                new Query("Q4", "导出的数据比页面上少，怎样核对是不是筛选条件造成的？", REPORT, "核对导出范围", "部门筛选条件"),
                new Query("Q5", "怎样给阳台上的薄荷浇水才不烂根？", null, null, null),
                new Query("Q6", "从地球飞到火星通常需要多长时间？", null, null, null),
                new Query("Q7", "怎样设置报表每天自动发给多位同事？", null, null, null));
        int matches = 0;
        for (Query query : queries) {
            var hits = retrieval.search(query.question(), TOP_K);
            assertThat(hits).as("%s ranking", query.id()).hasSize(TOP_K);
            int expectedRank = 0;
            for (int i = 0; i < hits.size(); i++) {
                var hit = hits.get(i);
                assertThat(Double.isFinite(hit.score())).isTrue();
                if (query.matches(hit)) {
                    expectedRank = i + 1;
                }
                System.out.printf(Locale.ROOT, "KNOWLEDGE_SMOKE %s rank=%d score=%.6f file=%s heading=%s page=%s%n",
                        query.id(), i + 1, hit.score(), hit.document().name(), String.join(" > ", hit.headingPath()), hit.pageNumber());
            }
            System.out.printf("KNOWLEDGE_SMOKE %s expectedRank=%d%n", query.id(), expectedRank);
            if (expectedRank > 0) {
                matches++;
            }
        }
        assertThat(matches).as("related questions that retrieved the expected text and heading").isPositive();
    }

    private String login(HttpClient http) throws Exception {
        String body = json.writeValueAsString(Map.of("username", ADMIN, "password", PASSWORD));
        var response = http.send(request("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("isolated admin login HTTP status").isEqualTo(200);
        String token = json.readTree(response.body()).path("accessToken").asString();
        if (token.isBlank()) {
            throw new IllegalStateException("Isolated admin login returned no token");
        }
        return token;
    }

    private long upload(HttpClient http, String token, String filename, String text) throws Exception {
        String boundary = "smoke-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename
                + "\"\r\nContent-Type: text/markdown; charset=UTF-8\r\n\r\n" + text + "\r\n--" + boundary + "--\r\n";
        var response = http.send(request("/api/knowledge/documents")
                .header("Authorization", "Bearer " + token).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s multipart upload HTTP status", filename).isEqualTo(201);
        JsonNode file = json.readTree(response.body());
        assertThat(file.path("name").asString()).isEqualTo(filename);
        assertThat(file.path("status").asString()).isEqualTo("READY");
        assertThat(file.path("chunkCount").asInt()).isEqualTo(2);
        long id = file.path("id").asLong();
        assertThat(id).isPositive();
        System.out.printf("KNOWLEDGE_SMOKE %s HTTP 201 READY, 2 chunks%n", filename);
        return id;
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(90));
    }

    private record Query(String id, String question, String filename, String heading, String excerpt) {
        boolean matches(KnowledgeRetrievalService.Hit hit) {
            return filename != null && filename.equals(hit.document().name()) && hit.headingPath().contains(heading)
                    && hit.content().contains(excerpt);
        }
    }
}
