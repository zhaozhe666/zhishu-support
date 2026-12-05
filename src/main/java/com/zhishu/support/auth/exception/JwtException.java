package com.zhishu.support.auth.exception;

public class JwtException extends RuntimeException {

    private final String errorCode;

    public JwtException(String message) {
        this("ACCESS_TOKEN_INVALID", message, null);
    }

    public JwtException(String message, Throwable cause) {
        this("ACCESS_TOKEN_INVALID", message, cause);
    }

    public JwtException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public JwtException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
