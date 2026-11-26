package com.zhishu.support.auth.dto;

import com.zhishu.support.common.validation.Utf8ByteLength;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(

        @NotBlank(message = "用户名不能为空")
        @Schema(description = "用户名", example = "admin")
        String username,

        @NotBlank(message = "密码不能为空")
        // BCrypt 只使用前 72 字节，更长的部分会被丢弃，登录时同样按 UTF-8 字节数限制
        @Utf8ByteLength(max = 72, message = "密码不能超过 72 个 UTF-8 字节")
        @Schema(description = "密码，按 UTF-8 编码最多 72 字节", example = "<你的管理员密码>", format = "password")
        String password
) {
}
