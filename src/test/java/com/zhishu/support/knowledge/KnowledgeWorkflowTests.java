package com.zhishu.support.knowledge;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddings;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.profiles.active=test", "app.knowledge.embedding.batch-size=1", "app.knowledge.import.max-file-size=64KB"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class KnowledgeWorkflowTests {

    private static final String PATH = "/api/knowledge/documents";
    private static final String MODEL = "Qwen/Qwen3-Embedding-8B";
    private static final String SECRET = UUID.randomUUID() + "-" + UUID.randomUUID();
    private static final String QUESTION = "忘记账户密码怎么重置？";
    private static final String RELEVANT = "在登录页通过邮箱验证码重置密码。";
    private static final String DISTRACTOR = "从报表页导出 CSV。";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
    @TempDir
    static Path files;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> SECRET);
        registry.add("app.knowledge.import.storage-root", () -> files.toString());
    }

    @LocalServerPort
    private int port;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JwtService tokens;
    @Autowired
    private KnowledgeRetrievalService retrieval;
    @Autowired
    private ObjectMapper json;
    @MockitoBean
    private KnowledgeEmbeddingClient embedding;

    @BeforeEach
    void resetDocuments() throws Exception {
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_document");
        try (var paths = Files.list(files)) {
            for (Path path : paths.toList()) {
                Files.delete(path);
            }
        }
    }

    @Test
    void upgradesV5AndPreservesExistingDataWhenExtensionAlreadyExistsInPublic() {
        String schema = "knowledge_upgrade";
        String url = postgres.getJdbcUrl();
        var ds = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                postgres.getUsername(), postgres.getPassword());
        Flyway v5 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("5").load();
        assertThat(v5.migrate().migrationsExecuted).isEqualTo(5);
        var upgrade = new JdbcTemplate(ds);
        upgrade.update("INSERT INTO app_user(username, password_hash) VALUES ('existing_admin', ?)", "x".repeat(60));

        Flyway v6 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("6").load();
        assertThat(v6.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.queryForObject("SELECT count(*) FROM app_user WHERE username='existing_admin'", Long.class)).isOne();
        assertThat(upgrade.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        assertThat(upgrade.queryForObject("""
                SELECT pg_catalog.format_type(atttypid, atttypmod) FROM pg_attribute
                WHERE attrelid='knowledge_chunk'::regclass AND attname='embedding'
                """, String.class)).endsWith("vector(2048)");
    }

    @Test
    void upgradesV6WithoutBackfillingExistingDocuments() {
        String schema = "knowledge_hash_upgrade";
        String url = postgres.getJdbcUrl();
        var ds = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                postgres.getUsername(), postgres.getPassword());
        Flyway v6 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("6").load();
        assertThat(v6.migrate().migrationsExecuted).isEqualTo(6);
        var upgrade = new JdbcTemplate(ds);
        long owner = upgrade.queryForObject("INSERT INTO app_user(username, password_hash) VALUES (?,?) RETURNING id",
                Long.class, "old-upload-owner", "x".repeat(60));
        for (int i = 0; i < 2; i++) {
            upgrade.update("""
                    INSERT INTO knowledge_document (name, file_type, storage_key, file_size, status, uploader_id, embedding_model)
                    VALUES ('old.txt', 'TXT', ?, 10, 'READY', ?, ?)
                    """, UUID.randomUUID() + ".txt", owner, MODEL);
        }
        Flyway v7 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("7").load();
        assertThat(v7.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.queryForObject("SELECT count(*) FROM knowledge_document WHERE content_sha256 IS NULL", Long.class))
                .isEqualTo(2);
    }

    @Test
    void rejectsIdenticalOriginalBytesEvenAfterRenamingButAllowsSameNameWithDifferentBytes() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String original = "\uFEFF账户手册\r\n第二行\r\n";
        String sameParsedText = "账户手册\n第二行\n";
        when(embedding.embed(eq(MODEL), anyList(), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        mvc.perform(multipart(PATH).file(upload("guide.txt", original)).header("Authorization", jwt))
                .andExpect(status().isCreated());
        var saved = jdbc.queryForMap("SELECT id, storage_key, content_sha256 FROM knowledge_document");
        long firstId = ((Number) saved.get("id")).longValue();
        byte[] originalBytes = original.getBytes(StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(originalBytes));
        assertThat(saved).containsEntry("content_sha256", hash);

        for (String name : List.of("guide.txt", "renamed.md")) {
            mvc.perform(multipart(PATH).file(upload(name, original)).header("Authorization", jwt))
                    .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.documentId").value(is(firstId), Long.class))
                    .andExpect(jsonPath("$.documentStatus").value("READY"));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isOne();
        assertThat(storedKeys()).containsExactly((String) saved.get("storage_key"));
        assertThat(Files.readAllBytes(files.resolve((String) saved.get("storage_key")))).isEqualTo(originalBytes);
        verify(embedding, times(1)).embed(eq(MODEL), eq(List.of("账户手册\n第二行")), any(Duration.class));

        mvc.perform(multipart(PATH).file(upload("guide.txt", sameParsedText)).header("Authorization", jwt))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("READY"));
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT content_sha256) FROM knowledge_document WHERE name='guide.txt'", Long.class))
                .isEqualTo(2);
        assertThat(storedKeys()).hasSize(2);
        verify(embedding, times(2)).embed(eq(MODEL), eq(List.of("账户手册\n第二行")), any(Duration.class));
        verifyNoMoreInteractions(embedding);
    }

    @Test
    void concurrentRequestsKeepOneDocumentAndOneOriginalWhileWinnerIsStillProcessing() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String original = "同一份并发上传手册";
        var processing = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(embedding.embed(eq(MODEL), eq(List.of(original)), any(Duration.class))).thenAnswer(call -> {
            processing.countDown();
            assertThat(finish.await(30, TimeUnit.SECONDS)).isTrue();
            return List.of(vector(1, 0));
        });
        try (HttpClient client = HttpClient.newHttpClient()) {
            var first = client.sendAsync(uploadRequest(jwt, "first.txt", original), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(uploadRequest(jwt, "second.txt", original), HttpResponse.BodyHandlers.ofString());
            long id;
            try {
                assertThat(processing.await(10, TimeUnit.SECONDS)).isTrue();
                var conflict = (HttpResponse<?>) CompletableFuture.anyOf(first, second).get(10, TimeUnit.SECONDS);
                assertThat(conflict.statusCode()).isEqualTo(409);
                assertThat(conflict.headers().firstValue("Content-Type"))
                        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
                var problem = json.readTree((String) conflict.body());
                var row = jdbc.queryForMap("SELECT id, status, storage_key FROM knowledge_document");
                id = ((Number) row.get("id")).longValue();
                assertThat(row).containsEntry("status", "PROCESSING");
                assertThat(problem.path("documentId").asLong()).isEqualTo(id);
                assertThat(problem.path("documentStatus").asString()).isEqualTo("PROCESSING");
                assertThat(storedKeys()).containsExactly((String) row.get("storage_key"));
                assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk", Long.class)).isZero();
            } finally {
                finish.countDown();
            }
            var replies = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(replies).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
            var created = replies.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow();
            assertThat(json.readTree(created.body()).path("id").asLong()).isEqualTo(id);
        }
        assertThat(jdbc.queryForList("SELECT status FROM knowledge_document", String.class)).containsExactly("READY");
        assertThat(storedKeys()).hasSize(1);
        verify(embedding, times(1)).embed(eq(MODEL), eq(List.of(original)), any(Duration.class));
        verifyNoMoreInteractions(embedding);
    }

    @Test
    void duplicateFailedDocumentKeepsOriginalStatusAndDoesNotParseAgain() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String emptyText = " \r\n\t";
        mvc.perform(multipart(PATH).file(upload("blank.txt", emptyText)).header("Authorization", jwt))
                .andExpect(status().is(422));
        var before = jdbc.queryForMap("SELECT id, status, storage_key, error_message, updated_at FROM knowledge_document");
        mvc.perform(multipart(PATH).file(upload("blank-copy.txt", emptyText)).header("Authorization", jwt))
                .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.documentId").value(is(((Number) before.get("id")).longValue()), Long.class))
                .andExpect(jsonPath("$.documentStatus").value("FAILED"))
                .andExpect(jsonPath("$.detail").value("相同内容的知识文档已存在但处理失败，请重新处理原文档"));
        assertThat(jdbc.queryForMap("SELECT id, status, storage_key, error_message, updated_at FROM knowledge_document")).isEqualTo(before);
        assertThat(storedKeys()).containsExactly((String) before.get("storage_key"));
        verifyNoInteractions(embedding);
    }

    @Test
    void onlyTheHashUniqueConstraintIsReportedAsDuplicate() throws Exception {
        String jwt = bearer(user("ADMIN"));
        when(embedding.embed(eq(MODEL), eq(List.of("原件文本")), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        mvc.perform(multipart(PATH).file(upload("guide.txt", "原件文本")).header("Authorization", jwt))
                .andExpect(status().isCreated());
        List<String> originals = storedKeys();
        jdbc.execute("ALTER TABLE knowledge_document ADD CONSTRAINT uk_probe_name UNIQUE (name)");
        try {
            mvc.perform(multipart(PATH).file(upload("guide.txt", "字节不同的合法文本")).header("Authorization", jwt))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.documentId").doesNotHaveJsonPath());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isOne();
            assertThat(storedKeys()).containsExactlyElementsOf(originals);
            verify(embedding).embed(eq(MODEL), eq(List.of("原件文本")), any(Duration.class));
            verifyNoMoreInteractions(embedding);
        } finally {
            jdbc.execute("ALTER TABLE knowledge_document DROP CONSTRAINT uk_probe_name");
        }
    }

    @Test
    void v8PreservesV7MetadataAndAllowsDisabledStatus() {
        String schema = "knowledge_lifecycle_upgrade";
        String url = postgres.getJdbcUrl();
        var ds = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                postgres.getUsername(), postgres.getPassword());
        Flyway v7 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("7").load();
        assertThat(v7.migrate().migrationsExecuted).isEqualTo(7);
        var upgrade = new JdbcTemplate(ds);
        long owner = upgrade.queryForObject("INSERT INTO app_user(username, password_hash) VALUES (?,?) RETURNING id",
                Long.class, "legacy-admin", "x".repeat(60));
        String hash = "ab".repeat(32);
        long id = upgrade.queryForObject("""
                INSERT INTO knowledge_document (name, file_type, storage_key, file_size, status, uploader_id,
                                                embedding_model, content_sha256, error_message)
                VALUES ('old.txt', 'TXT', ?, 10, 'FAILED', ?, ?, ?, 'old failure') RETURNING id
                """, Long.class, UUID.randomUUID() + ".txt", owner, MODEL, hash);
        Flyway v8 = Flyway.configure().dataSource(ds).defaultSchema(schema).target("8").load();
        assertThat(v8.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.queryForMap("SELECT content_sha256, status, processing_version, error_message FROM knowledge_document WHERE id=?", id))
                .containsEntry("content_sha256", hash).containsEntry("status", "FAILED")
                .containsEntry("processing_version", 0L).containsEntry("error_message", "old failure");
        assertThat(upgrade.update("UPDATE knowledge_document SET status='DISABLED' WHERE id=?", id)).isOne();
    }

    @Test
    void administratorListsDocumentsAndOnlyAdminsManageLifecycle() throws Exception {
        var admin = user("ADMIN");
        String jwt = bearer(admin);
        String agent = bearer(user("AGENT"));
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header("Authorization", agent)).andExpect(status().isForbidden());
        mvc.perform(put(PATH + "/1/status").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isUnauthorized());
        enabled(agent, 1, false).andExpect(status().isForbidden());
        mvc.perform(post(PATH + "/1/reprocess")).andExpect(status().isUnauthorized());
        reprocess(agent, 1).andExpect(status().isForbidden());
        reprocess(jwt, 999999).andExpect(status().isNotFound());
        enabled(jwt, 999999, false).andExpect(status().isNotFound());
        reprocess(jwt, 0).andExpect(status().isBadRequest());
        mvc.perform(put(PATH + "/1/status").header("Authorization", jwt).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).param("size", "101").header("Authorization", jwt)).andExpect(status().isBadRequest());

        long first = uploadReady(jwt, "first.txt", "第一份说明");
        long second = uploadReady(jwt, "second.txt", "第二份说明");
        enabled(jwt, second, false).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED"));
        mvc.perform(get(PATH).param("size", "1").header("Authorization", jwt)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[0].id").value(is(second), Long.class))
                .andExpect(jsonPath("$.items[0].status").value("DISABLED"))
                .andExpect(jsonPath("$.items[0].uploaderId").value(is(admin.getId()), Long.class))
                .andExpect(jsonPath("$.items[0].storageKey").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.items[0].contentSha256").doesNotHaveJsonPath());
        mvc.perform(get(PATH).param("page", "2").param("size", "1").header("Authorization", jwt)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(is(first), Long.class));
        mvc.perform(get(PATH).param("page", "3").param("size", "1").header("Authorization", jwt)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void failedDocumentMustBeRetriedAndDisabledDocumentIsNotImplicitlyEnabled() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String text = "初次处理失败的原文";
        when(embedding.embed(eq(MODEL), eq(List.of(text)), any(Duration.class))).thenThrow(new IllegalStateException("private gateway body"));
        mvc.perform(multipart(PATH).file(upload("failed.txt", text)).header("Authorization", jwt))
                .andExpect(status().isBadGateway());
        long id = jdbc.queryForObject("SELECT id FROM knowledge_document", Long.class);
        enabled(jwt, id, true).andExpect(status().isConflict()).andExpect(jsonPath("$.documentStatus").value("FAILED"));
        reprocess(jwt, id).andExpect(status().isBadGateway()).andExpect(jsonPath("$.documentStatus").value("FAILED"));
        assertThat(chunkIds(id)).isEmpty();
        enabled(jwt, id, false).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED"));
        enabled(jwt, id, true).andExpect(status().isConflict()).andExpect(jsonPath("$.documentStatus").value("DISABLED"));
        reprocess(jwt, id).andExpect(status().isBadGateway()).andExpect(jsonPath("$.documentStatus").value("DISABLED"));
        assertThat(jdbc.queryForObject("SELECT error_message FROM knowledge_document WHERE id=?", String.class, id))
                .isEqualTo("知识库向量生成失败，请稍后重试");

        doReturn(List.of(vector(1, 0))).when(embedding).embed(eq(MODEL), eq(List.of(text)), any(Duration.class));
        when(embedding.embed(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        reprocess(jwt, id).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED"));
        assertThat(chunkIds(id)).hasSize(1);
        assertThat(retrieval.search(QUESTION, 5)).isEmpty();
        enabled(jwt, id, true).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        enabled(jwt, id, true).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        assertThat(retrieval.search(QUESTION, 5)).extracting(KnowledgeRetrievalService.Hit::content).containsExactly(text);
        assertThat(storedKeys()).hasSize(1);
    }

    @Test
    void failingReplacementRollsBackOldChunksAndSuccessfulRetryAtomicallyReplacesThem() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String source = IntStream.range(0, 33).mapToObj(i -> "# Section " + i + "\nreplacement fragment " + i + "\n")
                .collect(Collectors.joining());
        when(embedding.embed(eq(MODEL), anyList(), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        mvc.perform(multipart(PATH).file(upload("replace.md", source)).header("Authorization", jwt))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.chunkCount").value(33));
        long id = jdbc.queryForObject("SELECT id FROM knowledge_document", Long.class);
        List<Long> oldIds = chunkIds(id);
        List<String> originals = storedKeys();
        jdbc.execute("ALTER TABLE knowledge_chunk ADD CONSTRAINT ck_probe_reprocessing CHECK (content <> 'replacement fragment 32') NOT VALID");
        try {
            reprocess(jwt, id).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.documentStatus").value("FAILED"));
            assertThat(chunkIds(id)).containsExactlyElementsOf(oldIds);
            assertThat(retrieval.search(QUESTION, 50)).isEmpty();
            enabled(jwt, id, true).andExpect(status().isConflict());
        } finally {
            jdbc.execute("ALTER TABLE knowledge_chunk DROP CONSTRAINT ck_probe_reprocessing");
        }
        reprocess(jwt, id).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.chunkCount").value(33));
        assertThat(chunkIds(id)).hasSize(33).doesNotContainAnyElementsOf(oldIds);
        assertThat(retrieval.search(QUESTION, 50)).hasSize(33);
        assertThat(storedKeys()).containsExactlyElementsOf(originals);
    }

    @Test
    void concurrentReprocessIsRejectedAndDisableInvalidatesInFlightSuccess() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String text = "停用与重处理竞争";
        long id = uploadReady(jwt, "race.txt", text);
        var oldIds = chunkIds(id);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(embedding.embed(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        when(embedding.embed(eq(MODEL), eq(List.of(text)), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            started.countDown();
            assertThat(release.await(25, TimeUnit.SECONDS)).isTrue();
            return List.of(vector(1, 0));
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> reprocess(jwt, id));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(chunkIds(id)).containsExactlyElementsOf(oldIds);
                assertThat(retrieval.search(QUESTION, 5)).isEmpty();
                reprocess(jwt, id).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.documentStatus").value("PROCESSING"));
                enabled(jwt, id, true).andExpect(status().isConflict());
                enabled(jwt, id, false).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED"));
            } finally {
                release.countDown();
            }
            pending.get(10, TimeUnit.SECONDS).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.documentStatus").value("DISABLED"));
        }
        assertThat(chunkIds(id)).containsExactlyElementsOf(oldIds);
        verify(embedding, times(2)).embed(eq(MODEL), eq(List.of(text)), any(Duration.class));
        assertThat(retrieval.search(QUESTION, 5)).isEmpty();
        enabled(jwt, id, true).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        assertThat(retrieval.search(QUESTION, 5)).hasSize(1);
    }

    @Test
    void cancelledAttemptCannotPublishFailureOverNewProcessingGeneration() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String text = "取消旧任务后发起新一轮";
        long id = uploadReady(jwt, "generation.txt", text);
        var oldIds = chunkIds(id);
        var firstStarted = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var callNumber = new AtomicInteger();
        when(embedding.embed(eq(MODEL), eq(List.of(text)), any(Duration.class))).thenAnswer(call -> {
            if (callNumber.incrementAndGet() == 1) {
                firstStarted.countDown();
                assertThat(releaseFirst.await(25, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("stale private error");
            }
            secondStarted.countDown();
            assertThat(releaseSecond.await(25, TimeUnit.SECONDS)).isTrue();
            return List.of(vector(0, 1));
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> reprocess(jwt, id));
            try {
                assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
                enabled(jwt, id, false).andExpect(status().isOk());
                enabled(jwt, id, true).andExpect(status().isOk());
                var second = executor.submit(() -> reprocess(jwt, id));
                assertThat(secondStarted.await(10, TimeUnit.SECONDS)).isTrue();
                releaseFirst.countDown();
                first.get(10, TimeUnit.SECONDS).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.documentStatus").value("PROCESSING"));
                assertThat(chunkIds(id)).containsExactlyElementsOf(oldIds);
                assertThat(jdbc.queryForObject("SELECT error_message FROM knowledge_document WHERE id=?", String.class, id)).isNull();
                releaseSecond.countDown();
                second.get(10, TimeUnit.SECONDS).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
        }
        assertThat(chunkIds(id)).hasSize(1).doesNotContainAnyElementsOf(oldIds);
        assertThat(jdbc.queryForObject("SELECT embedding <=> CAST(? AS vector) FROM knowledge_chunk WHERE document_id=?",
                Double.class, vectorText(0, 1), id)).isZero();
    }

    @Test
    void importsAndRetrievesExpectedEvidenceFromActualPdfTxtAndMarkdownFiles() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String pdfText = "Reset the device by holding the power button.";
        String txtText = "报表页面可以导出 CSV 文件。";
        String mdText = "忘记密码时使用邮箱验证码。";
        List<String> texts = List.of(pdfText, txtText, mdText);
        List<String> inputs = List.of(pdfText, txtText, "账号 / 找回密码\n\n" + mdText);
        List<String> queries = List.of("How to reset the device?", "怎么办理报表导出？", "如何重置密码？");
        for (int i = 0; i < texts.size(); i++) {
            float[] basis = new float[2048];
            basis[i] = 1;
            when(embedding.embed(eq(MODEL), eq(List.of(inputs.get(i))), any(Duration.class))).thenReturn(List.of(basis));
            when(embedding.embed(eq(MODEL), eq(List.of(queries.get(i))), any(Duration.class))).thenReturn(List.of(basis));
        }
        byte[] pdf;
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.addPage(new PDPage()); // 第 1 页没有文字，正文应引用第 2 页。
            var page = new PDPage();
            document.addPage(page);
            try (var out = new PDPageContentStream(document, page)) {
                out.beginText();
                out.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                out.newLineAtOffset(72, 720);
                out.showText(pdfText);
                out.endText();
            }
            document.save(bytes);
            pdf = bytes.toByteArray();
        }
        var samples = List.of(new MockMultipartFile("file", "device.pdf", "application/pdf", pdf),
                upload("report.txt", txtText), upload("account.md", "# 账号\n## 找回密码\n" + mdText));
        var types = List.of(KnowledgeFileType.PDF, KnowledgeFileType.TXT, KnowledgeFileType.MARKDOWN);
        for (var sample : samples) {
            mvc.perform(multipart(PATH).file(sample).header("Authorization", jwt))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("READY"))
                    .andExpect(jsonPath("$.chunkCount").value(1));
        }
        for (int i = 0; i < samples.size(); i++) {
            var hits = retrieval.search(queries.get(i), 3);
            assertThat(hits).hasSize(3);
            var hit = hits.getFirst();
            assertThat(hit.content()).isEqualTo(texts.get(i));
            assertThat(hit.score()).isEqualTo(1.0).isGreaterThan(hits.get(1).score());
            assertThat(hit.document().name()).isEqualTo(samples.get(i).getOriginalFilename());
            assertThat(hit.document().fileType()).isEqualTo(types.get(i));
            assertThat(hit.document().fileSize()).isEqualTo(samples.get(i).getSize());
            assertThat(hit.pageNumber()).isEqualTo(i == 0 ? 2 : null);
            assertThat(hit.headingPath()).isEqualTo(i == 2 ? List.of("账号", "找回密码") : List.of());
        }
    }

    @Test
    void markdownHeadingsDistinguishIdenticalBodiesWithoutChangingCitedText() throws Exception {
        String jwt = bearer(user("ADMIN"));
        String body = "点击右上角按钮。";
        String question = "如何导出报表？";
        when(embedding.embed(eq(MODEL), eq(List.of("操作手册 / 重置密码\n\n" + body)), any(Duration.class)))
                .thenReturn(List.of(vector(1, 0)));
        when(embedding.embed(eq(MODEL), eq(List.of("操作手册 / 导出报表\n\n" + body)), any(Duration.class)))
                .thenReturn(List.of(vector(0, 1)));
        when(embedding.embed(eq(MODEL), eq(List.of(question)), any(Duration.class))).thenReturn(List.of(vector(0, 1)));

        mvc.perform(multipart(PATH).file(upload("guide.md", "# 操作手册\n## 重置密码\n" + body + "\n## 导出报表\n" + body))
                        .header("Authorization", jwt))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.chunkCount").value(2));

        var hits = retrieval.search(question, 2);
        assertThat(hits).extracting(KnowledgeRetrievalService.Hit::headingPath)
                .containsExactly(List.of("操作手册", "导出报表"), List.of("操作手册", "重置密码"));
        assertThat(hits).extracting(KnowledgeRetrievalService.Hit::content).containsExactly(body, body);
        assertThat(hits.getFirst().score()).isGreaterThan(hits.getLast().score());
    }

    @Test
    void adminUploadAndExactReadyOnlySearchWithSameModelAndMetadata() throws Exception {
        var admin = user("ADMIN");
        when(embedding.embed(eq(MODEL), anyList(), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String input = call.<List<String>>getArgument(1).getFirst();
            if (!QUESTION.equals(input)) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document WHERE status='PROCESSING'", Long.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM knowledge_chunk c JOIN knowledge_document d ON c.document_id=d.id
                        WHERE d.status='PROCESSING'
                        """, Long.class)).isZero();
            }
            return List.of(input.equals(DISTRACTOR) ? vector(0, 1) : input.equals("账户 / 密码\n\n" + RELEVANT) ? vector(3, 1) : vector(1, 0));
        });
        assertThat(jdbc.queryForObject("SELECT extversion FROM pg_extension WHERE extname='vector'", String.class)).isNotBlank();
        mvc.perform(multipart(PATH).file(upload("账户手册.md", "# 账户\n## 密码\n" + RELEVANT)).header("Authorization", bearer(admin)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.chunkCount").value(1)).andExpect(jsonPath("$.name").value("账户手册.md"))
                .andExpect(jsonPath("$.storageKey").doesNotHaveJsonPath());
        mvc.perform(multipart(PATH).file(upload("报表.txt", DISTRACTOR)).header("Authorization", bearer(admin)))
                .andExpect(status().isCreated());
        long relevantId = jdbc.queryForObject("SELECT id FROM knowledge_document WHERE name='账户手册.md'", Long.class);
        String storageKey = jdbc.queryForObject("SELECT storage_key FROM knowledge_document WHERE id=?", String.class, relevantId);
        assertThat(Files.readString(files.resolve(storageKey))).contains(RELEVANT);
        assertThat(jdbc.queryForObject("SELECT vector_dims(embedding) FROM knowledge_chunk WHERE document_id=?", Integer.class, relevantId))
                .isEqualTo(2048);

        // 加入分数更高的不可见数据，防止测试只验证「失败文档本来就没有片段」。
        seed(admin.getId(), "PROCESSING", MODEL, 4, 1, 0);
        seed(admin.getId(), "FAILED", MODEL, 5, 1, 0);
        seed(admin.getId(), "READY", "different-model", 6, 1, 0);
        // READY PDF 的页码使用与空页测试相同的物理页号约定。
        seed(admin.getId(), "READY", MODEL, 3, 1, 1);
        var hits = retrieval.search(QUESTION, 10);
        assertThat(hits).extracting(KnowledgeRetrievalService.Hit::content).containsExactly(RELEVANT, "seed", DISTRACTOR);
        assertThat(hits.getFirst().document().id()).isEqualTo(relevantId);
        assertThat(hits.getFirst().document().name()).isEqualTo("账户手册.md");
        assertThat(hits.getFirst().document().fileType()).isEqualTo(KnowledgeFileType.MARKDOWN);
        assertThat(hits.getFirst().document().createdAt()).isNotNull();
        assertThat(hits.getFirst().headingPath()).containsExactly("账户", "密码");
        assertThat(hits.getFirst().pageNumber()).isNull();
        assertThat(hits.get(1).pageNumber()).isEqualTo(3);
        assertThat(hits.getFirst().score()).isGreaterThan(hits.get(1).score());
        assertThat(hits.getLast().score()).isZero();
        assertThat(retrieval.search(QUESTION, 1)).hasSize(1);
    }

    @Test
    void parsingErrorRecordsFailedAndDoesNotCallModel() throws Exception {
        var admin = user("ADMIN");
        mvc.perform(multipart(PATH).file(upload("blank.txt", " \n\t")).header("Authorization", bearer(admin)))
                .andExpect(status().is(422)).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("知识文档无可提取文本"))
                .andExpect(jsonPath("$.documentId").isNumber()).andExpect(jsonPath("$.documentStatus").value("FAILED"));
        verifyNoInteractions(embedding);
        assertFailed("blank.txt", "知识文档无可提取文本");
    }

    @Test
    void laterModelBatchFailureDoesNotPersistEarlierVectorsOrExposeErrorContent() throws Exception {
        var admin = user("ADMIN");
        when(embedding.embed(eq(MODEL), eq(List.of("A\n\n第一批克服了错误")), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        when(embedding.embed(eq(MODEL), eq(List.of("B\n\n第二批内容")), any(Duration.class))).thenThrow(new IllegalStateException("PRIVATE_TEST_TOKEN and body"));
        mvc.perform(multipart(PATH).file(upload("batches.md", "# A\n第一批克服了错误\n# B\n第二批内容"))
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isBadGateway()).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("知识库向量生成失败，请稍后重试"))
                .andExpect(jsonPath("$.documentStatus").value("FAILED"))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString()).doesNotContain("PRIVATE_TEST_TOKEN", "第二批内容"));
        assertFailed("batches.md", "知识库向量生成失败，请稍后重试");
    }

    @Test
    void documentEmbeddingTimeoutDoesNotPublishPartialBatchesOrAffectOtherReadyDocuments() throws Exception {
        String jwt = bearer(user("ADMIN"));
        long otherId = uploadReady(jwt, "other.txt", "另外一篇文档");
        when(embedding.embed(eq(MODEL), eq(List.of(QUESTION)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        var sample = upload("timed.md", "# 一\n本批成功\n# 二\n后续超时");
        when(embedding.embed(eq(MODEL), eq(List.of("一\n\n本批成功")), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        when(embedding.embed(eq(MODEL), eq(List.of("二\n\n后续超时")), any(Duration.class)))
                .thenThrow(KnowledgeEmbeddings.documentTimedOut());

        mvc.perform(multipart(PATH).file(sample).header("Authorization", jwt))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.documentStatus").value("FAILED"))
                .andExpect(jsonPath("$.detail").value("知识文档向量生成超时，请稍后重试"));
        long timedId = jdbc.queryForObject("SELECT id FROM knowledge_document WHERE name='timed.md'", Long.class);
        assertThat(chunkIds(timedId)).isEmpty();

        doReturn(List.of(vector(0, 1))).when(embedding).embed(eq(MODEL), eq(List.of("二\n\n后续超时")), any(Duration.class));
        reprocess(jwt, timedId).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        var previous = chunkIds(timedId);
        assertThat(previous).hasSize(2);
        when(embedding.embed(eq(MODEL), eq(List.of("二\n\n后续超时")), any(Duration.class)))
                .thenThrow(KnowledgeEmbeddings.documentTimedOut());
        reprocess(jwt, timedId).andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.documentStatus").value("FAILED"));
        assertThat(chunkIds(timedId)).isEqualTo(previous);
        assertThat(retrieval.search(QUESTION, 5)).extracting(hit -> hit.document().id()).containsExactly(otherId);
    }

    @Test
    void secondSqlBatchFailureRollsBackFirstBatchAndPersistsFailed() throws Exception {
        var admin = user("ADMIN");
        when(embedding.embed(eq(MODEL), anyList(), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        String source = IntStream.range(0, 32).mapToObj(i -> "# Section " + i + "\nfragment " + i + "\n")
                .collect(Collectors.joining()) + "# Last\nPRIVATE_SQL_TEST_VALUE";
        jdbc.execute("ALTER TABLE knowledge_chunk ADD CONSTRAINT ck_probe_block_last_chunk CHECK (content <> 'PRIVATE_SQL_TEST_VALUE')");
        try {
            mvc.perform(multipart(PATH).file(upload("rollback.md", source)).header("Authorization", bearer(admin)))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.documentStatus").value("FAILED"))
                    .andExpect(result -> assertThat(result.getResponse().getContentAsString()).doesNotContain("PRIVATE_SQL_TEST_VALUE"));
            assertFailed("rollback.md", "知识文档保存失败，请稍后重试");
        } finally {
            jdbc.execute("ALTER TABLE knowledge_chunk DROP CONSTRAINT ck_probe_block_last_chunk");
        }
    }

    @Test
    void openApiDeclaresChineseDocumentSummariesAndBearerJwt() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.securitySchemes['bearer-jwt'].scheme").value("bearer"))
                .andExpect(jsonPath("$.paths['" + PATH + "'].post.security[0]['bearer-jwt']").isArray())
                .andExpect(jsonPath("$.paths['" + PATH + "'].post.tags[0]").value("知识文档"))
                .andExpect(jsonPath("$.paths['" + PATH + "'].post.summary").value("上传知识文档"))
                .andExpect(jsonPath("$.paths['" + PATH + "'].get.summary").value("分页查询知识文档"))
                .andExpect(jsonPath("$.paths['" + PATH + "/{id}/status'].put.summary").value("启用或停用知识文档"))
                .andExpect(jsonPath("$.paths['" + PATH + "/{id}/reprocess'].post.summary").value("重新处理知识文档"));
    }

    @Test
    void rejectsUnauthorizedAndInvalidRequestsBeforeCreatingDocuments() throws Exception {
        mvc.perform(multipart(PATH).file(upload("guide.txt", "说明"))).andExpect(status().isUnauthorized());
        mvc.perform(multipart(PATH).file(upload("guide.txt", "说明")).header("Authorization", bearer(user("AGENT"))))
                .andExpect(status().isForbidden());
        var admin = user("ADMIN");
        mvc.perform(multipart(PATH).header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(multipart(PATH).file(upload("fake.pdf", "说明")).header("Authorization", bearer(admin)))
                .andExpect(status().isUnsupportedMediaType());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        verifyNoInteractions(embedding);
    }

    @Test
    void servletRejectsOversizedMultipartWithProblemDetail() throws Exception {
        String boundary = "knowledge-test-boundary";
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"guide.txt\"\r\n\r\n"
                + "x".repeat(65537) + "\r\n--" + boundary + "--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", bearer(user("ADMIN"))).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document", Long.class)).isZero();
        verifyNoInteractions(embedding);
    }

    private long uploadReady(String jwt, String name, String text) throws Exception {
        when(embedding.embed(eq(MODEL), eq(List.of(text)), any(Duration.class))).thenReturn(List.of(vector(1, 0)));
        var response = mvc.perform(multipart(PATH).file(upload(name, text)).header("Authorization", jwt))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(response.getContentAsString()).path("id").asLong();
    }

    private ResultActions enabled(String jwt, long id, boolean enabled) throws Exception {
        return mvc.perform(put(PATH + "/{id}/status", id).header("Authorization", jwt)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":" + enabled + "}"));
    }

    private ResultActions reprocess(String jwt, long id) throws Exception {
        return mvc.perform(post(PATH + "/{id}/reprocess", id).header("Authorization", jwt));
    }

    private List<Long> chunkIds(long id) {
        return jdbc.queryForList("SELECT id FROM knowledge_chunk WHERE document_id=? ORDER BY chunk_index", Long.class, id);
    }

    private HttpRequest uploadRequest(String jwt, String name, String text) {
        String boundary = "knowledge-hash-test-boundary";
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\n\r\n"
                + text + "\r\n--" + boundary + "--\r\n";
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH)).timeout(Duration.ofSeconds(35))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary).header("Authorization", jwt)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private List<String> storedKeys() throws Exception {
        try (var paths = Files.list(files)) {
            return paths.map(p -> p.getFileName().toString()).toList();
        }
    }

    private void assertFailed(String name, String message) {
        assertThat(jdbc.queryForMap("SELECT status,error_message FROM knowledge_document WHERE name=?", name))
                .containsEntry("status", "FAILED").containsEntry("error_message", message);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id WHERE d.name=?
                """, Long.class, name)).isZero();
    }

    private void seed(long user, String status, String model, int page, int x, int y) {
        long id = jdbc.queryForObject("""
                INSERT INTO knowledge_document (name, file_type, storage_key, file_size, status, uploader_id, embedding_model, error_message)
                VALUES ('seed.pdf','PDF',?,1,?,?,?,?) RETURNING id
                """, Long.class, UUID.randomUUID() + ".pdf", status, user, model, "FAILED".equals(status) ? "test" : null);
        jdbc.update("""
                INSERT INTO knowledge_chunk(document_id, chunk_index, content, heading_path, page_number, embedding)
                VALUES (?,0,'seed','[]',?,CAST(? AS vector))
                """, id, page, vectorText(x, y));
    }

    private AppUser user(String role) {
        var user = new AppUser();
        user.setUsername("knowledge-" + UUID.randomUUID());
        user.setId(jdbc.queryForObject("INSERT INTO app_user(username, password_hash) VALUES (?,?) RETURNING id", Long.class,
                user.getUsername(), "x".repeat(60)));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code=?", user.getId(), role);
        return user;
    }

    private String bearer(AppUser user) {
        return "Bearer " + tokens.issueToken(user, List.of());
    }

    private static MockMultipartFile upload(String name, String text) {
        return new MockMultipartFile("file", name, "application/octet-stream", text.getBytes(StandardCharsets.UTF_8));
    }

    private static float[] vector(int x, int y) {
        var values = new float[2048];
        values[0] = x;
        values[1] = y;
        return values;
    }

    private static String vectorText(int x, int y) {
        return IntStream.range(0, 2048).mapToObj(i -> Integer.toString(i == 0 ? x : i == 1 ? y : 0))
                .collect(Collectors.joining(",", "[", "]"));
    }
}
