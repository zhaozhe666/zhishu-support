package com.zhishu.support.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

public record CurrentUserResponse(

        @Schema(description = "用户 ID", example = "1")
        Long id,

        @Schema(description = "用户名", example = "admin")
        String username,

        @Schema(description = "账号状态", example = "ENABLED")
        String status,

        @Schema(description = "角色编码列表", example = "[\"ADMIN\"]")
        List<String> roles
) {
}
