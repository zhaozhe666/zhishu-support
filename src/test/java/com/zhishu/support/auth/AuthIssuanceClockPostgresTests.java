package com.zhishu.support.auth;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Real PostgreSQL creation guards remain enabled while the application clock differs by 50ms/2s. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.profiles.active=test", "app.ticket.auto-close.enabled=false", "app.auth.cleanup.enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AuthIssuanceClockPostgresTests.ClockConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
class AuthIssuanceClockPostgresTests {
    private static final String ORIGIN = "http://issuance-clock.invalid";
    private static final String PASSWORD = "isolated-issuance-clock-password";
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> "isolated-issuance-clock-secret-0123456789");
        registry.add("app.jwt.expiration-minutes", () -> "480");
        registry.add("app.auth.allowed-origins", () -> ORIGIN);
        registry.add("app.auth.session.absolute-lifetime", () -> "30d");
        registry.add("app.auth.session.idle-lifetime", () -> "7d");
        registry.add("app.auth.refresh-token.lifetime", () -> "7d");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {
        @Bean @Primary SkewedClock issuanceClock() { return new SkewedClock(); }
    }

    static class SkewedClock extends Clock {
        volatile long offsetMillis;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.now().plusMillis(offsetMillis); }
    }

    @Autowired MockMvc mvc;
    @Autowired SkewedClock clock;
    @Autowired AppUserMapper users;
    @Autowired RoleMapper roles;
    @Autowired UserRoleMapper userRoles;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthSessionMapper sessions;
    @Autowired AuthRefreshTokenMapper tokens;
    @Autowired JwtService jwt;

    @ParameterizedTest
    @ValueSource(longs = {-2000, -50, 50, 2000})
    void loginAndRepeatedRefreshUseDatabaseIssuanceTimesAndMatchingCookieDeadlines(long offsetMillis) throws Exception {
        clock.offsetMillis = offsetMillis;
        AppUser user = new AppUser();
        user.setUsername("ic_" + UUID.randomUUID());
        user.setPasswordHash(passwords.encode(PASSWORD));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());
        OffsetDateTime before = sessions.databaseTime();
        MvcResult response = mvc.perform(csrfPost("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(user.getUsername(), PASSWORD)))
                .andReturn();
        AuthRefreshToken current = verifyIssuance(response, before, 1);
        AuthSession session = sessions.selectById(current.getSessionId());
        assertThat(session.getCreatedAt()).isEqualTo(current.getCreatedAt());
        assertThat(session.getLastActivityAt()).isEqualTo(session.getCreatedAt());
        assertThat(session.getAbsoluteExpiresAt()).isEqualTo(session.getCreatedAt().plusDays(30));
        for (int generation = 2; generation <= 3; generation++) {
            String cookie = response.getResponse().getCookie("__Host-zhishu_refresh").getValue();
            before = sessions.databaseTime();
            response = mvc.perform(csrfPost("/api/auth/refresh")
                    .cookie(new Cookie("__Host-zhishu_refresh", cookie))).andReturn();
            AuthRefreshToken successor = verifyIssuance(response, before, generation);
            assertThat(tokens.selectById(current.getId()).getState()).isEqualTo(AuthRefreshToken.USED);
            assertThat(successor.getCreatedAt()).isAfter(current.getCreatedAt());
            assertThat(successor.getSessionId()).isEqualTo(session.getId());
            assertThat(sessions.selectById(session.getId()).getAbsoluteExpiresAt()).isEqualTo(session.getAbsoluteExpiresAt());
            assertThat(sessions.selectById(session.getId()).getLastActivityAt()).isEqualTo(session.getCreatedAt());
            current = successor;
        }
    }

    private AuthRefreshToken verifyIssuance(MvcResult response, OffsetDateTime before, long generation) throws Exception {
        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        OffsetDateTime after = sessions.databaseTime();
        Cookie cookie = response.getResponse().getCookie("__Host-zhishu_refresh");
        assertThat(cookie).isNotNull();
        AuthRefreshToken token = tokens.findByHash(AuthService.hashRefreshToken(cookie.getValue()));
        assertThat(token.getCreatedAt()).isBetween(before, after);
        assertThat(token.getGeneration()).isEqualTo(generation);
        assertThat(token.getExpiresAt()).isEqualTo(token.getCreatedAt().plusDays(7));
        assertThat((long) cookie.getMaxAge()).isBetween(
                Duration.between(after, token.getExpiresAt()).getSeconds() - 1,
                Duration.between(before, token.getExpiresAt()).getSeconds());
        String json = response.getResponse().getContentAsString();
        assertThat(json).doesNotContain(cookie.getValue(), "refreshToken");
        String rawJwt = JsonPath.read(json, "$.accessToken");
        JWTClaimsSet claims = SignedJWT.parse(rawJwt).getJWTClaimsSet();
        assertThat(claims.getIssueTime().toInstant()).isEqualTo(token.getCreatedAt().toInstant().truncatedTo(ChronoUnit.SECONDS));
        assertThat(claims.getExpirationTime().toInstant()).isEqualTo(
                token.getCreatedAt().plusHours(8).toInstant().truncatedTo(ChronoUnit.SECONDS));
        assertThat(jwt.parseToken(rawJwt).sessionId()).isEqualTo(token.getSessionId());
        assertThat((Integer) JsonPath.read(json, "$.expiresInSeconds")).isEqualTo(28800);
        return token;
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        MvcResult csrf = mvc.perform(get("/api/auth/csrf")).andReturn();
        assertThat(csrf.getResponse().getStatus()).isEqualTo(200);
        String token = JsonPath.read(csrf.getResponse().getContentAsString(), "$.token");
        return post(path).header(HttpHeaders.ORIGIN, ORIGIN).header("X-XSRF-TOKEN", token)
                .cookie(new Cookie("XSRF-TOKEN", token));
    }
}
