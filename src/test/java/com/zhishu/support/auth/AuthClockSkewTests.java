package com.zhishu.support.auth;

import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.auth.service.AuthSessionAuthenticationService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Uses real PostgreSQL time with deliberately behind/ahead application clocks; no clock tolerance. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.profiles.active=test")
@Testcontainers(disabledWithoutDocker = true)
class AuthClockSkewTests {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired private AppUserMapper users;
    @Autowired private com.zhishu.support.user.mapper.UserRoleMapper userRoles;
    @Autowired private AuthSessionMapper sessions;
    @Autowired private AuthRefreshTokenMapper refreshTokens;
    @Autowired private com.zhishu.support.auth.config.AuthSessionProperties properties;
    @Autowired private com.zhishu.support.audit.AuditService audit;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactions;

    @Test
    void behindApplicationClockCannotAuthenticateDatabaseExpiredJwt() {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusHours(1), databaseNow.plusDays(20));
        assertRejected(session, databaseNow.minusSeconds(1).toInstant(), databaseNow.minusDays(2), "ACCESS_TOKEN_EXPIRED");
    }

    @Test
    void behindApplicationClockCannotAuthenticateDatabaseExpiredIdleSession() {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusDays(7).minusSeconds(1), databaseNow.plusDays(20));
        assertRejected(session, databaseNow.plusHours(8).toInstant(), databaseNow.minusDays(2), "SESSION_EXPIRED");
    }

    @Test
    void behindApplicationClockCannotAuthenticateDatabaseExpiredAbsoluteSession() {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusHours(1), databaseNow.minusSeconds(1));
        assertRejected(session, databaseNow.plusHours(8).toInstant(), databaseNow.minusDays(2), "SESSION_EXPIRED");
    }

    @Test
    void successfulActivityUsesDatabaseTimeEvenWhenApplicationClockIsAhead() {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusHours(1), databaseNow.plusDays(20));
        OffsetDateTime before = sessions.databaseTime();
        authenticated(session, before.plusHours(8).toInstant(), before.plusHours(2));
        OffsetDateTime after = sessions.databaseTime();
        assertThat(sessions.selectById(session.getId()).getLastActivityAt()).isBetween(before, after);
    }

    @Test
    void behindApplicationClockCannotRotateDatabaseExpiredIdleSession() {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusDays(7).minusSeconds(1), databaseNow.plusDays(20));
        AuthRefreshToken current = token(session, 1, databaseNow.plusDays(7));
        refreshTokens.insert(current);
        assertRotationRejected(session, current, databaseNow.minusDays(2));
    }

    @Test
    void behindApplicationClockCannotRotateDatabaseExpiredRefreshToken() throws Exception {
        OffsetDateTime databaseNow = sessions.databaseTime();
        AuthSession session = session(databaseNow, databaseNow.minusHours(1), databaseNow.plusDays(20));
        AuthRefreshToken current = token(session, 1, databaseNow.plusSeconds(1));
        refreshTokens.insert(current);
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (sessions.databaseTime().isBefore(current.getExpiresAt())) {
            if (System.nanoTime() > deadline) throw new AssertionError("PostgreSQL clock did not reach token expiry");
            Thread.sleep(20);
        }
        assertRotationRejected(session, current, databaseNow.minusDays(2));
    }

    private void assertRotationRejected(AuthSession session, AuthRefreshToken current, OffsetDateTime appNow) {
        AuthSessionPersistence persistence = new AuthSessionPersistence(users, userRoles, sessions, refreshTokens,
                properties, Clock.fixed(appNow.toInstant(), ZoneOffset.UTC), audit);
        AuthRefreshToken replacement = token(session, 2, sessions.databaseTime().plusDays(7));
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        var result = tx.execute(status -> persistence.rotateRefreshToken(session.getUserId(), session.getId(),
                current.getTokenHash(), appNow, replacement));
        assertThat(result).isEqualTo(AuthSessionPersistence.RotationResult.INVALID);
        assertThat(refreshTokens.selectById(current.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(sessions.selectById(session.getId()).getRotationCounter()).isEqualTo(1L);
        assertThat(refreshTokens.selectById(replacement.getId())).isNull();
    }

    private void assertRejected(AuthSession session, Instant jwtExpiry, OffsetDateTime appNow, String code) {
        OffsetDateTime previousActivity = session.getLastActivityAt();
        assertThatThrownBy(() -> authenticated(session, jwtExpiry, appNow))
                .isInstanceOfSatisfying(AuthException.class, ex -> assertThat(ex.errorCode()).isEqualTo(code));
        assertThat(sessions.selectById(session.getId()).getLastActivityAt()).isEqualTo(previousActivity);
    }

    private void authenticated(AuthSession session, Instant jwtExpiry, OffsetDateTime appNow) {
        AuthSessionAuthenticationService service = new AuthSessionAuthenticationService(users, userRoles, sessions,
                properties, Clock.fixed(appNow.toInstant(), ZoneOffset.UTC));
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        var authenticated = tx.execute(status -> service.authenticate(new JwtService.ParsedToken(session.getUserId(),
                "clock-skew-user", List.of(), session.getId(), "access", jwtExpiry)));
        assertThat(authenticated).isNotNull();
    }

    private AuthSession session(OffsetDateTime databaseNow, OffsetDateTime activity, OffsetDateTime absoluteExpiry) {
        AppUser user = new AppUser();
        user.setUsername("clock_skew_" + UUID.randomUUID());
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus("ENABLED");
        users.insert(user);
        AuthSession session = new AuthSession();
        session.setId(UUID.randomUUID());
        session.setUserId(user.getId());
        session.setCreatedAt(databaseNow.minusDays(10));
        session.setLastActivityAt(activity);
        session.setAbsoluteExpiresAt(absoluteExpiry);
        session.setRotationCounter(0L);
        sessions.insert(session);
        return session;
    }

    private AuthRefreshToken token(AuthSession session, long generation, OffsetDateTime expiry) {
        AuthRefreshToken token = new AuthRefreshToken();
        token.setId(UUID.randomUUID());
        token.setSessionId(session.getId());
        token.setTokenHash(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        token.setHashVersion((short) 1);
        token.setGeneration(generation);
        token.setCreatedAt(session.getCreatedAt());
        token.setExpiresAt(expiry);
        token.setState(AuthRefreshToken.ACTIVE);
        return token;
    }
}
