package com.zhishu.support.auth;

import org.flywaydb.core.Flyway;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.UUID;

/** Selects an explicitly prepared isolated PostgreSQL schema, or the normal Docker test database. */
public final class PostgresTestTarget {

    private PostgresTestTarget() {
    }

    public static boolean localConfigured() {
        return !System.getProperty("auth.test.jdbcUrl", "").isBlank();
    }

    public static boolean available() {
        return localConfigured() || DockerClientFactory.instance().isDockerAvailable();
    }

    public static void configure(DynamicPropertyRegistry registry, PostgreSQLContainer postgres) {
        if (localConfigured()) {
            String schema = isolatedSchema();
            registry.add("spring.datasource.url", PostgresTestTarget::localJdbcUrl);
            registry.add("spring.datasource.username", PostgresTestTarget::localUsername);
            registry.add("spring.datasource.password", PostgresTestTarget::localPassword);
            registry.add("spring.flyway.url", PostgresTestTarget::localJdbcUrl);
            registry.add("spring.flyway.user", PostgresTestTarget::localUsername);
            registry.add("spring.flyway.password", PostgresTestTarget::localPassword);
            registry.add("spring.flyway.schemas", () -> schema);
            registry.add("spring.flyway.default-schema", () -> schema);
            registry.add("spring.flyway.baseline-on-migrate", () -> true);
            registry.add("spring.flyway.baseline-version", () -> "12");
        } else {
            postgres.start();
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", postgres::getUsername);
            registry.add("spring.datasource.password", postgres::getPassword);
            registry.add("spring.flyway.url", postgres::getJdbcUrl);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
        }
        registry.add("app.auth.session.absolute-lifetime", () -> "30d");
        registry.add("app.auth.session.idle-lifetime", () -> "7d");
        registry.add("app.auth.refresh-token.lifetime", () -> "7d");
        registry.add("app.admin-init.enabled", () -> false);
        registry.add("app.ticket.auto-close.enabled", () -> false);
    }

    public static void stop(PostgreSQLContainer postgres) {
        if (!localConfigured() && postgres.isRunning()) {
            postgres.stop();
        }
    }

    /** A separate real migration probe preserves the V2 assertion when the main schema is baselined at V12. */
    public static Flyway createBuiltInRolesMigrationProbe() {
        String probeSchema = "auth_seed_probe_" + UUID.randomUUID().toString().replace("-", "");
        Flyway probe = Flyway.configure()
                .dataSource(localJdbcUrl(), localUsername(), localPassword())
                .locations("classpath:db/migration")
                .schemas(probeSchema)
                .defaultSchema(probeSchema)
                .target("2")
                .cleanDisabled(false)
                .load();
        probe.migrate();
        return probe;
    }

    private static String localJdbcUrl() {
        String url = System.getProperty("auth.test.jdbcUrl");
        String schema = isolatedSchema();
        if (url.matches(".*[?&]currentSchema=[^&]*.*")) {
            return url.replaceAll("([?&])currentSchema=[^&]*", "$1currentSchema=" + schema);
        }
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static String isolatedSchema() {
        String schema = System.getProperty("auth.test.schema", "");
        if (!schema.matches("auth_[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("auth.test.schema must explicitly name an isolated auth_ test schema");
        }
        return schema;
    }

    private static String localUsername() {
        return System.getProperty("auth.test.username", "postgres");
    }

    private static String localPassword() {
        return System.getProperty("auth.test.password", "");
    }
}
