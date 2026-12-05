package com.zhishu.support.auth;

import com.zhishu.support.auth.controller.AuthController;
import com.zhishu.support.auth.security.AuthCookieService;
import com.zhishu.support.auth.security.AuthRequestSourceResolver;
import com.zhishu.support.auth.security.RotatingCookieCsrfTokenRepository;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.DeferredCsrfToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The opt-in browser credential reset must remain usable without database availability. */
class AuthLocalCredentialClearTests {
    @Test
    void clearingLocalCredentialsNeverCallsAuthenticationOrPersistenceAndCannotClaimRevocation() {
        var service = mock(AuthService.class);
        var cookies = mock(AuthCookieService.class);
        var limiter = mock(AuthRefreshRateLimiter.class);
        var sources = mock(AuthRequestSourceResolver.class);
        var loginCsrf = mock(CsrfAuthenticationStrategy.class);
        var logoutCsrf = mock(CsrfLogoutHandler.class);
        var repository = mock(RotatingCookieCsrfTokenRepository.class);
        var request = new MockHttpServletRequest("POST", "/api/auth/forget-local");
        var response = new MockHttpServletResponse();
        var token = new DefaultCsrfToken("X-XSRF-TOKEN", "_csrf", "new-local-clear-csrf");
        var deferred = mock(DeferredCsrfToken.class);
        when(repository.loadDeferredToken(request, response)).thenReturn(deferred);
        when(deferred.get()).thenReturn(token);
        when(repository.cookieHeader(token, request)).thenReturn("XSRF-TOKEN=new-local-clear-csrf; Path=/");
        when(cookies.clearRefreshCookieHeader()).thenReturn("__Host-zhishu_refresh=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Lax");

        var controller = new AuthController(service, cookies, limiter, sources, loginCsrf, logoutCsrf, repository);
        var result = controller.forgetLocal(request, response);

        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody()).isNotNull();
        assertThat(result.getBody().localCredentialsCleared()).isTrue();
        assertThat(result.getBody().serverRevocationConfirmed()).isFalse();
        assertThat(result.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(result.getHeaders().getFirst(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(result.getHeaders().get(HttpHeaders.SET_COOKIE)).hasSize(2);
        verify(logoutCsrf).logout(request, response, null);
        verify(cookies).clearRefreshCookieHeader();
        verifyNoInteractions(service, limiter, sources, loginCsrf);
    }
}
