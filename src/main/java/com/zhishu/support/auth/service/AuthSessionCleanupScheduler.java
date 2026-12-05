package com.zhishu.support.auth.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "app.auth.cleanup.enabled", havingValue = "true", matchIfMissing = true)
public class AuthSessionCleanupScheduler {
    private static final Logger log = LoggerFactory.getLogger(AuthSessionCleanupScheduler.class);
    private final AuthSessionCleanupService cleanup;

    public AuthSessionCleanupScheduler(AuthSessionCleanupService cleanup) {
        this.cleanup = cleanup;
    }

    @Scheduled(fixedDelayString = "${app.auth.cleanup.scan-interval:PT15M}",
            initialDelayString = "${app.auth.cleanup.scan-interval:PT15M}")
    public void cleanExpiredSessions() {
        try {
            cleanup.cleanBatch();
        } catch (RuntimeException failure) {
            // No session/token identifiers, digests or SQL diagnostics in routine scheduler logs.
            log.warn("Login session cleanup failed; the next bounded scan will retry");
        }
    }
}
