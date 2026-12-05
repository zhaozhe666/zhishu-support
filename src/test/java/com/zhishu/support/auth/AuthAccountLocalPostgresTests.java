package com.zhishu.support.auth;

import com.jayway.jsonpath.JsonPath;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.persistence.*;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real PostgreSQL step-3 acceptance; never uses the dev profile or local .env. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.profiles.active=test", "app.ticket.auto-close.enabled=false"})
@AutoConfigureMockMvc
@EnabledIf("postgresAvailable")
@Import(AuthSessionLocalPostgresTests.TestClockConfiguration.class)
class AuthAccountLocalPostgresTests {
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    static boolean postgresAvailable() { return PostgresTestTarget.available(); }

    @AfterAll
    static void stopPostgres() { PostgresTestTarget.stop(postgres); }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        AuthSessionLocalPostgresTests.configureDatabaseAndAuthProperties(registry, postgres);
        registry.add("app.auth.session.idle-lifetime", () -> "7d");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired AppUserMapper users;
    @Autowired UserRoleMapper userRoles;
    @Autowired RoleMapper roles;
    @Autowired AuthSessionMapper sessions;
    @Autowired AuthRefreshTokenMapper tokens;
    @Autowired AuthSessionPersistence persistence;
    @Autowired AuthService auth;
    @Autowired JwtService jwt;
    @Autowired UserService userService;
    @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager manager;
    @Autowired AuthSessionLocalPostgresTests.MutableClock clock;
    @Autowired AuthSessionProperties properties;

    @AfterEach
    void resetClock() {
        clock.set(java.time.Instant.now());
        properties.setIdleLifetime("7d");
    }

    @Test
    void businessAuthenticationChecksOwnershipRevocationExpiryAndOnlySuccessTouchesActivity() throws Exception {
        AppUser user = user("CUSTOMER");
        OffsetDateTime now = now();
        clock.set(now.toInstant());
        Fixture valid = session(user, now.minusHours(2), now.minusHours(1), now.plusDays(20));
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + valid.access()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roles[0]").value("CUSTOMER"));
        assertThat(sessions.selectById(valid.session().getId()).getLastActivityAt())
                .isBetween(now, sessions.databaseTime());

        AppUser other = user("AGENT");
        String wrongOwner = jwt.issueAccessToken(other, List.of("CUSTOMER"), valid.session().getId(), now.plusHours(8).toInstant());
        expectAuthenticationFailure(wrongOwner, "SESSION_INVALID");
        String missing = jwt.issueAccessToken(user, List.of(), UUID.randomUUID(), now.plusHours(8).toInstant());
        expectAuthenticationFailure(missing, "SESSION_INVALID");
        String legacy = jwt.issueToken(user, List.of());
        expectAuthenticationFailure(legacy, "ACCESS_TOKEN_INVALID");

        Fixture revoked = session(user, now.minusDays(2), now.minusDays(1), now.plusDays(20));
        persistence.revokeSession(user.getId(), revoked.session().getId(), "TEST");
        expectAuthenticationFailure(revoked.access(), "SESSION_REVOKED");
        assertThat(sessions.selectById(revoked.session().getId()).getLastActivityAt()).isEqualTo(now.minusDays(1));
        Fixture idle = session(user, now.minusDays(8), now.minusDays(7), now.plusDays(20));
        expectAuthenticationFailure(idle.access(), "SESSION_EXPIRED");
        assertThat(sessions.selectById(idle.session().getId()).getLastActivityAt()).isEqualTo(now.minusDays(7));
        Fixture absolute = session(user, now.minusDays(10), now.minusDays(1), now.plusSeconds(1));
        clock.set(now.plusSeconds(1).toInstant());
        expectAuthenticationFailure(absolute.access(), "SESSION_EXPIRED");
        assertThat(sessions.selectById(absolute.session().getId()).getLastActivityAt()).isEqualTo(now.minusDays(1));
    }

    @Test
    void successfulBusinessActivityExtendsIdleButNeverTheFixedAbsoluteDeadline() throws Exception {
        AppUser user = user("CUSTOMER");
        OffsetDateTime now = now();
        OffsetDateTime absoluteDeadline = now.plusHours(3);
        OffsetDateTime createdAt = absoluteDeadline.minusDays(30);
        OffsetDateTime originalActivity = now.minusDays(7).plusHours(1);
        clock.set(now.toInstant());
        // This fixture JWT deliberately outlives the session to exercise its absolute boundary.
        Fixture fixture = session(user, createdAt, originalActivity, absoluteDeadline);

        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + fixture.access()))
                .andExpect(status().isOk());
        assertThat(sessions.selectById(fixture.session().getId()).getLastActivityAt())
                .isBetween(now, sessions.databaseTime());

        OffsetDateTime beyondOriginalIdle = now.plusHours(2);
        assertThat(beyondOriginalIdle).isAfter(originalActivity.plusDays(7));
        clock.set(beyondOriginalIdle.toInstant());
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + fixture.access()))
                .andExpect(status().isOk());
        assertThat(sessions.selectById(fixture.session().getId()).getLastActivityAt())
                .isBetween(now, sessions.databaseTime()).isBefore(beyondOriginalIdle);

        OffsetDateTime finalActivity = absoluteDeadline.minusSeconds(1);
        clock.set(finalActivity.toInstant());
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + fixture.access()))
                .andExpect(status().isOk());
        AuthSession active = sessions.selectById(fixture.session().getId());
        assertThat(active.getLastActivityAt()).isBetween(now, sessions.databaseTime()).isBefore(finalActivity);
        assertThat(active.getAbsoluteExpiresAt()).isEqualTo(createdAt.plusDays(30));

        clock.set(absoluteDeadline.toInstant());
        expectAuthenticationFailure(fixture.access(), "SESSION_EXPIRED");
        AuthSession expired = sessions.selectById(fixture.session().getId());
        assertThat(expired.getLastActivityAt()).isEqualTo(active.getLastActivityAt());
        assertThat(expired.getAbsoluteExpiresAt()).isEqualTo(absoluteDeadline);
    }

    @Test
    void refreshCsrfHealthAndInvalidAuthenticationNeverExtendIdleDeadline() throws Exception {
        AppUser user = user("CUSTOMER");
        OffsetDateTime now = now();
        Fixture fixture = session(user, now.minusDays(6), now.minusDays(6), now.plusDays(24));
        clock.set(now.toInstant());
        AuthService.LoginResult rotated = auth.refresh(fixture.raw(), "192.0.2.1");
        mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk());
        mvc.perform(get("/api/health").header(HttpHeaders.AUTHORIZATION, "Bearer " + fixture.access()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer broken"))
                .andExpect(status().isUnauthorized());
        assertThat(sessions.selectById(fixture.session().getId()).getLastActivityAt()).isEqualTo(now.minusDays(6));

        // The newly rotated RT is unexpired, but refresh cannot revive an idle session.
        clock.set(now.plusDays(1).toInstant());
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(rotated.refreshCookieValue())).getExpiresAt())
                .isAfter(now.plusDays(1));
        assertThatThrownBy(() -> auth.refresh(rotated.refreshCookieValue(), "192.0.2.1"))
                .isInstanceOfSatisfying(AuthException.class, error -> assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"));
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(rotated.refreshCookieValue())).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
    }

    @Test
    void statusAndActualRoleChangesRevokeAllSessionsWhileNoOpsAndReenableDoNotReviveThem() throws Exception {
        AppUser admin = user("ADMIN");
        AppUser target = user("CUSTOMER");
        LoginUser actor = actor(admin);
        Fixture first = fresh(target);
        Fixture second = fresh(target);
        userService.setUserRoles(actor, target.getId(), new UpdateUserRolesRequest(List.of("CUSTOMER", "CUSTOMER")));
        userService.setUserStatus(actor, target.getId(), new UpdateUserStatusRequest("ENABLED"));
        assertThat(sessions.selectById(first.session().getId()).getRevokedAt()).isNull();
        userService.setUserRoles(actor, target.getId(), new UpdateUserRolesRequest(List.of("AGENT")));
        for (Fixture fixture : List.of(first, second)) {
            assertThat(sessions.selectById(fixture.session().getId()).getRevokeReason()).isEqualTo("USER_ROLES_CHANGED");
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(fixture.raw())).getState()).isEqualTo(AuthRefreshToken.REVOKED);
            expectAuthenticationFailure(fixture.access(), "SESSION_REVOKED");
        }
        Fixture agent = fresh(target);
        userService.setUserStatus(actor, target.getId(), new UpdateUserStatusRequest("DISABLED"));
        expectAuthenticationFailure(agent.access(), "ACCOUNT_DISABLED");
        assertThat(sessions.selectById(agent.session().getId()).getRevokeReason()).isEqualTo("USER_DISABLED");
        userService.setUserStatus(actor, target.getId(), new UpdateUserStatusRequest("ENABLED"));
        expectAuthenticationFailure(agent.access(), "SESSION_REVOKED");
        Fixture newLogin = fresh(target);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + newLogin.access()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roles[0]").value("AGENT"));
    }

    @Test
    void forcedFailureRollsBackAccountMutationAndEverySessionRevocation() {
        AppUser admin = user("ADMIN");
        AppUser target = user("CUSTOMER");
        Fixture fixture = fresh(target);
        TransactionTemplate transaction = new TransactionTemplate(manager);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            userService.setUserStatus(actor(admin), target.getId(), new UpdateUserStatusRequest("DISABLED"));
            throw new IllegalStateException("forced transaction failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(users.selectById(target.getId()).getStatus()).isEqualTo("ENABLED");
        assertThat(sessions.selectById(fixture.session().getId()).getRevokedAt()).isNull();
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(fixture.raw())).getState()).isEqualTo(AuthRefreshToken.ACTIVE);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            userService.setUserRoles(actor(admin), target.getId(), new UpdateUserRolesRequest(List.of("AGENT")));
            throw new IllegalStateException("forced transaction failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(userRoles.selectRolesByUserId(target.getId())).extracting(role -> role.getCode()).containsExactly("CUSTOMER");
        assertThat(sessions.selectById(fixture.session().getId()).getRevokedAt()).isNull();
    }

    @Test
    void simultaneousRefreshConsumesAtMostOnceAndReuseRevocationSurvivesThe401() throws Exception {
        Fixture fixture = fresh(user("CUSTOMER"));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Object> refresh = () -> {
                start.await();
                try { return auth.refresh(fixture.raw(), "192.0.2.2"); }
                catch (AuthException ex) { return ex; }
            };
            Future<Object> a = executor.submit(refresh);
            Future<Object> b = executor.submit(refresh);
            start.countDown();
            List<Object> results = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().filter(AuthService.LoginResult.class::isInstance).count()).isEqualTo(1);
            assertThat(results.stream().filter(AuthException.class::isInstance)).singleElement().satisfies(error ->
                    assertThat(((AuthException) error).errorCode()).isEqualTo("REFRESH_INVALID"));
            AuthService.LoginResult success = (AuthService.LoginResult) results.stream()
                    .filter(AuthService.LoginResult.class::isInstance).findFirst().orElseThrow();
            assertThat(sessions.selectById(fixture.session().getId()).getRotationCounter()).isEqualTo(2L);
            assertThat(sessions.selectById(fixture.session().getId()).getRevokeReason()).isEqualTo("REFRESH_TOKEN_REUSE");
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(success.refreshCookieValue())).getState()).isEqualTo(AuthRefreshToken.REVOKED);
            expectAuthenticationFailure(success.response().accessToken(), "SESSION_REVOKED");
            assertThatThrownBy(() -> auth.refresh(success.refreshCookieValue(), "192.0.2.2"))
                    .isInstanceOfSatisfying(AuthException.class, error ->
                            assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"));
        } finally { executor.shutdownNow(); }
    }

    @Test
    void refreshRacingLogoutDisableAndRoleChangeCannotLeaveUsableSuccessors() throws Exception {
        AppUser admin = user("ADMIN");
        for (String operation : List.of("LOGOUT", "DISABLE", "ROLES")) {
            AppUser target = user("CUSTOMER");
            Fixture fixture = fresh(target);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> refreshed = executor.submit(() -> {
                    await(start);
                    try { auth.refresh(fixture.raw(), "192.0.2.4"); }
                    catch (AuthException error) { assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"); }
                });
                Future<?> revoked = executor.submit(() -> {
                    await(start);
                    switch (operation) {
                        case "LOGOUT" -> auth.logout(fixture.raw(), "Bearer " + fixture.access());
                        case "DISABLE" -> userService.setUserStatus(actor(admin), target.getId(), new UpdateUserStatusRequest("DISABLED"));
                        case "ROLES" -> userService.setUserRoles(actor(admin), target.getId(), new UpdateUserRolesRequest(List.of("AGENT")));
                        default -> throw new AssertionError(operation);
                    }
                });
                start.countDown();
                refreshed.get(10, TimeUnit.SECONDS);
                revoked.get(10, TimeUnit.SECONDS);
                assertThat(sessions.selectById(fixture.session().getId()).getRevokedAt()).as(operation).isNotNull();
                assertThat(tokens.findRecentHistory(fixture.session().getId(), 10))
                        .noneMatch(token -> AuthRefreshToken.ACTIVE.equals(token.getState()));
                expectAuthenticationFailure(fixture.access(), operation.equals("DISABLE") ? "ACCOUNT_DISABLED" : "SESSION_REVOKED");
            } finally { executor.shutdownNow(); }
        }
    }

    @Test
    void concurrentAdminRemovalsLeaveExactlyOneEnabledAdmin() throws Exception {
        for (String operations : List.of("DISABLE_DISABLE", "ROLES_ROLES", "DISABLE_ROLES")) {
            AppUser first = user("ADMIN");
            AppUser second = user("ADMIN");
            var adminRoleId = roles.findByCode("ADMIN").getId();
            List<Long> previous = jdbc.queryForList("SELECT user_id FROM user_role WHERE role_id = ? AND user_id NOT IN (?, ?)",
                    Long.class, adminRoleId, first.getId(), second.getId());
            jdbc.update("DELETE FROM user_role WHERE role_id = ? AND user_id NOT IN (?, ?)", adminRoleId, first.getId(), second.getId());
            ExecutorService executor = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                Future<Integer> a = executor.submit(() -> removeAdmin(first, operations.startsWith("DISABLE"), start));
                Future<Integer> b = executor.submit(() -> removeAdmin(second, operations.endsWith("DISABLE"), start));
                start.countDown();
                assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(200, 409);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user u JOIN user_role ur ON ur.user_id = u.id WHERE ur.role_id = ? AND u.status = 'ENABLED'",
                        Integer.class, adminRoleId)).isEqualTo(1);
            } finally {
                executor.shutdownNow();
                for (long id : previous) {
                    jdbc.update("INSERT INTO user_role(user_id, role_id) VALUES (?, ?) ON CONFLICT DO NOTHING", id, adminRoleId);
                }
            }
        }
    }

    private int removeAdmin(AppUser user, boolean disable, CountDownLatch start) {
        await(start);
        try {
            if (disable) userService.setUserStatus(actor(user), user.getId(), new UpdateUserStatusRequest("DISABLED"));
            else userService.setUserRoles(actor(user), user.getId(), new UpdateUserRolesRequest(List.of("CUSTOMER")));
            return 200;
        } catch (ResponseStatusException error) { return error.getStatusCode().value(); }
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(10, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
    }

    @Test
    void unknownTokenDoesNotRevokeAnythingAndDatabaseFailureDoesNotConsumeCurrentToken() throws Exception {
        Fixture fixture = fresh(user("CUSTOMER"));
        assertThatThrownBy(() -> auth.refresh("unknown-" + UUID.randomUUID(), "192.0.2.3"))
                .isInstanceOfSatisfying(AuthException.class, error -> assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID"));
        assertThat(sessions.selectById(fixture.session().getId()).getRevokedAt()).isNull();
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION reject_test_rotation() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'forced rotation insert failure'; END; $$
                """);
        jdbc.execute("CREATE TRIGGER test_reject_rotation BEFORE INSERT ON auth_refresh_token FOR EACH ROW EXECUTE FUNCTION reject_test_rotation()");
        try {
            assertThatThrownBy(() -> auth.refresh(fixture.raw(), "192.0.2.3")).isInstanceOf(DataAccessException.class);
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(fixture.raw())).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
            assertThat(sessions.selectById(fixture.session().getId()).getRotationCounter()).isEqualTo(1L);
        } finally {
            jdbc.execute("DROP TRIGGER test_reject_rotation ON auth_refresh_token");
            jdbc.execute("DROP FUNCTION reject_test_rotation()");
        }
        auth.refresh(fixture.raw(), "192.0.2.3");
        assertThat(sessions.selectById(fixture.session().getId()).getRotationCounter()).isEqualTo(2L);
    }

    @Test
    void lastEnabledAdminCannotBeDisabledOrLoseItsRole() {
        AppUser onlyAdmin = user("ADMIN");
        // Existing fixture admins are hidden in this transaction only; rollback restores them.
        new TransactionTemplate(manager).executeWithoutResult(transaction -> {
            jdbc.update("DELETE FROM user_role WHERE role_id = ? AND user_id <> ?", roles.findByCode("ADMIN").getId(), onlyAdmin.getId());
            Fixture fixture = fresh(onlyAdmin);
            assertThatThrownBy(() -> userService.setUserStatus(actor(onlyAdmin), onlyAdmin.getId(), new UpdateUserStatusRequest("DISABLED")))
                    .isInstanceOfSatisfying(ResponseStatusException.class, ex -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
            assertThatThrownBy(() -> userService.setUserRoles(actor(onlyAdmin), onlyAdmin.getId(), new UpdateUserRolesRequest(List.of("CUSTOMER"))))
                    .isInstanceOfSatisfying(ResponseStatusException.class, ex -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
            assertThat(sessions.selectById(fixture.session().getId()).getRevokedAt()).isNull();
            transaction.setRollbackOnly();
        });
    }

    private void expectAuthenticationFailure(String access, String code) throws Exception {
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(code));
    }

    private AppUser user(String role) {
        AppUser user = new AppUser();
        user.setUsername("step3_" + UUID.randomUUID());
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode(role).getId());
        return user;
    }

    private LoginUser actor(AppUser user) { return new LoginUser(user.getId(), user.getUsername(), List.of("ADMIN")); }
    private Fixture fresh(AppUser user) { OffsetDateTime now = now(); return session(user, now.minusMinutes(2), now.minusMinutes(1), now.plusDays(30)); }
    private OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS); }

    private Fixture session(AppUser user, OffsetDateTime created, OffsetDateTime activity, OffsetDateTime absolute) {
        AuthSession session = new AuthSession();
        session.setId(UUID.randomUUID()); session.setUserId(user.getId()); session.setCreatedAt(created);
        session.setLastActivityAt(activity); session.setAbsoluteExpiresAt(absolute);
        String raw = "step3-" + UUID.randomUUID();
        AuthRefreshToken token = new AuthRefreshToken();
        token.setId(UUID.randomUUID()); token.setSessionId(session.getId()); token.setGeneration(1L);
        token.setTokenHash(AuthService.hashRefreshToken(raw)); token.setHashVersion((short) 1);
        token.setCreatedAt(created); token.setExpiresAt(absolute); token.setState(AuthRefreshToken.ACTIVE);
        persistence.createSession(session, token);
        return new Fixture(session, raw, jwt.issueAccessToken(user, List.of("ADMIN"), session.getId(),
                java.time.Instant.now().plusSeconds(28_800)));
    }

    private record Fixture(AuthSession session, String raw, String access) { }
}
