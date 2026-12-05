package com.zhishu.support.auth;

import com.github.dockerjava.api.model.ExposedPort;
import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Actual V12 upgrade and binary pg_dump/pg_restore exercise on dedicated disposable databases. */
@Testcontainers(disabledWithoutDocker = true)
class AuthUpgradeRecoveryTests {
    private static final String PASSWORD = "isolated-upgrade-test-password";
    private static final String ORIGIN = "http://auth-upgrade-test.invalid";
    private static final ObjectMapper JSON = new ObjectMapper();
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void v12UpgradeRejectsLegacyTokensUsingTheActualConfiguredLifetimeAndRestartKeepsSessionState() throws Exception {
        Database source = createV12Database("upgrade");
        String signingKey = randomKey();
        String oldAccess;
        AuthService.LoginResult first;
        AuthService.LoginResult current;
        AuthService.LoginResult revoked;
        UUID currentSid;
        UUID revokedSid;
        try (ConfigurableApplicationContext app = start(source, signingKey, 47)) {
            assertThat(app.getBean(Flyway.class).info().current().getVersion().getVersion()).isEqualTo("13");
            assertBusinessRows(source);
            JwtService jwt = app.getBean(JwtService.class);
            // Read the actual application configuration, deliberately different from code/default 480.
            assertThat(jwt.expirationMinutes()).isEqualTo(47);
            oldAccess = jwt.issueToken(source.user, List.of("CUSTOMER"));
            var oldClaims = SignedJWT.parse(oldAccess).getJWTClaimsSet();
            assertThat(Duration.between(oldClaims.getIssueTime().toInstant(), oldClaims.getExpirationTime().toInstant()).toSeconds())
                    .isBetween(Duration.ofMinutes(jwt.expirationMinutes()).toSeconds() - 1,
                            Duration.ofMinutes(jwt.expirationMinutes()).toSeconds());
            assertThat(oldClaims.getStringClaim("sid")).isNull();
            assertThat(business(app, oldAccess).statusCode()).isEqualTo(401);
            assertThat(business(app, oldAccess).body()).contains("ACCESS_TOKEN_INVALID");
            var legacyRefresh = refresh(app, null, oldAccess);
            assertThat(legacyRefresh.statusCode()).isEqualTo(401);
            assertThat(legacyRefresh.body()).contains("REFRESH_INVALID");
            assertThat(source.jdbc().queryForObject("SELECT count(*) FROM auth_session", Long.class)).isZero();

            AuthService auth = app.getBean(AuthService.class);
            first = auth.login(source.user.getUsername(), PASSWORD, null);
            current = auth.refresh(first.refreshCookieValue(), "192.0.2.130");
            currentSid = jwt.parseToken(current.response().accessToken()).sessionId();
            revoked = auth.login(source.user.getUsername(), PASSWORD, null);
            revokedSid = jwt.parseToken(revoked.response().accessToken()).sessionId();
            auth.logout(revoked.refreshCookieValue(), null);
            assertThat(business(app, current.response().accessToken()).statusCode()).isEqualTo(200);
        }

        postgres.getDockerClient().restartContainerCmd(postgres.getContainerId()).withTimeout(10).exec();
        source = source.afterContainerRestart();
        source.awaitReady();
        try (ConfigurableApplicationContext app = start(source, signingKey, 47)) {
            assertBusinessRows(source);
            var sessions = app.getBean(AuthSessionMapper.class);
            var tokens = app.getBean(AuthRefreshTokenMapper.class);
            assertThat(sessions.selectById(currentSid).getRotationCounter()).isEqualTo(2L);
            assertThat(sessions.selectById(revokedSid).getRevokeReason()).isEqualTo("LOGOUT");
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(first.refreshCookieValue())).getState())
                    .isEqualTo(AuthRefreshToken.USED);
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(current.refreshCookieValue())).getState())
                    .isEqualTo(AuthRefreshToken.ACTIVE);
            assertThat(business(app, current.response().accessToken()).statusCode()).isEqualTo(200);
            assertThat(business(app, revoked.response().accessToken()).body()).contains("SESSION_REVOKED");
            assertThat(business(app, oldAccess).body()).contains("ACCESS_TOKEN_INVALID");
        }
        System.out.println("AUTH_UPGRADE_ACCEPTANCE V12->V13; actualLegacyLifetimeMinutes=47; legacyJWT=401; bearerOnlyRefresh=401; restartState=retained");
    }

    @Test
    void actualBackupRestoreInvalidatesRestoredRefreshChainsBeforeTrafficAndKeyRotationRejectsOldJwt() throws Exception {
        Database source = createV12Database("backup");
        String oldKey = randomKey();
        AuthService.LoginResult first;
        AuthService.LoginResult current;
        AuthService.LoginResult revokedBeforeBackup;
        AuthService.LoginResult revokedAfterBackup;
        UUID liveSid;
        UUID revokedAfterSid;
        try (ConfigurableApplicationContext app = start(source, oldKey, 480)) {
            var auth = app.getBean(AuthService.class);
            var jwt = app.getBean(JwtService.class);
            first = auth.login(source.user.getUsername(), PASSWORD, null);
            current = auth.refresh(first.refreshCookieValue(), "192.0.2.131");
            liveSid = jwt.parseToken(current.response().accessToken()).sessionId();
            revokedBeforeBackup = auth.login(source.user.getUsername(), PASSWORD, null);
            auth.logout(revokedBeforeBackup.refreshCookieValue(), null);
            revokedAfterBackup = auth.login(source.user.getUsername(), PASSWORD, null);
            revokedAfterSid = jwt.parseToken(revokedAfterBackup.response().accessToken()).sessionId();
        }
        // All application writers are stopped. The binary archive stays inside this disposable container.
        String archive = "/tmp/auth-restore-" + UUID.randomUUID() + ".dump";
        exec("pg_dump", "-U", postgres.getUsername(), "-Fc", "-f", archive, source.name);
        try {
            try (ConfigurableApplicationContext app = start(source, oldKey, 480)) {
                app.getBean(AuthService.class).logout(revokedAfterBackup.refreshCookieValue(), null);
                assertThat(business(app, revokedAfterBackup.response().accessToken()).body()).contains("SESSION_REVOKED");
            }

            Database restored = createDatabase("restored", source.user);
            exec("pg_restore", "-U", postgres.getUsername(), "-d", restored.name,
                    "--exit-on-error", "--single-transaction", "--no-owner", "--no-privileges", archive);
            assertBusinessRows(restored);
            assertThat(restored.jdbc().queryForObject("SELECT revoked_at IS NULL FROM auth_session WHERE id = ?",
                    Boolean.class, revokedAfterSid)).isTrue();
            assertThat(source.jdbc().queryForObject("SELECT revoked_at IS NOT NULL FROM auth_session WHERE id = ?",
                    Boolean.class, revokedAfterSid)).isTrue();
            assertThat(restored.jdbc().queryForObject("SELECT count(*) FROM auth_refresh_token WHERE state = 'USED'", Long.class))
                    .isEqualTo(1L);

            // Prove key rotation alone does not change a stored opaque refresh credential.
            assertThat(restored.jdbc().queryForObject("SELECT state FROM auth_refresh_token WHERE token_hash = ?",
                    String.class, AuthService.hashRefreshToken(current.refreshCookieValue()))).isEqualTo("ACTIVE");
            String invalidation = Files.readString(Path.of("scripts/sql/auth-restore-invalidate.sql"));
            restored.jdbc().execute(invalidation);
            List<String> revokedSnapshot = restored.jdbc().queryForList(
                    "SELECT id::text || ':' || revoked_at::text || ':' || revoke_reason FROM auth_session ORDER BY id", String.class);
            restored.jdbc().execute(invalidation);
            assertThat(restored.jdbc().queryForList(
                    "SELECT id::text || ':' || revoked_at::text || ':' || revoke_reason FROM auth_session ORDER BY id", String.class))
                    .isEqualTo(revokedSnapshot);
            assertThat(restored.jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL", Long.class)).isZero();
            assertThat(restored.jdbc().queryForObject("SELECT count(*) FROM auth_refresh_token WHERE state = 'ACTIVE'", Long.class)).isZero();
            assertThat(restored.jdbc().queryForObject("SELECT count(*) FROM auth_refresh_token WHERE state = 'USED'", Long.class)).isEqualTo(1L);

            try (ConfigurableApplicationContext app = start(restored, randomKey(), 480)) {
                assertThat(business(app, current.response().accessToken()).body()).contains("ACCESS_TOKEN_INVALID");
                assertThat(business(app, revokedAfterBackup.response().accessToken()).statusCode()).isEqualTo(401);
                for (String oldRefresh : List.of(first.refreshCookieValue(), current.refreshCookieValue(),
                        revokedBeforeBackup.refreshCookieValue(), revokedAfterBackup.refreshCookieValue())) {
                    var response = refresh(app, oldRefresh, null);
                    assertThat(response.statusCode()).isEqualTo(401);
                    assertThat(response.body()).contains("REFRESH_INVALID");
                }
                // Even a freshly signed JWT pointing at restored historical sid is denied by DB state.
                var jwt = app.getBean(JwtService.class);
                String signedAgain = jwt.issueAccessToken(restored.user, List.of("CUSTOMER"), liveSid, Instant.now().plusSeconds(600));
                assertThat(business(app, signedAgain).body()).contains("SESSION_REVOKED");
                var fresh = app.getBean(AuthService.class).login(restored.user.getUsername(), PASSWORD, null);
                assertThat(business(app, fresh.response().accessToken()).statusCode()).isEqualTo(200);
                assertThat(refresh(app, fresh.refreshCookieValue(), null).statusCode()).isEqualTo(200);
                assertBusinessRows(restored);
            }
            System.out.println("AUTH_RESTORE_ACCEPTANCE pg_dump+pg_restore=actual; restoredSnapshotPrecedesLogout=true; offlineInvalidation=idempotent; keyRotated=true; historicalJWT+RT=401; passwordLogin=200");
        } finally {
            exec("rm", "-f", archive);
        }
    }

    private Database createV12Database(String label) {
        Database database = createDatabase(label, null);
        var flyway = Flyway.configure().dataSource(database.url, postgres.getUsername(), postgres.getPassword()).target("12").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(12);
        var jdbc = database.jdbc();
        String username = "upgrade_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long userId = jdbc.queryForObject("INSERT INTO app_user(username,password_hash) VALUES (?,?) RETURNING id", Long.class,
                username, new BCryptPasswordEncoder().encode(PASSWORD));
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT ?,id FROM role WHERE code='CUSTOMER'", userId);
        jdbc.update("""
                INSERT INTO ticket(product,category,title,description,priority,customer_id)
                VALUES ('upgrade-product','USAGE_QUESTION','before-v13','preserved-business-data','MEDIUM',?)
                """, userId);
        AppUser user = new AppUser();
        user.setId(userId);
        user.setUsername(username);
        user.setStatus("ENABLED");
        return new Database(database.name, database.url, user);
    }

    private Database createDatabase(String label, AppUser user) {
        String name = "auth_" + label + "_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(jdbcUrl(postgres.getDatabaseName()), postgres.getUsername(), postgres.getPassword()))
                .execute("CREATE DATABASE " + name);
        return new Database(name, jdbcUrl(name), user);
    }

    private static String jdbcUrl(String name) {
        var inspected = postgres.getDockerClient().inspectContainerCmd(postgres.getContainerId()).exec();
        String port = inspected.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432))[0].getHostPortSpec();
        return "jdbc:postgresql://" + postgres.getHost() + ":" + port + "/" + name;
    }

    private ConfigurableApplicationContext start(Database database, String key, int expirationMinutes) {
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).profiles("test").run(
                "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + database.url, "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.flyway.url=" + database.url,
                "--spring.flyway.user=" + postgres.getUsername(), "--spring.flyway.password=" + postgres.getPassword(),
                "--app.jwt.secret=" + key, "--app.jwt.expiration-minutes=" + expirationMinutes,
                "--app.auth.session.absolute-lifetime=30d", "--app.auth.session.idle-lifetime=7d",
                "--app.auth.refresh-token.lifetime=7d", "--app.auth.allowed-origins=" + ORIGIN,
                "--app.auth.refresh-rate-limit.source-requests=100", "--app.auth.refresh-rate-limit.account-requests=100",
                "--app.auth.refresh-rate-limit.session-requests=100", "--app.admin-init.enabled=false",
                "--app.ticket.auto-close.enabled=false", "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false");
    }

    private HttpResponse<String> business(ConfigurableApplicationContext app, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(app, "/api/users/me")).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> refresh(ConfigurableApplicationContext app, String refresh, String bearer) throws Exception {
        var csrf = http.send(HttpRequest.newBuilder(uri(app, "/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String value = JSON.readTree(csrf.body()).path("token").asString();
        var request = HttpRequest.newBuilder(uri(app, "/api/auth/refresh")).timeout(Duration.ofSeconds(10))
                .header("Origin", ORIGIN).header("X-XSRF-TOKEN", value)
                .header("Cookie", "XSRF-TOKEN=" + value + (refresh == null ? "" : "; __Host-zhishu_refresh=" + refresh));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return http.send(request.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(ConfigurableApplicationContext app, String path) {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static void assertBusinessRows(Database database) {
        assertThat(database.jdbc().queryForObject("SELECT description FROM ticket WHERE title='before-v13'", String.class))
                .isEqualTo("preserved-business-data");
        assertThat(database.jdbc().queryForObject("SELECT count(*) FROM user_role WHERE user_id=?", Long.class, database.user.getId()))
                .isEqualTo(1L);
    }

    private static String randomKey() { return UUID.randomUUID() + "-" + UUID.randomUUID(); }

    private static void exec(String... command) throws Exception {
        var result = postgres.execInContainer(command);
        assertThat(result.getExitCode()).as("isolated PostgreSQL command %s", command[0]).isZero();
    }

    private record Database(String name, String url, AppUser user) {
        JdbcTemplate jdbc() { return new JdbcTemplate(new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword())); }
        Database afterContainerRestart() { return new Database(name, jdbcUrl(name), user); }
        void awaitReady() throws Exception {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            SQLException last = null;
            while (System.nanoTime() < deadline) {
                try (var connection = DriverManager.getConnection(url + "?connectTimeout=1", postgres.getUsername(), postgres.getPassword())) {
                    if (connection.isValid(1)) return;
                } catch (SQLException error) { last = error; }
                Thread.sleep(100);
            }
            throw new IllegalStateException("Isolated PostgreSQL did not restart", last);
        }
    }
}
