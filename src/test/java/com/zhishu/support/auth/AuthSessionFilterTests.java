package com.zhishu.support.auth;

import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.auth.security.JwtAuthenticationFilter;
import com.zhishu.support.auth.service.AuthSessionAuthenticationService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.web.ProblemDetailWriter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthSessionFilterTests {
    private final JwtService jwt = mock(JwtService.class);
    private final AuthSessionAuthenticationService sessions = mock(AuthSessionAuthenticationService.class);
    private final FilterChain chain = mock(FilterChain.class);
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(
            jwt, sessions, new ProblemDetailWriter(new ObjectMapper()));
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/users/me");
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final JwtService.ParsedToken parsed = new JwtService.ParsedToken(42L, "jwt-name",
            List.of("ADMIN"), UUID.randomUUID(), "access", Instant.now().plusSeconds(3600));

    @BeforeEach
    void prepareRequest() {
        SecurityContextHolder.clearContext();
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer filter-test-token");
        when(jwt.parseToken("filter-test-token")).thenReturn(parsed);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void databaseFailureRejectsRequestAndClearsAuthentication() throws Exception {
        givenExistingAuthentication();
        when(sessions.authenticate(parsed)).thenThrow(new DataAccessResourceFailureException("database offline"));

        filter.doFilter(request, response, chain);

        assertRejected(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_TEMPORARY_FAILURE");
        assertThat(response.getContentAsString()).doesNotContain("database offline");
    }

    @Test
    void transactionCreationFailureRejectsRequestAndClearsAuthentication() throws Exception {
        givenExistingAuthentication();
        when(sessions.authenticate(parsed)).thenThrow(new CannotCreateTransactionException("cannot connect"));

        filter.doFilter(request, response, chain);

        assertRejected(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_TEMPORARY_FAILURE");
        assertThat(response.getContentAsString()).doesNotContain("cannot connect");
    }

    @Test
    void revokedSessionReturnsStableUnauthorizedResponse() throws Exception {
        givenExistingAuthentication();
        when(sessions.authenticate(parsed)).thenThrow(new AuthException(
                HttpStatus.UNAUTHORIZED, "SESSION_REVOKED", "登录会话已撤销"));

        filter.doFilter(request, response, chain);

        assertRejected(HttpStatus.UNAUTHORIZED, "SESSION_REVOKED");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    }

    @Test
    void successfulSessionAuthenticationUsesCurrentDatabaseIdentityAndRoles() throws Exception {
        LoginUser currentUser = new LoginUser(42L, "current-name", List.of("AGENT"));
        when(sessions.authenticate(parsed)).thenReturn(currentUser);

        filter.doFilter(request, response, chain);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getPrincipal()).isEqualTo(currentUser);
        assertThat(authentication.getAuthorities()).extracting("authority").containsExactly("ROLE_AGENT");
        verify(sessions).authenticate(parsed);
        verify(chain).doFilter(request, response);
    }

    @Test
    void healthRequestDoesNotAuthenticateOrUpdateSessionActivity() throws Exception {
        request.setRequestURI("/api/health");

        filter.doFilter(request, response, chain);

        verifyNoInteractions(jwt, sessions);
        verify(chain).doFilter(request, response);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void requestWithoutBearerProceedsToAuthorizationWithoutSessionAccess() throws Exception {
        request.removeHeader(HttpHeaders.AUTHORIZATION);

        filter.doFilter(request, response, chain);

        verifyNoInteractions(jwt, sessions);
        verify(chain).doFilter(request, response);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void legacyTokenWithoutSessionCannotEstablishBusinessAuthentication() throws Exception {
        JwtService.ParsedToken legacy = new JwtService.ParsedToken(42L, "legacy", List.of("ADMIN"),
                null, null, Instant.now().plusSeconds(3600));
        when(jwt.parseToken("filter-test-token")).thenReturn(legacy);
        when(sessions.authenticate(legacy)).thenThrow(new AuthException(
                HttpStatus.UNAUTHORIZED, "ACCESS_TOKEN_INVALID", "访问令牌缺少登录会话或用途"));

        filter.doFilter(request, response, chain);

        assertRejected(HttpStatus.UNAUTHORIZED, "ACCESS_TOKEN_INVALID");
        verify(sessions).authenticate(legacy);
    }

    @Test
    void invalidJwtIsRejectedBeforeAnySessionAccess() throws Exception {
        when(jwt.parseToken("filter-test-token")).thenThrow(
                new JwtException("ACCESS_TOKEN_INVALID", "invalid signature"));

        filter.doFilter(request, response, chain);

        assertRejected(HttpStatus.UNAUTHORIZED, "ACCESS_TOKEN_INVALID");
        verifyNoInteractions(sessions);
    }

    private void givenExistingAuthentication() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("previous", null, List.of()));
    }

    private void assertRejected(HttpStatus status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status.value());
        assertThat(response.getContentAsString()).contains(code);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(chain);
    }
}
