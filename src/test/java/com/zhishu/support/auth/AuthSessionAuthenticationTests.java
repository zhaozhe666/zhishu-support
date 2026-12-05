package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthSessionAuthenticationService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthSessionAuthenticationTests {

    @Test
    void accessTokenWithoutSessionIsRejectedBeforeDatabaseAccess() {
        Fixture fixture = new Fixture();

        fixture.assertRejected(fixture.token(null, "access"), "ACCESS_TOKEN_INVALID");

        verifyNoInteractions(fixture.users, fixture.sessions);
    }

    @Test
    void nonAccessAndUnspecifiedTokenUsesAreRejectedBeforeDatabaseAccess() {
        for (String use : new String[] {null, "refresh", "ACCESS"}) {
            Fixture fixture = new Fixture();

            fixture.assertRejected(fixture.token(Fixture.SESSION_ID, use), "ACCESS_TOKEN_INVALID");

            verifyNoInteractions(fixture.users, fixture.sessions);
        }
    }

    @Test
    void missingAccountIsRejectedWithoutSessionOrActivityAccess() {
        Fixture fixture = new Fixture();
        when(fixture.users.selectByIdForShare(Fixture.USER_ID)).thenReturn(null);

        fixture.assertRejected(fixture.token(), "ACCOUNT_DISABLED");

        verifyNoInteractions(fixture.sessions);
    }

    @Test
    void disabledAccountIsRejectedWithoutSessionOrActivityAccess() {
        Fixture fixture = new Fixture();
        fixture.user.setStatus("DISABLED");

        fixture.assertRejected(fixture.token(), "ACCOUNT_DISABLED");

        verifyNoInteractions(fixture.sessions);
    }

    @Test
    void unknownSessionIsRejectedWithoutUpdatingActivity() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.lockById(Fixture.SESSION_ID)).thenReturn(null);

        fixture.assertRejected(fixture.token(), "SESSION_INVALID");
    }

    @Test
    void sessionOwnedByAnotherAccountIsRejectedWithoutUpdatingActivity() {
        Fixture fixture = new Fixture();
        fixture.session.setUserId(999L);

        fixture.assertRejected(fixture.token(), "SESSION_INVALID");
    }

    @Test
    void revokedSessionIsRejectedWithoutUpdatingActivity() {
        Fixture fixture = new Fixture();
        fixture.session.setRevokedAt(Fixture.NOW.minusMinutes(1));

        fixture.assertRejected(fixture.token(), "SESSION_REVOKED");
    }

    @Test
    void activityAtExactIdleDeadlineIsRejected() {
        Fixture fixture = new Fixture();
        fixture.session.setLastActivityAt(Fixture.IDLE_DEADLINE);

        fixture.assertRejected(fixture.token(), "SESSION_EXPIRED");
    }

    @Test
    void activityBeforeIdleDeadlineIsRejected() {
        Fixture fixture = new Fixture();
        fixture.session.setLastActivityAt(Fixture.IDLE_DEADLINE.minusNanos(1_000));

        fixture.assertRejected(fixture.token(), "SESSION_EXPIRED");
    }

    @Test
    void absoluteExpiryAtExactCurrentTimeIsRejected() {
        Fixture fixture = new Fixture();
        fixture.session.setAbsoluteExpiresAt(Fixture.NOW);

        fixture.assertRejected(fixture.token(), "SESSION_EXPIRED");
    }

    @Test
    void absoluteExpiryBeforeCurrentTimeIsRejectedEvenWithRecentActivity() {
        Fixture fixture = new Fixture();
        fixture.session.setAbsoluteExpiresAt(Fixture.NOW.minusNanos(1_000));
        fixture.session.setLastActivityAt(Fixture.NOW.minusSeconds(1));

        fixture.assertRejected(fixture.token(), "SESSION_EXPIRED");
    }

    @Test
    void successUsesDatabaseIdentityAndRolesAndTouchesOnlyAfterAllValidation() {
        Fixture fixture = new Fixture();

        var authenticated = fixture.service.authenticate(fixture.token());

        assertThat(authenticated.userId()).isEqualTo(Fixture.USER_ID);
        assertThat(authenticated.username()).isEqualTo("current-name");
        assertThat(authenticated.roles()).containsExactly("AGENT");
        var order = inOrder(fixture.users, fixture.sessions, fixture.userRoles);
        order.verify(fixture.users).selectByIdForShare(Fixture.USER_ID);
        order.verify(fixture.sessions).lockById(Fixture.SESSION_ID);
        order.verify(fixture.sessions).databaseTime();
        order.verify(fixture.userRoles).selectRolesByUserId(Fixture.USER_ID);
        order.verify(fixture.sessions).touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, Fixture.NOW);
    }

    @Test
    void activityOneMicrosecondInsideIdleBoundaryIsStillUsable() {
        Fixture fixture = new Fixture();
        fixture.session.setLastActivityAt(Fixture.IDLE_DEADLINE.plusNanos(1_000));

        assertThat(fixture.service.authenticate(fixture.token()).userId()).isEqualTo(Fixture.USER_ID);

        verify(fixture.sessions).touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, Fixture.NOW);
    }

    @Test
    void conditionalActivityUpdateThatFindsSessionExpiredRejectsAuthentication() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, Fixture.NOW)).thenReturn(0);

        assertAuthFailure(() -> fixture.service.authenticate(fixture.token()), HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED");
    }

    @Test
    void invalidIdlePolicyRejectsBeforeReadingOrTouchingDatabaseState() {
        for (String lifetime : new String[] {null, "", " ", "0d", "-1d", "invalid"}) {
            Fixture fixture = new Fixture();
            fixture.properties.setIdleLifetime(lifetime);

            assertAuthFailure(() -> fixture.service.authenticate(fixture.token()), HttpStatus.SERVICE_UNAVAILABLE,
                    "AUTH_POLICY_UNCONFIGURED");

            verifyNoInteractions(fixture.users, fixture.sessions, fixture.userRoles);
        }
    }

    @Test
    void databaseFailureAtAccountReadCannotReturnAnAuthenticatedIdentity() {
        Fixture fixture = new Fixture();
        when(fixture.users.selectByIdForShare(Fixture.USER_ID))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        assertThatThrownBy(() -> fixture.service.authenticate(fixture.token()))
                .isInstanceOf(DataAccessResourceFailureException.class);

        verifyNoInteractions(fixture.sessions, fixture.userRoles);
    }

    @Test
    void databaseFailureAtRoleReadDoesNotTouchActivity() {
        Fixture fixture = new Fixture();
        when(fixture.userRoles.selectRolesByUserId(Fixture.USER_ID))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        assertThatThrownBy(() -> fixture.service.authenticate(fixture.token()))
                .isInstanceOf(DataAccessResourceFailureException.class);

        verify(fixture.sessions, never()).touchIfUsable(any(UUID.class), anyLong(),
                any(OffsetDateTime.class), any(OffsetDateTime.class));
    }

    @Test
    void databaseFailureAtActivityWriteCannotReturnAnAuthenticatedIdentity() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, Fixture.NOW))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        assertThatThrownBy(() -> fixture.service.authenticate(fixture.token()))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void tokenThatExpiresWhileWaitingForLocksCannotAuthenticateOrTouchActivity() {
        Fixture fixture = new Fixture();
        JwtService.ParsedToken token = new JwtService.ParsedToken(Fixture.USER_ID, "old-name", List.of("ADMIN"),
                Fixture.SESSION_ID, "access", Fixture.NOW.toInstant());
        fixture.assertRejected(token, "ACCESS_TOKEN_EXPIRED");
        verify(fixture.sessions, never()).touchIfUsable(any(UUID.class), anyLong(),
                any(OffsetDateTime.class), any(OffsetDateTime.class));
    }

    @Test
    void parseableButOverflowingIdleLifetimeReturnsConfigurationFailureBeforeActivityWrite() {
        Fixture fixture = new Fixture();
        fixture.properties.setIdleLifetime("PT9223372036854775807S");
        assertAuthFailure(() -> fixture.service.authenticate(fixture.token()), HttpStatus.SERVICE_UNAVAILABLE,
                "AUTH_POLICY_UNCONFIGURED");
        verify(fixture.sessions, never()).touchIfUsable(any(UUID.class), anyLong(),
                any(OffsetDateTime.class), any(OffsetDateTime.class));
    }

    @Test
    void databaseClockAheadCannotExtendAnExpiredAccessToken() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.databaseTime()).thenReturn(Fixture.NOW.plusHours(9));
        fixture.assertRejected(fixture.token(), "ACCESS_TOKEN_EXPIRED");
    }

    @Test
    void databaseClockAheadCannotExtendIdleOrAbsoluteExpiry() {
        for (boolean idle : new boolean[] {true, false}) {
            Fixture fixture = new Fixture();
            when(fixture.sessions.databaseTime()).thenReturn(Fixture.NOW.plusHours(2));
            if (idle) fixture.session.setLastActivityAt(Fixture.NOW.minusDays(7).plusHours(1));
            else fixture.session.setAbsoluteExpiresAt(Fixture.NOW.plusHours(1));
            fixture.assertRejected(fixture.token(), "SESSION_EXPIRED");
        }
    }

    @Test
    void aheadApplicationClockStillControlsExpiryButDoesNotWriteFutureActivity() {
        Fixture fixture = new Fixture();
        OffsetDateTime databaseNow = Fixture.NOW.minusHours(1);
        when(fixture.sessions.databaseTime()).thenReturn(databaseNow);
        when(fixture.sessions.touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, databaseNow)).thenReturn(1);

        assertThat(fixture.service.authenticate(fixture.token()).userId()).isEqualTo(Fixture.USER_ID);

        verify(fixture.sessions).touchIfUsable(Fixture.SESSION_ID, Fixture.USER_ID,
                Fixture.IDLE_DEADLINE, databaseNow);
    }

    @Test
    void unavailableDatabaseClockCannotFallBackToApplicationTime() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.databaseTime()).thenThrow(new DataAccessResourceFailureException("clock unavailable"));
        assertThatThrownBy(() -> fixture.service.authenticate(fixture.token()))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(fixture.sessions, never()).touchIfUsable(any(UUID.class), anyLong(), any(), any());
        verifyNoInteractions(fixture.userRoles);
    }

    @Test
    void missingDatabaseClockCannotFallBackToApplicationTime() {
        Fixture fixture = new Fixture();
        when(fixture.sessions.databaseTime()).thenReturn(null);
        assertThatThrownBy(() -> fixture.service.authenticate(fixture.token()))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(fixture.sessions, never()).touchIfUsable(any(UUID.class), anyLong(), any(), any());
        verifyNoInteractions(fixture.userRoles);
    }

    private static void assertAuthFailure(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AuthException.class, exception -> {
            assertThat(exception.status()).isEqualTo(status);
            assertThat(exception.errorCode()).isEqualTo(code);
        });
    }

    private static final class Fixture {
        static final long USER_ID = 42L;
        static final UUID SESSION_ID = UUID.fromString("00000000-0000-0000-0000-000000000042");
        static final Instant CLOCK_INSTANT = Instant.parse("2026-12-05T12:00:00.123456789Z");
        static final OffsetDateTime NOW = CLOCK_INSTANT.atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        static final OffsetDateTime IDLE_DEADLINE = NOW.minusDays(7);

        final AppUserMapper users = mock(AppUserMapper.class);
        final UserRoleMapper userRoles = mock(UserRoleMapper.class);
        final AuthSessionMapper sessions = mock(AuthSessionMapper.class);
        final AuthSessionProperties properties = new AuthSessionProperties();
        final AuthSessionAuthenticationService service = new AuthSessionAuthenticationService(users, userRoles, sessions,
                properties, Clock.fixed(CLOCK_INSTANT, ZoneOffset.UTC));
        final AppUser user = new AppUser();
        final AuthSession session = new AuthSession();

        Fixture() {
            properties.setAbsoluteLifetime("30d");
            properties.setIdleLifetime("7d");
            user.setId(USER_ID);
            user.setUsername("current-name");
            user.setStatus("ENABLED");
            session.setId(SESSION_ID);
            session.setUserId(USER_ID);
            session.setCreatedAt(NOW.minusDays(1));
            session.setLastActivityAt(NOW.minusHours(1));
            session.setAbsoluteExpiresAt(NOW.plusDays(29));
            when(users.selectByIdForShare(USER_ID)).thenReturn(user);
            when(sessions.lockById(SESSION_ID)).thenReturn(session);
            when(sessions.databaseTime()).thenReturn(NOW);
            Role databaseRole = new Role();
            databaseRole.setCode("AGENT");
            when(userRoles.selectRolesByUserId(USER_ID)).thenReturn(List.of(databaseRole));
            when(sessions.touchIfUsable(SESSION_ID, USER_ID, IDLE_DEADLINE, NOW)).thenReturn(1);
        }

        JwtService.ParsedToken token() {
            return token(SESSION_ID, "access");
        }

        JwtService.ParsedToken token(UUID sessionId, String use) {
            return new JwtService.ParsedToken(USER_ID, "old-name", List.of("ADMIN"), sessionId, use,
                    CLOCK_INSTANT.plusSeconds(8 * 60 * 60));
        }

        void assertRejected(JwtService.ParsedToken token, String code) {
            assertAuthFailure(() -> service.authenticate(token), HttpStatus.UNAUTHORIZED, code);
            verify(sessions, never()).touchIfUsable(any(UUID.class), anyLong(),
                    any(OffsetDateTime.class), any(OffsetDateTime.class));
            verifyNoInteractions(userRoles);
        }
    }
}
