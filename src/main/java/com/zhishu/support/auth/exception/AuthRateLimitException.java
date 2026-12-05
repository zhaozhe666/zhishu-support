package com.zhishu.support.auth.exception;

import org.springframework.http.HttpStatus;

public final class AuthRateLimitException extends AuthException {
    private final long retryAfterSeconds;

    public AuthRateLimitException(long retryAfterSeconds) {
        super(HttpStatus.TOO_MANY_REQUESTS, "AUTH_RATE_LIMITED", "刷新请求过于频繁，请稍后重试");
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
