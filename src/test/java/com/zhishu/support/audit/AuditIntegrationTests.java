package com.zhishu.support.audit;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingClient;
import com.zhishu.support.ticket.mapper.TicketMapper;
import com.zhishu.support.ticket.service.TicketAutoCloseScheduler;
import com.zhishu.support.ticket.service.TicketService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.profiles.active=test", "app.ticket.auto-close.enabled=false"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class AuditIntegrationTests {
    private static final String JWT_SECRET = UUID.randomUUID() + ":" + UUID.randomUUID();
    private static final String DOC_CONTENT = "synthetic confidential uploaded document payload";
    private static final String DOC_TITLE = "synthetic-private-filename.txt";
    private static final String TICKET_CONTENT = "synthetic confidential ticket body payload";
    private static final String REPLY = "synthetic confidential formal reply payload";
    private static final String SUPPLEMENT = "synthetic confidential customer supplement payload";
    @TempDir static Path uploads;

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
        registry.add("app.knowledge.import.storage-root", () -> uploads.toString());
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AppUserMapper users;
    @Autowired private UserRoleMapper roles;
    @Autowired private RoleMapper roleLookup;
    @Autowired private PasswordEncoder encoder;
    @Autowired private JwtService jwt;
    @Autowired private AuditLogMapper audits;
    @Autowired private AuditService auditService;
    @Autowired private TicketMapper tickets;
    @Autowired private TicketService ticketService;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private KnowledgeEmbeddingClient embedding;

    @Test
    void uploadAuditsOnlyAfterChunksAndReprocessUsesCurrentAdmin() throws Exception {
        Actor original = actor("ADMIN");
        Actor reprocessor = actor("ADMIN");
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT status FROM knowledge_document WHERE uploader_id = ?", String.class,
                    original.id())).isEqualTo("PROCESSING");
            assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT",
                    jdbc.queryForObject("SELECT id FROM knowledge_document WHERE uploader_id = ?", Long.class, original.id()),
                    null, null)).isZero();
            return List.of(unitVector());
        });
        byte[] content = DOC_CONTENT.getBytes(StandardCharsets.UTF_8);
        long id = json.readTree(mvc.perform(multipart("/api/knowledge/documents")
                .file(new MockMultipartFile("file", DOC_TITLE, "text/plain", content))
                .header("Authorization", original.bearer())).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("id").asLong();
        assertThat(id).isPositive();
        assertThat(jdbc.queryForObject("SELECT status FROM knowledge_document WHERE id = ?", String.class, id)).isEqualTo("READY");
        assertThat(count("knowledge_chunk", "document_id", id)).isEqualTo(1);
        assertAudit("UPLOAD_DOCUMENT", "DOCUMENT", id, original.id(), Map.of(
                "fileType", "TXT", "sizeBytes", content.length, "chunkCount", 1, "status", "READY", "trigger", "UPLOAD"));

        mvc.perform(multipart("/api/knowledge/documents")
                .file(new MockMultipartFile("file", "same-bytes.txt", "text/plain", content))
                .header("Authorization", reprocessor.bearer())).andExpect(status().isConflict());
        assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT", id, null, null)).isEqualTo(1);

        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT status FROM knowledge_document WHERE id = ?", String.class, id))
                    .isEqualTo("PROCESSING");
            assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT", id, null, null)).isEqualTo(1);
            return List.of(unitVector());
        });
        mvc.perform(post("/api/knowledge/documents/{id}/reprocess", id).header("Authorization", reprocessor.bearer()))
                .andExpect(status().isOk());
        assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT", id, null, null)).isEqualTo(2);
        assertAudit("UPLOAD_DOCUMENT", "DOCUMENT", id, reprocessor.id(), Map.of(
                "fileType", "TXT", "sizeBytes", content.length, "chunkCount", 1, "status", "READY", "trigger", "REPROCESS"));
        assertNoSensitiveData(DOC_CONTENT, DOC_TITLE, original.bearer(), reprocessor.bearer());
    }

    @Test
    void failedEmbeddingNeverCreatesUploadSuccess() throws Exception {
        Actor admin = actor("ADMIN");
        when(embedding.embed(anyString(), anyList(), any(Duration.class)))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "synthetic upstream error"));
        mvc.perform(multipart("/api/knowledge/documents")
                .file(new MockMultipartFile("file", "failed.txt", "text/plain", "unique upload failure payload".getBytes(StandardCharsets.UTF_8)))
                .header("Authorization", admin.bearer())).andExpect(status().isBadGateway());
        long id = jdbc.queryForObject("SELECT id FROM knowledge_document WHERE uploader_id = ? AND status = 'FAILED'",
                Long.class, admin.id());
        assertThat(count("knowledge_chunk", "document_id", id)).isZero();
        assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT", id, null, null)).isZero();
    }

    @Test
    void uploadChunksAndSuccessAuditRollBackOnCommitFailure() throws Exception {
        Actor admin = actor("ADMIN");
        when(embedding.embed(anyString(), anyList(), any(Duration.class))).thenReturn(List.of(unitVector()));
        jdbc.execute("CREATE SEQUENCE upload_audit_commit_checkpoint");
        // 延迟触发器在提交时读到 READY、片段和已插入的审计行，再抛出异常。
        // 序列取号不随事务回滚，可用来确认确实到达了故障注入点。
        jdbc.execute("""
                CREATE FUNCTION fail_upload_audit_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT FROM knowledge_document WHERE id = NEW.target_id AND status = 'READY')
                       AND EXISTS (SELECT FROM knowledge_chunk WHERE document_id = NEW.target_id)
                       AND EXISTS (SELECT FROM audit_log WHERE id = NEW.id AND outcome = 'SUCCESS') THEN
                        PERFORM nextval('upload_audit_commit_checkpoint');
                    END IF;
                    RAISE EXCEPTION 'synthetic upload commit failure';
                END;
                $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER fail_upload_audit_commit AFTER INSERT ON audit_log
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.action = 'UPLOAD_DOCUMENT' AND NEW.actor_id = %d)
                EXECUTE FUNCTION fail_upload_audit_commit()
                """.formatted(admin.id()));

        mvc.perform(multipart("/api/knowledge/documents")
                .file(new MockMultipartFile("file", "rollback.txt", "text/plain", "unique commit failure upload".getBytes(StandardCharsets.UTF_8)))
                .header("Authorization", admin.bearer())).andExpect(status().isInternalServerError());

        assertThat(jdbc.queryForObject("SELECT is_called FROM upload_audit_commit_checkpoint", Boolean.class)).isTrue();
        var document = jdbc.queryForMap("SELECT id, status FROM knowledge_document WHERE uploader_id = ?", admin.id());
        long id = ((Number) document.get("id")).longValue();
        assertThat(document.get("status")).isEqualTo("FAILED");
        assertThat(count("knowledge_chunk", "document_id", id)).isZero();
        assertThat(audits.countByFilters(null, "UPLOAD_DOCUMENT", "DOCUMENT", id, null, null)).isZero();
    }

    @Test
    void assignmentReplyStatusAndAutoCloseAreAuditedOnlyWhenTheyTakeEffect() throws Exception {
        Actor admin = actor("ADMIN");
        Actor agent = actor("AGENT");
        Actor customer = actor("CUSTOMER");
        long id = newTicket(customer);
        String number = tickets.selectById(id).getTicketNo();
        String path = "/api/tickets/" + id;
        var assignment = json.writeValueAsString(Map.of("assigneeId", agent.id()));
        mvc.perform(post(path + "/assign").header("Authorization", admin.bearer()).contentType("application/json")
                .content(assignment)).andExpect(status().isOk());
        mvc.perform(post(path + "/assign").header("Authorization", admin.bearer()).contentType("application/json")
                .content(assignment)).andExpect(status().isConflict());
        assertAudit("ASSIGN_TICKET", "TICKET", id, admin.id(), Map.of("ticketNo", number, "assigneeId", agent.id(),
                "fromStatus", "PENDING_ASSIGNMENT", "toStatus", "PENDING"));
        mvc.perform(post(path + "/start").header("Authorization", agent.bearer())).andExpect(status().isOk());
        mvc.perform(post(path + "/start").header("Authorization", agent.bearer())).andExpect(status().isConflict());

        long firstReply = send(path, agent, REPLY);
        send(path, customer, SUPPLEMENT);
        long secondReply = send(path, agent, REPLY);
        var replies = audits.selectPage(agent.id(), "REPLY_TICKET", "TICKET", id, null, null, 10, 0);
        assertThat(replies).hasSize(2);
        assertDetail(replies.get(0), Map.of("ticketNo", number, "messageId", secondReply));
        assertDetail(replies.get(1), Map.of("ticketNo", number, "messageId", firstReply));

        jdbc.update("UPDATE ticket SET auto_close_at = statement_timestamp() - interval '1 second' WHERE id = ?", id);
        var scheduler = new TicketAutoCloseScheduler(tickets, ticketService, 100);
        scheduler.closeDueTickets();
        scheduler.closeDueTickets();
        assertThat(tickets.selectById(id).getStatus().name()).isEqualTo("CLOSED");
        var changes = audits.selectPage(null, "CHANGE_TICKET_STATUS", "TICKET", id, null, null, 20, 0);
        assertThat(changes).hasSize(6);
        assertThat(changes).extracting(AuditLog::getActorId).containsExactly(null, agent.id(), customer.id(),
                agent.id(), agent.id(), admin.id());
        assertThat(changes.stream().map(row -> json.readTree(row.getDetail()).path("toStatus").asText()))
                .containsExactly("CLOSED", "WAITING_CUSTOMER", "IN_PROGRESS", "WAITING_CUSTOMER", "IN_PROGRESS", "PENDING");
        assertDetail(changes.getFirst(), Map.of("ticketNo", number, "fromStatus", "WAITING_CUSTOMER", "toStatus", "CLOSED",
                "trigger", "AUTO_CLOSE"));
        assertNoSensitiveData(TICKET_CONTENT, REPLY, SUPPLEMENT);
    }

    @Test
    void existingBusinessAndSuccessAuditRowsRollBackOnPreCommitFailure() throws Exception {
        Actor admin = actor("ADMIN");
        Actor agent = actor("AGENT");
        long id = newTicket(actor("CUSTOMER"));
        long originalHistoryCount = count("ticket_history", "ticket_id", id);
        int originalVersion = tickets.selectById(id).getVersion();
        String number = tickets.selectById(id).getTicketNo();
        var tx = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> tx.executeWithoutResult(transaction -> {
            ticketService.assign(new LoginUser(admin.id(), admin.username(), List.of("ADMIN")), id, agent.id());
            assertThat(tickets.selectById(id).getStatus().name()).isEqualTo("PENDING");
            assertThat(tickets.selectById(id).getAssigneeId()).isEqualTo(agent.id());
            assertThat(count("ticket_history", "ticket_id", id)).isEqualTo(originalHistoryCount + 2);
            assertAudit("ASSIGN_TICKET", "TICKET", id, admin.id(), Map.of("ticketNo", number,
                    "assigneeId", agent.id(), "fromStatus", "PENDING_ASSIGNMENT", "toStatus", "PENDING"));
            assertAudit("CHANGE_TICKET_STATUS", "TICKET", id, admin.id(), Map.of("ticketNo", number,
                    "fromStatus", "PENDING_ASSIGNMENT", "toStatus", "PENDING"));
            throw new IllegalStateException("injected rollback after audit write");
        })).isInstanceOf(IllegalStateException.class).hasMessage("injected rollback after audit write");
        var ticket = tickets.selectById(id);
        assertThat(ticket.getStatus().name()).isEqualTo("PENDING_ASSIGNMENT");
        assertThat(ticket.getAssigneeId()).isNull();
        assertThat(ticket.getVersion()).isEqualTo(originalVersion);
        assertThat(count("ticket_history", "ticket_id", id)).isEqualTo(originalHistoryCount);
        assertThat(audits.selectPage(null, null, "TICKET", id, null, null, 10, 0))
                .extracting(AuditLog::getAction).containsExactly("CREATE_TICKET");
    }

    @Test
    void dropsUnapprovedFieldsBeforeWritingJson() {
        Actor agent = actor("AGENT");
        long id = 999999;
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> auditService.logSuccessInTransaction(
                agent.id(), AuditAction.REPLY_TICKET, AuditTargetType.TICKET, id,
                Map.of("ticketNo", "T-AUDIT-FIXTURE", "messageId", 23, "suggestionId", 42, "password", "synthetic-secret-1",
                        "apiKey", "synthetic-secret-2", "content", "synthetic-secret-3", "ticketNumber", "obsolete-field")));
        assertAudit("REPLY_TICKET", "TICKET", id, agent.id(),
                Map.of("ticketNo", "T-AUDIT-FIXTURE", "messageId", 23, "suggestionId", 42));
        assertNoSensitiveData("synthetic-secret-1", "synthetic-secret-2", "synthetic-secret-3", "obsolete-field");
    }

    private void assertAudit(String action, String type, long id, long actor, Map<String, Object> detail) {
        var rows = audits.selectPage(actor, action, type, id, null, null, 10, 0);
        assertThat(rows).hasSize(1);
        assertDetail(rows.getFirst(), detail);
    }

    private void assertDetail(AuditLog log, Map<String, Object> detail) {
        assertThat(log.getOutcome()).isEqualTo("SUCCESS");
        assertThat(log.getCreatedAt()).isNotNull();
        assertThat(json.readTree(log.getDetail())).isEqualTo(json.readTree(json.writeValueAsString(detail)));
    }

    private void assertNoSensitiveData(String... sentinels) {
        assertThat(jdbc.queryForList("SELECT row_to_json(audit_log)::text FROM audit_log", String.class))
                .allSatisfy(row -> assertThat(row).doesNotContain(sentinels));
    }

    private long count(String table, String column, long id) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Long.class, id);
    }

    private long newTicket(Actor customer) throws Exception {
        return json.readTree(mvc.perform(post("/api/tickets").header("Authorization", customer.bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("product", "Synthetic product",
                        "category", "ACCOUNT_LOGIN", "title", "Synthetic ticket", "description", TICKET_CONTENT,
                        "priority", "MEDIUM")))).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).path("id").asLong();
    }

    private long send(String path, Actor actor, String content) throws Exception {
        JsonNode response = json.readTree(mvc.perform(post(path + "/messages").header("Authorization", actor.bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("content", content))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        return response.path("id").asLong();
    }

    private Actor actor(String role) {
        var user = new AppUser();
        user.setUsername("audit-write-" + UUID.randomUUID());
        user.setPasswordHash(encoder.encode("synthetic-write-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        roles.bindRole(user.getId(), roleLookup.findByCode(role).getId());
        return new Actor(user.getId(), user.getUsername(), "Bearer " + SessionJwtFixtures.issue(jdbc, jwt, user, List.of()));
    }

    private static float[] unitVector() {
        var vector = new float[2048];
        vector[0] = 1;
        return vector;
    }

    private record Actor(long id, String username, String bearer) {}
}
