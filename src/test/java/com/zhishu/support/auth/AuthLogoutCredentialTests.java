package com.zhishu.support.auth;

import com.zhishu.support.audit.AuditService;
import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.auth.service.AuthRefreshRateLimiter;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.auth.service.RefreshTokenExpiryPolicy;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

class AuthLogoutCredentialTests {

    @ParameterizedTest
    @EnumSource(HistoricalCookie.class)
    void historicalCookieDoesNotBlockAnotherValidBearer(HistoricalCookie historicalCookie) {
        Fixture fixture = new Fixture();
        historicalCookie.apply(fixture.cookie);

        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);

        fixture.assertOnlyRevoked(fixture.bearerSession);
    }

    @ParameterizedTest
    @EnumSource(InvalidSession.class)
    void activeCookieFromInvalidSessionDoesNotBlockAnotherValidBearer(InvalidSession invalidSession) {
        Fixture fixture = new Fixture();
        invalidSession.apply(fixture);

        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);

        fixture.assertOnlyRevoked(fixture.bearerSession);
    }

    @Test
    void twoValidCredentialsForDifferentSessionsAreRejectedWithoutRevokingEither() {
        Fixture fixture = new Fixture();

        assertThatThrownBy(() -> fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER))
                .isInstanceOfSatisfying(AuthException.class, exception -> {
                    assertThat(exception.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(exception.errorCode()).isEqualTo("AUTH_SESSION_MISMATCH");
                });

        verifyNoInteractions(fixture.persistence, fixture.audit);
    }

    @Test
    void databaseAheadMakesExpiredCookieHistoricalWithoutBlockingValidBearer() {
        Fixture fixture = new Fixture();
        fixture.cookie.setExpiresAt(Fixture.NOW.plusMinutes(1));
        when(fixture.sessions.databaseTime()).thenReturn(Fixture.NOW.plusMinutes(2));
        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);
        fixture.assertOnlyRevoked(fixture.bearerSession);
    }

    @Test
    void missingDatabaseTimeCannotConfirmAuthenticatedLogout() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.databaseTime()).thenReturn(null);
        assertThatThrownBy(() -> fixture.service.logout(Fixture.COOKIE_VALUE, null))
                .isInstanceOfSatisfying(AuthException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("AUTH_TEMPORARY_FAILURE"));
        verifyNoInteractions(fixture.persistence);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCESS_TOKEN_EXPIRED", "ACCESS_TOKEN_INVALID"})
    void invalidBearerDoesNotBlockAValidCookie(String errorCode) {
        Fixture fixture = new Fixture();
        when(fixture.jwtService.parseToken(Fixture.BEARER_VALUE))
                .thenThrow(new JwtException(errorCode, "Rejected test credential"));

        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);

        fixture.assertOnlyRevoked(fixture.cookieSession);
    }

    @Test
    void credentialsForTheSameValidSessionRevokeOnlyOnce() {
        Fixture fixture = new Fixture();
        when(fixture.jwtService.parseToken(Fixture.BEARER_VALUE))
                .thenReturn(fixture.parsedToken(fixture.cookieSession, fixture.cookieSession.getUserId()));

        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);

        fixture.assertOnlyRevoked(fixture.cookieSession);
    }

    @ParameterizedTest
    @EnumSource(HistoricalCookie.class)
    void historicalCookieWithoutBearerRevokesItsRecordedChain(HistoricalCookie historicalCookie) {
        Fixture fixture = new Fixture();
        historicalCookie.apply(fixture.cookie);

        assertThat(fixture.service.logout(Fixture.COOKIE_VALUE, null)).isTrue();

        verify(fixture.persistence).revokeKnownCookieSession(fixture.cookieSession.getUserId(),
                fixture.cookieSession.getId(), fixture.cookie.getTokenHash(), "LOGOUT");
        verifyNoMoreInteractions(fixture.persistence);
    }

    @Test
    void unknownCookieCannotConfirmLogoutWithoutAnotherValidCredential() {
        Fixture fixture = new Fixture();
        assertThatThrownBy(() -> fixture.service.logout("unrecognized-cookie", null))
                .isInstanceOfSatisfying(AuthException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.errorCode()).isEqualTo("AUTH_LOGOUT_UNCONFIRMED");
                });
        verifyNoInteractions(fixture.persistence, fixture.audit);
    }

    @Test
    void unknownCookieDoesNotBlockValidBearerLogout() {
        Fixture fixture = new Fixture();
        fixture.service.logout("unrecognized-cookie", Fixture.BEARER_HEADER);
        fixture.assertOnlyRevoked(fixture.bearerSession);
    }

    @Test
    void disappearingSessionCannotConfirmLogout() {
        Fixture fixture = new Fixture();
        when(fixture.persistence.revokeSession(anyLong(), any(UUID.class), anyString()))
                .thenReturn(AuthSessionPersistence.RevokeResult.NOT_FOUND);
        assertThatThrownBy(() -> fixture.service.logout(null, Fixture.BEARER_HEADER))
                .isInstanceOfSatisfying(AuthException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("AUTH_LOGOUT_UNCONFIRMED"));
    }

    @Test
    void noCredentialsRemainsAnonymousIdempotentLogout() {
        Fixture fixture = new Fixture();
        assertThat(fixture.service.logout(null, null)).isFalse();
        verifyNoInteractions(fixture.persistence, fixture.audit);
    }

    @Test
    void bearerWhoseUserDoesNotOwnItsSessionDoesNotBlockAValidCookie() {
        Fixture fixture = new Fixture();
        when(fixture.jwtService.parseToken(Fixture.BEARER_VALUE))
                .thenReturn(fixture.parsedToken(fixture.bearerSession, fixture.cookieSession.getUserId()));

        fixture.service.logout(Fixture.COOKIE_VALUE, Fixture.BEARER_HEADER);

        fixture.assertOnlyRevoked(fixture.cookieSession);
    }

    private enum HistoricalCookie {
        USED, REVOKED, EXPIRES_NOW, EXPIRED;

        void apply(AuthRefreshToken cookie) {
            switch (this) {
                case USED -> cookie.setState(AuthRefreshToken.USED);
                case REVOKED -> cookie.setState(AuthRefreshToken.REVOKED);
                case EXPIRES_NOW -> cookie.setExpiresAt(Fixture.NOW);
                case EXPIRED -> cookie.setExpiresAt(Fixture.NOW.minusNanos(1));
            }
        }
    }

    private enum InvalidSession {
        REVOKED, EXPIRES_NOW, EXPIRED, MISSING, OWNER_DISABLED;

        void apply(Fixture fixture) {
            switch (this) {
                case REVOKED -> fixture.cookieSession.setRevokedAt(Fixture.NOW.minusSeconds(1));
                case EXPIRES_NOW -> fixture.cookieSession.setAbsoluteExpiresAt(Fixture.NOW);
                case EXPIRED -> fixture.cookieSession.setAbsoluteExpiresAt(Fixture.NOW.minusNanos(1));
                case MISSING -> when(fixture.sessions.selectById(fixture.cookieSession.getId())).thenReturn(null);
                case OWNER_DISABLED -> fixture.cookieOwner.setStatus("DISABLED");
            }
        }
    }

    private static final class Fixture {
        static final OffsetDateTime NOW = Instant.parse("2026-12-05T12:00:00Z").atOffset(ZoneOffset.UTC);
        static final String COOKIE_VALUE = "logout-cookie-credential";
        static final String BEARER_VALUE = "logout-bearer-credential";
        static final String BEARER_HEADER = "Bearer " + BEARER_VALUE;

        final AppUserMapper users = mock(AppUserMapper.class);
        final AuthSessionMapper sessions = mock(AuthSessionMapper.class);
        final AuthSessionPersistence persistence = mock(AuthSessionPersistence.class);
        final JwtService jwtService = mock(JwtService.class);
        final AuditService audit = mock(AuditService.class);
        final AppUser cookieOwner = enabledUser(42L);
        final AuthSession cookieSession = validSession(cookieOwner.getId());
        final AuthSession bearerSession = validSession(43L);
        final AuthRefreshToken cookie = new AuthRefreshToken();
        final AuthService service;

        @SuppressWarnings("unchecked")
        Fixture() {
            AuthRefreshTokenMapper refreshTokens = mock(AuthRefreshTokenMapper.class);
            ObjectProvider<RefreshTokenExpiryPolicy> policies = mock(ObjectProvider.class);
            cookie.setId(UUID.randomUUID());
            cookie.setSessionId(cookieSession.getId());
            cookie.setState(AuthRefreshToken.ACTIVE);
            cookie.setExpiresAt(NOW.plusDays(7));
            cookie.setTokenHash(AuthService.hashRefreshToken(COOKIE_VALUE));
            when(refreshTokens.findByHash(cookie.getTokenHash())).thenReturn(cookie);
            when(sessions.selectById(cookieSession.getId())).thenReturn(cookieSession);
            when(sessions.databaseTime()).thenReturn(NOW);
            when(sessions.selectById(bearerSession.getId())).thenReturn(bearerSession);
            when(users.selectById(cookieOwner.getId())).thenReturn(cookieOwner);
            when(users.selectById(bearerSession.getUserId())).thenReturn(enabledUser(bearerSession.getUserId()));
            when(jwtService.parseToken(BEARER_VALUE)).thenReturn(parsedToken(bearerSession, bearerSession.getUserId()));
            when(persistence.revokeSession(anyLong(), any(UUID.class), anyString()))
                    .thenReturn(AuthSessionPersistence.RevokeResult.REVOKED);
            when(persistence.revokeKnownCookieSession(anyLong(), any(UUID.class), anyString(), anyString()))
                    .thenReturn(AuthSessionPersistence.RevokeResult.REVOKED);

            AuthSessionProperties sessionProperties = new AuthSessionProperties();
            sessionProperties.setIdleLifetime("7d");
            service = new AuthService(users, mock(UserRoleMapper.class), sessions, refreshTokens, persistence,
                    mock(PasswordEncoder.class), jwtService, audit, sessionProperties, policies,
                    Clock.fixed(NOW.toInstant(), ZoneOffset.UTC), new AuthRefreshRateLimiter(
                            new AuthRefreshRateLimitProperties(30, 20, 10, Duration.ofMinutes(1), 100)));
        }

        void assertOnlyRevoked(AuthSession session) {
            verify(persistence).revokeSession(session.getUserId(), session.getId(), "LOGOUT");
            verifyNoMoreInteractions(persistence);
        }

        JwtService.ParsedToken parsedToken(AuthSession session, Long userId) {
            return new JwtService.ParsedToken(userId, "logout-user-" + userId, List.of("CUSTOMER"),
                    session.getId(), "access", NOW.plusHours(8).toInstant());
        }

        private static AppUser enabledUser(Long id) {
            AppUser user = new AppUser();
            user.setId(id);
            user.setStatus("ENABLED");
            return user;
        }

        private static AuthSession validSession(Long userId) {
            AuthSession session = new AuthSession();
            session.setId(UUID.randomUUID());
            session.setUserId(userId);
            session.setCreatedAt(NOW.minusDays(1));
            session.setLastActivityAt(NOW.minusDays(1));
            session.setAbsoluteExpiresAt(NOW.plusDays(29));
            return session;
        }
    }
}
