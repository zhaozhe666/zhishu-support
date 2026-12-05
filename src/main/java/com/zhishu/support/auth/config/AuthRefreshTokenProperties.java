package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationStyle;

import java.time.Duration;

@ConfigurationProperties("app.auth.refresh-token")
public class AuthRefreshTokenProperties {

    private String lifetime;

    public String getLifetime() {
        return lifetime;
    }

    public void setLifetime(String lifetime) {
        this.lifetime = lifetime;
    }

    public Duration lifetimeDuration() {
        if (lifetime == null || lifetime.isBlank()) {
            throw new IllegalArgumentException("刷新令牌期限未配置");
        }
        Duration duration = DurationStyle.detectAndParse(lifetime.trim());
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException("刷新令牌期限必须为正数");
        }
        return duration;
    }
}
