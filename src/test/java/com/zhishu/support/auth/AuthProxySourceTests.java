package com.zhishu.support.auth;

import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Actual servlet HTTP and PostgreSQL verify proxy trust is applied before rotation. */
@Testcontainers(disabledWithoutDocker = true)
class AuthProxySourceTests {
    private static final String ORIGIN = "http://proxy-client.invalid";
    private static final String PASSWORD = "isolated-proxy-test-password";
    private static final ObjectMapper JSON = new ObjectMapper();
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyExplicitlyTrustedProxySeparatesClientQuotas(boolean trustProxy) throws Exception {
        try (ConfigurableApplicationContext app = start(trustProxy)) {
            Client first = new Client(app);
            Client second = new Client(app);
            String firstSid = first.login(createUser(app));
            String secondSid = second.login(createUser(app));
            assertThat(first.refresh("203.0.113.1").statusCode()).isEqualTo(200);
            HttpResponse<String> overLimit = first.refresh("203.0.113.1");
            assertThat(overLimit.statusCode()).isEqualTo(429);
            assertThat(JSON.readTree(overLimit.body()).path("code").asString()).isEqualTo("AUTH_RATE_LIMITED");
            assertThat(overLimit.headers().firstValue("Retry-After")).isPresent();
            assertThat(rotations(app, firstSid)).isEqualTo(2L);

            HttpResponse<String> otherClient = second.refresh("203.0.113.2");
            assertThat(otherClient.statusCode()).isEqualTo(trustProxy ? 200 : 429);
            assertThat(rotations(app, secondSid)).isEqualTo(trustProxy ? 2L : 1L);
            // Without trust, changing XFF cannot create a fresh source quota even on another account.
            assertThat(first.refresh("198.51.100.99").statusCode()).isEqualTo(trustProxy ? 200 : 429);
            assertThat(rotations(app, firstSid)).isEqualTo(trustProxy ? 3L : 2L);
        }
    }

    private static long rotations(ConfigurableApplicationContext app, String sid) {
        return app.getBean(JdbcTemplate.class).queryForObject(
                "SELECT rotation_counter FROM auth_session WHERE id = CAST(? AS uuid)", Long.class, sid);
    }

    private static AppUser createUser(ConfigurableApplicationContext app) {
        AppUser user = new AppUser();
        user.setUsername("proxy_" + UUID.randomUUID());
        user.setPasswordHash(app.getBean(PasswordEncoder.class).encode(PASSWORD));
        user.setStatus("ENABLED");
        app.getBean(AppUserMapper.class).insert(user);
        return user;
    }

    private static ConfigurableApplicationContext start(boolean trustProxy) {
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).profiles("test").run(
                "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.flyway.url=" + postgres.getJdbcUrl(),
                "--spring.flyway.user=" + postgres.getUsername(), "--spring.flyway.password=" + postgres.getPassword(),
                "--app.jwt.secret=isolated-proxy-test-signing-secret-0123456789", "--app.jwt.expiration-minutes=480",
                "--app.auth.session.absolute-lifetime=30d", "--app.auth.session.idle-lifetime=7d", "--app.auth.refresh-token.lifetime=7d",
                "--app.auth.source.trusted-proxy-cidrs=" + (trustProxy ? "127.0.0.1/32" : ""),
                "--app.auth.refresh-rate-limit.source-requests=1", "--app.auth.refresh-rate-limit.account-requests=100",
                "--app.auth.refresh-rate-limit.session-requests=100", "--app.auth.refresh-rate-limit.window=1m",
                "--app.auth.cookie.refresh-name=proxy_refresh", "--app.auth.cookie.secure=false", "--app.auth.allowed-origins=" + ORIGIN,
                "--app.admin-init.enabled=false", "--app.ticket.auto-close.enabled=false",
                "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false");
    }

    private static final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(3)).build();
        private final String base;

        Client(ConfigurableApplicationContext app) {
            base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort();
        }

        String login(AppUser user) throws Exception {
            HttpResponse<String> login = post("/api/auth/login", null,
                    JSON.writeValueAsString(Map.of("username", user.getUsername(), "password", PASSWORD)));
            assertThat(login.statusCode()).isEqualTo(200);
            return SignedJWT.parse(JSON.readTree(login.body()).path("accessToken").asString())
                    .getJWTClaimsSet().getStringClaim("sid");
        }

        HttpResponse<String> refresh(String source) throws Exception {
            return post("/api/auth/refresh", source, "");
        }

        private HttpResponse<String> post(String path, String source, String body) throws Exception {
            HttpResponse<String> csrf = http.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(csrf.statusCode()).isEqualTo(200);
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").header("Origin", ORIGIN)
                    .header("X-XSRF-TOKEN", JSON.readTree(csrf.body()).path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (source != null) request.header("X-Forwarded-For", source);
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
