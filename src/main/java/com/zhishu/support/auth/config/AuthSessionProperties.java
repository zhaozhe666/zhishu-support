package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationStyle;
import com.zhishu.support.auth.exception.AuthException;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.DateTimeException;

@ConfigurationProperties("app.auth.session")
public class AuthSessionProperties {

    private String absoluteLifetime;
    private String idleLifetime;

    public String getIdleLifetime() { return idleLifetime; }

    public void setIdleLifetime(String idleLifetime) { this.idleLifetime = idleLifetime; }

    public Duration requiredIdleLifetime() {
        try {
            if (idleLifetime == null || idleLifetime.isBlank()) {
                throw new IllegalArgumentException("闲置期限未配置");
            }
            Duration lifetime = DurationStyle.detectAndParse(idleLifetime.trim());
            if (lifetime.isZero() || lifetime.isNegative()) {
                throw new IllegalArgumentException("闲置期限必须为正数");
            }
            return lifetime;
        } catch (IllegalArgumentException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "登录会话闲置期限配置无效", ex);
        }
    }

    public OffsetDateTime idleDeadline(OffsetDateTime now) {
        try {
            return now.minus(requiredIdleLifetime());
        } catch (ArithmeticException | DateTimeException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "登录会话闲置期限配置无效", ex);
        }
    }

    public String getAbsoluteLifetime() {
        return absoluteLifetime;
    }

    public void setAbsoluteLifetime(String absoluteLifetime) {
        this.absoluteLifetime = absoluteLifetime;
    }

    public Duration absoluteLifetimeDuration() {
        if (absoluteLifetime == null || absoluteLifetime.isBlank()) {
            return null;
        }
        return DurationStyle.detectAndParse(absoluteLifetime.trim());
    }
}
