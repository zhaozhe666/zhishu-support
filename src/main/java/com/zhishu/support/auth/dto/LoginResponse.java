package com.zhishu.support.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record LoginResponse(

        @Schema(description = "令牌类型", example = "Bearer")
        String tokenType,

        @Schema(description = "JWT 访问令牌")
        String accessToken,

        @Schema(description = "有效期（秒）", example = "28800")
        long expiresInSeconds
) {
}
