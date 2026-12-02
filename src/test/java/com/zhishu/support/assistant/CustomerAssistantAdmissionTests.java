package com.zhishu.support.assistant;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class CustomerAssistantAdmissionTests {
    private final AtomicLong clock = new AtomicLong();

    @Test
    void windowReopensAtExpiry() {
        var gate = gate(1, 4);
        gate.acquire(1).close();
        gate.acquire(2).close();
        clock.set(Duration.ofMillis(59_100).toNanos());
        assertThatExceptionOfType(ResponseStatusException.class).isThrownBy(() -> gate.acquire(1)).satisfies(error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(429);
            assertThat(error.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        });
        clock.set(Duration.ofMinutes(1).toNanos());
        gate.acquire(1).close();
        gate.acquire(2).close();
        System.out.println("WEEK7_GUARD_WINDOW clock 59.1s=429 Retry-After 1; clock 60s=admitted");
    }

    @Test
    void boundedTableDoesNotEvictActiveWindowsAndLaterReclaimsSpace() {
        var gate = gate(2, 1);
        gate.acquire(1).close();
        rejected(gate, 2, 503);
        gate.acquire(1).close();
        rejected(gate, 1, 429);
        clock.set(Duration.ofMinutes(1).toNanos());
        gate.acquire(2).close();
        rejected(gate, 1, 503);
        System.out.println("WEEK7_GUARD_MEMORY capacity 1; active window retained; expired window reclaimed");
    }

    private CustomerAssistantAdmission gate(int quota, int accounts) {
        var config = new CustomerAssistantProperties(3, 0.7, null, 1000, quota, Duration.ofMinutes(1),
                accounts, 1, Duration.ofSeconds(20));
        return new CustomerAssistantAdmission(config, clock::get);
    }

    private static void rejected(CustomerAssistantAdmission gate, long accountId, int status) {
        assertThatExceptionOfType(ResponseStatusException.class).isThrownBy(() -> gate.acquire(accountId))
                .satisfies(error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
