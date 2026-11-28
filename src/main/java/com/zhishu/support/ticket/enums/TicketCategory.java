package com.zhishu.support.ticket.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;

@Schema(enumAsRef = true, description = "问题分类：ACCOUNT_LOGIN（账号与登录）、ACCESS_PERMISSION（权限与访问）、"
        + "FUNCTIONAL_ISSUE（功能故障）、USAGE_QUESTION（使用咨询）、"
        + "SUGGESTION_FEEDBACK（建议与反馈）、OTHER（其他，自定义）")
public enum TicketCategory {
    ACCOUNT_LOGIN,
    ACCESS_PERMISSION,
    FUNCTIONAL_ISSUE,
    USAGE_QUESTION,
    SUGGESTION_FEEDBACK,
    OTHER;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static TicketCategory fromJson(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("问题分类必须是英文代码字符串");
        }
        return valueOf(value.asString());
    }
}
