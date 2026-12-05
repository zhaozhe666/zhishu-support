package com.zhishu.support.auth;

import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.auth.config.AuthRefreshTokenProperties;
import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.auth.security.RotatingCookieCsrfTokenRepository;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.flywaydb.core.Flyway;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.util.UUID;
import java.util.List;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Uses an explicitly prepared isolated PostgreSQL schema, or a dedicated pgvector container. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.profiles.active=test", "app.ticket.auto-close.enabled=false"})
@AutoConfigureMockMvc
@EnabledIf("postgresAvailable")
@Import(AuthSessionLocalPostgresTests.TestClockConfiguration.class)
class AuthSessionLocalPostgresTests {
    private static final AtomicInteger CSRF_SOURCE_COUNTER = new AtomicInteger();
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    static boolean postgresAvailable() { return PostgresTestTarget.available(); }

    @AfterAll
    static void stopPostgres() { PostgresTestTarget.stop(postgres); }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfiguration {
        @Bean
        @Primary
        MutableClock authAcceptanceClock() {
            return new MutableClock(Instant.now());
        }

        @Bean
        InvalidateCsrfAfterSecurityFilter invalidateCsrfAfterSecurityFilter(
                RotatingCookieCsrfTokenRepository repository) {
            return new InvalidateCsrfAfterSecurityFilter(repository);
        }
    }

    /** Deterministically simulates a concurrent logout after CsrfFilter has accepted a refresh. */
    static class InvalidateCsrfAfterSecurityFilter extends OncePerRequestFilter implements Ordered {
        private final RotatingCookieCsrfTokenRepository repository;

        InvalidateCsrfAfterSecurityFilter(RotatingCookieCsrfTokenRepository repository) {
            this.repository = repository;
        }

        @Override
        public int getOrder() { return -99; } // Boot's security filter order is -100.

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain chain) throws ServletException, IOException {
            if ("/api/auth/refresh".equals(request.getRequestURI())
                    && "true".equals(request.getHeader("X-Test-Invalidate-Csrf"))) {
                CsrfToken acceptedToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
                assertThat(acceptedToken).isNotNull();
                assertThat(acceptedToken.getToken()).isEqualTo(request.getHeader("X-XSRF-TOKEN"));
                repository.saveToken(null, request, new MockHttpServletResponse());
                assertThat(repository.loadToken(request)).isNull();
                request.setAttribute("csrfInvalidatedAfterSecurity", true);
            }
            chain.doFilter(request, response);
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant current) {
            this.current = new AtomicReference<>(current);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        configureDatabaseAndAuthProperties(registry, postgres);
    }

    static void configureDatabaseAndAuthProperties(DynamicPropertyRegistry registry, PostgreSQLContainer target) {
        PostgresTestTarget.configure(registry, target);
        registry.add("app.jwt.secret", () -> "local-postgres-auth-test-secret-0123456789abcdef");
        registry.add("app.jwt.expiration-minutes", () -> "480");
        registry.add("app.auth.session.absolute-lifetime", () -> "30d");
        registry.add("app.auth.session.idle-lifetime", () -> "7d");
        registry.add("app.auth.refresh-token.lifetime", () -> "7d");
        registry.add("app.auth.refresh-rate-limit.source-requests", () -> "30");
        registry.add("app.auth.refresh-rate-limit.account-requests", () -> "20");
        registry.add("app.auth.refresh-rate-limit.session-requests", () -> "10");
        registry.add("app.auth.refresh-rate-limit.window", () -> "1m");
        registry.add("app.auth.refresh-rate-limit.max-tracked-keys", () -> "20000");
        registry.add("app.auth.allowed-origins", () -> "http://localhost:5173");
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
    private AuthRefreshTokenProperties refreshTokenProperties;

    @Autowired
    private AuthSessionProperties sessionProperties;

    @Autowired
    private AuthRefreshRateLimitProperties rateLimitProperties;

    @Autowired
    private MutableClock clock;

    @AfterEach
    void resetAcceptanceClock() {
        clock.set(Instant.now());
        refreshTokenProperties.setLifetime("7d");
        sessionProperties.setAbsoluteLifetime("30d");
        sessionProperties.setIdleLifetime("7d");
        rateLimitProperties.setSourceRequests(30);
        rateLimitProperties.setAccountRequests(20);
        rateLimitProperties.setSessionRequests(10);
        rateLimitProperties.setWindow(java.time.Duration.ofMinutes(1));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppUserMapper users;

    @Autowired
    private UserRoleMapper userRoles;

    @Autowired
    private RoleMapper roles;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Test
    void flywayAndSessionRotationWorkAgainstThePreparedPostgresSchema() {
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("13");

        long userId = jdbc.queryForObject("""
                INSERT INTO app_user (username, password_hash) VALUES (?, ?) RETURNING id
                """, Long.class, "local_auth_" + UUID.randomUUID(), "$2a$10$" + "a".repeat(53));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        AuthSession session = new AuthSession();
        session.setId(UUID.randomUUID());
        session.setUserId(userId);
        session.setAbsoluteExpiresAt(now.plusDays(14));

        AuthRefreshToken first = newToken(session.getId(), 1, uniqueHash(), now.plusDays(7));
        persistence.createSession(session, first);
        assertThat(sessions.selectById(session.getId()).getRotationCounter()).isEqualTo(1L);

        AuthRefreshToken invalidNext = newToken(session.getId(), 2, uniqueHash(), now.plusDays(15));
        assertThatThrownBy(() -> persistence.rotateRefreshToken(userId, session.getId(), first.getTokenHash(),
                now.plusSeconds(2), invalidNext))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);

        AuthRefreshToken next = newToken(session.getId(), 2, uniqueHash(), now.plusDays(7));
        assertThat(persistence.rotateRefreshToken(userId, session.getId(), first.getTokenHash(),
                now.plusSeconds(3), next)).isEqualTo(AuthSessionPersistence.RotationResult.ROTATED);
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.USED);
        assertThat(refreshTokens.selectById(next.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(jdbc.queryForObject("SELECT rotation_counter FROM auth_session WHERE id = ?", Long.class,
                session.getId())).isEqualTo(2L);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void loginCookiesCsrfReuseDetectionAndLogoutWorkAgainstRealPostgres(CapturedOutput capturedOutput) throws Exception {
        // Deliberate application skew must not change the database issuance timeline.
        clock.set(Instant.now().minusSeconds(5));
        AppUser user = new AppUser();
        user.setUsername("local_http_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.expiresInSeconds").value(28800))
                .andReturn();
        String refreshValue = refreshCookieValue(login);
        String responseJson = login.getResponse().getContentAsString();
        clock.set(Instant.now());
        org.assertj.core.api.Assertions.assertThat(login.getRequest().getRequestURI()).doesNotContain(refreshValue);
        org.assertj.core.api.Assertions.assertThat(responseJson).doesNotContain(refreshValue, "refreshToken");
        org.assertj.core.api.Assertions.assertThat(login.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/");
        JwtService.ParsedToken access = jwtService.parseToken(JsonPath.read(responseJson, "$.accessToken"));
        AuthSession session = sessions.selectById(access.sessionId());
        assertSessionAccessJwt(JsonPath.read(responseJson, "$.accessToken"), session, user.getId());
        AuthRefreshToken first = refreshTokens.findRecentHistory(session.getId(), 1).getFirst();
        assertRefreshCookieDeadline(login, first.getExpiresAt());
        org.assertj.core.api.Assertions.assertThat(first.getTokenHash()).isEqualTo(AuthService.hashRefreshToken(refreshValue));
        org.assertj.core.api.Assertions.assertThat(session.getAbsoluteExpiresAt())
                .isEqualTo(session.getCreatedAt().plusDays(30));
        org.assertj.core.api.Assertions.assertThat(first.getExpiresAt()).isEqualTo(first.getCreatedAt().plusDays(7));

        refreshTokenProperties.setLifetime(null);
        mockMvc.perform(csrfPost("/api/auth/refresh").cookie(new Cookie("__Host-zhishu_refresh", refreshValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("AUTH_POLICY_UNCONFIGURED"));
        refreshTokenProperties.setLifetime("not-a-duration");
        mockMvc.perform(csrfPost("/api/auth/refresh").cookie(new Cookie("__Host-zhishu_refresh", refreshValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("AUTH_POLICY_UNCONFIGURED"));
        org.assertj.core.api.Assertions.assertThat(refreshTokens.selectById(first.getId()).getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);
        refreshTokenProperties.setLifetime("7d");

        AuthRefreshToken failedSuccessor = newToken(session.getId(), 2, first.getTokenHash(),
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(7));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> persistence.rotateRefreshToken(user.getId(),
                session.getId(), first.getTokenHash(), OffsetDateTime.now(ZoneOffset.UTC), failedSuccessor))
                .isInstanceOf(DataIntegrityViolationException.class);
        org.assertj.core.api.Assertions.assertThat(refreshTokens.selectById(first.getId()).getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);

        MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", refreshValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.expiresInSeconds").value(28800))
                .andReturn();
        String rotatedRefreshValue = refreshCookieValue(refreshed);
        org.assertj.core.api.Assertions.assertThat(refreshed.getResponse().getContentAsString())
                .doesNotContain(rotatedRefreshValue, "refreshToken");
        org.assertj.core.api.Assertions.assertThat(refreshed.getRequest().getRequestURI())
                .doesNotContain(refreshValue, rotatedRefreshValue);
        org.assertj.core.api.Assertions.assertThat(capturedOutput.getAll())
                .doesNotContain(refreshValue, rotatedRefreshValue);
        org.assertj.core.api.Assertions.assertThat(refreshed.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/");
        AuthRefreshToken next = refreshTokens.findRecentHistory(session.getId(), 1).getFirst();
        assertRefreshCookieDeadline(refreshed, next.getExpiresAt());
        org.assertj.core.api.Assertions.assertThat(next.getGeneration()).isEqualTo(2L);
        org.assertj.core.api.Assertions.assertThat(next.getExpiresAt()).isAfter(first.getExpiresAt());
        org.assertj.core.api.Assertions.assertThat(next.getExpiresAt()).isEqualTo(next.getCreatedAt().plusDays(7));
        org.assertj.core.api.Assertions.assertThat(next.getExpiresAt()).isBefore(session.getAbsoluteExpiresAt());
        assertSessionAccessJwt(JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken"), session,
                user.getId());
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", refreshValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("REFRESH_INVALID"));
        org.assertj.core.api.Assertions.assertThat(sessions.selectById(session.getId()).getRevokedAt()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(refreshTokens.selectById(next.getId()).getState())
                .isEqualTo(AuthRefreshToken.REVOKED);

        mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", rotatedRefreshValue))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken")))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent());
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE detail LIKE ?",
                Integer.class, "%" + refreshValue + "%")).isZero();
    }

    @Test
    void refreshExpiryIsCappedByAnEarlierSessionDeadline() throws Exception {
        sessionProperties.setAbsoluteLifetime("2d");
        try {
            AppUser user = new AppUser();
            user.setUsername("local_cap_" + UUID.randomUUID());
            user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
            user.setStatus("ENABLED");
            users.insert(user);
            userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

            MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                    .formatted(user.getUsername())))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andReturn();
            String firstValue = refreshCookieValue(login);
            UUID sessionId = jwtService.parseToken(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"))
                    .sessionId();
            AuthSession session = sessions.selectById(sessionId);
            AuthRefreshToken first = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
            org.assertj.core.api.Assertions.assertThat(first.getExpiresAt()).isEqualTo(session.getAbsoluteExpiresAt());
            assertRefreshCookieDeadline(login, first.getExpiresAt());

            MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                            .cookie(new Cookie("__Host-zhishu_refresh", firstValue)))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andReturn();
            AuthRefreshToken next = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
            org.assertj.core.api.Assertions.assertThat(next.getExpiresAt()).isEqualTo(session.getAbsoluteExpiresAt());
            long expectedRemainingSeconds = java.time.Duration.between(next.getCreatedAt(), next.getExpiresAt()).getSeconds();
            String refreshedCookie = refreshed.getResponse().getHeader(HttpHeaders.SET_COOKIE);
            long cookieMaxAge = Long.parseLong(refreshedCookie.replaceAll(".*Max-Age=(\\d+).*", "$1"));
            org.assertj.core.api.Assertions.assertThat(expectedRemainingSeconds - cookieMaxAge)
                    .as("Max-Age is rounded down against the persisted absolute deadline")
                    .isBetween(0L, 1L);
            org.assertj.core.api.Assertions.assertThat(expectedRemainingSeconds).isBetween(0L, 172800L);
            org.assertj.core.api.Assertions.assertThat(jwtService.parseToken(
                    JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken")).expiresAt())
                    .isBeforeOrEqualTo(session.getAbsoluteExpiresAt().toInstant());
        } finally {
            sessionProperties.setAbsoluteLifetime("30d");
        }
    }

    @Test
    void accessJwtAndBothRefreshGenerationsAreCappedByAShortSession() throws Exception {
        sessionProperties.setAbsoluteLifetime("2h");
        clock.set(Instant.now());
        try {
            AppUser user = new AppUser();
            user.setUsername("local_short_" + UUID.randomUUID());
            user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
            user.setStatus("ENABLED");
            users.insert(user);
            userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

            MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                    .formatted(user.getUsername())))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.expiresInSeconds").value(7200))
                    .andReturn();
            String firstValue = refreshCookieValue(login);
            String accessValue = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
            UUID sessionId = jwtService.parseToken(accessValue).sessionId();
            AuthSession session = sessions.selectById(sessionId);
            AuthRefreshToken first = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
            org.assertj.core.api.Assertions.assertThat(session.getAbsoluteExpiresAt())
                    .isEqualTo(session.getCreatedAt().plusHours(2));
            org.assertj.core.api.Assertions.assertThat(first.getExpiresAt()).isEqualTo(session.getAbsoluteExpiresAt());
            assertRefreshCookieDeadline(login, first.getExpiresAt());
            org.assertj.core.api.Assertions.assertThat(jwtService.parseToken(accessValue).expiresAt())
                    .isBeforeOrEqualTo(session.getAbsoluteExpiresAt().toInstant());

            MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                            .cookie(new Cookie("__Host-zhishu_refresh", firstValue)))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andReturn();
            Number accessRemainingValue = JsonPath.read(refreshed.getResponse().getContentAsString(), "$.expiresInSeconds");
            long accessRemainingSeconds = accessRemainingValue.longValue();
            org.assertj.core.api.Assertions.assertThat(accessRemainingSeconds).isBetween(7199L, 7200L);
            AuthRefreshToken next = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
            org.assertj.core.api.Assertions.assertThat(next.getExpiresAt()).isEqualTo(session.getAbsoluteExpiresAt());
            org.assertj.core.api.Assertions.assertThat(jwtService.parseToken(
                    JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken")).expiresAt())
                    .isBeforeOrEqualTo(session.getAbsoluteExpiresAt().toInstant());
            long dbRemainingSeconds = java.time.Duration.between(next.getCreatedAt(), next.getExpiresAt()).getSeconds();
            long cookieMaxAge = Long.parseLong(refreshed.getResponse().getHeader(HttpHeaders.SET_COOKIE)
                    .replaceAll(".*Max-Age=(\\d+).*", "$1"));
            org.assertj.core.api.Assertions.assertThat(dbRemainingSeconds - cookieMaxAge).isBetween(0L, 1L);
        } finally {
            sessionProperties.setAbsoluteLifetime("30d");
        }
    }

    @Test
    void refreshAtExactExpiryIsRejectedWithoutConsumingTheActiveToken() throws Exception {
        clock.set(Instant.now());
        AppUser user = new AppUser();
        user.setUsername("local_expired_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String refreshValue = refreshCookieValue(login);
        UUID sessionId = jwtService.parseToken(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"))
                .sessionId();
        AuthRefreshToken first = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
        clock.set(first.getExpiresAt().toInstant());

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", refreshValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("REFRESH_INVALID"));
        org.assertj.core.api.Assertions.assertThat(refreshTokens.selectById(first.getId()).getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);
        org.assertj.core.api.Assertions.assertThat(sessions.selectById(sessionId).getRevokedAt()).isNull();
        clock.set(Instant.now());
    }

    @Test
    void logoutRevokesTheCurrentSessionAndClearsItsCookieInPostgres() throws Exception {
        AppUser user = new AppUser();
        user.setUsername("local_logout_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String refreshValue = refreshCookieValue(login);
        String accessValue = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        UUID sessionId = jwtService.parseToken(accessValue).sessionId();

        MvcResult logout = mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", refreshValue))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessValue))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent())
                .andReturn();

        org.assertj.core.api.Assertions.assertThat(sessions.selectById(sessionId).getRevokedAt()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(refreshTokens.findRecentHistory(sessionId, 1).getFirst().getState())
                .isEqualTo(AuthRefreshToken.REVOKED);
        org.assertj.core.api.Assertions.assertThat(logout.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anySatisfy(header -> org.assertj.core.api.Assertions.assertThat(header)
                        .contains("__Host-zhishu_refresh=").contains("Max-Age=0"));
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE detail LIKE ?", Integer.class, "%" + refreshValue + "%"))
                .isZero();
    }

    @Test
    void loginReplacesTheSessionNamedByAnExistingRefreshCookie() throws Exception {
        AppUser user = new AppUser();
        user.setUsername("local_replace_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        MvcResult firstLogin = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String previousRefresh = refreshCookieValue(firstLogin);
        UUID previousSessionId = jwtService.parseToken(
                JsonPath.read(firstLogin.getResponse().getContentAsString(), "$.accessToken")).sessionId();

        MvcResult nextLogin = mockMvc.perform(csrfPost("/api/auth/login")
                        .cookie(new Cookie("__Host-zhishu_refresh", previousRefresh))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        UUID nextSessionId = jwtService.parseToken(
                JsonPath.read(nextLogin.getResponse().getContentAsString(), "$.accessToken")).sessionId();

        org.assertj.core.api.Assertions.assertThat(nextSessionId).isNotEqualTo(previousSessionId);
        org.assertj.core.api.Assertions.assertThat(sessions.selectById(previousSessionId).getRevokedAt()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(refreshTokens.findRecentHistory(previousSessionId, 10))
                .singleElement().extracting(AuthRefreshToken::getState).isEqualTo(AuthRefreshToken.REVOKED);
        org.assertj.core.api.Assertions.assertThat(sessions.selectById(nextSessionId).getRevokedAt()).isNull();
    }

    @Test
    void csrfOriginAndBearerOnlyBoundariesAreEnforced() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/login")
                        .header("Origin", "http://localhost:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"unused\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("CSRF_INVALID"));

        MvcResult csrf = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/csrf"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        Cookie csrfCookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        String csrfValue = JsonPath.read(csrf.getResponse().getContentAsString(), "$.token");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/login")
                        .cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfValue)
                        .header("Origin", "https://attacker.example")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"unused\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("CSRF_INVALID"));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me")
                        .cookie(new Cookie("__Host-zhishu_refresh", "any-refresh-cookie")))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("AUTHENTICATION_REQUIRED"));

        AppUser user = new AppUser();
        user.setUsername("expired_local_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        String expiredAccess = jwtService.issueToken(user, List.of("CUSTOMER"),
                java.time.Instant.now().minusSeconds(1));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredAccess))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("ACCESS_TOKEN_EXPIRED"));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    void refreshSourceLimitReturnsStable429AndRecoversAfterItsWindow() throws Exception {
        rateLimitProperties.setSourceRequests(1);
        rateLimitProperties.setWindow(java.time.Duration.ofSeconds(1));
        String source = "198.51.100.221";

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", "unknown-source-limited-token"))
                        .with(request -> { request.setRemoteAddr(source); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("REFRESH_INVALID"));

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", "unknown-source-limited-token"))
                        .with(request -> { request.setRemoteAddr(source); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("AUTH_RATE_LIMITED"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().exists(HttpHeaders.RETRY_AFTER));

        Thread.sleep(1100);
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", "unknown-source-limited-token"))
                        .with(request -> { request.setRemoteAddr(source); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("REFRESH_INVALID"));
    }

    @Test
    void refreshSessionLimitDoesNotConsumeTheSuccessorAndRecoversAfterItsWindow() throws Exception {
        rateLimitProperties.setSessionRequests(1);
        rateLimitProperties.setWindow(java.time.Duration.ofSeconds(1));
        AppUser user = new AppUser();
        user.setUsername("rl_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String firstValue = refreshCookieValue(login);
        UUID sessionId = jwtService.parseToken(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"))
                .sessionId();
        MvcResult firstRefresh = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", firstValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String successor = refreshCookieValue(firstRefresh);

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", successor)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("AUTH_RATE_LIMITED"));
        AuthRefreshToken active = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
        org.assertj.core.api.Assertions.assertThat(active.getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        org.assertj.core.api.Assertions.assertThat(sessions.selectById(sessionId).getRevokedAt()).isNull();

        Thread.sleep(1100);
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", successor)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        org.assertj.core.api.Assertions.assertThat(refreshTokens.findRecentHistory(sessionId, 1).getFirst().getGeneration())
                .isEqualTo(3L);
    }

    @Test
    void invalidIdleLifetimeDoesNotCreateOrReplaceDatabaseSessions() throws Exception {
        LoginFixture existing = loginFixture("idle_policy");
        AuthSession original = sessions.selectById(existing.sessionId());
        AppUser owner = users.selectById(original.getUserId());

        for (String lifetime : new String[] {null, "", " ", "0d", "-1d", "not-a-duration",
                "PT9223372036854775807S"}) {
            sessionProperties.setIdleLifetime(lifetime);
            mockMvc.perform(csrfPost("/api/auth/login")
                            .cookie(new Cookie("__Host-zhishu_refresh", existing.refreshValue()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                    .formatted(owner.getUsername())))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                            .value("AUTH_POLICY_UNCONFIGURED"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE user_id = ?", Long.class,
                    owner.getId())).as("session count for idle lifetime %s", lifetime).isEqualTo(1L);
            assertThat(refreshTokens.findRecentHistory(existing.sessionId(), 10)).hasSize(1);
            assertThat(sessions.selectById(existing.sessionId()).getRevokedAt()).isNull();
            assertThat(refreshTokens.findByHash(AuthService.hashRefreshToken(existing.refreshValue())).getState())
                    .isEqualTo(AuthRefreshToken.ACTIVE);
        }

        sessionProperties.setIdleLifetime("7d");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + existing.accessValue()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    }

    @Test
    void knownReplayRevokesAfterIdentityExhaustionWhileSourceLimitStillGuardsTheDatabase() throws Exception {
        rateLimitProperties.setSourceRequests(1);
        rateLimitProperties.setAccountRequests(1);
        rateLimitProperties.setSessionRequests(1);
        rateLimitProperties.setWindow(java.time.Duration.ofMinutes(1));
        LoginFixture fixture = loginFixture("replay_quota");
        MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", fixture.refreshValue()))
                        .with(request -> { request.setRemoteAddr("192.0.2.31"); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String successor = refreshCookieValue(refreshed);
        String access = JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken");

        // The pre-database source limit deliberately takes precedence even over a known replay.
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", fixture.refreshValue()))
                        .with(request -> { request.setRemoteAddr("192.0.2.31"); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("AUTH_RATE_LIMITED"));
        assertThat(sessions.selectById(fixture.sessionId()).getRevokedAt()).isNull();

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", successor))
                        .with(request -> { request.setRemoteAddr("192.0.2.32"); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("AUTH_RATE_LIMITED"));
        assertThat(sessions.selectById(fixture.sessionId()).getRevokedAt()).isNull();

        // An admitted source must commit reuse revocation despite the account/session quota.
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", fixture.refreshValue()))
                        .with(request -> { request.setRemoteAddr("192.0.2.33"); return request; }))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("REFRESH_INVALID"));
        assertThat(sessions.selectById(fixture.sessionId()).getRevokeReason()).isEqualTo("REFRESH_TOKEN_REUSE");
        assertThat(refreshTokens.findByHash(AuthService.hashRefreshToken(successor)).getState())
                .isEqualTo(AuthRefreshToken.REVOKED);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + access))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("SESSION_REVOKED"));
    }

    @Test
    void loginAndLogoutRotateTheCsrfCookieAndRejectPriorTokenPairs() throws Exception {
        AppUser user = new AppUser();
        user.setUsername("csrf_" + UUID.randomUUID());
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());

        CsrfPair beforeLogin = csrfPair();
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login", beforeLogin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        CsrfPair afterLogin = csrfPairFromResponse(login);
        org.assertj.core.api.Assertions.assertThat(afterLogin.token()).isNotEqualTo(beforeLogin.token());

        mockMvc.perform(csrfPost("/api/auth/login", beforeLogin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("CSRF_INVALID"));
        mockMvc.perform(csrfPost("/api/auth/login", afterLogin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());

        String refresh = refreshCookieValue(login);
        MvcResult logout = mockMvc.perform(csrfPost("/api/auth/logout", afterLogin)
                        .cookie(new Cookie("__Host-zhishu_refresh", refresh)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent())
                .andReturn();
        CsrfPair afterLogout = csrfPairFromResponse(logout);
        org.assertj.core.api.Assertions.assertThat(afterLogout.token()).isNotEqualTo(afterLogin.token());
        mockMvc.perform(csrfPost("/api/auth/login", afterLogin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("CSRF_INVALID"));
        mockMvc.perform(csrfPost("/api/auth/login", afterLogout)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
    }

    @Test
    void csrfInvalidatedAfterFilterValidationCannotBreakACommittedRefresh() throws Exception {
        LoginFixture fixture = loginFixture("csrf_race");
        CsrfPair acceptedCsrf = csrfPair();
        MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh", acceptedCsrf)
                        .cookie(new Cookie("__Host-zhishu_refresh", fixture.refreshValue()))
                        .header("X-Test-Invalidate-Csrf", "true"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();

        assertThat(refreshed.getRequest().getAttribute("csrfInvalidatedAfterSecurity")).isEqualTo(true);
        assertThat(refreshed.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .singleElement().satisfies(header -> assertThat(header).startsWith("__Host-zhishu_refresh="));
        String successorValue = refreshCookieValue(refreshed);
        AuthRefreshToken first = refreshTokens.findByHash(AuthService.hashRefreshToken(fixture.refreshValue()));
        AuthRefreshToken successor = refreshTokens.findByHash(AuthService.hashRefreshToken(successorValue));
        assertThat(first.getState()).isEqualTo(AuthRefreshToken.USED);
        assertThat(first.getReplacedById()).isEqualTo(successor.getId());
        assertThat(successor.getState()).isEqualTo(AuthRefreshToken.ACTIVE);

        mockMvc.perform(csrfPost("/api/auth/refresh", acceptedCsrf)
                        .cookie(new Cookie("__Host-zhishu_refresh", successorValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("CSRF_INVALID"));
        assertThat(refreshTokens.selectById(successor.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", successorValue)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertThat(sessions.selectById(fixture.sessionId()).getRevokedAt()).isNull();
        assertThat(sessions.selectById(fixture.sessionId()).getRotationCounter()).isEqualTo(3L);
    }

    @Test
    void usedCookieCannotBlockLogoutOfAnotherValidBearerSession() throws Exception {
        LoginFixture historical = loginFixture("used_a");
        LoginFixture target = loginFixture("valid_b");
        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", historical.refreshValue())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertThat(refreshTokens.findByHash(AuthService.hashRefreshToken(historical.refreshValue())).getState())
                .isEqualTo(AuthRefreshToken.USED);

        MvcResult logout = mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", historical.refreshValue()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + target.accessValue()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent())
                .andReturn();
        assertThat(sessions.selectById(target.sessionId()).getRevokeReason()).isEqualTo("LOGOUT");
        assertThat(sessions.selectById(historical.sessionId()).getRevokedAt()).isNull();
        assertThat(refreshTokens.findRecentHistory(historical.sessionId(), 1).getFirst().getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(logout.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).anySatisfy(header ->
                assertThat(header).startsWith("__Host-zhishu_refresh=").contains("Max-Age=0"));
    }

    @Test
    void exactlyExpiredCookieCannotBlockLogoutOfAnotherValidBearerSession() throws Exception {
        // Keep B's eight-hour JWT valid at the controlled instant when A's short RT expires.
        refreshTokenProperties.setLifetime("1m");
        LoginFixture historical = loginFixture("expired_a");
        refreshTokenProperties.setLifetime("7d");
        LoginFixture target = loginFixture("valid_b");
        AuthRefreshToken first = refreshTokens.findByHash(AuthService.hashRefreshToken(historical.refreshValue()));
        clock.set(first.getExpiresAt().toInstant());
        assertThat(jwtService.parseToken(target.accessValue()).expiresAt()).isAfter(clock.instant());

        mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", historical.refreshValue()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + target.accessValue()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent());
        assertThat(sessions.selectById(target.sessionId()).getRevokeReason()).isEqualTo("LOGOUT");
        assertThat(sessions.selectById(historical.sessionId()).getRevokedAt()).isNull();
    }

    @Test
    void twoValidDifferentSessionsStillRejectLogoutWithoutRevokingEither() throws Exception {
        LoginFixture first = loginFixture("valid_a");
        LoginFixture second = loginFixture("valid_b");
        mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", first.refreshValue()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + second.accessValue()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("AUTH_SESSION_MISMATCH"));
        assertThat(sessions.selectById(first.sessionId()).getRevokedAt()).isNull();
        assertThat(sessions.selectById(second.sessionId()).getRevokedAt()).isNull();
    }

    private LoginFixture loginFixture(String prefix) throws Exception {
        AppUser user = new AppUser();
        user.setUsername(prefix + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPasswordHash(passwordEncoder.encode("local-auth-password"));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"local-auth-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        String accessValue = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        return new LoginFixture(jwtService.parseToken(accessValue).sessionId(), accessValue, refreshCookieValue(login));
    }

    private record LoginFixture(UUID sessionId, String accessValue, String refreshValue) { }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        return csrfPost(path, csrfPair());
    }

    private MockHttpServletRequestBuilder csrfPost(String path, CsrfPair pair) {
        int suffix = Math.floorMod(CSRF_SOURCE_COUNTER.incrementAndGet(), 200) + 1;
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .cookie(pair.cookie())
                .header("X-XSRF-TOKEN", pair.token())
                .header("Origin", "http://localhost:5173")
                .with(request -> { request.setRemoteAddr("203.0.113." + suffix); return request; });
    }

    private CsrfPair csrfPair() throws Exception {
        MvcResult csrf = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/csrf"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        Cookie csrfCookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        String csrfValue = JsonPath.read(csrf.getResponse().getContentAsString(), "$.token");
        return new CsrfPair(csrfCookie, csrfValue);
    }

    private static CsrfPair csrfPairFromResponse(MvcResult response) {
        String value = response.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith("XSRF-TOKEN="))
                .map(header -> header.substring("XSRF-TOKEN=".length(), header.indexOf(';')))
                .filter(token -> !token.isBlank())
                .reduce((first, second) -> second)
                .orElse(null);
        if (value == null) {
            throw new AssertionError("响应未设置新的 CSRF Cookie");
        }
        return new CsrfPair(new Cookie("XSRF-TOKEN", value), value);
    }

    private record CsrfPair(Cookie cookie, String token) { }

    private static String refreshCookieValue(MvcResult result) {
        String setCookie = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(value -> value.startsWith("__Host-zhishu_refresh="))
                .findFirst().orElseThrow();
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }

    private static String uniqueHash() {
        return UUID.randomUUID().toString().replace("-", "").repeat(2);
    }

    private void assertRefreshCookieDeadline(MvcResult response, OffsetDateTime expiry) {
        long expectedRemaining = java.time.Duration.between(sessions.databaseTime(), expiry).getSeconds();
        long maxAge = response.getResponse().getCookie("__Host-zhishu_refresh").getMaxAge();
        assertThat(maxAge).isBetween(expectedRemaining - 1, expectedRemaining + 2);
    }

    private static void assertSessionAccessJwt(String token, AuthSession session, long userId) throws Exception {
        JWTClaimsSet claims = SignedJWT.parse(token).getJWTClaimsSet();
        org.assertj.core.api.Assertions.assertThat(claims.getIssuer()).isEqualTo("zhishu-support");
        org.assertj.core.api.Assertions.assertThat(claims.getAudience()).contains("zhishu-api");
        org.assertj.core.api.Assertions.assertThat(claims.getStringClaim("token_use")).isEqualTo("access");
        org.assertj.core.api.Assertions.assertThat(claims.getStringClaim("sid")).isEqualTo(session.getId().toString());
        org.assertj.core.api.Assertions.assertThat(claims.getLongClaim("uid")).isEqualTo(userId);
        org.assertj.core.api.Assertions.assertThat(claims.getIssueTime()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(claims.getExpirationTime().toInstant())
                .isBeforeOrEqualTo(session.getAbsoluteExpiresAt().toInstant());
        org.assertj.core.api.Assertions.assertThat(java.time.Duration.between(claims.getIssueTime().toInstant(),
                claims.getExpirationTime().toInstant()).getSeconds()).isBetween(28790L, 28800L);
    }

    private static AuthRefreshToken newToken(UUID sessionId, long generation, String tokenHash,
                                             OffsetDateTime expiresAt) {
        AuthRefreshToken token = new AuthRefreshToken();
        token.setId(UUID.randomUUID());
        token.setSessionId(sessionId);
        token.setTokenHash(tokenHash);
        token.setHashVersion((short) 1);
        token.setGeneration(generation);
        token.setExpiresAt(expiresAt);
        token.setState(AuthRefreshToken.ACTIVE);
        return token;
    }
}
