package com.zhishu.support.auth;

import com.zhishu.support.auth.config.AuthSessionCleanupProperties;
import com.zhishu.support.auth.persistence.AuthSessionCleanupMapper;
import com.zhishu.support.auth.service.AuthSessionCleanupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.profiles.active=test", "app.auth.cleanup.enabled=false", "app.auth.cleanup.batch-size=2",
        "app.ticket.auto-close.enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
class AuthSessionCleanupTests {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired AuthSessionCleanupMapper mapper;
    @Autowired AuthSessionCleanupService cleanup;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach void clearFixtures() {
        jdbc.execute("TRUNCATE auth_refresh_token, auth_session");
    }

    @Test void keepsWholeChainUntilRetentionExpiresThenDeletesAllGenerationsAndCanRepeat() {
        OffsetDateTime now = databaseNow();
        UUID retained = chain(now.minusHours(23).minusMinutes(59), false);
        UUID expired = chain(now.minusHours(24).minusMinutes(1), false);
        UUID revokedButNotAbsolutelyExpired = chain(now.plusDays(2), true);

        assertThat(cleanup.cleanBatch()).isEqualTo(1);
        assertThat(sessionCount(expired)).isZero();
        assertThat(tokenCount(expired)).isZero();
        assertThat(sessionCount(retained)).isOne();
        assertThat(tokenCount(retained)).isEqualTo(2);
        assertThat(sessionCount(revokedButNotAbsolutelyExpired)).isOne();
        assertThat(tokenCount(revokedButNotAbsolutelyExpired)).isEqualTo(2);
        assertThat(cleanup.cleanBatch()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_token r LEFT JOIN auth_session s ON s.id=r.session_id WHERE s.id IS NULL", Integer.class))
                .isZero();
    }

    @Test void exactTwentyFourHourCutoffIsEligibleAndOneMicrosecondBeforeItIsNot() {
        OffsetDateTime expiry = databaseNow().minusHours(24).minusSeconds(1);
        UUID id = chain(expiry, false);
        Long userId = owner(id);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(mapper.lockOwner(userId)).isEqualTo(userId);
            assertThat(mapper.lockRetainedOutSession(id, userId, expiry.minusNanos(1_000))).isNull();
            assertThat(mapper.lockRetainedOutSession(id, userId, expiry)).isEqualTo(id);
            assertThat(mapper.deleteWholeChain(id, userId, expiry)).isOne();
        });
        assertThat(sessionCount(id)).isZero();
        assertThat(tokenCount(id)).isZero();
    }

    @Test void oneInvocationIsBoundedAndLaterInvocationsContinueWithoutChangingUsers() {
        OffsetDateTime expired = databaseNow().minusDays(2);
        for (int i = 0; i < 5; i++) chain(expired, false);
        int userCount = jdbc.queryForObject("SELECT count(*) FROM app_user", Integer.class);
        assertThat(cleanup.cleanBatch()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session", Integer.class)).isEqualTo(3);
        assertThat(cleanup.cleanBatch()).isEqualTo(2);
        assertThat(cleanup.cleanBatch()).isEqualTo(1);
        assertThat(cleanup.cleanBatch()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user", Integer.class)).isEqualTo(userCount);
    }

    @Test void busyUserOrSessionIsSkippedAndRevisitedAfterTheLockIsReleased() throws Exception {
        UUID id = chain(databaseNow().minusDays(2), false);
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            connection.setAutoCommit(false);
            try (var locked = connection.prepareStatement("SELECT id FROM app_user WHERE id=? FOR NO KEY UPDATE")) {
                locked.setLong(1, owner(id));
                locked.executeQuery().close();
                assertThat(cleanup.cleanBatch()).isZero();
                assertThat(tokenCount(id)).isEqualTo(2);
            }
            connection.rollback();
            try (var locked = connection.prepareStatement("SELECT id FROM auth_session WHERE id=? FOR UPDATE")) {
                locked.setObject(1, id);
                locked.executeQuery().close();
                assertThat(cleanup.cleanBatch()).isZero();
                assertThat(sessionCount(id)).isOne();
            }
            connection.rollback();
        }
        assertThat(cleanup.cleanBatch()).isOne();
        assertThat(tokenCount(id)).isZero();
    }

    @Test void failedDeleteRollsBackTheBatchIncludingCascadedHistory() {
        chain(databaseNow().minusDays(2), false);
        UUID second = chain(databaseNow().minusDays(2), false);
        jdbc.execute("""
                CREATE FUNCTION reject_cleanup_test_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF OLD.id = '%s'::uuid THEN RAISE EXCEPTION 'forced cleanup failure'; END IF; RETURN OLD; END; $$
                """.formatted(second));
        jdbc.execute("CREATE TRIGGER reject_cleanup_test_delete BEFORE DELETE ON auth_session FOR EACH ROW EXECUTE FUNCTION reject_cleanup_test_delete()");
        try {
            assertThatThrownBy(cleanup::cleanBatch).isInstanceOf(DataAccessException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session", Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_token", Integer.class)).isEqualTo(4);
        } finally {
            jdbc.execute("DROP TRIGGER reject_cleanup_test_delete ON auth_session");
            jdbc.execute("DROP FUNCTION reject_cleanup_test_delete()");
        }
        assertThat(cleanup.cleanBatch()).isEqualTo(2);
    }

    @Test void batchLimitsRejectInvalidConfigurationAndDefaultIsOneHundred() {
        assertThat(new AuthSessionCleanupProperties(100).batchSize()).isEqualTo(100);
        assertThatThrownBy(() -> new AuthSessionCleanupProperties(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSessionCleanupProperties(1_001)).isInstanceOf(IllegalArgumentException.class);
        assertThat(mapper.retentionCutoff()).isBefore(databaseNow().minusHours(24).plusSeconds(1));
    }

    private UUID chain(OffsetDateTime absoluteExpiry, boolean revoked) {
        return new TransactionTemplate(transactions).execute(status -> {
            long owner = jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id",
                    Long.class, "cleanup-" + UUID.randomUUID(), "$2a$10$" + "a".repeat(53));
            UUID id = UUID.randomUUID();
            OffsetDateTime created = absoluteExpiry.minusDays(30);
            jdbc.update("""
                    INSERT INTO auth_session(id,user_id,created_at,last_activity_at,absolute_expires_at,revoked_at,revoke_reason,rotation_counter)
                    VALUES (?,?,?,?,?,?,?,2)
                    """, id, owner, created, created, absoluteExpiry, revoked ? created.plusDays(1) : null,
                    revoked ? "TEST_LOGOUT" : null);
            // Historical fixture loader only: bypass the insert guard against expired chains.
            // The FK/check constraints stay enabled and are forced before committing fixtures.
            jdbc.execute("ALTER TABLE auth_refresh_token DISABLE TRIGGER trg_auth_refresh_token_before_insert");
            try {
                UUID first = UUID.randomUUID();
                UUID second = UUID.randomUUID();
                jdbc.update("""
                        INSERT INTO auth_refresh_token(id,session_id,token_hash,hash_version,generation,created_at,expires_at,state,used_at,replaced_by_id)
                        VALUES (?,?,?,1,1,?,?,'USED',?,?)
                        """, first, id, first.toString().replace("-", "").repeat(2), created, absoluteExpiry,
                        created.plusHours(1), second);
                jdbc.update("""
                        INSERT INTO auth_refresh_token(id,session_id,token_hash,hash_version,generation,created_at,expires_at,state,revoked_at)
                        VALUES (?,?,?,1,2,?,?,?,?)
                        """, second, id, second.toString().replace("-", "").repeat(2), created.plusHours(1),
                        absoluteExpiry, revoked ? "REVOKED" : "ACTIVE", revoked ? created.plusDays(1) : null);
                jdbc.execute("SET CONSTRAINTS ALL IMMEDIATE");
            } finally {
                jdbc.execute("ALTER TABLE auth_refresh_token ENABLE TRIGGER trg_auth_refresh_token_before_insert");
            }
            return id;
        });
    }

    private OffsetDateTime databaseNow() { return jdbc.queryForObject("SELECT statement_timestamp()", OffsetDateTime.class); }
    private long owner(UUID id) { return jdbc.queryForObject("SELECT user_id FROM auth_session WHERE id=?", Long.class, id); }
    private int sessionCount(UUID id) { return jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE id=?", Integer.class, id); }
    private int tokenCount(UUID id) { return jdbc.queryForObject("SELECT count(*) FROM auth_refresh_token WHERE session_id=?", Integer.class, id); }
}
