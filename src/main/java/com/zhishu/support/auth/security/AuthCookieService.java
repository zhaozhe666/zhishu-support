package com.zhishu.support.auth.security;

import com.zhishu.support.auth.config.AuthCookieProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Clock;
import java.time.Instant;

@Component
public class AuthCookieService {

    private final AuthCookieProperties properties;
    private final Clock clock;

    public AuthCookieService(AuthCookieProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public String refreshToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (properties.effectiveRefreshName().equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public String refreshCookieHeader(String value, Instant expiresAt) {
        return refreshCookieHeader(value, expiresAt, null);
    }

    public String refreshCookieHeader(String value, Instant expiresAt, Instant databaseReferencedNow) {
        Instant now = databaseReferencedNow == null ? clock.instant() : databaseReferencedNow;
        long remainingSeconds = Math.max(0, Duration.between(now, expiresAt).getSeconds());
        return cookie(value, Duration.ofSeconds(remainingSeconds)).build().toString();
    }

    public String clearRefreshCookieHeader() {
        return cookie("", Duration.ZERO).build().toString();
    }

    public boolean secure() {
        return properties.secure();
    }

    private ResponseCookie.ResponseCookieBuilder cookie(String value, Duration maxAge) {
        return ResponseCookie.from(properties.effectiveRefreshName(), value)
                .httpOnly(true)
                .secure(properties.secure())
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge);
    }
}
