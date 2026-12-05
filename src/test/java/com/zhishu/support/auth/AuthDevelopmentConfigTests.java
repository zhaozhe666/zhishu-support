package com.zhishu.support.auth;

import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs repository dev/compose configuration against a copied example, never the workspace .env. */
@Testcontainers(disabledWithoutDocker = true)
class AuthDevelopmentConfigTests {
    private static final String ORIGIN = "http://127.0.0.1:5173";
    private static final String PASSWORD = "isolated-configuration-test-password";
    private static final ObjectMapper JSON = new ObjectMapper();
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
    @TempDir Path temporary;

    @Test
    void freshExampleUsesTheDevelopmentOriginDefaultAndPasswordLoginWorks() throws Exception {
        Path config = isolatedConfig("dev");
        String example = Files.readString(Path.of(".env.example"), StandardCharsets.UTF_8);
        Properties values = new Properties();
        values.load(new java.io.StringReader(example));
        assertThat(values.getProperty("AUTH_ALLOWED_ORIGINS")).isNull();
        Path env = config.resolve("isolated.env");
        Files.writeString(env, example + "\nDB_URL=" + postgres.getJdbcUrl()
                + "\nDB_USERNAME=" + postgres.getUsername() + "\nDB_PASSWORD=" + postgres.getPassword()
                + "\nJWT_SECRET=isolated-copy-example-test-signing-key-0123456789\n", StandardCharsets.UTF_8);
        String dev = Files.readString(config.resolve("application-dev.yml"), StandardCharsets.UTF_8);
        dev = dev.replace("optional:file:./.env[.properties][encoding=UTF-8]",
                env.toUri() + "[.properties][encoding=UTF-8]");
        Files.writeString(config.resolve("application-dev.yml"), dev, StandardCharsets.UTF_8);

        try (ConfigurableApplicationContext app = start(config, "dev")) {
            assertThat(app.getEnvironment().getProperty("app.auth.allowed-origins")).contains(ORIGIN);
            assertThat(app.getEnvironment().getProperty("AUTH_ALLOWED_ORIGINS")).isNull();
            AppUser user = createUser(app);
            var response = login(app, user.getUsername());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).path("accessToken").asString()).isNotBlank();
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT count(*) FROM auth_session WHERE user_id = ?", Long.class, user.getId())).isEqualTo(1L);
        }
    }

    @Test
    void composeDoesNotInheritDevelopmentOriginsAndRequiresAnExplicitAllowedOrigin() throws Exception {
        Path config = isolatedConfig("compose");
        for (String origin : List.of("", ORIGIN)) {
            try (ConfigurableApplicationContext app = start(config, "compose",
                    "--AUTH_ALLOWED_ORIGINS=" + origin,
                    "--JWT_SECRET=isolated-compose-test-signing-key-0123456789",
                    "--DB_PASSWORD=" + postgres.getPassword(),
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword())) {
                assertThat(app.getEnvironment().getProperty("app.auth.allowed-origins")).isEqualTo(origin);
                AppUser user = createUser(app);
                var response = login(app, user.getUsername());
                assertThat(response.statusCode()).isEqualTo(origin.isEmpty() ? 403 : 200);
                if (origin.isEmpty()) {
                    assertThat(JSON.readTree(response.body()).path("code").asString()).isEqualTo("CSRF_INVALID");
                    assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                            "SELECT count(*) FROM auth_session WHERE user_id = ?", Long.class, user.getId())).isZero();
                }
            }
        }
    }

    private Path isolatedConfig(String profile) throws Exception {
        Path config = Files.createDirectories(temporary.resolve(profile));
        // Override config locations completely, so no default cwd/dev .env can be imported.
        for (String filename : List.of("application.yaml", "application-" + profile + ".yml")) {
            Files.copy(Path.of("src/main/resources", filename), config.resolve(filename));
        }
        return config;
    }

    private ConfigurableApplicationContext start(Path config, String profile, String... extra) {
        List<String> options = new ArrayList<>(List.of("--spring.profiles.active=" + profile,
                "--spring.config.location=" + config.toUri(), "--server.address=127.0.0.1", "--server.port=0",
                "--spring.flyway.url=" + postgres.getJdbcUrl(), "--spring.flyway.user=" + postgres.getUsername(),
                "--spring.flyway.password=" + postgres.getPassword(), "--app.admin-init.enabled=false",
                "--app.ticket.auto-close.enabled=false", "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"));
        options.addAll(List.of(extra));
        return new SpringApplicationBuilder(ZhishuSupportApplication.class).run(options.toArray(String[]::new));
    }

    private static AppUser createUser(ConfigurableApplicationContext app) {
        AppUser user = new AppUser();
        user.setUsername("config_" + UUID.randomUUID());
        user.setPasswordHash(app.getBean(PasswordEncoder.class).encode(PASSWORD));
        user.setStatus("ENABLED");
        app.getBean(AppUserMapper.class).insert(user);
        app.getBean(UserRoleMapper.class).bindRole(user.getId(), app.getBean(RoleMapper.class).findByCode("CUSTOMER").getId());
        return user;
    }

    private static HttpResponse<String> login(ConfigurableApplicationContext app, String username) throws Exception {
        String base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var csrf = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String value = JSON.readTree(csrf.body()).path("token").asString();
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Origin", ORIGIN).header("X-XSRF-TOKEN", value).header("Cookie", "XSRF-TOKEN=" + value)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        java.util.Map.of("username", username, "password", PASSWORD)))).build(), HttpResponse.BodyHandlers.ofString());
    }
}
