package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.ticket.enums.TicketStatus;
import com.zhishu.support.ticket.service.TicketStateMachine;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
class TicketAiSuggestionStore {
    private static final TypeReference<List<String>> HEADINGS = new TypeReference<>() {};
    private static final String ASSIGNED_TICKET = """
            SELECT title, description, status, customer_id FROM ticket WHERE id = ? AND assignee_id = ?
            """;
    private static final String FIELDS = """
            id, ticket_id, generator_id, result, content, embedding_model, chat_model, top_k, threshold, created_at, feedback, feedback_at, feedback_by
            """;
    private static final String PAGE = """
            FROM ai_suggestion WHERE ticket_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService auditService;

    TicketAiSuggestionStore(JdbcTemplate jdbc, ObjectMapper json, AuditService auditService) {
        this.jdbc = jdbc;
        this.json = json;
        this.auditService = auditService;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public QuerySource prepare(LoginUser user, long ticketId) {
        requireAgent(user);
        var ticket = assignedTicket(user, ticketId, false);
        requireReplyable(ticket);
        var supplements = jdbc.queryForList("""
                SELECT content FROM ticket_message
                WHERE ticket_id = ? AND sender_type = 'CUSTOMER' AND sender_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 3
                """, String.class, ticketId, ticket.customerId());
        return new QuerySource(ticket.title(), ticket.description(), supplements);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketAiSuggestion save(LoginUser user, long ticketId, NewSuggestion suggestion) {
        // 锁和保存都在这里；网络调用期间不持锁。只在仍归此客服且仍可回复时发布。
        requireReplyable(assignedTicket(user, ticketId, true));
        var account = jdbc.queryForList("SELECT status FROM app_user WHERE id = ? FOR SHARE", String.class, user.userId());
        if (!account.equals(List.of("ENABLED")) || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM user_role ur JOIN role r ON ur.role_id = r.id
                               WHERE ur.user_id = ? AND r.code = 'AGENT')
                """, Boolean.class, user.userId()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前用户已不具备客服权限");
        }
        var saved = jdbc.queryForObject("""
                INSERT INTO ai_suggestion(ticket_id, generator_id, query_text, content, embedding_model,
                                          chat_model, top_k, threshold, result)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING
                """ + FIELDS, (rs, index) -> suggestionRow(rs, suggestion.citations()),
                ticketId, user.userId(), suggestion.query(), suggestion.content(), suggestion.embeddingModel(),
                suggestion.chatModel(), suggestion.topK(), suggestion.threshold(), suggestion.result().name());
        if (!suggestion.citations().isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO ai_suggestion_citation(suggestion_id, citation_order, document_id, document_name,
                        chunk_id, chunk_index, heading_path, page_number, excerpt, score)
                    VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)
                    """, suggestion.citations().stream().map(c -> new Object[]{saved.id(), c.order(), c.documentId(),
                    c.documentName(), c.chunkId(), c.chunkIndex(), json.writeValueAsString(c.headingPath()),
                    c.pageNumber(), c.excerpt(), c.score()}).toList());
        }

        // 保留 NO_MATCH 业务历史，只审计实际生成的草稿。
        if (suggestion.result() == TicketAiSuggestion.Result.GENERATED) {
            String ticketNo = jdbc.queryForObject("SELECT ticket_no FROM ticket WHERE id = ?", String.class, ticketId);
            auditService.logSuccessInTransaction(
                    user.userId(),
                    AuditAction.GENERATE_AI_SUGGESTION,
                    AuditTargetType.TICKET,
                    ticketId,
                    Map.of(
                            "ticketNo", ticketNo,
                            "suggestionId", saved.id(),
                            "result", suggestion.result().name(),
                            "citationCount", suggestion.citations().size()
                    )
            );
        }

        return saved;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketAiSuggestion.Page history(LoginUser user, long ticketId, int page, int size) {
        requireAgent(user);
        assignedTicket(user, ticketId, false);
        long total = jdbc.queryForObject("SELECT count(*) FROM ai_suggestion WHERE ticket_id = ?", Long.class, ticketId);
        long offset = (page - 1L) * size;
        if (offset >= total) {
            return new TicketAiSuggestion.Page(page, size, total, List.of());
        }
        var citations = new HashMap<Long, List<TicketAiSuggestion.Citation>>();
        jdbc.query("""
                SELECT c.* FROM ai_suggestion_citation c WHERE suggestion_id IN (SELECT id
                """ + PAGE + ") ORDER BY suggestion_id, citation_order", rs -> {
            var citation = new TicketAiSuggestion.Citation(rs.getInt("citation_order"), rs.getLong("document_id"),
                    rs.getString("document_name"), rs.getLong("chunk_id"), rs.getInt("chunk_index"),
                    json.readValue(rs.getString("heading_path"), HEADINGS), rs.getObject("page_number", Integer.class),
                    rs.getString("excerpt"), rs.getDouble("score"));
            citations.computeIfAbsent(rs.getLong("suggestion_id"), id -> new ArrayList<>()).add(citation);
        }, ticketId, size, offset);
        var items = jdbc.query("SELECT " + FIELDS + PAGE, (rs, index) -> {
            var snapshots = citations.get(rs.getLong("id"));
            return suggestionRow(rs, snapshots == null ? List.of() : snapshots);
        }, ticketId, size, offset);
        return new TicketAiSuggestion.Page(page, size, total, items);
    }

    private TicketAiSuggestion suggestionRow(ResultSet rs, List<TicketAiSuggestion.Citation> citations) throws SQLException {
        String feedback = rs.getString("feedback");
        return new TicketAiSuggestion(rs.getLong("id"), rs.getLong("ticket_id"), rs.getLong("generator_id"),
                TicketAiSuggestion.Result.valueOf(rs.getString("result")), rs.getString("content"),
                rs.getString("embedding_model"), rs.getString("chat_model"), rs.getInt("top_k"),
                rs.getDouble("threshold"), rs.getObject("created_at", OffsetDateTime.class),
                feedback == null ? null : TicketAiSuggestionFeedbackService.Feedback.valueOf(feedback),
                rs.getObject("feedback_at", OffsetDateTime.class), rs.getObject("feedback_by", Long.class), citations);
    }

    private AssignedTicket assignedTicket(LoginUser user, long ticketId, boolean lock) {
        return jdbc.query(ASSIGNED_TICKET + (lock ? " FOR SHARE" : ""), (rs, row) -> new AssignedTicket(
                        rs.getString("title"), rs.getString("description"), TicketStatus.valueOf(rs.getString("status")),
                        rs.getLong("customer_id")), ticketId, user.userId()).stream().findFirst()
                .orElseThrow(() -> lock
                        ? new ResponseStatusException(HttpStatus.CONFLICT, "工单负责人已变化，本次建议未保存")
                        : new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不存在或当前客服未负责该工单"));
    }

    private static void requireAgent(LoginUser user) {
        if (!user.roles().contains("AGENT")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅当前负责客服可访问工单 AI 建议");
        }
    }

    private static void requireReplyable(AssignedTicket ticket) {
        if (TicketStateMachine.nextStatus(ticket.status(), TicketStateMachine.Action.REPLY).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工单当前状态不允许生成 AI 回复建议");
        }
    }

    private record AssignedTicket(String title, String description, TicketStatus status, long customerId) {}
    record QuerySource(String title, String description, List<String> latestSupplements) {}
    record NewSuggestion(String query, String content, String embeddingModel, String chatModel, int topK,
                         double threshold, TicketAiSuggestion.Result result, List<TicketAiSuggestion.Citation> citations) {}
}
