package com.zhishu.support.audit;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 审计服务
 */
@Service
public class AuditService {

    private static final Map<AuditAction, Set<String>> ALLOWED_FIELDS = Map.ofEntries(
            Map.entry(AuditAction.LOGIN, Set.of("reason", "sessionId")),
            Map.entry(AuditAction.REFRESH_SESSION, Set.of("sessionId", "reason")),
            Map.entry(AuditAction.LOGOUT_SESSION, Set.of("sessionId", "reason")),
            Map.entry(AuditAction.UPLOAD_DOCUMENT, Set.of("fileType", "sizeBytes", "chunkCount", "status", "trigger")),
            Map.entry(AuditAction.ASSIGN_TICKET, Set.of("ticketNo", "assigneeId", "fromStatus", "toStatus")),
            Map.entry(AuditAction.REPLY_TICKET, Set.of("ticketNo", "messageId", "suggestionId")),
            Map.entry(AuditAction.CHANGE_TICKET_STATUS, Set.of("ticketNo", "fromStatus", "toStatus", "trigger")),
            Map.entry(AuditAction.GENERATE_AI_SUGGESTION, Set.of("ticketNo", "suggestionId", "result", "citationCount")),
            Map.entry(AuditAction.FEEDBACK_AI_SUGGESTION, Set.of("ticketNo", "suggestionId", "feedback")),
            Map.entry(AuditAction.CREATE_TICKET, Set.of("ticketNo", "status")),
            Map.entry(AuditAction.ADD_CUSTOMER_MESSAGE, Set.of("messageId", "trigger")),
            Map.entry(AuditAction.CREATE_USER, Set.of("roles", "status")),
            Map.entry(AuditAction.CHANGE_USER_ROLES, Set.of("fromRoles", "toRoles")),
            Map.entry(AuditAction.CHANGE_USER_STATUS, Set.of("fromStatus", "toStatus")),
            Map.entry(AuditAction.CHANGE_DOCUMENT_STATUS, Set.of("fromStatus", "toStatus")),
            Map.entry(AuditAction.CHANGE_DOCUMENT_VISIBILITY, Set.of("processingVersion", "published", "trigger"))
    );

    private final AuditLogMapper mapper;
    private final ObjectMapper objectMapper;

    public AuditService(AuditLogMapper mapper, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    /**
     * 登录不写业务表，令牌签发完成后独立提交审计。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void logLoginSuccess(long userId) {
        log(userId, AuditAction.LOGIN, AuditTargetType.USER, userId, AuditOutcome.SUCCESS, Map.of());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void logLoginSuccess(long userId, UUID sessionId) {
        log(userId, AuditAction.LOGIN, AuditTargetType.USER, userId, AuditOutcome.SUCCESS,
                Map.of("sessionId", sessionId.toString()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void logAuthSessionEvent(Long userId, AuditAction action, UUID sessionId,
                                    AuditOutcome outcome, String reason) {
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        if (sessionId != null) {
            detail.put("sessionId", sessionId.toString());
        }
        if (reason != null) {
            detail.put("reason", reason);
        }
        log(userId, action, AuditTargetType.USER, userId, outcome, detail);
    }

    /**
     * 记录审计日志（失败）
     * REQUIRES_NEW: 独立事务
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void logLoginFailure(Long userId, LoginFailure reason) {
        log(userId, AuditAction.LOGIN, AuditTargetType.USER, userId, AuditOutcome.FAILURE, Map.of("reason", reason.code));
    }

    public enum LoginFailure {
        INVALID_CREDENTIALS("invalid_credentials"), ACCOUNT_DISABLED("account_disabled");

        private final String code;

        LoginFailure(String code) {
            this.code = code;
        }
    }

    /**
     * 在当前事务中记录成功审计（用于业务操作与审计需要在同一事务的场景）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void logSuccessInTransaction(Long actorId, AuditAction action, AuditTargetType targetType, Long targetId, Map<String, Object> detailMap) {
        log(actorId, action, targetType, targetId, AuditOutcome.SUCCESS, detailMap);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AuditLogResponse query(AuditLogQueryRequest request) {
        long total = mapper.countByFilters(
                request.actorId(),
                request.action(),
                request.targetType(),
                request.targetId(),
                request.timeFrom(),
                request.timeTo()
        );

        if (request.offset() >= total) {
            return new AuditLogResponse(List.of(), request.pageOrDefault(), request.sizeOrDefault(), total);
        }

        List<AuditLog> logs = mapper.selectPage(
                request.actorId(),
                request.action(),
                request.targetType(),
                request.targetId(),
                request.timeFrom(),
                request.timeTo(),
                request.sizeOrDefault(),
                request.offset()
        );

        List<AuditLogResponse.AuditLogItem> items = logs.stream()
                .map(log -> AuditLogResponse.AuditLogItem.from(log, visibleDetail(log)))
                .toList();

        return new AuditLogResponse(items, request.pageOrDefault(), request.sizeOrDefault(), total);
    }

    private JsonNode visibleDetail(AuditLog log) {
        var detail = objectMapper.readTree(log.getDetail());
        var visible = objectMapper.createObjectNode();
        var action = AuditAction.valueOf(log.getAction());
        for (String field : ALLOWED_FIELDS.get(action)) {
            if (detail.has(field) && allowedValue(field, detail.get(field))) {
                visible.set(field, detail.get(field));
            }
        }
        return visible;
    }

    private static boolean allowedValue(String field, JsonNode value) {
        return switch (field) {
            case "roles", "fromRoles", "toRoles" -> value.isArray() && value.valueStream().allMatch(JsonNode::isTextual);
            case "processingVersion" -> value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0;
            case "published" -> value.isBoolean();
            default -> value.isValueNode();
        };
    }

    private void log(Long actorId, AuditAction action, AuditTargetType targetType, Long targetId, AuditOutcome outcome, Map<String, Object> detailMap) {
        var filtered = objectMapper.createObjectNode();
        if (detailMap != null) {
            for (String field : ALLOWED_FIELDS.get(action)) {
                if (detailMap.containsKey(field)) {
                    JsonNode value = objectMapper.valueToTree(detailMap.get(field));
                    if (allowedValue(field, value)) {
                        filtered.set(field, value);
                    }
                }
            }
        }
        String detailJson = objectMapper.writeValueAsString(filtered);

        AuditLog log = new AuditLog(
                actorId,
                action.code(),
                targetType.code(),
                targetId,
                outcome.code(),
                detailJson
        );

        mapper.insert(log);
    }

}
