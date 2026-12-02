package com.zhishu.support.assistant;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 单进程接入保护；只保存认证账号 ID 和当前窗口计数，不保存问题。 */
@Component
class CustomerAssistantAdmission {
    private final CustomerAssistantProperties config;
    private final LongSupplier clock;
    private final long windowNanos;
    private final Semaphore inFlight;
    // 窗口长度固定，插入顺序即过期顺序。不驱逐尚未过期的额度记录。
    private final LinkedHashMap<Long, Window> windows = new LinkedHashMap<>();

    @Autowired
    CustomerAssistantAdmission(CustomerAssistantProperties config) {
        this(config, System::nanoTime);
    }

    CustomerAssistantAdmission(CustomerAssistantProperties config, LongSupplier clock) {
        this.config = config;
        this.clock = clock;
        this.windowNanos = config.quotaWindow().toNanos();
        this.inFlight = new Semaphore(config.maxConcurrent());
    }

    synchronized Permit acquire(long accountId) {
        long now = clock.getAsLong();
        while (!windows.isEmpty() && now - windows.firstEntry().getValue().expiresAt >= 0) {
            windows.pollFirstEntry();
        }
        var window = windows.get(accountId);
        if (window != null && window.used >= config.quotaRequests()) {
            long seconds = Math.ceilDiv(window.expiresAt - now, TimeUnit.SECONDS.toNanos(1));
            throw new QuotaExceeded(seconds);
        }
        if (window == null && windows.size() >= config.maxTrackedAccounts()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "客户问答额度容量已满，请稍后重试");
        }
        if (!inFlight.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "客户问答服务繁忙，请稍后重试");
        }
        if (window == null) {
            window = new Window(now + windowNanos);
            windows.put(accountId, window);
        }
        window.used++;
        return inFlight::release;
    }

    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private static final class Window {
        final long expiresAt;
        int used;

        Window(long expiresAt) {
            this.expiresAt = expiresAt;
        }
    }

    private static final class QuotaExceeded extends ResponseStatusException {
        private final HttpHeaders headers = new HttpHeaders();

        QuotaExceeded(long retryAfterSeconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "客户问答调用额度已用完，请稍后重试");
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }
}
