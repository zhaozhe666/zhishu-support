package com.zhishu.support.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * 管理员启用或停用账号的请求。
 */
public record UpdateUserStatusRequest(

        @NotNull(message = "账号状态不能为空")
        @Pattern(regexp = "ENABLED|DISABLED", message = "账号状态只能是 ENABLED 或 DISABLED")
        @Schema(description = "账号状态", example = "DISABLED", allowableValues = {"ENABLED", "DISABLED"})
        String status
) {
}
