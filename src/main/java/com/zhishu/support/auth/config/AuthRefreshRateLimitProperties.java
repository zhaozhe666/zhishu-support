package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("app.auth.refresh-rate-limit")
public class AuthRefreshRateLimitProperties {
    private int sourceRequests;
    private int accountRequests;
    private int sessionRequests;
    private Duration window;
    private int maxTrackedKeys;

    public AuthRefreshRateLimitProperties() {
        this(30, 20, 10, Duration.ofMinutes(1), 20_000);
    }

    public AuthRefreshRateLimitProperties(int sourceRequests, int accountRequests, int sessionRequests,
                                          Duration window, int maxTrackedKeys) {
        this.sourceRequests = sourceRequests;
        this.accountRequests = accountRequests;
        this.sessionRequests = sessionRequests;
        this.window = window;
        this.maxTrackedKeys = maxTrackedKeys;
        validate();
    }

    public int sourceRequests() { return sourceRequests; }
    public int accountRequests() { return accountRequests; }
    public int sessionRequests() { return sessionRequests; }
    public Duration window() { return window; }
    public int maxTrackedKeys() { return maxTrackedKeys; }

    public void setSourceRequests(int value) { sourceRequests = value; validate(); }
    public void setAccountRequests(int value) { accountRequests = value; validate(); }
    public void setSessionRequests(int value) { sessionRequests = value; validate(); }
    public void setWindow(Duration value) { window = value; validate(); }
    public void setMaxTrackedKeys(int value) { maxTrackedKeys = value; validate(); }

    private void validate() {
        if (sourceRequests < 1 || accountRequests < 1 || sessionRequests < 1
                || window == null || window.compareTo(Duration.ofSeconds(1)) < 0
                || window.compareTo(Duration.ofHours(1)) > 0
                || maxTrackedKeys < 3 || maxTrackedKeys > 100_000) {
            throw new IllegalArgumentException("刷新频率限制配置无效");
        }
    }
}
