package com.zhishu.support.ticket.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "当前用户可见的工单分页")
public record TicketPageResponse(
        List<TicketListItem> items,
        int page,
        int size,
        @Schema(description = "当前用户可见的工单总数")
        long total
) {
}
