package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.auth.security.LoginUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.Map;

@Service
public class TicketAiSuggestionFeedbackService {
    private static final String LOCK_BY_SUGGESTION = """
            SELECT id FROM ticket WHERE id = (SELECT ticket_id FROM ai_suggestion WHERE id = ?)
            AND assignee_id = ? FOR SHARE
            """;
    private static final String LOCK_BY_TICKET = """
            SELECT id FROM ticket WHERE id = ? AND assignee_id = ? FOR SHARE
            """;

    private final JdbcTemplate jdbc;
    private final AppUserMapper users;
    private final UserRoleMapper roles;
    private final AuditService auditService;

    public TicketAiSuggestionFeedbackService(JdbcTemplate jdbc, AppUserMapper users, UserRoleMapper roles, AuditService auditService) {
        this.jdbc = jdbc;
        this.users = users;
        this.roles = roles;
        this.auditService = auditService;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FeedbackResponse record(LoginUser user, long suggestionId, Feedback requested) {
        requireAgent(user);
        // 所有写路径先锁工单再锁建议，避免反馈与发送按相反顺序取锁。
        long ticketId = lockAssignedTicket(user, LOCK_BY_SUGGESTION, suggestionId);
        return apply(lockUsableSuggestion(ticketId, suggestionId), user.userId(), requested);
    }

    /** 只能由正式发送的事务调用；失败时状态、消息和本次反馈一起回滚。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void bindToReply(LoginUser user, long ticketId, long suggestionId, String content) {
        requireAgent(user);
        lockAssignedTicket(user, LOCK_BY_TICKET, ticketId);
        var suggestion = lockUsableSuggestion(ticketId, suggestionId);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ticket_message WHERE suggestion_id = ?)
                """, Boolean.class, suggestionId))) {
            throw conflict("该 AI 建议已用于正式回复");
        }
        apply(suggestion, user.userId(), suggestion.content().equals(content) ? Feedback.ADOPTED : Feedback.MODIFIED);
    }

    private long lockAssignedTicket(LoginUser user, String sql, long id) {
        var ticket = jdbc.query(sql, (rs, row) -> rs.getLong(1), id, user.userId())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "工单或 AI 建议不存在，或当前客服无权操作"));
        var account = users.selectByIdForShare(user.userId());
        if (account == null || !"ENABLED".equals(account.getStatus())
                || roles.selectRolesByUserId(user.userId()).stream().noneMatch(role -> "AGENT".equals(role.getCode()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前用户已不具备客服权限");
        }
        return ticket;
    }

    private Suggestion lockUsableSuggestion(long ticketId, long suggestionId) {
        var suggestion = jdbc.query("""
                SELECT id, ticket_id, result, content, feedback, feedback_at, feedback_by
                FROM ai_suggestion WHERE id = ? AND ticket_id = ? FOR UPDATE
                """, (rs, row) -> {
            String feedback = rs.getString("feedback");
            return new Suggestion(rs.getString("result"), rs.getString("content"),
                    new FeedbackResponse(rs.getLong("id"), rs.getLong("ticket_id"),
                            feedback == null ? null : Feedback.valueOf(feedback),
                            rs.getObject("feedback_at", OffsetDateTime.class), rs.getObject("feedback_by", Long.class)));
        }, suggestionId, ticketId).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "当前工单没有该 AI 建议"));
        if (!"GENERATED".equals(suggestion.result()) || suggestion.content() == null || suggestion.content().isBlank()) {
            throw conflict("仅已生成且有正文的 AI 建议可以反馈或用于正式回复");
        }
        return suggestion;
    }

    private FeedbackResponse apply(Suggestion suggestion, long actor, Feedback requested) {
        var existing = suggestion.feedback();
        if (existing.feedback() == requested) {
            return existing;
        }
        if (existing.feedback() != null) {
            throw conflict(existing.feedback() == Feedback.DISCARDED
                    ? "该 AI 建议已放弃" : "已有反馈与本次操作不一致");
        }
        FeedbackResponse result = jdbc.queryForObject("""
                UPDATE ai_suggestion SET feedback = ?, feedback_at = statement_timestamp(), feedback_by = ?
                WHERE id = ? RETURNING feedback_at
                """, (rs, row) -> new FeedbackResponse(existing.suggestionId(), existing.ticketId(), requested,
                rs.getObject(1, OffsetDateTime.class), actor), requested.name(), actor, existing.suggestionId());

        // AI 建议反馈审计 - 在同一事务中记录
        String ticketNo = jdbc.queryForObject("SELECT ticket_no FROM ticket WHERE id = ?", String.class, existing.ticketId());
        auditService.logSuccessInTransaction(
                actor,
                AuditAction.FEEDBACK_AI_SUGGESTION,
                AuditTargetType.TICKET,
                existing.ticketId(),
                Map.of(
                        "ticketNo", ticketNo,
                        "suggestionId", existing.suggestionId(),
                        "feedback", requested.name()
                )
        );

        return result;
    }

    private static void requireAgent(LoginUser user) {
        if (!user.roles().contains("AGENT")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅当前负责客服可操作 AI 建议");
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    public enum Feedback { ADOPTED, MODIFIED, DISCARDED }

    public record FeedbackResponse(long suggestionId, long ticketId, Feedback feedback, OffsetDateTime feedbackAt, Long feedbackBy) {}

    private record Suggestion(String result, String content, FeedbackResponse feedback) {}
}
