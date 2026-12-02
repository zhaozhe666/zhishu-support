package com.zhishu.support.assistant;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("app.customer-assistant.conversation")
record CustomerConversationProperties(Duration idleTimeout, int maxActive, int maxMessages, int maxHistoryLength,
                                      Duration cleanupInterval) {
    CustomerConversationProperties {
        if (idleTimeout == null || idleTimeout.isNegative() || idleTimeout.isZero()
                || cleanupInterval == null || cleanupInterval.toMillis() < 1
                || maxActive < 1 || maxMessages < 1 || maxHistoryLength < 1) {
            throw new IllegalArgumentException("客户会话的超时、清理间隔和容量必须为正数");
        }
    }
}
