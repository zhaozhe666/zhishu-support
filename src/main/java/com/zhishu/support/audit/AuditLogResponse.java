package com.zhishu.support.audit;

import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;

public record AuditLogResponse(
        List<AuditLogItem> items,
        int page,
        int size,
        long total
) {
    public AuditLogResponse {
        items = List.copyOf(items);
    }

    public record AuditLogItem(
            Long id,
            Long actorId,
            String action,
            String targetType,
            Long targetId,
            String outcome,
            JsonNode detail,
            OffsetDateTime createdAt
    ) {
        public static AuditLogItem from(AuditLog log, JsonNode detail) {
            return new AuditLogItem(
                    log.getId(),
                    log.getActorId(),
                    log.getAction(),
                    log.getTargetType(),
                    log.getTargetId(),
                    log.getOutcome(),
                    detail,
                    log.getCreatedAt()
            );
        }
    }
}
