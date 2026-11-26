package com.zhishu.support.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 用户的公开信息，不含密码和密码哈希。
 */
public record UserResponse(

        @Schema(description = "用户 ID", example = "10")
        Long id,

        @Schema(description = "用户名", example = "customer01")
        String username,

        @Schema(description = "账号状态", example = "ENABLED")
        String status,

        @Schema(description = "角色编码列表", example = "[\"CUSTOMER\"]")
        List<String> roles
) {
}
