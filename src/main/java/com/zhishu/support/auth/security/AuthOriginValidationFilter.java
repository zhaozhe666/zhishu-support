package com.zhishu.support.auth.security;

import com.zhishu.support.common.web.ProblemDetailWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Same-site Origin allowlist for login and Cookie-authenticated refresh/logout requests. */
@Component
public class AuthOriginValidationFilter extends OncePerRequestFilter {

    private final ProblemDetailWriter problemDetailWriter;
    private final Set<String> allowedOrigins;

    public AuthOriginValidationFilter(ProblemDetailWriter problemDetailWriter,
                                      @Value("${app.auth.allowed-origins:}") String allowedOrigins) {
        this.problemDetailWriter = problemDetailWriter;
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !AuthRequestPaths.isCookieMutation(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (origin == null || !allowedOrigins.contains(origin)) {
            problemDetailWriter.write(request, response, HttpStatus.FORBIDDEN,
                    "CSRF_INVALID", "请求来源未获允许");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
