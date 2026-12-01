package com.zhishu.support.ticket.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.zhishu.support.ticket.dto.CreateTicketMessageRequest.ContentDeserializer;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

public record ReopenTicketRequest(
        @JsonDeserialize(using = ContentDeserializer.class)
        @NotBlank(message = "消息内容不能为空")
        @Size(max = 10000, message = "消息内容长度不能超过 10000 个字符")
        @Pattern(regexp = "(?U)\\s*+[^\\s\\x00][^\\x00]*+", message = "消息须包含非空白内容且不能含 U+0000")
        @Schema(description = "重开说明，必填，最多 10000 个字符", example = "更新后，原来的登录问题再次出现。")
        String content
) {
    @JsonAnySetter
    public void rejectUnknownProperty(String name, Object value) {
        throw new IllegalArgumentException("工单重开请求只接受 content");
    }
}
