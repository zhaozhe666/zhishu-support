package com.zhishu.support.auth.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseCookie;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.web.util.WebUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Readable double-submit cookie tokens with server-side rotation/revocation and bounded storage. */
public final class RotatingCookieCsrfTokenRepository implements CsrfTokenRepository {
    private static final String COOKIE_NAME = "XSRF-TOKEN";
    private static final String HEADER_NAME = "X-XSRF-TOKEN";
    private static final String PARAMETER_NAME = "_csrf";
    private static final int MAX_ACTIVE_TOKENS = 20_000;
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(12);

    private final Clock clock;
    private final boolean secure;
    private final LinkedHashMap<String, Long> activeTokens = new LinkedHashMap<>();

    public RotatingCookieCsrfTokenRepository(Clock clock, boolean secure) {
        this.clock = clock;
        this.secure = secure;
    }

    public String cookieHeader(CsrfToken token, HttpServletRequest request) {
        return ResponseCookie.from(COOKIE_NAME, token.getToken())
                .httpOnly(false)
                .secure(secure || request.isSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(TOKEN_LIFETIME)
                .build()
                .toString();
    }

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
        return new DefaultCsrfToken(HEADER_NAME, PARAMETER_NAME, UUID.randomUUID().toString());
    }

    @Override
    public synchronized CsrfToken loadToken(HttpServletRequest request) {
        purgeExpired();
        Cookie cookie = WebUtils.getCookie(request, COOKIE_NAME);
        if (cookie == null || cookie.getValue() == null || !activeTokens.containsKey(cookie.getValue())) {
            return null;
        }
        return new DefaultCsrfToken(HEADER_NAME, PARAMETER_NAME, cookie.getValue());
    }

    @Override
    public synchronized void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        purgeExpired();
        Cookie existing = WebUtils.getCookie(request, COOKIE_NAME);
        if (token == null) {
            if (existing != null) {
                activeTokens.remove(existing.getValue());
            }
            writeCookie("", Duration.ZERO, request, response);
            return;
        }

        String value = token.getToken();
        if (!activeTokens.containsKey(value) && activeTokens.size() >= MAX_ACTIVE_TOKENS) {
            String oldest = activeTokens.keySet().iterator().next();
            activeTokens.remove(oldest);
        }
        activeTokens.put(value, clock.millis() + TOKEN_LIFETIME.toMillis());
        writeCookie(value, Duration.ofMillis(TOKEN_LIFETIME.toMillis()), request, response);
    }

    private void purgeExpired() {
        long now = clock.millis();
        var iterator = activeTokens.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue() <= now) {
                iterator.remove();
            }
        }
    }

    private void writeCookie(String value, Duration maxAge, HttpServletRequest request,
                             HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(COOKIE_NAME, value)
                .httpOnly(false)
                .secure(secure || request.isSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge)
                .build();
        response.addHeader("Set-Cookie", cookie.toString());
    }
}
