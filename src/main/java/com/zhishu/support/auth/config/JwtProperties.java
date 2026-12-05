package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * JWT 配置。secret 从环境配置读取（HS256，至少 32 字节），expirationMinutes 为访问令牌有效期（默认 8 小时）。
 */
@ConfigurationProperties("app.jwt")
public record JwtProperties(
        String secret,
        long expirationMinutes
) {
}
