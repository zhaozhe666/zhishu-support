package com.zhishu.support.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Only these immediate socket peers may supply the refresh request's client address. */
@ConfigurationProperties("app.auth.source")
public record AuthSourceProperties(List<String> trustedProxyCidrs) {
    public AuthSourceProperties {
        trustedProxyCidrs = trustedProxyCidrs == null ? List.of() : List.copyOf(trustedProxyCidrs);
        if (trustedProxyCidrs.size() > 32) {
            throw new IllegalArgumentException("最多配置 32 个认证可信代理 CIDR");
        }
    }
}
