package com.zhishu.support.ticket.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zhishu.support.ticket.enums.TicketSenderType;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;

@Schema(description = "工单消息")
public record TicketMessageResponse(
        Long id,
        Long senderId,
        TicketSenderType senderType,
        String content,
        OffsetDateTime createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "内部 AI 建议 ID，仅当前负责客服可见", example = "18")
        Long suggestionId
) {
}
