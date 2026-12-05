package com.zhishu.support.auth.dto;

public record CsrfTokenResponse(String headerName, String parameterName, String token) {
}
