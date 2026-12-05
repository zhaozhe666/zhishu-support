package com.zhishu.support.auth.service;

import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.exception.AuthRateLimitCapacityException;
import com.zhishu.support.auth.exception.AuthRateLimitException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Single-instance fixed-window limits with a hard key bound and no eviction of live windows. */
@Component
public class AuthRefreshRateLimiter {
    private final AuthRefreshRateLimitProperties properties;
    private final LongSupplier ticker;
    private final LinkedHashMap<Key, Window> windows = new LinkedHashMap<>();

    @Autowired
    public AuthRefreshRateLimiter(AuthRefreshRateLimitProperties properties) {
        this(properties, System::nanoTime);
    }

    public AuthRefreshRateLimiter(AuthRefreshRateLimitProperties properties, LongSupplier ticker) {
        this.properties = properties;
        this.ticker = ticker;
    }

    public synchronized void checkSource(String remoteAddress) {
        String source = normalizeSource(remoteAddress);
        check(List.of(new Quota(new Key(Dimension.SOURCE, source), properties.sourceRequests())));
    }

    public synchronized void checkIdentity(long accountId, UUID sessionId) {
        check(List.of(
                new Quota(new Key(Dimension.ACCOUNT, Long.toString(accountId)), properties.accountRequests()),
                new Quota(new Key(Dimension.SESSION, sessionId.toString()), properties.sessionRequests())
        ));
    }

    private void check(List<Quota> quotas) {
        long now = ticker.getAsLong();
        long windowNanos = properties.window().toNanos();
        purgeExpired(now);

        int newKeys = 0;
        for (Quota quota : quotas) {
            Window window = windows.get(quota.key());
            if (window == null) {
                newKeys++;
            } else if (now - window.startedAt < windowNanos && window.used >= quota.limit()) {
                long remainingNanos = windowNanos - (now - window.startedAt);
                throw new AuthRateLimitException(Math.ceilDiv(remainingNanos, TimeUnit.SECONDS.toNanos(1)));
            }
        }
        if (windows.size() + newKeys > properties.maxTrackedKeys()) {
            throw new AuthRateLimitCapacityException();
        }

        for (Quota quota : quotas) {
            Window window = windows.get(quota.key());
            if (window == null || now - window.startedAt >= windowNanos) {
                windows.put(quota.key(), new Window(now));
            } else {
                window.used++;
            }
        }
    }

    private void purgeExpired(long now) {
        long windowNanos = properties.window().toNanos();
        var iterator = windows.entrySet().iterator();
        while (iterator.hasNext()) {
            if (now - iterator.next().getValue().startedAt >= windowNanos) {
                iterator.remove();
            }
        }
    }

    private static String normalizeSource(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return "unknown";
        }
        return remoteAddress.trim();
    }

    private enum Dimension { SOURCE, ACCOUNT, SESSION }
    private record Key(Dimension dimension, String value) { }
    private record Quota(Key key, int limit) { }

    private static final class Window {
        final long startedAt;
        int used = 1;

        Window(long startedAt) {
            this.startedAt = startedAt;
        }
    }
}
