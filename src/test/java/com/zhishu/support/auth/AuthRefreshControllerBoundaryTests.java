package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthCookieProperties;
import com.zhishu.support.auth.config.AuthSourceProperties;
import com.zhishu.support.auth.controller.AuthController;
import com.zhishu.support.auth.dto.LoginResponse;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.security.AuthCookieService;
import com.zhishu.support.auth.security.AuthRequestSourceResolver;
import com.zhishu.support.auth.security.RotatingCookieCsrfTokenRepository;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.AuthService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The security filter has already validated CSRF before dispatching to this controller. */
class AuthRefreshControllerBoundaryTests {
    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String REMOTE_ADDRESS = "192.0.2.31";
    private static final String OLD_REFRESH = "controller-old-refresh-fixture";
    private static final String NEXT_REFRESH = "controller-next-refresh-fixture";

    @Test
    void successfulRefreshDoesNotReadCsrfRegistryAgainWhenItsEntryHasDisappeared() {
        AuthService service = mock(AuthService.class);
        RotatingCookieCsrfTokenRepository repository = mock(RotatingCookieCsrfTokenRepository.class);
        AuthRefreshRateLimiter rateLimiter = mock(AuthRefreshRateLimiter.class);
        AuthController controller = controller(service, repository, rateLimiter);
        MockHttpServletRequest request = refreshRequest();
        AuthService.LoginResult result = successfulRotation();
        when(service.refresh(OLD_REFRESH, REMOTE_ADDRESS)).thenReturn(result);

        // The repository has no entry, as can happen after validation due to expiry or eviction.
        ResponseEntity<LoginResponse> response = controller.refresh(request);

        assertSuccessfulRefresh(response, result.response());
        verify(rateLimiter).checkSource(REMOTE_ADDRESS);
        verifyNoInteractions(repository);
    }

    @Test
    void concurrentCsrfRevocationDuringRotationDoesNotLoseTheCommittedRefreshCredential() {
        AuthService service = mock(AuthService.class);
        RotatingCookieCsrfTokenRepository repository = spy(new RotatingCookieCsrfTokenRepository(CLOCK, true));
        AuthRefreshRateLimiter rateLimiter = mock(AuthRefreshRateLimiter.class);
        AuthController controller = controller(service, repository, rateLimiter);
        MockHttpServletRequest request = refreshRequest();
        CsrfToken validated = repository.generateToken(request);
        repository.saveToken(validated, request, new MockHttpServletResponse());
        request.setCookies(new Cookie("__Host-zhishu_refresh", OLD_REFRESH),
                new Cookie("XSRF-TOKEN", validated.getToken()));
        assertThat(repository.loadToken(request)).isNotNull();
        request.setAttribute(CsrfToken.class.getName(), validated);
        when(service.refresh(OLD_REFRESH, REMOTE_ADDRESS)).thenAnswer(invocation -> {
            // A concurrent successful logout invalidates the already-validated CSRF value.
            repository.saveToken(null, request, new MockHttpServletResponse());
            return successfulRotation();
        });

        ResponseEntity<LoginResponse> response = controller.refresh(request);

        assertSuccessfulRefresh(response, successfulRotation().response());
        assertThat(repository.loadToken(request)).isNull();
        verify(repository, never()).cookieHeader(any(), any());
    }

    @Test
    void failedRefreshPropagatesItsStableErrorWithoutReadingOrReissuingCsrf() {
        AuthService service = mock(AuthService.class);
        RotatingCookieCsrfTokenRepository repository = mock(RotatingCookieCsrfTokenRepository.class);
        AuthController controller = controller(service, repository, mock(AuthRefreshRateLimiter.class));
        AuthException failure = new AuthException(HttpStatus.UNAUTHORIZED, "REFRESH_INVALID", "刷新凭证无效或已失效");
        when(service.refresh(OLD_REFRESH, REMOTE_ADDRESS)).thenThrow(failure);

        assertThatThrownBy(() -> controller.refresh(refreshRequest())).isSameAs(failure);

        verifyNoInteractions(repository);
    }

    private static AuthController controller(AuthService service, RotatingCookieCsrfTokenRepository repository,
                                              AuthRefreshRateLimiter rateLimiter) {
        return new AuthController(service,
                new AuthCookieService(new AuthCookieProperties("__Host-zhishu_refresh", true), CLOCK),
                rateLimiter, new AuthRequestSourceResolver(new AuthSourceProperties(java.util.List.of())),
                mock(CsrfAuthenticationStrategy.class), mock(CsrfLogoutHandler.class), repository);
    }

    private static MockHttpServletRequest refreshRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/refresh");
        request.setRemoteAddr(REMOTE_ADDRESS);
        request.setCookies(new Cookie("__Host-zhishu_refresh", OLD_REFRESH));
        return request;
    }

    private static AuthService.LoginResult successfulRotation() {
        return new AuthService.LoginResult(new LoginResponse("Bearer", "new-access-token-fixture", 28800),
                NEXT_REFRESH, NOW.plus(Duration.ofDays(7)));
    }

    private static void assertSuccessfulRefresh(ResponseEntity<LoginResponse> response, LoginResponse expectedBody) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(expectedBody);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).singleElement().satisfies(cookie ->
                assertThat(cookie).startsWith("__Host-zhishu_refresh=" + NEXT_REFRESH + ";")
                        .contains("Max-Age=604800", "HttpOnly", "Secure", "SameSite=Lax")
                        .doesNotContain("XSRF-TOKEN"));
    }
}
