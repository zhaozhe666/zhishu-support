package com.zhishu.support.user;

import com.zhishu.support.audit.AuditService;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UserSessionRevocationTests {

    @Test
    void actualRoleChangeRevokesSessionsBeforeSuccessAudit() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.CUSTOMER));
        when(fixture.userRoles.selectRolesByUserId(Fixture.USER_ID))
                .thenReturn(List.of(Fixture.CUSTOMER), List.of(Fixture.AGENT));
        when(fixture.userRoles.bindRole(Fixture.USER_ID, Fixture.AGENT.getId())).thenReturn(1);

        assertThat(fixture.service.setUserRoles(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserRolesRequest(List.of("AGENT", "AGENT"))).roles()).containsExactly("AGENT");

        var order = inOrder(fixture.roles, fixture.users, fixture.userRoles, fixture.sessions, fixture.audit);
        order.verify(fixture.roles).lockAdminRole();
        order.verify(fixture.users).selectByIdForMutation(Fixture.USER_ID);
        order.verify(fixture.userRoles).deleteByUserId(Fixture.USER_ID);
        order.verify(fixture.userRoles).bindRole(Fixture.USER_ID, Fixture.AGENT.getId());
        order.verify(fixture.sessions).revokeUserSessions(Fixture.USER_ID, "USER_ROLES_CHANGED");
        order.verify(fixture.audit).logSuccessInTransaction(anyLong(), any(), any(), eq(Fixture.USER_ID), any());
    }

    @Test
    void equivalentRoleSetDoesNotRevokeOrRewriteDespiteOrderingAndDuplicates() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.ADMIN_ROLE, Fixture.AGENT));

        fixture.service.setUserRoles(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserRolesRequest(List.of("AGENT", "ADMIN", "AGENT")));

        verifyNoInteractions(fixture.sessions, fixture.audit);
        verify(fixture.userRoles, never()).deleteByUserId(anyLong());
        verify(fixture.userRoles, never()).bindRole(anyLong(), anyLong());
        verify(fixture.users, never()).existsOtherEnabledAdmin(anyLong(), anyLong());
    }

    @Test
    void disablingAnEnabledAccountRevokesSessionsBeforeSuccessAudit() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.CUSTOMER));

        assertThat(fixture.service.setUserStatus(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserStatusRequest("DISABLED")).status()).isEqualTo("DISABLED");

        var order = inOrder(fixture.roles, fixture.users, fixture.sessions, fixture.audit);
        order.verify(fixture.roles).lockAdminRole();
        order.verify(fixture.users).selectByIdForMutation(Fixture.USER_ID);
        order.verify(fixture.users).updateById(any(AppUser.class));
        order.verify(fixture.sessions).revokeUserSessions(Fixture.USER_ID, "USER_DISABLED");
        order.verify(fixture.audit).logSuccessInTransaction(anyLong(), any(), any(), eq(Fixture.USER_ID), any());
    }

    @Test
    void repeatedDisableDoesNotRevokeOrWriteAnotherAudit() {
        Fixture fixture = new Fixture("DISABLED", List.of(Fixture.CUSTOMER));

        fixture.service.setUserStatus(Fixture.ADMIN, Fixture.USER_ID, new UpdateUserStatusRequest("DISABLED"));

        verifyNoInteractions(fixture.sessions, fixture.audit);
        verify(fixture.users, never()).updateById(any(AppUser.class));
    }

    @Test
    void enablingAccountDoesNotRestoreOrRevokeSessions() {
        Fixture fixture = new Fixture("DISABLED", List.of(Fixture.CUSTOMER));

        assertThat(fixture.service.setUserStatus(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserStatusRequest("ENABLED")).status()).isEqualTo("ENABLED");

        verifyNoInteractions(fixture.sessions);
        verify(fixture.audit).logSuccessInTransaction(anyLong(), any(), any(), eq(Fixture.USER_ID), any());
    }

    @Test
    void lastEnabledAdminCannotBeDisabledAndRetainsSessions() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.ADMIN_ROLE));

        assertThatThrownBy(() -> fixture.service.setUserStatus(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserStatusRequest("DISABLED")))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        verify(fixture.users).existsOtherEnabledAdmin(Fixture.ADMIN_ROLE.getId(), Fixture.USER_ID);
        verify(fixture.users, never()).updateById(any(AppUser.class));
        verifyNoInteractions(fixture.sessions, fixture.audit);
    }

    @Test
    void lastEnabledAdminCannotLoseRoleAndRetainsSessions() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.ADMIN_ROLE));

        assertThatThrownBy(() -> fixture.service.setUserRoles(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserRolesRequest(List.of("AGENT"))))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        verify(fixture.userRoles, never()).deleteByUserId(anyLong());
        verifyNoInteractions(fixture.sessions, fixture.audit);
    }

    @Test
    void revocationFailurePropagatesInsteadOfReportingSuccessfulAccountMutation() {
        Fixture fixture = new Fixture("ENABLED", List.of(Fixture.CUSTOMER));
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(fixture.sessions).revokeUserSessions(Fixture.USER_ID, "USER_DISABLED");

        assertThatThrownBy(() -> fixture.service.setUserStatus(Fixture.ADMIN, Fixture.USER_ID,
                new UpdateUserStatusRequest("DISABLED"))).isInstanceOf(DataAccessResourceFailureException.class);

        verifyNoInteractions(fixture.audit);
    }

    @Test
    void allSessionRevocationLocksUserThenOrderedSessionsAndRevokesTheirActiveTokens() {
        AppUserMapper users = mock(AppUserMapper.class);
        AuthSessionMapper sessions = mock(AuthSessionMapper.class);
        AuthRefreshTokenMapper tokens = mock(AuthRefreshTokenMapper.class);
        AuthSessionPersistence persistence = new AuthSessionPersistence(users, mock(UserRoleMapper.class), sessions, tokens,
                new AuthSessionProperties(), Clock.systemUTC(), mock(AuditService.class));
        when(users.selectByIdForMutation(Fixture.USER_ID)).thenReturn(new AppUser());
        AuthSession first = session("00000000-0000-0000-0000-000000000001");
        AuthSession second = session("00000000-0000-0000-0000-000000000002");
        when(sessions.lockActiveByUser(Fixture.USER_ID)).thenReturn(List.of(first, second));
        OffsetDateTime databaseNow = OffsetDateTime.parse("2026-12-05T12:00:00Z");
        when(sessions.databaseTime()).thenReturn(databaseNow);
        when(sessions.revokeIfActive(any(UUID.class), any(OffsetDateTime.class), anyString())).thenReturn(1);

        assertThat(persistence.revokeUserSessions(Fixture.USER_ID, "USER_ROLES_CHANGED")).isEqualTo(2);

        var order = inOrder(users, sessions, tokens);
        ArgumentCaptor<OffsetDateTime> timestamp = ArgumentCaptor.forClass(OffsetDateTime.class);
        order.verify(users).selectByIdForMutation(Fixture.USER_ID);
        order.verify(sessions).lockActiveByUser(Fixture.USER_ID);
        order.verify(sessions).databaseTime();
        order.verify(sessions).revokeIfActive(eq(first.getId()), timestamp.capture(), eq("USER_ROLES_CHANGED"));
        order.verify(tokens).revokeActiveBySession(first.getId(), timestamp.getValue());
        order.verify(sessions).revokeIfActive(second.getId(), timestamp.getValue(), "USER_ROLES_CHANGED");
        order.verify(tokens).revokeActiveBySession(second.getId(), timestamp.getValue());
        assertThat(timestamp.getValue()).isEqualTo(databaseNow);
    }

    @Test
    void missingDatabaseClockRejectsRevocationBeforeAnyWrite() {
        AppUserMapper users = mock(AppUserMapper.class);
        AuthSessionMapper sessions = mock(AuthSessionMapper.class);
        AuthRefreshTokenMapper tokens = mock(AuthRefreshTokenMapper.class);
        var persistence = new AuthSessionPersistence(users, mock(UserRoleMapper.class), sessions, tokens,
                new AuthSessionProperties(), Clock.systemUTC(), mock(AuditService.class));
        when(users.selectByIdForMutation(Fixture.USER_ID)).thenReturn(new AppUser());
        when(sessions.lockActiveByUser(Fixture.USER_ID)).thenReturn(List.of(session(UUID.randomUUID().toString())));
        assertThatThrownBy(() -> persistence.revokeUserSessions(Fixture.USER_ID, "USER_DISABLED"))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(sessions, never()).revokeIfActive(any(), any(), any());
        verifyNoInteractions(tokens);
    }

    @Test
    void missingAccountDoesNotTouchAnySessions() {
        AppUserMapper users = mock(AppUserMapper.class);
        AuthSessionMapper sessions = mock(AuthSessionMapper.class);
        AuthRefreshTokenMapper tokens = mock(AuthRefreshTokenMapper.class);
        AuthSessionPersistence persistence = new AuthSessionPersistence(users, mock(UserRoleMapper.class), sessions, tokens,
                new AuthSessionProperties(), Clock.systemUTC(), mock(AuditService.class));

        assertThat(persistence.revokeUserSessions(Fixture.USER_ID, "USER_DISABLED")).isZero();

        verifyNoInteractions(sessions, tokens);
    }

    private static AuthSession session(String id) {
        AuthSession session = new AuthSession();
        session.setId(UUID.fromString(id));
        session.setUserId(Fixture.USER_ID);
        return session;
    }

    private static final class Fixture {
        static final long USER_ID = 42L;
        static final LoginUser ADMIN = new LoginUser(1L, "operator", List.of("ADMIN"));
        static final Role ADMIN_ROLE = role(1L, "ADMIN");
        static final Role AGENT = role(2L, "AGENT");
        static final Role CUSTOMER = role(3L, "CUSTOMER");

        final AppUserMapper users = mock(AppUserMapper.class);
        final RoleMapper roles = mock(RoleMapper.class);
        final UserRoleMapper userRoles = mock(UserRoleMapper.class);
        final AuditService audit = mock(AuditService.class);
        final AuthSessionPersistence sessions = mock(AuthSessionPersistence.class);
        final UserService service = new UserService(users, roles, userRoles, mock(PasswordEncoder.class), audit, sessions);

        Fixture(String status, List<Role> currentRoles) {
            AppUser user = new AppUser();
            user.setId(USER_ID);
            user.setUsername("session-owner");
            user.setStatus(status);
            when(roles.lockAdminRole()).thenReturn(ADMIN_ROLE.getId());
            for (Role role : List.of(ADMIN_ROLE, AGENT, CUSTOMER)) {
                when(roles.findByCode(role.getCode())).thenReturn(role);
            }
            when(users.selectByIdForMutation(USER_ID)).thenReturn(user);
            when(users.selectById(USER_ID)).thenReturn(user);
            when(userRoles.selectRolesByUserId(USER_ID)).thenReturn(currentRoles);
            doAnswer(invocation -> {
                user.setStatus(((AppUser) invocation.getArgument(0)).getStatus());
                return 1;
            }).when(users).updateById(any(AppUser.class));
        }

        private static Role role(long id, String code) {
            Role role = new Role();
            role.setId(id);
            role.setCode(code);
            return role;
        }
    }
}
