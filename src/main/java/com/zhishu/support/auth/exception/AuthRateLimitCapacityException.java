package com.zhishu.support.auth.exception;

import org.springframework.http.HttpStatus;

public final class AuthRateLimitCapacityException extends AuthException {
    public AuthRateLimitCapacityException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_RATE_LIMIT_CAPACITY",
                "认证请求保护容量已满，请稍后重试");
    }
}
