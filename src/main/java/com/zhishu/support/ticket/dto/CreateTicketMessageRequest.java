package com.zhishu.support.ticket.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record CreateTicketMessageRequest(
        @JsonDeserialize(using = ContentDeserializer.class)
        @NotBlank(message = "消息内容不能为空")
        @Size(max = 10000, message = "消息内容长度不能超过 10000 个字符")
        @Pattern(regexp = "(?U)\\s*+[^\\s\\x00][^\\x00]*+", message = "消息须包含非空白内容且不能含 U+0000")
        @Schema(description = "消息正文，必填，最多 10000 个字符", example = "已重置登录配置，请重试。")
        String content
) {
    @JsonAnySetter
    public void rejectUnknownProperty(String name, Object value) {
        throw new IllegalArgumentException("工单消息请求只接受 content");
    }

    public static final class ContentDeserializer extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (String) context.handleUnexpectedToken(String.class, parser);
            }
            return parser.getString();
        }
    }
}
