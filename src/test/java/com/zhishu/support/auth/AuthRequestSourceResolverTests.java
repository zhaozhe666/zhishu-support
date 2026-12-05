package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.config.AuthSourceProperties;
import com.zhishu.support.auth.controller.AuthController;
import com.zhishu.support.auth.dto.LoginResponse;
import com.zhishu.support.auth.exception.AuthRateLimitException;
import com.zhishu.support.auth.security.AuthCookieService;
import com.zhishu.support.auth.security.AuthRequestSourceResolver;
import com.zhishu.support.auth.security.RotatingCookieCsrfTokenRepository;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.AuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthRequestSourceResolverTests {
    @Test
    void noConfiguredProxyTrustsOnlyTheSocketPeer() {
        MockHttpServletRequest request = request("192.0.2.1", "203.0.113.1");
        request.addHeader("Forwarded", "for=198.51.100.9");
        assertThat(resolver().resolve(request)).isEqualTo("192.0.2.1");
    }

    @Test
    void forwardingHeadersFromUntrustedPeerCannotChangeItsQuotaKey() {
        assertThat(resolver("192.0.2.0/24").resolve(request("198.51.100.10", "203.0.113.1")))
                .isEqualTo("198.51.100.10");
    }

    @Test
    void trustedImmediatePeerUsesTheObservedClientAddress() {
        assertThat(resolver("192.0.2.1/32").resolve(request("192.0.2.1", "203.0.113.7")))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void onlyConsecutiveTrustedHopsAreRemovedFromRightToLeft() {
        assertThat(resolver("192.0.2.0/24").resolve(
                request("192.0.2.1", "198.51.100.99, 203.0.113.7, 192.0.2.2")))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void multipleHeaderLinesPreserveTheirHopOrder() {
        MockHttpServletRequest request = request("192.0.2.1", "198.51.100.99");
        request.addHeader("X-Forwarded-For", "203.0.113.7, 192.0.2.2");
        assertThat(resolver("192.0.2.0/24").resolve(request)).isEqualTo("203.0.113.7");
    }

    @Test
    void ipv6AddressesAndCidrPrefixesAreNormalized() {
        assertThat(resolver("2001:db8:1::/48").resolve(request("2001:db8:1::9", "2001:db8:2::7")))
                .isEqualTo("2001:db8:2:0:0:0:0:7");
        assertThat(resolver("2001:db8:1::/64").resolve(request("2001:db8:2::9", "203.0.113.7")))
                .isEqualTo("2001:db8:2:0:0:0:0:9");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "localhost", "2130706433", "127.1", "1.2.3.999", "01.2.3.4",
            "203.0.113.7:443", "[2001:db8::1]", "fe80::1%eth0", "unknown", "1.2.3.4,", ",1.2.3.4"})
    void missingOrMalformedHeadersUseTrustedPeerWithoutDnsLookup(String header) {
        assertThat(resolver("192.0.2.1").resolve(request("192.0.2.1", header))).isEqualTo("192.0.2.1");
    }

    @Test
    void excessiveHeaderBytesOrHopCountFallsBackWithoutExpandingQuotaKeys() {
        assertThat(resolver("192.0.2.1").resolve(request("192.0.2.1", "1".repeat(2049))))
                .isEqualTo("192.0.2.1");
        assertThat(resolver("192.0.2.1").resolve(request("192.0.2.1", "203.0.113.7,".repeat(16) + "203.0.113.7")))
                .isEqualTo("192.0.2.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "1.2.3.4/33", "2001:db8::1/129", "1.2.3.4/-1",
            "1.2.3.4/", "1.2.3.4/24/8", "1.2.3.4:8080", "", "fe80::1%eth0"})
    void invalidProxyConfigurationFailsAtConstruction(String cidr) {
        assertThatThrownBy(() -> resolver(cidr)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyEnvironmentDefaultBindsToNoTrustedProxies() {
        Binder binder = new Binder(new MapConfigurationPropertySource(
                Map.of("app.auth.source.trusted-proxy-cidrs", "")));
        AuthSourceProperties properties = binder.bind("app.auth.source", Bindable.of(AuthSourceProperties.class)).get();
        assertThat(new AuthRequestSourceResolver(properties).resolve(request("192.0.2.1", "203.0.113.7")))
                .isEqualTo("192.0.2.1");
    }

    @Test
    void excessiveTrustedProxyConfigurationIsRejected() {
        assertThatThrownBy(() -> new AuthSourceProperties(java.util.Collections.nCopies(33, "192.0.2.1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void controllerUsesSeparateSourceQuotasForClientsBehindTheSameTrustedProxyAndRecovers() {
        AuthService service = mock(AuthService.class);
        when(service.refresh(any(), any())).thenReturn(new AuthService.LoginResult(
                new LoginResponse("Bearer", "access", 28800), "refresh", Instant.now().plusSeconds(100)));
        long[] nanos = {0};
        AuthRefreshRateLimiter limiter = new AuthRefreshRateLimiter(
                new AuthRefreshRateLimitProperties(2, 100, 100, Duration.ofMinutes(1), 10), () -> nanos[0]);
        AuthCookieService cookieService = mock(AuthCookieService.class);
        when(cookieService.refreshCookieHeader(any(), any(), org.mockito.ArgumentMatchers.nullable(Instant.class)))
                .thenReturn("refresh=fixture");
        AuthController controller = new AuthController(service, cookieService, limiter, resolver("192.0.2.1"),
                mock(CsrfAuthenticationStrategy.class), mock(CsrfLogoutHandler.class),
                mock(RotatingCookieCsrfTokenRepository.class));
        MockHttpServletRequest first = request("192.0.2.1", "203.0.113.1");
        MockHttpServletRequest second = request("192.0.2.1", "203.0.113.2");

        controller.refresh(first);
        controller.refresh(first);
        assertThatThrownBy(() -> controller.refresh(first)).isInstanceOf(AuthRateLimitException.class);
        controller.refresh(second);
        controller.refresh(second);
        assertThatThrownBy(() -> controller.refresh(second)).isInstanceOf(AuthRateLimitException.class);
        nanos[0] += Duration.ofMinutes(1).toNanos();
        controller.refresh(first);
        controller.refresh(second);

        verify(service, times(3)).refresh(null, "203.0.113.1");
        verify(service, times(3)).refresh(null, "203.0.113.2");
    }

    private static AuthRequestSourceResolver resolver(String... cidrs) {
        return new AuthRequestSourceResolver(new AuthSourceProperties(List.of(cidrs)));
    }

    private static MockHttpServletRequest request(String peer, String header) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/refresh");
        request.setRemoteAddr(peer);
        if (header != null) request.addHeader("X-Forwarded-For", header);
        return request;
    }
}
