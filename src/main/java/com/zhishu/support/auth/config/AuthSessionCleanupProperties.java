package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Retention is deliberately fixed at a minimum of 24 hours after absolute expiry. */
@ConfigurationProperties("app.auth.cleanup")
public record AuthSessionCleanupProperties(@DefaultValue("100") int batchSize) {
    public AuthSessionCleanupProperties {
        if (batchSize < 1 || batchSize > 1_000) {
            throw new IllegalArgumentException("app.auth.cleanup.batch-size must be between 1 and 1000");
        }
    }
}
