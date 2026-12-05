package com.zhishu.support.auth;

import com.jayway.jsonpath.JsonPath;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@EnabledIf("postgresAvailable")
class AuthLogoutConfirmationTests {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String PASSWORD = "isolated-logout-confirmation";
    private static final String SIGNING_KEY = UUID.randomUUID() + "-" + UUID.randomUUID();
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
    static boolean postgresAvailable() { return PostgresTestTarget.available(); }
    @AfterAll static void stopPostgres() { PostgresTestTarget.stop(postgres); }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        PostgresTestTarget.configure(registry, postgres);
        registry.add("app.jwt.secret", () -> SIGNING_KEY);
        registry.add("app.jwt.expiration-minutes", () -> "480");
        registry.add("app.auth.allowed-origins", () -> ORIGIN);
    }
    @Autowired MockMvc mvc;
    @Autowired AppUserMapper users;
    @Autowired RoleMapper roles;
    @Autowired UserRoleMapper userRoles;
    @Autowired PasswordEncoder encoder;
    @Autowired AuthService auth;
    @Autowired JwtService jwt;
    @Autowired AuthSessionMapper sessions;
    @Autowired AuthRefreshTokenMapper tokens;
    @Autowired JdbcTemplate jdbc;

    @Test
    void lostRefreshCookieAndNoJwtRevokesTheChainUsingItsUsedAncestor() throws Exception {
        var first = login();
        // Server committed rotation, but the browser only retained this previous Cookie.
        var successor = auth.refresh(first.refreshCookieValue(), "192.0.2.1");
        UUID sid = jwt.parseToken(successor.response().accessToken()).sessionId();
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(first.refreshCookieValue())).getState())
                .isEqualTo(AuthRefreshToken.USED);

        mvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", first.refreshCookieValue())))
                .andExpect(status().isNoContent()).andExpect(header().string("X-Auth-Session-Revoked", "true"));
        assertThat(sessions.selectById(sid).getRevokeReason()).isEqualTo("LOGOUT");
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(successor.refreshCookieValue())).getState())
                .isEqualTo(AuthRefreshToken.REVOKED);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + successor.response().accessToken()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REVOKED"));
        mvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", successor.refreshCookieValue())))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("REFRESH_INVALID"));
        // Retried logout can confirm an already-revoked chain, not just emit an optimistic 204.
        mvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", first.refreshCookieValue())))
                .andExpect(status().isNoContent()).andExpect(header().string("X-Auth-Session-Revoked", "true"));
        assertThat(sessions.selectById(sid).getRevokeReason()).isEqualTo("LOGOUT");
    }

    @Test
    void unknownCookieWithoutJwtIsUnconfirmedAndDoesNotRevokeUnrelatedSession() throws Exception {
        var active = login();
        UUID sid = jwt.parseToken(active.response().accessToken()).sessionId();
        MvcResult result = mvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", "unknown-" + UUID.randomUUID())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AUTH_LOGOUT_UNCONFIRMED"))
                .andReturn();
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(header -> header.startsWith("__Host-zhishu_refresh=") && header.contains("Max-Age=0"));
        assertThat(result.getResponse().getHeader("X-Auth-Session-Revoked")).isNull();
        assertThat(sessions.selectById(sid).getRevokedAt()).isNull();
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + active.response().accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void cookieAbsentFromRestoredStateCanBeExplicitlyForgottenBeforeFreshPasswordLogin() throws Exception {
        var lost = login();
        UUID lostSid = jwt.parseToken(lost.response().accessToken()).sessionId();
        String username = jwt.parseToken(lost.response().accessToken()).username();
        var unrelated = login();
        UUID unrelatedSid = jwt.parseToken(unrelated.response().accessToken()).sessionId();
        // Model a restored snapshot that predates this session; keep users and unrelated
        // state intact. Actual pg_dump/restore is covered by AuthUpgradeRecoveryTests.
        jdbc.update("DELETE FROM auth_session WHERE id = ?", lostSid);
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(lost.refreshCookieValue()))).isNull();

        var unknownCookie = new Cookie("__Host-zhishu_refresh", lost.refreshCookieValue());
        mvc.perform(csrfPost("/api/auth/logout").cookie(unknownCookie))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AUTH_LOGOUT_UNCONFIRMED"));
        var cleared = mvc.perform(csrfPost("/api/auth/forget-local").cookie(unknownCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localCredentialsCleared").value(true))
                .andExpect(jsonPath("$.serverRevocationConfirmed").value(false)).andReturn();
        assertThat(cleared.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(cleared.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(header -> header.startsWith("__Host-zhishu_refresh=;") && header.contains("Max-Age=0")
                        && header.contains("Path=/") && header.contains("HttpOnly") && header.contains("Secure"));
        assertThat(sessions.selectById(unrelatedSid).getRevokedAt()).isNull();

        var fresh = mvc.perform(csrfPost("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk()).andReturn();
        String freshAccess = JsonPath.read(fresh.getResponse().getContentAsString(), "$.accessToken");
        assertThat(jwt.parseToken(freshAccess).sessionId()).isNotEqualTo(lostSid);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + freshAccess))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + lost.response().accessToken()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_INVALID"));
        mvc.perform(csrfPost("/api/auth/refresh").cookie(unknownCookie))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("REFRESH_INVALID"));
    }

    @Test
    void explicitLocalClearDoesNotRevokeOrAuthenticateAKnownCookie() throws Exception {
        var active = login();
        UUID sid = jwt.parseToken(active.response().accessToken()).sessionId();
        mvc.perform(csrfPost("/api/auth/forget-local")
                        .cookie(new Cookie("__Host-zhishu_refresh", active.refreshCookieValue())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localCredentialsCleared").value(true))
                .andExpect(jsonPath("$.serverRevocationConfirmed").value(false));
        assertThat(sessions.selectById(sid).getRevokedAt()).isNull();
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(active.refreshCookieValue())).getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + active.response().accessToken()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/me").cookie(new Cookie("__Host-zhishu_refresh", active.refreshCookieValue())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anonymousLogoutAfterLocalClearCannotConfirmTheStillActiveDiscardedChain() throws Exception {
        var active = login();
        UUID sid = jwt.parseToken(active.response().accessToken()).sessionId();
        // Model Set-Cookie being applied while the local-clear body is lost to the caller.
        mvc.perform(csrfPost("/api/auth/forget-local")
                        .cookie(new Cookie("__Host-zhishu_refresh", active.refreshCookieValue())))
                .andExpect(status().isOk());
        mvc.perform(csrfPost("/api/auth/logout"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Auth-Session-Revoked", "false"));
        assertThat(sessions.selectById(sid).getRevokedAt()).isNull();
        assertThat(tokens.findByHash(AuthService.hashRefreshToken(active.refreshCookieValue())).getState())
                .isEqualTo(AuthRefreshToken.ACTIVE);
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + active.response().accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void usedCookieDoesNotBlockDifferentValidBearerAndDoesNotRevokeThatHistoricalChain() throws Exception {
        var a = login();
        var nextA = auth.refresh(a.refreshCookieValue(), "192.0.2.2");
        var b = login();
        UUID sidA = jwt.parseToken(nextA.response().accessToken()).sessionId();
        UUID sidB = jwt.parseToken(b.response().accessToken()).sessionId();
        mvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", a.refreshCookieValue()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.response().accessToken()))
                .andExpect(status().isNoContent());
        assertThat(sessions.selectById(sidB).getRevokedAt()).isNotNull();
        assertThat(sessions.selectById(sidA).getRevokedAt()).isNull();
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + nextA.response().accessToken()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + b.response().accessToken()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void twoValidDifferentCredentialsConflictWithoutRevokingEither() throws Exception {
        var a = login();
        var b = login();
        mvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", a.refreshCookieValue()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + b.response().accessToken()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AUTH_SESSION_MISMATCH"));
        for (var active : new AuthService.LoginResult[] {a, b}) {
            assertThat(sessions.selectById(jwt.parseToken(active.response().accessToken()).sessionId()).getRevokedAt()).isNull();
            mvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + active.response().accessToken()))
                    .andExpect(status().isOk());
        }
    }

    private AuthService.LoginResult login() {
        AppUser user = new AppUser();
        user.setUsername("logout-proof-" + UUID.randomUUID());
        user.setPasswordHash(encoder.encode(PASSWORD));
        user.setStatus("ENABLED");
        users.insert(user);
        userRoles.bindRole(user.getId(), roles.findByCode("CUSTOMER").getId());
        return auth.login(user.getUsername(), PASSWORD, null);
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        return post(path).header("Origin", ORIGIN)
                .cookie(csrf.getResponse().getCookie("XSRF-TOKEN"))
                .header("X-XSRF-TOKEN", (String) JsonPath.read(csrf.getResponse().getContentAsString(), "$.token"));
    }
}
