package com.zhishu.support.ticket.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.zhishu.support.ticket.enums.TicketCategory;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record CreateTicketRequest(
        @NotBlank(message = "产品不能为空")
        @Size(max = 100, message = "产品长度不能超过 100 个字符")
        @Pattern(regexp = "[^\\x00]*", message = "产品不能包含空字符 U+0000")
        @Schema(description = "产品", example = "知枢智能服务")
        String product,

        @NotNull(message = "分类不能为空")
        @Schema(example = "ACCOUNT_LOGIN")
        TicketCategory category,

        @JsonDeserialize(using = CustomNameDeserializer.class)
        @Pattern(regexp = "[^\\x00]{1,100}", message = "自定义分类名称须为 1 至 100 个字符且不能包含 U+0000")
        @Schema(description = "仅 OTHER 必填，去除首尾空白后须为 1 至 100 个字符。固定分类省略或传 null。",
                example = "数据迁移咨询", maxLength = 100, nullable = true)
        String categoryCustomName,

        @NotBlank(message = "标题不能为空")
        @Size(max = 200, message = "标题长度不能超过 200 个字符")
        @Pattern(regexp = "[^\\x00]*", message = "标题不能包含空字符 U+0000")
        @Schema(description = "工单标题", example = "无法登录")
        String title,

        @NotBlank(message = "描述不能为空")
        @Size(max = 10000, message = "描述长度不能超过 10000 个字符")
        @Pattern(regexp = "[^\\x00]*", message = "描述不能包含空字符 U+0000")
        @Schema(description = "问题描述", example = "输入凭据后出现错误提示")
        String description,

        @NotNull(message = "优先级不能为空")
        @Pattern(regexp = "LOW|MEDIUM|HIGH|URGENT", message = "优先级只能是 LOW、MEDIUM、HIGH 或 URGENT")
        @Schema(description = "优先级", example = "MEDIUM", allowableValues = {"LOW", "MEDIUM", "HIGH", "URGENT"})
        String priority
) {

    // Unicode White_Space，与 V4 中的数据库约束一致。
    private static final java.util.regex.Pattern CATEGORY_NAME_EDGES =
            java.util.regex.Pattern.compile("(?U)\\A\\s++|(?<!\\s)\\s++\\z");

    public CreateTicketRequest {
        product = product == null ? null : product.strip();
        if (categoryCustomName != null) {
            categoryCustomName = CATEGORY_NAME_EDGES.matcher(categoryCustomName).replaceAll("");
        }
        title = title == null ? null : title.strip();
    }

    // 仅本接口拒绝额外字段（包括 customerId），不改变其他接口的反序列化行为。
    @JsonAnySetter
    public void rejectUnknownProperty(String name, Object value) {
        throw new IllegalArgumentException("工单创建请求含有不支持的字段");
    }

    public static final class CustomNameDeserializer extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (String) context.handleUnexpectedToken(String.class, parser);
            }
            return parser.getString();
        }
    }
}
