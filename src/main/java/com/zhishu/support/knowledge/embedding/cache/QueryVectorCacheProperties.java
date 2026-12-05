package com.zhishu.support.knowledge.embedding.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Optional, disposable customer-query cache. Disabled configuration needs no Redis or secrets. */
@ConfigurationProperties("app.knowledge.query-cache")
public record QueryVectorCacheProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String environment,
        @DefaultValue("") String provider,
        @DefaultValue("127.0.0.1") String redisHost,
        @DefaultValue("6379") int redisPort,
        @DefaultValue("") String redisUsername,
        @DefaultValue("") String redisPassword,
        @DefaultValue("") String hmacSecret,
        @DefaultValue("1") String spaceVersion,
        @DefaultValue("strip-followup-topic-newline-v1") String inputVersion,
        @DefaultValue("24h") Duration ttl,
        @DefaultValue("100ms") Duration readTimeout,
        @DefaultValue("50ms") Duration commandTimeout,
        @DefaultValue("100ms") Duration writeTimeout
) {
    public QueryVectorCacheProperties {
        if (enabled && (!label(environment) || !label(provider) || !label(spaceVersion) || !label(inputVersion)
                || !numericIpv4(redisHost) || redisPort < 1 || redisPort > 65535
                || redisUsername == null || redisUsername.length() > 256
                || redisPassword == null || redisPassword.isEmpty() || redisPassword.length() > 4096
                || hmacSecret == null || hmacSecret.getBytes(StandardCharsets.UTF_8).length < 32
                || hmacSecret.getBytes(StandardCharsets.UTF_8).length > 4096
                || !bounded(ttl, Duration.ofHours(24)) || !bounded(readTimeout, Duration.ofSeconds(1))
                || !bounded(commandTimeout, Duration.ofSeconds(1)) || !bounded(writeTimeout, Duration.ofSeconds(1)))) {
            // Do not retain a cause or interpolate configuration: these fields contain secrets.
            throw new IllegalArgumentException("查询向量缓存配置无效");
        }
    }

    private static boolean label(String text) {
        return text != null && text.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    }

    private static boolean bounded(Duration value, Duration max) {
        return value != null && value.compareTo(Duration.ofMillis(1)) >= 0 && value.compareTo(max) <= 0;
    }

    static boolean numericIpv4(String host) {
        if (host == null || !host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
        for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    @Override
    public String toString() {
        return "QueryVectorCacheProperties[enabled=" + enabled + "]";
    }
}
