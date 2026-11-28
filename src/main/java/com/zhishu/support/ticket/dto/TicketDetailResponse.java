package com.zhishu.support.ticket.dto;

import com.zhishu.support.ticket.enums.TicketCategory;
import com.zhishu.support.ticket.enums.TicketPriority;
import com.zhishu.support.ticket.enums.TicketStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;

@Schema(description = "工单详情")
public record TicketDetailResponse(
        Long id,
        String ticketNo,
        String product,
        TicketCategory category,
        @Schema(description = "OTHER 的自定义名称，固定分类为 null", nullable = true)
        String categoryCustomName,
        String title,
        String description,
        TicketPriority priority,
        TicketStatus status,
        Long customerId,
        Long assigneeId,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
