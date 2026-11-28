package com.zhishu.support.ticket.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record AssignTicketRequest(
        @NotNull(message = "负责人 ID 不能为空")
        @Positive(message = "负责人 ID 必须大于 0")
        @JsonDeserialize(using = AssigneeIdDeserializer.class)
        @Schema(description = "启用且拥有 AGENT 角色的用户 ID", example = "42")
        Long assigneeId
) {
    public static final class AssigneeIdDeserializer extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return (Long) context.handleUnexpectedToken(Long.class, parser);
            }
            return parser.getLongValue();
        }
    }
}
