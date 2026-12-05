package com.zhishu.support.auth.controller;

import com.zhishu.support.auth.dto.CsrfTokenResponse;
import com.zhishu.support.auth.dto.LoginRequest;
import com.zhishu.support.auth.dto.LoginResponse;
import com.zhishu.support.auth.dto.LocalCredentialsClearedResponse;
import com.zhishu.support.auth.security.AuthCookieService;
import com.zhishu.support.auth.security.AuthRequestSourceResolver;
import com.zhishu.support.auth.security.RotatingCookieCsrfTokenRepository;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
@Tag(name = "认证", description = "登录、刷新访问令牌并退出当前会话")
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final AuthCookieService cookies;
    private final AuthRefreshRateLimiter refreshRateLimiter;
    private final AuthRequestSourceResolver requestSourceResolver;
    private final CsrfAuthenticationStrategy csrfAuthenticationStrategy;
    private final CsrfLogoutHandler csrfLogoutHandler;
    private final RotatingCookieCsrfTokenRepository csrfTokenRepository;

    public AuthController(AuthService authService, AuthCookieService cookies,
                          AuthRefreshRateLimiter refreshRateLimiter,
                          AuthRequestSourceResolver requestSourceResolver,
                          CsrfAuthenticationStrategy csrfAuthenticationStrategy,
                          CsrfLogoutHandler csrfLogoutHandler,
                          RotatingCookieCsrfTokenRepository csrfTokenRepository) {
        this.authService = authService;
        this.cookies = cookies;
        this.refreshRateLimiter = refreshRateLimiter;
        this.requestSourceResolver = requestSourceResolver;
        this.csrfAuthenticationStrategy = csrfAuthenticationStrategy;
        this.csrfLogoutHandler = csrfLogoutHandler;
        this.csrfTokenRepository = csrfTokenRepository;
    }

    @Operation(summary = "获取 CSRF 初始化令牌")
    @GetMapping("/csrf")
    public ResponseEntity<CsrfTokenResponse> csrf(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (token == null) {
            token = (CsrfToken) request.getAttribute("_csrf");
        }
        if (token == null) {
            throw new IllegalStateException("Spring Security 未提供 CSRF token");
        }
        return noStore().body(new CsrfTokenResponse(token.getHeaderName(), token.getParameterName(), token.getToken()));
    }

    @Operation(summary = "登录", description = "用户名密码登录，返回 Bearer JWT，并通过 HttpOnly Cookie 设置刷新凭证")
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest request,
                                               HttpServletRequest servletRequest,
                                               HttpServletResponse servletResponse) {
        AuthService.LoginResult result = authService.login(request.username(), request.password(),
                cookies.refreshToken(servletRequest));
        csrfAuthenticationStrategy.onAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(request.username(), null, java.util.List.of()),
                servletRequest, servletResponse);
        CsrfToken csrfToken = refreshCsrfToken(servletRequest, servletResponse);
        return withRefreshCookie(result, csrfToken, servletRequest);
    }

    @Operation(summary = "刷新访问令牌", description = "只从 HttpOnly Cookie 读取刷新凭证，JSON 中不返回刷新令牌")
    @PostMapping("/refresh")
    public ResponseEntity<LoginResponse> refresh(HttpServletRequest request) {
        String source = requestSourceResolver.resolve(request);
        refreshRateLimiter.checkSource(source);
        // CsrfFilter already validated this request. Do not re-read or reissue its token after rotation.
        return withRefreshCookie(authService.refresh(cookies.refreshToken(request), source));
    }

    @Operation(summary = "退出当前登录会话", description = "撤销 Cookie 所属会话并清 Cookie；X-Auth-Session-Revoked 区分已确认撤销与匿名空操作")
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        boolean revoked = authService.logout(cookies.refreshToken(request), request.getHeader(HttpHeaders.AUTHORIZATION));
        csrfLogoutHandler.logout(request, response, null);
        CsrfToken csrfToken = refreshCsrfToken(request, response);
        return ResponseEntity.noContent()
                .header("X-Auth-Session-Revoked", Boolean.toString(revoked))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header(HttpHeaders.SET_COOKIE, cookies.clearRefreshCookieHeader())
                .header(HttpHeaders.SET_COOKIE, csrfTokenRepository.cookieHeader(csrfToken, request))
                .build();
    }

    @Operation(summary = "清除本机登录凭证", description = "仅清除浏览器刷新 Cookie，不确认或代替服务端会话撤销；须由用户明确选择")
    @PostMapping("/forget-local")
    public ResponseEntity<LocalCredentialsClearedResponse> forgetLocal(HttpServletRequest request,
                                                                       HttpServletResponse response) {
        // Deliberately independent of the database: a restored database may no longer know
        // this browser's cookie. Origin/CSRF protection still applies to this mutation.
        csrfLogoutHandler.logout(request, response, null);
        CsrfToken csrfToken = refreshCsrfToken(request, response);
        return noStore()
                .header(HttpHeaders.SET_COOKIE, cookies.clearRefreshCookieHeader())
                .header(HttpHeaders.SET_COOKIE, csrfTokenRepository.cookieHeader(csrfToken, request))
                .body(new LocalCredentialsClearedResponse(true, false));
    }

    private CsrfToken refreshCsrfToken(HttpServletRequest request, HttpServletResponse response) {
        CsrfToken token = csrfTokenRepository.loadDeferredToken(request, response).get();
        request.setAttribute(CsrfToken.class.getName(), token);
        request.setAttribute("_csrf", token);
        return token;
    }

    private ResponseEntity<LoginResponse> withRefreshCookie(AuthService.LoginResult result, CsrfToken csrfToken,
                                                             HttpServletRequest request) {
        return noStore()
                .header(HttpHeaders.SET_COOKIE,
                        cookies.refreshCookieHeader(result.refreshCookieValue(), result.refreshCookieExpiresAt(), result.refreshCookieNow()),
                        csrfTokenRepository.cookieHeader(csrfToken, request))
                .body(result.response());
    }

    private ResponseEntity<LoginResponse> withRefreshCookie(AuthService.LoginResult result) {
        return noStore()
                .header(HttpHeaders.SET_COOKIE,
                        cookies.refreshCookieHeader(result.refreshCookieValue(), result.refreshCookieExpiresAt(), result.refreshCookieNow()))
                .body(result.response());
    }

    private static ResponseEntity.BodyBuilder noStore() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.PRAGMA, "no-cache");
    }
}
