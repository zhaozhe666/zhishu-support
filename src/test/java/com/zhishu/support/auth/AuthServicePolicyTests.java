package com.zhishu.support.auth;

import com.zhishu.support.audit.AuditService;
import com.zhishu.support.auth.config.AuthRefreshTokenProperties;
import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.exception.AuthRateLimitException;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.ConfiguredRefreshTokenExpiryPolicy;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.auth.service.RefreshTokenExpiryPolicy;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthServicePolicyTests {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "0d", "-1d", "not-a-duration", "PT9223372036854775807S"})
    void invalidIdleLifetimeNeverCreatesALoginSession(String lifetime) {
        Fixture fixture = new Fixture();
        fixture.sessionProperties.setIdleLifetime(lifetime);

        assertPolicyUnavailable(() -> fixture.service.login("policy-user", "test-password", null));

        verifyNoInteractions(fixture.persistence);
    }

    @Test
    void identityQuotaExhaustionCannotSuppressKnownUsedTokenReplayRevocation() {
        Fixture fixture = new Fixture();
        for (int attempt = 0; attempt < 10; attempt++) {
            fixture.rateLimiter.checkIdentity(42L, fixture.session.getId());
        }
        assertThatThrownBy(() -> fixture.rateLimiter.checkIdentity(42L, fixture.session.getId()))
                .isInstanceOf(AuthRateLimitException.class);
        fixture.current.setState(AuthRefreshToken.USED);
        when(fixture.persistence.revokeAfterReuse(42L, fixture.session.getId(), fixture.current.getTokenHash()))
                .thenReturn(true);

        assertThatThrownBy(() -> fixture.service.refresh(Fixture.REFRESH_VALUE, "192.0.2.10"))
                .isInstanceOfSatisfying(AuthException.class, exception -> {
                    assertThat(exception.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(exception.errorCode()).isEqualTo("REFRESH_INVALID");
                });

        verify(fixture.persistence).revokeAfterReuse(42L, fixture.session.getId(), fixture.current.getTokenHash());
        verify(fixture.persistence, never()).rotateRefreshToken(anyLong(), any(UUID.class), anyString(),
                any(OffsetDateTime.class), any(AuthRefreshToken.class));
    }

    @Test
    void roleLookupFailureLeavesTheCookieUnconsumedAndRecoveryReadsRolesBeforeRotation() {
        Fixture fixture = new Fixture();
        when(fixture.userRoles.selectRolesByUserId(42L))
                .thenThrow(new DataAccessResourceFailureException("role lookup unavailable"));

        assertThatThrownBy(() -> fixture.service.refresh(Fixture.REFRESH_VALUE, "192.0.2.10"))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(fixture.persistence);
        assertThat(fixture.current.getState()).isEqualTo(AuthRefreshToken.ACTIVE);

        Role role = new Role();
        role.setCode("CUSTOMER");
        org.mockito.Mockito.doReturn(List.of(role)).when(fixture.userRoles).selectRolesByUserId(42L);
        when(fixture.persistence.rotateRefreshToken(anyLong(), any(UUID.class), anyString(),
                any(OffsetDateTime.class), any(AuthRefreshToken.class)))
                .thenReturn(AuthSessionPersistence.RotationResult.ROTATED);

        AuthService.LoginResult recovered = fixture.service.refresh(Fixture.REFRESH_VALUE, "192.0.2.10");

        assertThat(recovered.refreshCookieValue()).isNotBlank();
        var calls = inOrder(fixture.userRoles, fixture.persistence);
        calls.verify(fixture.userRoles, org.mockito.Mockito.times(2)).selectRolesByUserId(42L);
        calls.verify(fixture.persistence).rotateRefreshToken(anyLong(), any(UUID.class), anyString(),
                any(OffsetDateTime.class), any(AuthRefreshToken.class));
        verify(fixture.jwtService).issueAccessToken(any(AppUser.class),
                org.mockito.ArgumentMatchers.eq(List.of("CUSTOMER")), any(UUID.class), any(Instant.class), any(Instant.class));
    }

    @Test
    void overflowingAccessLifetimeDoesNotConsumeTheCurrentRefreshToken() {
        Fixture fixture = new Fixture();
        when(fixture.jwtService.expirationMinutes()).thenReturn(Long.MAX_VALUE);

        assertPolicyUnavailable(() -> fixture.service.refresh(Fixture.REFRESH_VALUE, "192.0.2.10"));

        verify(fixture.persistence, never()).rotateRefreshToken(anyLong(), any(UUID.class), anyString(),
                any(OffsetDateTime.class), any(AuthRefreshToken.class));
        verifyNoInteractions(fixture.persistence);
        assertThat(fixture.current.getState()).isEqualTo(AuthRefreshToken.ACTIVE);
    }

    @Test
    void overflowingAccessLifetimeDoesNotCreateALoginSession() {
        Fixture fixture = new Fixture();
        when(fixture.jwtService.expirationMinutes()).thenReturn(Long.MAX_VALUE);

        assertPolicyUnavailable(() -> fixture.service.login("policy-user", "test-password", null));

        verify(fixture.persistence, never()).createLoginSession(any(AuthSession.class), any(AuthRefreshToken.class), any());
        verifyNoInteractions(fixture.persistence);
    }

    @Test
    void missingEmptyZeroNegativeAndMalformedRefreshLifetimesNeverConsumeTheCurrentToken() {
        for (String lifetime : new String[] {null, "", " ", "0d", "-1d", "not-a-duration"}) {
            Fixture fixture = new Fixture();
            fixture.refreshProperties.setLifetime(lifetime);

            assertPolicyUnavailable(() -> fixture.service.refresh(Fixture.REFRESH_VALUE, "192.0.2.10"));

            verify(fixture.persistence, never()).rotateRefreshToken(anyLong(), any(UUID.class), anyString(),
                    any(OffsetDateTime.class), any(AuthRefreshToken.class));
            verifyNoInteractions(fixture.persistence);
            assertThat(fixture.current.getState()).as("unchanged credential for lifetime %s", lifetime)
                    .isEqualTo(AuthRefreshToken.ACTIVE);
        }
    }

    private static void assertPolicyUnavailable(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AuthException.class, exception -> {
            assertThat(exception.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(exception.errorCode()).isEqualTo("AUTH_POLICY_UNCONFIGURED");
        });
    }

    private static final class Fixture {
        static final String REFRESH_VALUE = "policy-test-refresh-credential";
        static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");

        final AuthRefreshTokenProperties refreshProperties = new AuthRefreshTokenProperties();
        final AuthSessionProperties sessionProperties = new AuthSessionProperties();
        final AuthRefreshRateLimiter rateLimiter = new AuthRefreshRateLimiter(new AuthRefreshRateLimitProperties(
                30, 20, 10, java.time.Duration.ofMinutes(1), 100));
        final JwtService jwtService = mock(JwtService.class);
        final UserRoleMapper userRoles = mock(UserRoleMapper.class);
        final AuthSessionPersistence persistence = mock(AuthSessionPersistence.class);
        final AuthRefreshToken current = new AuthRefreshToken();
        final AuthSession session = new AuthSession();
        final AuthService service;

        @SuppressWarnings("unchecked")
        Fixture() {
            AppUserMapper users = mock(AppUserMapper.class);
            AuthSessionMapper sessions = mock(AuthSessionMapper.class);
            AuthRefreshTokenMapper refreshTokens = mock(AuthRefreshTokenMapper.class);
            PasswordEncoder passwords = mock(PasswordEncoder.class);
            AuditService audit = mock(AuditService.class);
            ObjectProvider<RefreshTokenExpiryPolicy> policies = mock(ObjectProvider.class);
            sessionProperties.setAbsoluteLifetime("30d");
            sessionProperties.setIdleLifetime("7d");
            refreshProperties.setLifetime("7d");
            when(policies.getIfAvailable()).thenReturn(new ConfiguredRefreshTokenExpiryPolicy(refreshProperties));
            when(jwtService.expirationMinutes()).thenReturn(480L);

            AppUser user = new AppUser();
            user.setId(42L);
            user.setUsername("policy-user");
            user.setPasswordHash("test-password-hash");
            user.setStatus("ENABLED");
            when(users.selectById(user.getId())).thenReturn(user);
            when(users.findByUsername(user.getUsername())).thenReturn(user);
            when(passwords.matches("test-password", user.getPasswordHash())).thenReturn(true);

            OffsetDateTime now = NOW.atOffset(ZoneOffset.UTC);
            when(sessions.databaseTime()).thenReturn(now);
            session.setId(UUID.randomUUID());
            session.setUserId(user.getId());
            session.setCreatedAt(now.minusDays(1));
            session.setLastActivityAt(now.minusDays(1));
            session.setAbsoluteExpiresAt(now.plusDays(29));
            session.setRotationCounter(1L);
            when(sessions.selectById(session.getId())).thenReturn(session);

            current.setId(UUID.randomUUID());
            current.setSessionId(session.getId());
            current.setGeneration(1L);
            current.setCreatedAt(now.minusDays(1));
            current.setExpiresAt(now.plusDays(6));
            current.setState(AuthRefreshToken.ACTIVE);
            current.setTokenHash(AuthService.hashRefreshToken(REFRESH_VALUE));
            when(refreshTokens.findByHash(current.getTokenHash())).thenReturn(current);

            service = new AuthService(users, userRoles, sessions, refreshTokens, persistence, passwords,
                    jwtService, audit, sessionProperties, policies, Clock.fixed(NOW, ZoneOffset.UTC), rateLimiter);
        }
    }
}
