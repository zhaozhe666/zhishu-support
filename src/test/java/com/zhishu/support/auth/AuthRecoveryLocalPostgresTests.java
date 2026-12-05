package com.zhishu.support.auth;

import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import com.github.dockerjava.api.model.ExposedPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises a dedicated Docker database, or an explicitly supplied isolated local cluster. */
@EnabledIf("postgresAvailable")
class AuthRecoveryLocalPostgresTests {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    static boolean postgresAvailable() {
        return !System.getProperty("auth.test.pgDataRoot", "").isBlank()
                || (!PostgresTestTarget.localConfigured() && DockerClientFactory.instance().isDockerAvailable());
    }

    @Test
    void applicationAndPostgresRestartsPreserveUsedActiveAndRevokedStateAndOutageRejectsAuthentication() throws Exception {
        try (DatabaseTarget database = DatabaseTarget.open()) {
            verifyRecovery(database);
        }
    }

    private void verifyRecovery(DatabaseTarget database) throws Exception {
        AuthService.LoginResult first;
        AuthService.LoginResult current;
        AuthService.LoginResult revoked;
        UUID currentSession;
        UUID revokedSession;
        try (ConfigurableApplicationContext app = startApplication(database)) {
            AppUser user = user(app);
            AuthService auth = app.getBean(AuthService.class);
            first = auth.login(user.getUsername(), "recovery-test-password", null);
            current = auth.refresh(first.refreshCookieValue(), "192.0.2.200");
            revoked = auth.login(user.getUsername(), "recovery-test-password", null);
            revokedSession = app.getBean(JwtService.class).parseToken(revoked.response().accessToken()).sessionId();
            currentSession = app.getBean(JwtService.class).parseToken(current.response().accessToken()).sessionId();
            auth.logout(revoked.refreshCookieValue(), null);
            assertThat(businessRequest(app, current.response().accessToken()).statusCode()).isEqualTo(200);
            assertThat(businessRequest(app, revoked.response().accessToken()).statusCode()).isEqualTo(401);
        }

        // No Java application context survives this boundary.
        database.lifecycle("restart");
        try (ConfigurableApplicationContext app = startApplication(database)) {
            AuthSessionMapper sessions = app.getBean(AuthSessionMapper.class);
            AuthRefreshTokenMapper tokens = app.getBean(AuthRefreshTokenMapper.class);
            assertThat(sessions.selectById(currentSession).getRotationCounter()).isEqualTo(2L);
            assertThat(sessions.selectById(revokedSession).getRevokeReason()).isEqualTo("LOGOUT");
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(first.refreshCookieValue())).getState()).isEqualTo(AuthRefreshToken.USED);
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(current.refreshCookieValue())).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
            assertThat(tokens.findByHash(AuthService.hashRefreshToken(revoked.refreshCookieValue())).getState()).isEqualTo(AuthRefreshToken.REVOKED);
            assertThat(businessRequest(app, current.response().accessToken()).statusCode()).isEqualTo(200);
            assertThat(businessRequest(app, revoked.response().accessToken()).body()).contains("SESSION_REVOKED");

            database.lifecycle("stop");
            var unavailable = businessRequest(app, current.response().accessToken());
            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(unavailable.body()).contains("AUTH_TEMPORARY_FAILURE");
        } finally {
            // Docker can allocate a different host port on start. Close the old pool first;
            // the new application uses the freshly inspected binding instead of a cached port.
            database.ensureStarted();
        }
        try (ConfigurableApplicationContext app = startApplication(database)) {
            AuthSessionMapper sessions = app.getBean(AuthSessionMapper.class);
            assertThat(businessRequest(app, current.response().accessToken()).statusCode()).isEqualTo(200);
            // USED remains remembered after both restarts; its reuse commits revocation before reporting 401.
            try {
                app.getBean(AuthService.class).refresh(first.refreshCookieValue(), "192.0.2.200");
                throw new AssertionError("used RT was accepted after restart");
            } catch (com.zhishu.support.auth.exception.AuthException error) {
                assertThat(error.errorCode()).isEqualTo("REFRESH_INVALID");
            }
            assertThat(sessions.selectById(currentSession).getRevokeReason()).isEqualTo("REFRESH_TOKEN_REUSE");
            assertThat(businessRequest(app, current.response().accessToken()).body()).contains("SESSION_REVOKED");
        }
    }

    private ConfigurableApplicationContext startApplication(DatabaseTarget database) {
        String url = database.url;
        String username = database.username;
        String password = database.password;
        String schema = database.schema;
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).profiles("test").run(
                "--spring.profiles.active=test", "--server.port=0", "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + username, "--spring.datasource.password=" + password,
                "--spring.datasource.hikari.connection-timeout=1000", "--spring.datasource.hikari.validation-timeout=1000",
                "--spring.flyway.url=" + url, "--spring.flyway.user=" + username, "--spring.flyway.password=" + password,
                "--spring.flyway.schemas=" + schema, "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.baseline-on-migrate=" + database.local(), "--spring.flyway.baseline-version=12",
                "--app.jwt.secret=local-postgres-recovery-test-secret-0123456789abcdef",
                "--app.jwt.expiration-minutes=480", "--app.auth.session.absolute-lifetime=30d",
                "--app.auth.session.idle-lifetime=7d", "--app.auth.refresh-token.lifetime=7d",
                "--app.ticket.auto-close.enabled=false", "--app.admin-init.enabled=false");
    }

    private HttpResponse<String> businessRequest(ConfigurableApplicationContext app, String access) throws Exception {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/users/me"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + access).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private AppUser user(ConfigurableApplicationContext app) {
        AppUser user = new AppUser();
        user.setUsername("restart_" + UUID.randomUUID());
        user.setPasswordHash(app.getBean(PasswordEncoder.class).encode("recovery-test-password"));
        user.setStatus("ENABLED");
        app.getBean(AppUserMapper.class).insert(user);
        app.getBean(UserRoleMapper.class).bindRole(user.getId(), app.getBean(RoleMapper.class).findByCode("CUSTOMER").getId());
        return user;
    }

    private static final class DatabaseTarget implements AutoCloseable {
        private final PostgreSQLContainer container;
        private final java.nio.file.Path cluster;
        private final String username;
        private final String password;
        private final String schema;
        private String url;
        private boolean localStopped;

        private DatabaseTarget(PostgreSQLContainer container, java.nio.file.Path cluster,
                               String url, String username, String password, String schema) {
            this.container = container;
            this.cluster = cluster;
            this.url = url;
            this.username = username;
            this.password = password;
            this.schema = schema;
        }

        static DatabaseTarget open() throws Exception {
            if (!System.getProperty("auth.test.pgDataRoot", "").isBlank()) {
                java.nio.file.Path cluster = java.nio.file.Path.of(System.getProperty("auth.test.pgDataRoot")).toRealPath();
                java.nio.file.Path temp = java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
                String url = System.getProperty("auth.test.jdbcUrl", "");
                String schema = System.getProperty("auth.test.schema", "");
                if (!cluster.startsWith(temp) || !cluster.getFileName().toString().startsWith("zhishu-auth-step3-pg-")
                        || !url.startsWith("jdbc:postgresql://127.0.0.1:15440/")
                        || !schema.matches("auth_[a-zA-Z0-9_]+")) {
                    throw new IllegalArgumentException("PostgreSQL lifecycle acceptance requires an isolated temporary cluster");
                }
                return new DatabaseTarget(null, cluster, url,
                        System.getProperty("auth.test.username", "postgres"),
                        System.getProperty("auth.test.password", ""), schema);
            }

            PostgreSQLContainer container = new PostgreSQLContainer(
                    DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
            DatabaseTarget database = new DatabaseTarget(container, null, null,
                    container.getUsername(), container.getPassword(), "public");
            try {
                container.start();
                database.refreshDockerTarget();
                database.awaitReady();
                return database;
            } catch (Exception | Error failure) {
                container.close();
                throw failure;
            }
        }

        boolean local() { return cluster != null; }

        void lifecycle(String action) throws Exception {
            if (local()) {
                if (action.equals("stop")) localStopped = true;
                localPostgres(action);
                if (!action.equals("stop")) localStopped = false;
            } else {
                // These commands use only the ID of the dedicated container created above.
                var docker = DockerClientFactory.instance().client();
                switch (action) {
                    case "stop" -> docker.stopContainerCmd(container.getContainerId()).withTimeout(10).exec();
                    case "start" -> docker.startContainerCmd(container.getContainerId()).exec();
                    case "restart" -> docker.restartContainerCmd(container.getContainerId()).withTimeout(10).exec();
                    default -> throw new IllegalArgumentException("Unsupported PostgreSQL lifecycle action");
                }
                if (!action.equals("stop")) refreshDockerTarget();
            }
            if (!action.equals("stop")) awaitReady();
        }

        void ensureStarted() throws Exception {
            if (local()) {
                if (localStopped) lifecycle("start");
            } else {
                var state = DockerClientFactory.instance().client()
                        .inspectContainerCmd(container.getContainerId()).exec().getState();
                if (!Boolean.TRUE.equals(state.getRunning())) lifecycle("start");
                else {
                    refreshDockerTarget();
                    awaitReady();
                }
            }
        }

        private void refreshDockerTarget() {
            var inspected = DockerClientFactory.instance().client()
                    .inspectContainerCmd(container.getContainerId()).exec();
            var bindings = inspected.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432));
            if (bindings == null || bindings.length == 0) {
                throw new IllegalStateException("Dedicated PostgreSQL container has no current mapped port");
            }
            String host = container.getHost();
            if (host.contains(":")) host = "[" + host + "]";
            url = "jdbc:postgresql://" + host + ":" + bindings[0].getHostPortSpec() + "/" + container.getDatabaseName();
        }

        private void awaitReady() throws Exception {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            SQLException lastFailure = null;
            String probeUrl = url + (url.contains("?") ? "&" : "?") + "connectTimeout=1&socketTimeout=1";
            while (System.nanoTime() < deadline) {
                try (var connection = DriverManager.getConnection(probeUrl, username, password);
                     var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT 1")) {
                    if (result.next() && result.getInt(1) == 1) return;
                } catch (SQLException failure) {
                    lastFailure = failure;
                }
                Thread.sleep(200);
            }
            throw new IllegalStateException("Dedicated PostgreSQL database did not recover", lastFailure);
        }

        private void localPostgres(String action) throws Exception {
            var command = new java.util.ArrayList<>(java.util.List.of(System.getProperty("auth.test.pgCtl", "pg_ctl"),
                    "-D", cluster.toString(), "-m", "fast", "-w"));
            if (!action.equals("stop")) {
                command.addAll(java.util.List.of("-o", "-p 15440 -h 127.0.0.1", "-l", cluster.resolve("postgres.log").toString()));
            }
            command.add(action);
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("isolated PostgreSQL " + action + " timed out");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("isolated PostgreSQL " + action + " failed");
        }

        @Override
        public void close() throws Exception {
            if (local()) ensureStarted();
            else container.close();
        }
    }
}
