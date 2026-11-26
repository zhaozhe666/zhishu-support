package com.zhishu.support.user.dto;

import com.zhishu.support.common.validation.Utf8ByteLength;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 管理员创建用户的请求。用户名在构造时去除首尾空格，之后的校验和入库都使用去除后的值；密码原样保留。
 */
public record CreateUserRequest(

        @NotBlank(message = "用户名不能为空")
        @Size(max = 50, message = "用户名长度不能超过 50 个字符")
        @Schema(description = "用户名，首尾空格会被去除", example = "customer01")
        String username,

        @NotBlank(message = "密码不能为空")
        // BCrypt 只使用前 72 字节，更长的部分会被丢弃，因此按 UTF-8 字节数设上限
        @Utf8ByteLength(max = 72, message = "密码不能超过 72 个 UTF-8 字节")
        @Schema(description = "密码，按 UTF-8 编码最多 72 字节", example = "customer-password", format = "password")
        String password
) {

    public CreateUserRequest {
        username = username == null ? null : username.strip();
    }
}
