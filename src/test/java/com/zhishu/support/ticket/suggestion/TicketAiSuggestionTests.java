package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.user.entity.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.profiles.active=test", "app.ticket.auto-close.enabled=false",
        "app.ticket.ai-suggestions.retrieval.top-k=3", "app.ticket.ai-suggestions.retrieval.min-score=0.68",
        "app.ticket.ai-suggestions.chat.model=synthetic-chat"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class TicketAiSuggestionTests {
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String PASSWORD_EXCERPT = "登录页可以通过注册邮箱接收验证码以重设密码。";
    private static final String SECOND_EXCERPT = "收不到验证码时，请先检查垃圾邮件。";
    private static final String DRAFT = "请在登录页使用注册邮箱接收验证码，再重设密码。";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
    @TempDir
    static Path uploads;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.knowledge.import.storage-root", () -> uploads.toString());
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwt;
    @Autowired private ObjectMapper json;
    @MockitoBean private KnowledgeEmbeddingClient embedding;
    @MockitoBean private TicketAiChatClient chat;

    private Actor customer;
    private Actor owner;
    private Actor other;
    private Actor admin;
    private long ticketId;

    @BeforeEach
    void seedTicket() {
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_document");
        customer = actor("CUSTOMER");
        owner = actor("AGENT");
        other = actor("AGENT");
        admin = actor("ADMIN");
        ticketId = jdbc.queryForObject("""
                INSERT INTO ticket(product, category, title, description, priority, status, customer_id, assignee_id)
                VALUES ('样例', 'ACCOUNT_LOGIN', '记不起登录口令', ?, 'MEDIUM', 'IN_PROGRESS', ?, ?) RETURNING id
                """, Long.class, "无法进入账号。" + "甲".repeat(5000), customer.id(), owner.id());
        jdbc.update("INSERT INTO ticket_message(ticket_id,sender_id,sender_type,content) VALUES (?,?,'CUSTOMER','收到注册邮箱了')",
                ticketId, customer.id());
        jdbc.update("INSERT INTO ticket_message(ticket_id,sender_id,sender_type,content) VALUES (?,?,'AGENT','内部回复不应发往模型')",
                ticketId, owner.id());
    }

    @Test
    void savesOnlyTheOrderedExcerptsSentToChatAndDoesNotReply() throws Exception {
        uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String question = call.getArgument(0);
            assertThat(question).hasSizeLessThanOrEqualTo(4000).contains("记不起登录口令", "无法进入账号", "收到注册邮箱了")
                    .doesNotContain("内部回复不应发往模型");
            assertThat(call.<List<String>>getArgument(1)).containsExactly(PASSWORD_EXCERPT, SECOND_EXCERPT);
            return DRAFT;
        });
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.result").value("GENERATED")).andExpect(jsonPath("$.content").value(DRAFT))
                .andExpect(jsonPath("$.chatModel").value("synthetic-chat"))
                .andExpect(jsonPath("$.topK").value(3)).andExpect(jsonPath("$.threshold").value(0.68))
                .andExpect(jsonPath("$.citations.length()").value(2))
                .andExpect(jsonPath("$.citations[0].order").value(1))
                .andExpect(jsonPath("$.citations[0].headingPath[1]").value("重置密码"))
                .andExpect(jsonPath("$.citations[0].excerpt").value(PASSWORD_EXCERPT))
                .andExpect(jsonPath("$.citations[1].order").value(2));
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].content").value(DRAFT))
                .andExpect(jsonPath("$.items[0].citations[1].excerpt").value(SECOND_EXCERPT));
        assertTicketUnchanged();
    }

    @Test
    void belowThresholdPersistsNoMatchWithoutChat() throws Exception {
        uploadKnowledge();
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenReturn(List.of(vector(0, 0, 0, 1)));
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.result").value("NO_MATCH")).andExpect(jsonPath("$.citations").isEmpty());
        verifyNoInteractions(chat);
        assertThat(auditDetails("GENERATE_AI_SUGGESTION")).isEmpty();
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].result").value("NO_MATCH"));
        assertTicketUnchanged();
    }

    @Test
    void deniesCustomerAdminAndOtherAgentBeforeEitherModelForBothRoutes() throws Exception {
        for (Actor actor : List.of(customer, admin)) {
            mvc.perform(post(path()).header("Authorization", actor.bearer())).andExpect(status().isForbidden());
            mvc.perform(get(path()).header("Authorization", actor.bearer())).andExpect(status().isForbidden());
        }
        mvc.perform(post(path()).header("Authorization", other.bearer())).andExpect(status().isNotFound());
        mvc.perform(get(path()).header("Authorization", other.bearer())).andExpect(status().isNotFound());
        verifyNoInteractions(embedding, chat);
        assertNoSuggestion();
    }

    @Test
    void notReplyableRejectsGenerationWithoutModelsButAllowsHistory() throws Exception {
        jdbc.update("UPDATE ticket SET status='RESOLVED' WHERE id=?", ticketId);
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isConflict());
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        verifyNoInteractions(embedding, chat);
    }

    @Test
    void chatTimeoutIsNotNoMatchAndDoesNotTouchTicket() throws Exception {
        uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Chat 超时"));
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.status").value(504));
        assertNoSuggestion();
        assertTicketUnchanged();
    }

    @Test
    void embeddingFailureIsNotNoMatchAndNeverReachesChat() throws Exception {
        when(embedding.embed(anyString(), anyList(), any(Duration.class)))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Embedding 调用失败"));
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isBadGateway());
        verifyNoInteractions(chat);
        assertNoSuggestion();
        assertTicketUnchanged();
    }

    @Test
    void changedAssigneeDuringChatPreventsPersistence() throws Exception {
        uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            jdbc.update("UPDATE ticket SET assignee_id = ? WHERE id = ?", other.id(), ticketId);
            return DRAFT;
        });
        mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isConflict());
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isNotFound());
        assertNoSuggestion();
    }

    @Test
    void oldCitationsSurviveRealKnowledgeReprocessingAndDocumentRename() throws Exception {
        long doc = uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenReturn(DRAFT);
        var generation = mvc.perform(post(path()).header("Authorization", owner.bearer()))
                .andExpect(status().isCreated()).andReturn();
        JsonNode old = json.readTree(generation.getResponse().getContentAsByteArray()).path("citations");
        long oldChunkId = old.path(0).path("chunkId").asLong();
        mvc.perform(post("/api/knowledge/documents/{id}/reprocess", doc).header("Authorization", admin.bearer()))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE id=?", Long.class, oldChunkId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE document_id=?", Long.class, doc)).isEqualTo(3);
        jdbc.update("UPDATE knowledge_document SET name='renamed.md' WHERE id=?", doc);
        var history = mvc.perform(get(path()).header("Authorization", owner.bearer()))
                .andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(history.getResponse().getContentAsByteArray()).path("items").path(0).path("citations"))
                .isEqualTo(old);
    }

    @Test
    void failedCitationWriteRollsBackTheWholeSuggestion() throws Exception {
        uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenReturn(DRAFT);
        jdbc.execute("""
                ALTER TABLE ai_suggestion_citation ADD CONSTRAINT smoke_reject_second_citation
                CHECK (citation_order <> 2) NOT VALID
                """);
        try {
            mvc.perform(post(path()).header("Authorization", owner.bearer()))
                    .andExpect(status().isInternalServerError());
            assertNoSuggestion();
            assertTicketUnchanged();
        } finally {
            jdbc.execute("ALTER TABLE ai_suggestion_citation DROP CONSTRAINT smoke_reject_second_citation");
        }
    }

    @Test
    void historyPagesNewestFirstAndRequiresCurrentOwnership() throws Exception {
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenReturn(List.of(vector(1, 0, 0, 0)));
        var first = mvc.perform(post(path()).header("Authorization", owner.bearer()))
                .andExpect(status().isCreated()).andReturn();
        long firstId = json.readTree(first.getResponse().getContentAsByteArray()).path("id").asLong();
        var second = mvc.perform(post(path()).header("Authorization", owner.bearer()))
                .andExpect(status().isCreated()).andReturn();
        long secondId = json.readTree(second.getResponse().getContentAsByteArray()).path("id").asLong();
        mvc.perform(get(path()).param("size", "1").header("Authorization", owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].id").value(secondId));
        jdbc.update("UPDATE ticket SET assignee_id=? WHERE id=?", other.id(), ticketId);
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isNotFound());
        mvc.perform(get(path()).param("size", "1").param("page", "2").header("Authorization", other.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(firstId));
        verifyNoInteractions(chat);
    }

    @Test
    void manualAdoptionDoesNotSendAndReplyCanTraceBackToOriginalCitation() throws Exception {
        JsonNode original = generateDraft();
        long suggestion = original.path("id").asLong();
        String ticketNo = ticketNumber();
        assertAudit("GENERATE_AI_SUGGESTION", Map.of("ticketNo", ticketNo, "suggestionId", suggestion,
                "result", "GENERATED", "citationCount", 2));
        var first = feedback(suggestion, "ADOPTED", owner, 200);
        assertThat(first.path("feedback").asString()).isEqualTo("ADOPTED");
        assertThat(feedback(suggestion, "ADOPTED", owner, 200)).isEqualTo(first);
        feedback(suggestion, "DISCARDED", owner, 409);
        assertTicketUnchanged();
        var reply = send(DRAFT, suggestion, owner, 201).andReturn().getResponse();
        long messageId = json.readTree(reply.getContentAsByteArray()).path("id").asLong();
        assertAudit("REPLY_TICKET", Map.of("ticketNo", ticketNo, "messageId", messageId, "suggestionId", suggestion));
        assertAudit("FEEDBACK_AI_SUGGESTION", Map.of("ticketNo", ticketNo, "suggestionId", suggestion, "feedback", "ADOPTED"));
        assertThat(jdbc.queryForList("SELECT row_to_json(audit_log)::text FROM audit_log", String.class))
                .allSatisfy(row -> assertThat(row).doesNotContain(DRAFT, PASSWORD_EXCERPT, SECOND_EXCERPT,
                        "记不起登录口令", "无法进入账号", "收到注册邮箱了", "内部回复不应发往模型"));
        assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticketId))
                .isEqualTo("WAITING_CUSTOMER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_message WHERE suggestion_id=?", Long.class, suggestion)).isOne();
        for (var viewer : List.of(owner, customer, admin)) {
            var result = mvc.perform(get(messagesPath()).header("Authorization", viewer.bearer()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[2].content").value(DRAFT));
            if (viewer == owner) {
                result.andExpect(jsonPath("$[2].suggestionId").value(suggestion));
            } else {
                result.andExpect(jsonPath("$[2].suggestionId").doesNotHaveJsonPath());
            }
        }
        var history = mvc.perform(get(path()).header("Authorization", owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(suggestion))
                .andExpect(jsonPath("$.items[0].feedback").value("ADOPTED"))
                .andExpect(jsonPath("$.items[0].feedbackBy").value(owner.id())).andReturn();
        var saved = json.readTree(history.getResponse().getContentAsByteArray()).path("items").path(0);
        assertThat(saved.path("citations")).isEqualTo(original.path("citations"));
        assertThat(saved.path("feedbackAt")).isEqualTo(first.path("feedbackAt"));
    }

    @Test
    void changedReplyAutomaticallyRecordsModifiedWithoutChangingOriginalDraft() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        String edited = DRAFT + "若没有收到验证码，请检查垃圾邮件。";
        send(edited, suggestion, owner, 201).andExpect(jsonPath("$.content").value(edited))
                .andExpect(jsonPath("$.suggestionId").value(suggestion));
        mvc.perform(get(path()).header("Authorization", owner.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].content").value(DRAFT))
                .andExpect(jsonPath("$.items[0].feedback").value("MODIFIED"));
        feedback(suggestion, "ADOPTED", owner, 409);
        assertAudit("FEEDBACK_AI_SUGGESTION", Map.of("ticketNo", ticketNumber(), "suggestionId", suggestion,
                "feedback", "MODIFIED"));
        assertThat(auditDetails("REPLY_TICKET")).hasSize(1);
    }

    @Test
    void discardedSuggestionIsNeverAReplySourceAndDoesNotChangeTicket() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        feedback(suggestion, "DISCARDED", owner, 200);
        feedback(suggestion, "DISCARDED", owner, 200);
        send(DRAFT, suggestion, owner, 409);
        assertTicketUnchanged();
        assertThat(jdbc.queryForObject("SELECT feedback FROM ai_suggestion WHERE id=?", String.class, suggestion)).isEqualTo("DISCARDED");
        assertAudit("FEEDBACK_AI_SUGGESTION", Map.of("ticketNo", ticketNumber(), "suggestionId", suggestion,
                "feedback", "DISCARDED"));
        assertThat(auditDetails("REPLY_TICKET")).isEmpty();
        send("客服独立回复", null, owner, 201).andExpect(jsonPath("$.suggestionId").doesNotHaveJsonPath());
    }

    @Test
    void explicitlyModifiedFeedbackMustMatchActualSentContent() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        var recorded = feedback(suggestion, "MODIFIED", owner, 200);
        send(DRAFT, suggestion, owner, 409);
        assertTicketUnchanged();
        send(DRAFT + "请重试。", suggestion, owner, 201);
        assertThat(feedback(suggestion, "MODIFIED", owner, 200)).isEqualTo(recorded);
    }

    @Test
    void nonAssignedStaffAndCustomersCannotGiveFeedbackOrLinkASuggestion() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        feedback(suggestion, "ADOPTED", admin, 403);
        feedback(suggestion, "ADOPTED", customer, 403);
        feedback(suggestion, "ADOPTED", other, 404);
        send(DRAFT, suggestion, admin, 403);
        send(DRAFT, suggestion, other, 404);
        send(DRAFT, null, owner, 201);
        send("客户补充", suggestion, customer, 403);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticketId)).isEqualTo("WAITING_CUSTOMER");
        assertThat(jdbc.queryForObject("SELECT feedback FROM ai_suggestion WHERE id=?", String.class, suggestion)).isNull();
        send("客户普通补充", null, customer, 201);
    }

    @Test
    void suggestionFromAnotherTicketIsRejectedEvenForTheirSharedAssignee() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        ticketId = jdbc.queryForObject("""
                INSERT INTO ticket(product,category,title,description,priority,status,customer_id,assignee_id)
                VALUES ('样例','ACCOUNT_LOGIN','另一个工单','不同问题','MEDIUM','IN_PROGRESS',?,?) RETURNING id
                """, Long.class, customer.id(), owner.id());
        send(DRAFT, suggestion, owner, 404);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticketId)).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForObject("SELECT feedback FROM ai_suggestion WHERE id=?", String.class, suggestion)).isNull();
    }

    @Test
    void noMatchCannotBeUsedOrAccepted() throws Exception {
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenReturn(List.of(vector(1, 0, 0, 0)));
        var response = mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.result").value("NO_MATCH")).andReturn();
        long suggestion = json.readTree(response.getResponse().getContentAsByteArray()).path("id").asLong();
        feedback(suggestion, "ADOPTED", owner, 409);
        send(DRAFT, suggestion, owner, 409);
        assertTicketUnchanged();
    }

    @Test
    void failedMessageInsertRollsBackNewFeedbackStatusAndHistory() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        jdbc.execute("""
                ALTER TABLE ticket_message ADD CONSTRAINT smoke_reject_linked_message
                CHECK (suggestion_id IS NULL) NOT VALID
                """);
        try {
            send(DRAFT, suggestion, owner, 500);
            assertTicketUnchanged();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_history WHERE ticket_id=?", Long.class, ticketId)).isZero();
            assertThat(jdbc.queryForMap("SELECT feedback, feedback_at, feedback_by FROM ai_suggestion WHERE id=?", suggestion))
                    .containsEntry("feedback", null).containsEntry("feedback_at", null).containsEntry("feedback_by", null);
        } finally {
            jdbc.execute("ALTER TABLE ticket_message DROP CONSTRAINT smoke_reject_linked_message");
        }
        send(DRAFT, suggestion, owner, 201);
    }

    @Test
    void suggestionCannotBeSentAgainAfterCustomerReopensTheReplyCycle() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        send(DRAFT, suggestion, owner, 201);
        send("问题仍存在", null, customer, 201);
        send(DRAFT, suggestion, owner, 409);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticketId)).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_message WHERE suggestion_id=?", Long.class, suggestion)).isOne();
    }

    @Test
    void concurrentDiscardAndSendCannotBothSucceed() throws Exception {
        long suggestion = generateDraft().path("id").asLong();
        var gate = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var discard = workers.submit(() -> {
                gate.await();
                return mvc.perform(post("/api/ai-suggestions/{id}/feedback", suggestion)
                                .header("Authorization", owner.bearer()).contentType("application/json")
                                .content(json.writeValueAsString(Map.of("feedback", "DISCARDED"))))
                        .andReturn().getResponse().getStatus();
            });
            var reply = workers.submit(() -> {
                gate.await();
                return mvc.perform(post(messagesPath()).header("Authorization", owner.bearer()).contentType("application/json")
                                .content(json.writeValueAsString(Map.of("content", DRAFT, "suggestionId", suggestion))))
                        .andReturn().getResponse().getStatus();
            });
            gate.countDown();
            int discardStatus = discard.get(10, TimeUnit.SECONDS);
            int replyStatus = reply.get(10, TimeUnit.SECONDS);
            var finalFeedback = jdbc.queryForObject("SELECT feedback FROM ai_suggestion WHERE id=?", String.class, suggestion);
            var linked = jdbc.queryForObject("SELECT count(*) FROM ticket_message WHERE suggestion_id=?", Long.class, suggestion);
            if (discardStatus == 200) {
                assertThat(replyStatus).isEqualTo(409);
                assertThat(finalFeedback).isEqualTo("DISCARDED");
                assertThat(linked).isZero();
                assertTicketUnchanged();
            } else {
                assertThat(discardStatus).isEqualTo(409);
                assertThat(replyStatus).isEqualTo(201);
                assertThat(finalFeedback).isEqualTo("ADOPTED");
                assertThat(linked).isOne();
            }
        }
    }

    private JsonNode generateDraft() throws Exception {
        uploadKnowledge();
        when(chat.draft(anyString(), anyList())).thenReturn(DRAFT);
        var response = mvc.perform(post(path()).header("Authorization", owner.bearer())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.result").value("GENERATED")).andReturn();
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private JsonNode feedback(long suggestion, String value, Actor actor, int expectedStatus) throws Exception {
        var response = mvc.perform(post("/api/ai-suggestions/{id}/feedback", suggestion).header("Authorization", actor.bearer())
                        .contentType("application/json").content(json.writeValueAsString(Map.of("feedback", value))))
                .andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private ResultActions send(String body, Long suggestion, Actor actor, int expectedStatus) throws Exception {
        var content = suggestion == null ? Map.of("content", body) : Map.of("content", body, "suggestionId", suggestion);
        return mvc.perform(post(messagesPath()).header("Authorization", actor.bearer())
                        .contentType("application/json").content(json.writeValueAsString(content)))
                .andExpect(status().is(expectedStatus));
    }

    private String messagesPath() { return "/api/tickets/" + ticketId + "/messages"; }

    private long uploadKnowledge() throws Exception {
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.<List<String>>getArgument(1).stream().map(text -> text.contains(PASSWORD_EXCERPT)
                    || text.startsWith("标题：") ? vector(1, 0, 0, 0)
                    : text.contains(SECOND_EXCERPT) ? vector(0.8f, 0.6f, 0, 0) : vector(0, 0, 1, 0)).toList();
        });
        var result = mvc.perform(multipart("/api/knowledge/documents")
                        .file(new MockMultipartFile("file", "example.md", "text/markdown",
                                ("# 账号指南\n## 重置密码\n" + PASSWORD_EXCERPT + "\n## 邮件排错\n" + SECOND_EXCERPT
                                        + "\n## 报表\n导出 CSV。\n" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", admin.bearer())).andExpect(status().isCreated()).andReturn();
        clearInvocations(embedding);
        return json.readTree(result.getResponse().getContentAsByteArray()).path("id").asLong();
    }

    private Actor actor(String role) {
        String name = "test_" + UUID.randomUUID().toString().replace("-", "");
        long id = jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                Long.class, name, "x".repeat(60));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code=?", id, role);
        var user = new AppUser();
        user.setId(id);
        user.setUsername(name);
        return new Actor(id, "Bearer " + SessionJwtFixtures.issue(jdbc, jwt, user, List.of()));
    }

    private String ticketNumber() {
        return jdbc.queryForObject("SELECT ticket_no FROM ticket WHERE id = ?", String.class, ticketId);
    }

    private List<JsonNode> auditDetails(String action) {
        return jdbc.queryForList("""
                SELECT detail FROM audit_log WHERE actor_id = ? AND action = ?
                    AND target_type = 'TICKET' AND target_id = ? AND outcome = 'SUCCESS'
                """, String.class, owner.id(), action, ticketId).stream().map(json::readTree).toList();
    }

    private void assertAudit(String action, Map<String, Object> expected) {
        assertThat(auditDetails(action)).containsExactly(json.readTree(json.writeValueAsString(expected)));
    }

    private String path() { return "/api/tickets/" + ticketId + "/ai-suggestions"; }
    private void assertNoSuggestion() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_suggestion WHERE ticket_id=?", Long.class, ticketId)).isZero();
        assertThat(auditDetails("GENERATE_AI_SUGGESTION")).isEmpty();
    }
    private void assertTicketUnchanged() {
        assertThat(jdbc.queryForObject("SELECT status FROM ticket WHERE id=?", String.class, ticketId)).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForObject("SELECT version FROM ticket WHERE id=?", Integer.class, ticketId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_message WHERE ticket_id=?", Long.class, ticketId)).isEqualTo(2);
    }
    private static float[] vector(float a, float b, float c, float d) {
        var vector = new float[2048];
        vector[0] = a; vector[1] = b; vector[2] = c; vector[3] = d;
        return vector;
    }
    private record Actor(long id, String bearer) {}
}
