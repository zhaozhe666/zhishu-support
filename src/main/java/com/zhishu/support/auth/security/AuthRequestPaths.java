package com.zhishu.support.auth.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/** MVC PathPattern matching relative to the servlet context, shared by all auth filters. */
public final class AuthRequestPaths {
    private AuthRequestPaths() { }

    public static final RequestMatcher COOKIE_MUTATION = new OrRequestMatcher(
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/login"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/refresh"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/logout"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/forget-local"));

    public static final RequestMatcher PUBLIC = new OrRequestMatcher(
            PathPatternRequestMatcher.pathPattern("/api/auth/login"),
            PathPatternRequestMatcher.pathPattern("/api/auth/csrf"),
            PathPatternRequestMatcher.pathPattern("/api/auth/refresh"),
            PathPatternRequestMatcher.pathPattern("/api/auth/logout"),
            PathPatternRequestMatcher.pathPattern("/api/auth/forget-local"),
            PathPatternRequestMatcher.pathPattern("/api/health"),
            PathPatternRequestMatcher.pathPattern("/v3/api-docs/**"),
            PathPatternRequestMatcher.pathPattern("/swagger-ui/**"),
            PathPatternRequestMatcher.pathPattern("/swagger-ui.html"));

    public static boolean isCookieMutation(HttpServletRequest request) {
        return COOKIE_MUTATION.matches(request);
    }
}
