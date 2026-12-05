package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.auth.cookie")
public record AuthCookieProperties(String refreshName, boolean secure) {

    public String effectiveRefreshName() {
        return refreshName == null || refreshName.isBlank() ? "__Host-zhishu_refresh" : refreshName;
    }
}
