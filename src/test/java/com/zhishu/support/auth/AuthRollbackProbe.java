package com.zhishu.support.auth;

import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Explicitly launched negative control for the actual archived pre-session application binary.
 * Never included in production or the normal JUnit test suite. Uses only its own disposable DB.
 */
public final class AuthRollbackProbe {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public static void main(String[] args) throws Exception {
        Path legacyJar = Path.of(System.getProperty("auth.rollback.legacyJar", "")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(legacyJar) || !legacyJar.getFileName().toString().endsWith(".jar")) {
            throw new IllegalArgumentException("Explicit archived legacy JAR required");
        }
        Path currentJar = Path.of(System.getProperty("auth.rollback.currentJar", "target/support-0.0.1-SNAPSHOT.jar"))
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(currentJar)) throw new IllegalArgumentException("Session-aware rollback JAR required");
        String signingKey = UUID.randomUUID() + "-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        String revokedToken;
        String username = "rollback_probe_" + UUID.randomUUID().toString().substring(0, 8);
        try (PostgreSQLContainer postgres = new PostgreSQLContainer(
                DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))) {
            postgres.start();
            try (ConfigurableApplicationContext app = current(postgres, signingKey)) {
                AppUser user = new AppUser();
                user.setUsername(username);
                user.setPasswordHash(app.getBean(PasswordEncoder.class).encode(password));
                user.setStatus("ENABLED");
                app.getBean(AppUserMapper.class).insert(user);
                app.getBean(UserRoleMapper.class).bindRole(user.getId(), app.getBean(RoleMapper.class).findByCode("CUSTOMER").getId());
                AuthService auth = app.getBean(AuthService.class);
                var login = auth.login(username, password, null);
                revokedToken = login.response().accessToken();
                requireStatus(business(port(app), revokedToken), 200, "current valid access");
                auth.logout(login.refreshCookieValue(), null);
                requireStatus(business(port(app), revokedToken), 401, "current revoked access");
            }

            int legacyPort;
            try (ServerSocket reservation = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
                legacyPort = reservation.getLocalPort();
            }
            Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            List<String> command = new ArrayList<>(List.of(java.toString(), "-jar", legacyJar.toString()));
            command.addAll(properties(postgres, signingKey));
            command.add("--server.port=" + legacyPort);
            // Deliberately bypass normal schema validation ONLY inside this negative control.
            // The deployment preflight must reject this binary before it is ever started.
            command.add("--spring.flyway.enabled=false");
            Process legacy = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                awaitReady(legacy, legacyPort);
                requireStatus(business(legacyPort, revokedToken), 200, "legacy negative control accepts revoked token");
            } finally {
                legacy.destroy();
                if (!legacy.waitFor(10, TimeUnit.SECONDS)) {
                    legacy.destroyForcibly();
                    legacy.waitFor(10, TimeUnit.SECONDS);
                }
            }
            List<String> rollbackCommand = new ArrayList<>(List.of(java.toString(), "-jar", currentJar.toString()));
            rollbackCommand.addAll(properties(postgres, signingKey));
            rollbackCommand.add("--server.port=" + legacyPort);
            Process rollback = new ProcessBuilder(rollbackCommand).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                awaitReady(rollback, legacyPort);
                requireStatus(business(legacyPort, revokedToken), 401, "session-aware rollback JAR rejects revoked token");
            } finally {
                rollback.destroy();
                if (!rollback.waitFor(10, TimeUnit.SECONDS)) {
                    rollback.destroyForcibly();
                    rollback.waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
        System.out.println("AUTH_ROLLBACK_NEGATIVE_CONTROL legacyAcceptedRevokedJWT=true; explicitFlywayBypass=true; sessionAwareRollbackJarRejected=true");
    }

    private static ConfigurableApplicationContext current(PostgreSQLContainer postgres, String key) {
        List<String> properties = properties(postgres, key);
        properties.add("--server.port=0");
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).profiles("test")
                .run(properties.toArray(String[]::new));
    }

    private static List<String> properties(PostgreSQLContainer postgres, String key) {
        return new ArrayList<>(List.of("--spring.profiles.active=test", "--server.address=127.0.0.1",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.flyway.url=" + postgres.getJdbcUrl(),
                "--spring.flyway.user=" + postgres.getUsername(), "--spring.flyway.password=" + postgres.getPassword(),
                "--app.jwt.secret=" + key, "--app.jwt.expiration-minutes=47",
                "--app.auth.session.absolute-lifetime=30d", "--app.auth.session.idle-lifetime=7d",
                "--app.auth.refresh-token.lifetime=7d", "--app.admin-init.enabled=false",
                "--app.ticket.auto-close.enabled=false", "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"));
    }

    private static int port(ConfigurableApplicationContext app) {
        return ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    private static HttpResponse<String> business(int port, String token) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/users/me"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void requireStatus(HttpResponse<?> response, int expected, String stage) {
        if (response.statusCode() != expected) {
            throw new AssertionError(stage + " status=" + response.statusCode() + ", expected=" + expected);
        }
    }

    private static void awaitReady(Process process, int port) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        while (System.nanoTime() < until) {
            if (!process.isAlive()) throw new IllegalStateException("Archived legacy process failed to start");
            try {
                var response = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health"))
                        .timeout(Duration.ofSeconds(1)).GET().build(), HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) return;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(200);
        }
        throw new IllegalStateException("Archived legacy process did not become ready");
    }
}
