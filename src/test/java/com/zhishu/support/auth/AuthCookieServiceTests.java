package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthCookieProperties;
import com.zhishu.support.auth.security.AuthCookieService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class AuthCookieServiceTests {

    @Test
    void authoritativeResponseReferenceIgnoresAheadAndBehindApplicationClock() {
        Instant databaseNow = Instant.parse("2026-12-04T12:00:00Z");
        AuthCookieProperties properties = new AuthCookieProperties("__Host-zhishu_refresh", true);
        for (long skewMillis : new long[] {-2000, -50, 50, 2000}) {
            AuthCookieService cookies = new AuthCookieService(properties,
                    Clock.fixed(databaseNow.plusMillis(skewMillis), ZoneOffset.UTC));
            assertThat(cookies.refreshCookieHeader("opaque-fixture", databaseNow.plusSeconds(600), databaseNow.plusMillis(1500)))
                    .contains("Max-Age=598");
        }
    }

    @Test
    void cookieMaxAgeUsesTheRemainingDatabaseLifetimeAtResponseTime() {
        Instant issuedAt = Instant.parse("2026-12-04T12:00:00Z");
        Instant databaseExpiry = issuedAt.plus(Duration.ofDays(7));
        AuthCookieProperties properties = new AuthCookieProperties("__Host-zhishu_refresh", true);
        AuthCookieService atIssue = new AuthCookieService(properties, Clock.fixed(issuedAt, ZoneOffset.UTC));
        AuthCookieService atResponse = new AuthCookieService(properties,
                Clock.fixed(issuedAt.plusSeconds(3).plusMillis(100), ZoneOffset.UTC));

        assertThat(atIssue.refreshCookieHeader("opaque-test-token", databaseExpiry)).contains("Max-Age=604800");
        assertThat(atResponse.refreshCookieHeader("opaque-test-token", databaseExpiry))
                .contains("Max-Age=604796", "HttpOnly", "Secure", "SameSite=Lax", "Path=/");
    }

    @Test
    void cookieAtOrAfterItsDatabaseDeadlineHasZeroMaxAge() {
        Instant deadline = Instant.parse("2026-12-04T12:00:00Z");
        AuthCookieProperties properties = new AuthCookieProperties("__Host-zhishu_refresh", true);
        assertThat(new AuthCookieService(properties, Clock.fixed(deadline, ZoneOffset.UTC))
                .refreshCookieHeader("expired-test-token", deadline)).contains("Max-Age=0");
        assertThat(new AuthCookieService(properties, Clock.fixed(deadline.plusSeconds(1), ZoneOffset.UTC))
                .refreshCookieHeader("expired-test-token", deadline)).contains("Max-Age=0");
    }
}
