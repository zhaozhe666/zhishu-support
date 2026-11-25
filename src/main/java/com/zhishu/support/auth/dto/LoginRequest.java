package com.zhishu.support.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(

        @NotBlank(message = "用户名不能为空")
        @Schema(description = "用户名", example = "admin")
        String username,

        @NotBlank(message = "密码不能为空")
        @Schema(description = "密码", example = "<你的管理员密码>")
        String password
) {
}
