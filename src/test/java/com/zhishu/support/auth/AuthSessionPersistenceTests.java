package com.zhishu.support.auth;

import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.profiles.active=test")
@Testcontainers(disabledWithoutDocker = true)
class AuthSessionPersistenceTests {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired
    private Flyway flyway;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AuthSessionMapper sessions;

    @Autowired
    private AuthRefreshTokenMapper refreshTokens;

    @Autowired
    private AuthSessionPersistence persistence;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void migrationConstraintsAtomicRotationAndPostgresRestartPersistence() throws Exception {
        assertThat(flyway.info().applied())
                .filteredOn(migration -> migration.getVersion() != null)
                .extracting(MigrationInfo::getVersion)
                .extracting(MigrationVersion::getVersion)
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13");

        long userId = insertUser();
        AuthSession session = newSession(userId);
        AuthRefreshToken first = newToken(session.getId(), 1, hash('a'), session.getAbsoluteExpiresAt().minusDays(1));
        persistence.createSession(session, first);

        AuthSession storedSession = sessions.selectById(session.getId());
        AuthRefreshToken storedFirst = refreshTokens.selectById(first.getId());
        assertThat(storedSession.getRotationCounter()).isEqualTo(1L);
        assertThat(storedSession.getCreatedAt()).isNotNull();
        assertThat(storedSession.getLastActivityAt()).isNotNull();
        assertThat(storedFirst.getTokenHash()).isEqualTo(hash('a'));
        assertThat(storedFirst.getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(storedFirst.getCreatedAt()).isNotNull();

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        AuthRefreshToken invalidSuccessor = newToken(session.getId(), 2, hash('b'), session.getAbsoluteExpiresAt().plusDays(1));
        assertThatThrownBy(() -> persistence.rotateRefreshToken(userId, session.getId(), first.getTokenHash(),
                now, invalidSuccessor)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(sessions.selectById(session.getId()).getRotationCounter()).isEqualTo(1L);

        AuthRefreshToken second = newToken(session.getId(), 2, hash('b'), session.getAbsoluteExpiresAt().minusHours(1));
        assertThat(persistence.rotateRefreshToken(userId, session.getId(), first.getTokenHash(),
                now, second)).isEqualTo(AuthSessionPersistence.RotationResult.ROTATED);
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.USED);
        assertThat(refreshTokens.selectById(first.getId()).getReplacedById()).isEqualTo(second.getId());
        assertThat(refreshTokens.selectById(second.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(sessions.selectById(session.getId()).getRotationCounter()).isEqualTo(2L);
        assertThat(persistence.rotateRefreshToken(userId, session.getId(), first.getTokenHash(),
                now, newToken(session.getId(), 3, hash('c'), session.getAbsoluteExpiresAt().minusMinutes(1))))
                .isEqualTo(AuthSessionPersistence.RotationResult.REUSED);

        AuthSession anotherSession = newSession(userId);
        AuthRefreshToken anotherFirst = newToken(anotherSession.getId(), 1, hash('d'), anotherSession.getAbsoluteExpiresAt().minusDays(1));
        persistence.createSession(anotherSession, anotherFirst);

        AuthRefreshToken duplicateHash = newToken(anotherSession.getId(), 2, first.getTokenHash(),
                anotherSession.getAbsoluteExpiresAt().minusHours(1));
        duplicateHash.setState(AuthRefreshToken.REVOKED);
        duplicateHash.setCreatedAt(sessions.selectById(anotherSession.getId()).getCreatedAt());
        duplicateHash.setRevokedAt(OffsetDateTime.now(ZoneOffset.UTC));
        assertThatThrownBy(() -> refreshTokens.insert(duplicateHash))
                .isInstanceOf(DataIntegrityViolationException.class);

        AuthRefreshToken inconsistentState = newToken(anotherSession.getId(), 2, hash('e'),
                anotherSession.getAbsoluteExpiresAt().minusHours(1));
        inconsistentState.setState(AuthRefreshToken.USED);
        assertThatThrownBy(() -> refreshTokens.insert(inconsistentState))
                .isInstanceOf(DataIntegrityViolationException.class);

        AuthSession expiredSession = newSession(userId);
        OffsetDateTime oldTime = now.minusDays(3);
        expiredSession.setCreatedAt(oldTime);
        expiredSession.setLastActivityAt(oldTime);
        expiredSession.setAbsoluteExpiresAt(now.minusDays(1));
        AuthRefreshToken expiredToken = newToken(expiredSession.getId(), 1, hash('f'), now.minusHours(1));
        assertThatThrownBy(() -> persistence.createSession(expiredSession, expiredToken))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(sessions.selectById(expiredSession.getId())).isNull();

        AuthRefreshToken anotherSecond = newToken(anotherSession.getId(), 2, hash('0'), anotherSession.getAbsoluteExpiresAt().minusMinutes(1));
        assertThat(persistence.rotateRefreshToken(userId, anotherSession.getId(), anotherFirst.getTokenHash(),
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(1), anotherSecond))
                .isEqualTo(AuthSessionPersistence.RotationResult.ROTATED);
        AuthSession thirdSession = newSession(userId);
        AuthRefreshToken thirdFirst = newToken(thirdSession.getId(), 1, hash('1'), thirdSession.getAbsoluteExpiresAt().minusDays(1));
        persistence.createSession(thirdSession, thirdFirst);
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
            jdbc.update("""
                    UPDATE auth_refresh_token
                    SET state = 'USED', used_at = ?, replaced_by_id = ?
                    WHERE id = ?
                    """, OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(1), thirdFirst.getId(), anotherSecond.getId());
            jdbc.execute("SET CONSTRAINTS ALL IMMEDIATE");
        }))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema() " +
                "AND indexname IN ('idx_auth_session_user_active', 'idx_auth_session_absolute_expiry', " +
                "'uq_auth_refresh_token_one_active_per_session', 'idx_auth_refresh_token_session_history', " +
                "'idx_auth_refresh_token_expiry')", Integer.class)).isEqualTo(5);

        postgres.getDockerClient().restartContainerCmd(postgres.getContainerId()).exec();
        // Docker can assign a new host port on restart; Testcontainers caches its original mapping.
        var restarted = postgres.getDockerClient().inspectContainerCmd(postgres.getContainerId()).exec();
        assertThat(restarted.getState().getRunning()).isTrue();
        String restartedPort = restarted.getNetworkSettings().getPorts().getBindings()
                .get(com.github.dockerjava.api.model.ExposedPort.tcp(5432))[0].getHostPortSpec();
        JdbcTemplate afterRestart = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:postgresql://" + postgres.getHost() + ":" + restartedPort + "/" + postgres.getDatabaseName(),
                postgres.getUsername(), postgres.getPassword()));
        long readyDeadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (true) {
            try {
                afterRestart.queryForObject("SELECT 1", Integer.class);
                break;
            } catch (org.springframework.dao.DataAccessException notReady) {
                if (System.nanoTime() >= readyDeadline) {
                    throw notReady;
                }
                Thread.sleep(100);
            }
        }
        assertThat(afterRestart.queryForObject("SELECT rotation_counter FROM auth_session WHERE id = ?",
                Long.class, session.getId())).isEqualTo(2L);
        assertThat(afterRestart.queryForObject("SELECT count(*) FROM auth_refresh_token WHERE session_id = ?",
                Integer.class, session.getId())).isEqualTo(2);
        assertThat(afterRestart.queryForObject("SELECT state FROM auth_refresh_token WHERE id = ?",
                String.class, first.getId())).isEqualTo(AuthRefreshToken.USED);
        assertThat(afterRestart.queryForObject("SELECT state FROM auth_refresh_token WHERE id = ?",
                String.class, second.getId())).isEqualTo(AuthRefreshToken.ACTIVE);
    }

    private long insertUser() {
        return jdbc.queryForObject("""
                INSERT INTO app_user (username, password_hash) VALUES (?, ?) RETURNING id
                """, Long.class, "auth_session_" + UUID.randomUUID(), "$2a$10$" + "a".repeat(53));
    }

    private static AuthSession newSession(long userId) {
        AuthSession session = new AuthSession();
        session.setId(UUID.randomUUID());
        session.setUserId(userId);
        session.setAbsoluteExpiresAt(OffsetDateTime.now(ZoneOffset.UTC).plusDays(14));
        return session;
    }

    private static AuthRefreshToken newToken(UUID sessionId, long generation, String hash, OffsetDateTime expiresAt) {
        AuthRefreshToken token = new AuthRefreshToken();
        token.setId(UUID.randomUUID());
        token.setSessionId(sessionId);
        token.setTokenHash(hash);
        token.setHashVersion((short) 1);
        token.setGeneration(generation);
        token.setExpiresAt(expiresAt);
        token.setState(AuthRefreshToken.ACTIVE);
        return token;
    }

    private static String hash(char c) {
        return String.valueOf(c).repeat(64);
    }
}
