package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.exception.AuthRateLimitCapacityException;
import com.zhishu.support.auth.exception.AuthRateLimitException;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthRefreshRateLimiterTests {

    @Test
    void sourceLimitReturnsRetryAfterAndRecoversAtWindowExpiry() {
        MutableTicker clock = new MutableTicker();
        AuthRefreshRateLimiter limiter = limiter(2, 10, 10, 3, clock);

        limiter.checkSource("203.0.113.7");
        limiter.checkSource("203.0.113.7");
        assertThatThrownBy(() -> limiter.checkSource("203.0.113.7"))
                .isInstanceOfSatisfying(AuthRateLimitException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(error.errorCode()).isEqualTo("AUTH_RATE_LIMITED");
                    assertThat(error.retryAfterSeconds()).isEqualTo(60L);
                });

        clock.advance(Duration.ofSeconds(60));
        limiter.checkSource("203.0.113.7");
    }

    @Test
    void accountAndSessionLimitsAreIndependentAndResetAfterTheWindow() {
        MutableTicker clock = new MutableTicker();
        AuthRefreshRateLimiter limiter = limiter(10, 2, 1, 10, clock);
        UUID firstSession = UUID.randomUUID();

        limiter.checkIdentity(41, firstSession);
        assertThatThrownBy(() -> limiter.checkIdentity(41, firstSession))
                .isInstanceOf(AuthRateLimitException.class); // session quota is lower

        limiter.checkIdentity(41, UUID.randomUUID()); // account quota permits a second session
        assertThatThrownBy(() -> limiter.checkIdentity(41, UUID.randomUUID()))
                .isInstanceOf(AuthRateLimitException.class); // account limit applies across sessions

        clock.advance(Duration.ofMinutes(1));
        limiter.checkIdentity(41, firstSession);
    }

    @Test
    void capacityNeverEvictsActiveQuotaKeysAndExpiredKeysMakeRoom() {
        MutableTicker clock = new MutableTicker();
        AuthRefreshRateLimiter limiter = limiter(1, 10, 10, 3, clock);

        limiter.checkSource("198.51.100.1");
        limiter.checkSource("198.51.100.2");
        limiter.checkSource("198.51.100.3");
        assertThatThrownBy(() -> limiter.checkSource("198.51.100.4"))
                .isInstanceOfSatisfying(AuthRateLimitCapacityException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(error.errorCode()).isEqualTo("AUTH_RATE_LIMIT_CAPACITY");
                });
        assertThatThrownBy(() -> limiter.checkSource("198.51.100.1"))
                .isInstanceOf(AuthRateLimitException.class); // active bucket was not evicted

        clock.advance(Duration.ofMinutes(1));
        limiter.checkSource("198.51.100.4");
    }

    private static AuthRefreshRateLimiter limiter(int source, int account, int session, int capacity,
                                                   MutableTicker clock) {
        return new AuthRefreshRateLimiter(new AuthRefreshRateLimitProperties(source, account, session,
                Duration.ofMinutes(1), capacity), clock);
    }

    private static final class MutableTicker implements LongSupplier {
        private final AtomicLong nanos = new AtomicLong();

        void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }

        @Override
        public long getAsLong() {
            return nanos.get();
        }
    }
}
