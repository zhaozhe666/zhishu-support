package com.zhishu.support.auth;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zhishu.support.ZhishuSupportApplication;
import com.zhishu.support.auth.config.JwtProperties;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Explicitly launched browser-acceptance fixture, never included in production classes or default tests.
 * All application data lives in one disposable pgvector container. Control endpoints use a separate
 * loopback listener and a random key written only to the ignored target directory.
 */
public final class AuthBrowserAcceptanceServer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Controls CONTROLS = new Controls();

    public static void main(String[] args) throws Exception {
        int appPort = Integer.getInteger("auth.browser.port", 18084);
        int controlPort = Integer.getInteger("auth.browser.controlPort", 18085);
        String origin = System.getProperty("auth.browser.origin", "http://127.0.0.1:5187");
        boolean secureCookie = Boolean.getBoolean("auth.browser.secureCookie");
        String cookieName = System.getProperty("auth.browser.cookieName",
                secureCookie ? "__Host-zhishu_refresh" : "zhishu_refresh_dev");
        long expirationMinutes = Long.getLong("auth.browser.expirationMinutes", 480L);
        String controlKey = randomSecret();
        String passwordA = randomSecret();
        String passwordB = randomSecret();
        String signingSecret = randomSecret();
        CountDownLatch stopped = new CountDownLatch(1);
        Path artifact = Path.of(System.getProperty("auth.browser.artifact", "target/step4-browser/fixture.json")).toAbsolutePath();
        Files.createDirectories(artifact.getParent());

        try (PostgreSQLContainer postgres = new PostgreSQLContainer(
                DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))) {
            postgres.start();
            try (ConfigurableApplicationContext app = new SpringApplicationBuilder(
                    ZhishuSupportApplication.class, FixtureConfiguration.class).profiles("test").run(
                    "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=" + appPort,
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword(),
                    "--spring.flyway.url=" + postgres.getJdbcUrl(),
                    "--spring.flyway.user=" + postgres.getUsername(), "--spring.flyway.password=" + postgres.getPassword(),
                    "--app.jwt.secret=" + signingSecret, "--app.jwt.expiration-minutes=" + expirationMinutes,
                    "--app.auth.cookie.refresh-name=" + cookieName, "--app.auth.cookie.secure=" + secureCookie,
                    "--app.auth.allowed-origins=" + origin,
                    "--app.auth.session.absolute-lifetime=30d", "--app.auth.session.idle-lifetime=7d",
                    "--app.auth.refresh-token.lifetime=7d", "--app.auth.refresh-rate-limit.source-requests=1000",
                    "--app.auth.refresh-rate-limit.account-requests=1000", "--app.auth.refresh-rate-limit.session-requests=1000",
                    "--app.admin-init.enabled=false", "--app.ticket.auto-close.enabled=false",
                    "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false")) {
                List<Map<String, Object>> accounts = new ArrayList<>();
                accounts.add(seedUser(app, "browser_customer_a", passwordA, "CUSTOMER"));
                accounts.add(seedUser(app, "browser_customer_b", passwordB, "CUSTOMER"));
                if (Boolean.getBoolean("auth.browser.extraUsers")) {
                    accounts.add(seedUser(app, "browser_agent", randomSecret(), "AGENT"));
                    accounts.add(seedUser(app, "browser_admin", randomSecret(), "ADMIN"));
                }
                HttpServer management = HttpServer.create(new InetSocketAddress("127.0.0.1", controlPort), 0);
                management.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                management.createContext("/", exchange -> {
                    try {
                        if (!controlKey.equals(exchange.getRequestHeaders().getFirst("X-Acceptance-Key"))) {
                            respond(exchange, 403, Map.of("error", "control key required"));
                            return;
                        }
                        String path = exchange.getRequestURI().getPath();
                        if ("/state".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                            Map<String, Object> result = new LinkedHashMap<>();
                            Map<String, Long> counts = new LinkedHashMap<>();
                            CONTROLS.requests.forEach((key, value) -> counts.put(key, value.get()));
                            result.put("requests", counts);
                            result.put("clockOffsetSeconds", CONTROLS.clockOffsetSeconds.get());
                            result.put("jwtExpirationMinutes", app.getBean(JwtService.class).expirationMinutes());
                            result.put("cookieName", cookieName);
                            result.put("cookieSecure", secureCookie);
                            result.put("sessions", app.getBean(JdbcTemplate.class).queryForList(
                                    "SELECT user_id, count(*) AS total, count(*) FILTER (WHERE revoked_at IS NULL) AS unrevoked "
                                            + "FROM auth_session GROUP BY user_id ORDER BY user_id"));
                            result.put("tokens", app.getBean(JdbcTemplate.class).queryForList(
                                    "SELECT state, count(*) AS total FROM auth_refresh_token GROUP BY state ORDER BY state"));
                            respond(exchange, 200, result);
                        } else if ("/legacy-access".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
                            String account = query.getOrDefault("account", "browser_customer_a");
                            AppUser user = app.getBean(AppUserMapper.class).findByUsername(account);
                            if (user == null) throw new IllegalArgumentException("unknown fixture user");
                            List<String> roles = app.getBean(UserRoleMapper.class).selectRolesByUserId(user.getId())
                                    .stream().map(role -> role.getCode()).toList();
                            respond(exchange, 200, Map.of("accessToken", app.getBean(JwtService.class).issueToken(user, roles),
                                    "expirationMinutes", app.getBean(JwtService.class).expirationMinutes()));
                        } else if ("/control".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
                            if (query.containsKey("resetCounters")) CONTROLS.requests.clear();
                            if (query.containsKey("clockOffsetSeconds"))
                                CONTROLS.clockOffsetSeconds.set(Long.parseLong(query.get("clockOffsetSeconds")));
                            if (query.containsKey("refreshDelayMs"))
                                CONTROLS.refreshDelayMs.set(bounded(query.get("refreshDelayMs"), 30_000));
                            if (query.containsKey("loginDelayMs"))
                                CONTROLS.loginDelayMs.set(bounded(query.get("loginDelayMs"), 30_000));
                            if (query.containsKey("logoutDelayMs"))
                                CONTROLS.logoutDelayMs.set(bounded(query.get("logoutDelayMs"), 30_000));
                            if (query.containsKey("failLogout"))
                                CONTROLS.failLogout.set(Boolean.parseBoolean(query.get("failLogout")));
                            if (query.containsKey("failRefresh"))
                                CONTROLS.failRefresh.set(Boolean.parseBoolean(query.get("failRefresh")));
                            if (query.containsKey("nextAccessLifetimeSeconds"))
                                CONTROLS.nextAccessLifetimeSeconds.set(bounded(query.get("nextAccessLifetimeSeconds"), 28_800));
                            respond(exchange, 200, Map.of("ok", true));
                        } else if ("/shutdown".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                            respond(exchange, 200, Map.of("ok", true));
                            stopped.countDown();
                        } else {
                            respond(exchange, 404, Map.of("error", "unknown control operation"));
                        }
                    } catch (Exception failure) {
                        respond(exchange, 400, Map.of("error", "invalid control operation"));
                    }
                });
                management.start();
                try {
                    Files.writeString(artifact, JSON.writeValueAsString(Map.of(
                            "api", "http://127.0.0.1:" + appPort,
                            "origin", origin,
                            "jwtExpirationMinutes", expirationMinutes,
                            "refreshCookieName", cookieName,
                            "refreshCookieSecure", secureCookie,
                            "control", "http://127.0.0.1:" + controlPort,
                            "controlKey", controlKey,
                            "users", accounts)), StandardCharsets.UTF_8);
                    System.out.println("AUTH_BROWSER_FIXTURE_READY " + artifact);
                    stopped.await();
                } finally {
                    management.stop(0);
                }
            }
        }
    }

    private static Map<String, Object> seedUser(ConfigurableApplicationContext app, String name, String password, String role) {
        AppUser user = new AppUser();
        user.setUsername(name);
        user.setPasswordHash(app.getBean(PasswordEncoder.class).encode(password));
        user.setStatus("ENABLED");
        app.getBean(AppUserMapper.class).insert(user);
        app.getBean(UserRoleMapper.class).bindRole(user.getId(), app.getBean(RoleMapper.class).findByCode(role).getId());
        return Map.of("id", user.getId(), "username", name, "password", password, "role", role);
    }

    private static String randomSecret() {
        byte[] value = new byte[48];
        new SecureRandom().nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static long bounded(String value, long maximum) {
        long parsed = Long.parseLong(value);
        if (parsed < 0 || parsed > maximum) throw new IllegalArgumentException("outside fixture bounds");
        return parsed;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw != null) for (String item : raw.split("&")) {
            String[] entry = item.split("=", 2);
            result.put(URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
                    entry.length == 2 ? URLDecoder.decode(entry[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    private static void respond(HttpExchange exchange, int status, Object result) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(result);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, payload.length);
        try (var body = exchange.getResponseBody()) { body.write(payload); }
    }

    private static final class Controls {
        private final Map<String, AtomicLong> requests = new ConcurrentHashMap<>();
        private final AtomicLong clockOffsetSeconds = new AtomicLong();
        private final AtomicLong refreshDelayMs = new AtomicLong();
        private final AtomicLong loginDelayMs = new AtomicLong();
        private final AtomicLong logoutDelayMs = new AtomicLong();
        private final AtomicLong nextAccessLifetimeSeconds = new AtomicLong(-1);
        private final AtomicBoolean failLogout = new AtomicBoolean();
        private final AtomicBoolean failRefresh = new AtomicBoolean();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureConfiguration {
        @Bean
        @Primary
        Clock acceptanceClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return Instant.now().plusSeconds(CONTROLS.clockOffsetSeconds.get()); }
            };
        }

        @Bean
        @Primary
        JwtService acceptanceJwtService(JwtProperties properties) {
            return new JwtService(properties) {
                @Override
                public String issueAccessToken(AppUser user, List<String> roles, UUID sid,
                                               Instant issuedAt, Instant expiresAt) {
                    long nextLifetime = CONTROLS.nextAccessLifetimeSeconds.getAndSet(-1);
                    // Test-only one-shot short token: normal signing/verification, configurable expiry for browser tests.
                    Instant fixtureExpiry = nextLifetime >= 0 ? Instant.now().plusSeconds(nextLifetime) : expiresAt;
                    return super.issueAccessToken(user, roles, sid, issuedAt, fixtureExpiry);
                }
            };
        }

        @Bean
        FilterRegistrationBean<OncePerRequestFilter> acceptanceControls() {
            FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    String path = request.getRequestURI();
                    CONTROLS.requests.computeIfAbsent(request.getMethod() + " " + path, ignored -> new AtomicLong()).incrementAndGet();
                    boolean refresh = path.equals("/api/auth/refresh");
                    boolean logout = path.equals("/api/auth/logout");
                    long delay = refresh ? CONTROLS.refreshDelayMs.get()
                            : logout ? CONTROLS.logoutDelayMs.get()
                            : path.equals("/api/auth/login") ? CONTROLS.loginDelayMs.get() : 0;
                    if (delay > 0) {
                        try { Thread.sleep(delay); }
                        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new ServletException(failure); }
                    }
                    if ((refresh && CONTROLS.failRefresh.get()) || (logout && CONTROLS.failLogout.get())) {
                        response.setStatus(503);
                        response.setContentType("application/problem+json");
                        response.getWriter().write("{\"status\":503,\"code\":\"AUTH_TEMPORARY_FAILURE\",\"detail\":\"Browser fixture temporary failure\"}");
                        return;
                    }
                    chain.doFilter(request, response);
                }
            });
            registration.setOrder(-200);
            return registration;
        }
    }
}
