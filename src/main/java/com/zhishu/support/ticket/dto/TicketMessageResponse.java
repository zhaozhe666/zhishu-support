package com.zhishu.support.ticket.dto;

import com.zhishu.support.ticket.enums.TicketSenderType;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;

@Schema(description = "工单消息")
public record TicketMessageResponse(
        Long id,
        Long senderId,
        TicketSenderType senderType,
        String content,
        OffsetDateTime createdAt
) {
}
