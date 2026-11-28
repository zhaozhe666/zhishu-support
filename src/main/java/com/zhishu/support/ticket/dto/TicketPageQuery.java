package com.zhishu.support.ticket.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record TicketPageQuery(
        @Min(value = 1, message = "页码不能小于 1")
        @Schema(description = "从 1 开始的页码", defaultValue = "1")
        Integer page,

        @Min(value = 1, message = "每页条数不能小于 1")
        @Max(value = 100, message = "每页条数不能超过 100")
        @Schema(description = "每页条数，最多 100 条", defaultValue = "20")
        Integer size
) {

    public TicketPageQuery {
        page = page == null ? 1 : page;
        size = size == null ? 20 : size;
    }

    public long offset() {
        return (page - 1L) * size;
    }
}
