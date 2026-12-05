package com.zhishu.support.auth.service;

import com.zhishu.support.auth.config.AuthRefreshTokenProperties;
import com.zhishu.support.auth.persistence.AuthSession;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.OffsetDateTime;

@Component
public class ConfiguredRefreshTokenExpiryPolicy implements RefreshTokenExpiryPolicy {

    private final AuthRefreshTokenProperties properties;

    public ConfiguredRefreshTokenExpiryPolicy(AuthRefreshTokenProperties properties) {
        this.properties = properties;
    }

    @Override
    public OffsetDateTime expiryFrom(AuthSession session, OffsetDateTime issuedAt) {
        try {
            OffsetDateTime rollingExpiry = issuedAt.plus(properties.lifetimeDuration());
            OffsetDateTime deadline = rollingExpiry.isBefore(session.getAbsoluteExpiresAt())
                    ? rollingExpiry : session.getAbsoluteExpiresAt();
            if (!deadline.isAfter(issuedAt)) {
                throw new IllegalArgumentException("刷新令牌期限已被会话截止时间耗尽");
            }
            return deadline;
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("刷新令牌期限超出可表示范围", ex);
        }
    }
}
