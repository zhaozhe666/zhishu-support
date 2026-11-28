package com.zhishu.support.ticket.dto;

import com.zhishu.support.ticket.enums.TicketChangeType;
import com.zhishu.support.ticket.enums.TicketOperatorSource;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;

@Schema(description = "工单变更历史。状态值为状态代码，负责人值为用户 ID 的字符串表示。")
public record TicketHistoryResponse(
        Long id,
        @Schema(description = "人工操作的用户 ID。系统操作为 null。")
        Long operatorId,
        @Schema(description = "操作来源，USER 表示人工操作，SYSTEM 表示系统操作。")
        TicketOperatorSource operatorSource,
        TicketChangeType changeType,
        String beforeValue,
        String afterValue,
        String remark,
        OffsetDateTime createdAt
) {
}
