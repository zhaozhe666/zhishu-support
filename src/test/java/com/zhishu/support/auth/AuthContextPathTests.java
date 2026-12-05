package com.zhishu.support.auth;

import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real servlet containers prove matching is relative to context and agrees with MVC routes. */
@Testcontainers(disabledWithoutDocker = true)
class AuthContextPathTests {
    private static final String ORIGIN = "http://context-path-client.invalid";
    private static final String PASSWORD = "isolated-context-path-password";
    private static final ObjectMapper JSON = new ObjectMapper();
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @ParameterizedTest
    @ValueSource(strings = {"", "/support"})
    void loginRefreshLogoutAndBearerOnlyBusinessWorkInEachServletContext(String context) throws Exception {
        try (ConfigurableApplicationContext app = start(context)) {
            AppUser owner = createUser(app);
            Client client = new Client(app, context);
            HttpResponse<String> login = client.post("/api/auth/login", client.csrf(), ORIGIN, null,
                    JSON.writeValueAsString(java.util.Map.of("username", owner.getUsername(), "password", PASSWORD)));
            assertThat(login.statusCode()).isEqualTo(200);
            String firstJwt = JSON.readTree(login.body()).path("accessToken").asString();
            String sid = SignedJWT.parse(firstJwt).getJWTClaimsSet().getStringClaim("sid");
            assertThat(sid).isNotBlank();

            assertThat(client.get("/api/users/me", null).statusCode()).isEqualTo(401);
            assertThat(client.get("/api/users/me", firstJwt).statusCode()).isEqualTo(200);
            // An unrelated/expired bearer must not turn a public cookie-auth endpoint into business auth.
            HttpResponse<String> refresh = client.post("/api/auth/refresh", client.csrf(), ORIGIN, "invalid-jwt", "");
            assertThat(refresh.statusCode()).isEqualTo(200);
            String nextJwt = JSON.readTree(refresh.body()).path("accessToken").asString();
            assertThat(SignedJWT.parse(nextJwt).getJWTClaimsSet().getStringClaim("sid")).isEqualTo(sid);
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT rotation_counter FROM auth_session WHERE id = CAST(? AS uuid)", Long.class, sid)).isEqualTo(2L);
            HttpResponse<String> logout = client.post("/api/auth/logout", client.csrf(), ORIGIN, nextJwt, "");
            assertThat(logout.statusCode()).isEqualTo(204);
            assertThat(logout.headers().firstValue("X-Auth-Session-Revoked")).contains("true");
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT revoked_at IS NOT NULL FROM auth_session WHERE id = CAST(? AS uuid)", Boolean.class, sid)).isTrue();
            HttpResponse<String> after = client.get("/api/users/me", nextJwt);
            assertThat(after.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(after.body()).path("code").asString()).isEqualTo("SESSION_REVOKED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/support"})
    void everyMvcAuthMutationRequiresOriginAndCsrfAndAliasesCannotBypass(String context) throws Exception {
        try (ConfigurableApplicationContext app = start(context)) {
            AppUser owner = createUser(app);
            Client client = new Client(app, context);
            long before = sessionCount(app, owner.getId());
            String body = JSON.writeValueAsString(java.util.Map.of("username", owner.getUsername(), "password", PASSWORD));
            for (String path : List.of("/api/auth/login", "/api/auth/refresh", "/api/auth/logout", "/api/auth/forget-local")) {
                assertCsrfRejected(client.post(path, null, null, null, body));
                assertCsrfRejected(client.post(path, client.csrf(), null, null, body));
                assertCsrfRejected(client.post(path, client.csrf(), "https://untrusted.invalid", null, body));
                assertCsrfRejected(client.post(path, null, ORIGIN, null, body));
                assertCsrfRejected(client.post(path, "wrong", ORIGIN, null, body));
                assertCsrfRejected(client.post(path + "?ignored=query", null, null, null, body));
            }
            assertThat(sessionCount(app, owner.getId())).isEqualTo(before);

            var login = app.getBean(AuthService.class).login(owner.getUsername(), PASSWORD, null);
            // MVC does not register trailing slash aliases. Do not strip or invent one in auth matching.
            long afterLogin = sessionCount(app, owner.getId());
            for (String path : List.of("/api/auth/login/", "/api/auth/refresh/", "/api/auth/logout/", "/api/auth/forget-local/")) {
                HttpResponse<String> response = client.post(path, null, null, login.response().accessToken(), body);
                assertThat(response.statusCode()).isEqualTo(404);
            }
            assertThat(client.get("/api/auth/login", null).statusCode()).isEqualTo(405);
            assertThat(sessionCount(app, owner.getId())).isEqualTo(afterLogin);
            assertThat(client.get("/api/users/me", login.response().accessToken()).statusCode()).isEqualTo(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/support"})
    void explicitLocalClearRemovesCookieButDoesNotClaimServerRevocation(String context) throws Exception {
        try (ConfigurableApplicationContext app = start(context)) {
            AppUser owner = createUser(app);
            Client client = new Client(app, context);
            String body = JSON.writeValueAsString(java.util.Map.of("username", owner.getUsername(), "password", PASSWORD));
            var login = client.post("/api/auth/login", client.csrf(), ORIGIN, null, body);
            assertThat(login.statusCode()).isEqualTo(200);
            String access = JSON.readTree(login.body()).path("accessToken").asString();
            String sid = SignedJWT.parse(access).getJWTClaimsSet().getStringClaim("sid");
            String previousCsrf = client.csrf();

            var cleared = client.post("/api/auth/forget-local", previousCsrf, ORIGIN, "invalid-jwt", "");
            assertThat(cleared.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(cleared.body()).path("localCredentialsCleared").asBoolean()).isTrue();
            assertThat(JSON.readTree(cleared.body()).path("serverRevocationConfirmed").asBoolean()).isFalse();
            assertThat(cleared.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(cleared.headers().allValues("Set-Cookie"))
                    .anyMatch(cookie -> cookie.startsWith("context_refresh=;") && cookie.contains("Max-Age=0")
                            && cookie.contains("Path=/") && cookie.contains("HttpOnly"));
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT revoked_at IS NULL AND rotation_counter = 1 FROM auth_session WHERE id=CAST(? AS uuid)",
                    Boolean.class, sid)).isTrue();
            assertThat(client.get("/api/users/me", access).statusCode()).isEqualTo(200);
            assertThat(client.get("/api/users/me", null).statusCode()).isEqualTo(401);
            var anonymousLogout = client.post("/api/auth/logout", client.csrf(), ORIGIN, null, "");
            assertThat(anonymousLogout.statusCode()).isEqualTo(204);
            assertThat(anonymousLogout.headers().firstValue("X-Auth-Session-Revoked")).contains("false");
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT revoked_at IS NULL FROM auth_session WHERE id=CAST(? AS uuid)", Boolean.class, sid)).isTrue();
            assertThat(client.get("/api/users/me", access).statusCode()).isEqualTo(200);
            assertCsrfRejected(client.post("/api/auth/login", previousCsrf, ORIGIN, null, body));
            assertThat(client.post("/api/auth/refresh", client.csrf(), ORIGIN, null, "").statusCode()).isEqualTo(401);
            assertThat(client.post("/api/auth/login", client.csrf(), ORIGIN, null, body).statusCode()).isEqualTo(200);
        }
    }

    private static void assertCsrfRejected(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(response.body()).path("code").asString()).isEqualTo("CSRF_INVALID");
        assertThat(response.headers().allValues("Set-Cookie"))
                .noneMatch(cookie -> cookie.startsWith("context_refresh="));
    }

    private static long sessionCount(ConfigurableApplicationContext app, long userId) {
        return app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM auth_session WHERE user_id = ?", Long.class, userId);
    }

    private static AppUser createUser(ConfigurableApplicationContext app) {
        AppUser owner = new AppUser();
        owner.setUsername("context_" + UUID.randomUUID());
        owner.setPasswordHash(app.getBean(PasswordEncoder.class).encode(PASSWORD));
        owner.setStatus("ENABLED");
        app.getBean(AppUserMapper.class).insert(owner);
        app.getBean(UserRoleMapper.class).bindRole(owner.getId(), app.getBean(RoleMapper.class).findByCode("CUSTOMER").getId());
        return owner;
    }

    private static ConfigurableApplicationContext start(String context) {
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).profiles("test").run(
                "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=0",
                "--server.servlet.context-path=" + context,
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.flyway.url=" + postgres.getJdbcUrl(),
                "--spring.flyway.user=" + postgres.getUsername(), "--spring.flyway.password=" + postgres.getPassword(),
                "--app.jwt.secret=isolated-context-test-signing-secret-0123456789", "--app.jwt.expiration-minutes=480",
                "--app.auth.session.absolute-lifetime=30d", "--app.auth.session.idle-lifetime=7d", "--app.auth.refresh-token.lifetime=7d",
                "--app.auth.cookie.refresh-name=context_refresh", "--app.auth.cookie.secure=false", "--app.auth.allowed-origins=" + ORIGIN,
                "--app.admin-init.enabled=false", "--app.ticket.auto-close.enabled=false",
                "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false");
    }

    private static final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(3)).build();
        private final String base;
        Client(ConfigurableApplicationContext app, String context) {
            base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort() + context;
        }
        String csrf() throws Exception {
            HttpResponse<String> response = get("/api/auth/csrf", null);
            assertThat(response.statusCode()).isEqualTo(200);
            return JSON.readTree(response.body()).path("token").asString();
        }
        HttpResponse<String> get(String path, String bearer) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10)).GET();
            if (bearer != null) request.header("Authorization", "Bearer " + bearer);
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> post(String path, String csrf, String origin, String bearer, String body) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            if (csrf != null) request.header("X-XSRF-TOKEN", csrf);
            if (origin != null) request.header("Origin", origin);
            if (bearer != null) request.header("Authorization", "Bearer " + bearer);
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
