package com.zhishu.support.auth;

import com.jayway.jsonpath.JsonPath;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.auth.service.AuthService;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@EnabledIf("postgresAvailable")
class AuthControllerTests {

    static boolean postgresAvailable() { return PostgresTestTarget.available(); }

    @AfterAll
    static void stopPostgres() { PostgresTestTarget.stop(postgres); }

    // 64 个随机十六进制字符，仅存在内存和一次性容器中
    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String RAW_PASSWORD = "login-test-pass-123";

    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseAndJwtProperties(DynamicPropertyRegistry registry) {
        PostgresTestTarget.configure(registry, postgres);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        registry.add("app.jwt.expiration-minutes", () -> "480");
        registry.add("app.auth.session.absolute-lifetime", () -> "30d");
        registry.add("app.auth.refresh-token.lifetime", () -> "7d");
        registry.add("app.auth.allowed-origins", () -> "http://localhost:5173");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppUserMapper appUserMapper;

    @Autowired
    private UserRoleMapper userRoleMapper;

    @Autowired
    private RoleMapper roleMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private AuthSessionMapper sessions;

    @Autowired
    private AuthRefreshTokenMapper refreshTokens;

    @Autowired
    private AuthSessionPersistence persistence;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void loginSucceedsForEnabledUserAndReturnsValidJwt() throws Exception {
        AppUser user = insertUser("ok", "ENABLED", RAW_PASSWORD);
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());

        MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.expiresInSeconds").value(28800))
                .andReturn();

        String token = com.jayway.jsonpath.JsonPath
                .read(result.getResponse().getContentAsString(), "$.accessToken");
        JwtService.ParsedToken parsed = jwtService.parseToken(token);
        assertThat(parsed.username()).isEqualTo(user.getUsername());
        assertThat(parsed.userId()).isEqualTo(user.getId());
        assertThat(parsed.roles()).containsExactly("CUSTOMER");
        assertThat(parsed.sessionId()).isNotNull();
        assertThat(parsed.tokenUse()).isEqualTo("access");
        assertThat(Duration.between(java.time.Instant.now(), parsed.expiresAt()).toHours()).isBetween(7L, 8L);
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        String refreshCookie = refreshCookieValue(result);
        assertThat(result.getResponse().getContentAsString()).doesNotContain(refreshCookie, "refreshToken");
        assertThat(result.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("__Host-zhishu_refresh=")
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Lax")
                .contains("Path=/");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE id = ? AND user_id = ?",
                Integer.class, parsed.sessionId(), user.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_token WHERE session_id = ? AND token_hash = ?",
                Integer.class, parsed.sessionId(), AuthService.hashRefreshToken(refreshCookie))).isEqualTo(1);
    }

    @Test
    void loginFailsWithWrongPassword() throws Exception {
        AppUser user = insertUser("wrong_pass", "ENABLED", RAW_PASSWORD);

        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"not-the-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginFailsForUnknownUser() throws Exception {
        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"no_such_user\",\"password\":\"whatever\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginFailsForDisabledAccount() throws Exception {
        AppUser user = insertUser("disabled", "DISABLED", RAW_PASSWORD);

        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginSucceedsWithPasswordAtUtf8ByteLimit() throws Exception {
        String password = "a".repeat(64) + "12345678";
        assertThat(password.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(72);

        AppUser user = insertUser("max_bytes", "ENABLED", password);

        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), password)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    void loginRejectsPasswordBeyondUtf8ByteLimit() throws Exception {
        String password = "a".repeat(64) + "12345678";
        AppUser user = insertUser("too_many_bytes", "ENABLED", password);

        MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), password + "x")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail", containsString("密码不能超过 72 个 UTF-8 字节")))
                .andReturn();

        assertFieldError(result, "password", "密码不能超过 72 个 UTF-8 字节");
        // errors 只包含字段名和提示，不回显提交的密码原值
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain(password, "rejectedValue", "passwordHash", "accessToken", "eyJ");
    }

    @Test
    void loginRejectsMultibytePasswordBeyondUtf8ByteLimit() throws Exception {
        AppUser user = insertUser("multibyte", "ENABLED", RAW_PASSWORD);

        // 30 个中文字符（3 字节/字符，共 90 字节）与 19 个表情（4 字节/个，共 76 字节）都不到 72 个字符，但超过 72 字节
        String chinese = "\u4e2d".repeat(30);
        String emoji = new String(Character.toChars(0x1F600)).repeat(19);

        for (String password : new String[]{chinese, emoji}) {
            assertThat(password.length()).isLessThan(72);
            assertThat(password.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);

            MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                    .formatted(user.getUsername(), password)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400))
                    .andExpect(jsonPath("$.detail", containsString("密码不能超过 72 个 UTF-8 字节")))
                    .andReturn();

            assertFieldError(result, "password", "密码不能超过 72 个 UTF-8 字节");
        }
    }

    @Test
    void loginRejectsBlankFields() throws Exception {
        MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail", containsString("用户名不能为空")))
                .andExpect(jsonPath("$.detail", containsString("密码不能为空")))
                .andExpect(jsonPath("$.instance").value("/api/auth/login"))
                .andReturn();

        // 两个字段的校验错误都要出现在 errors 中，按 field 核对提示，不依赖数组顺序
        assertFieldError(result, "username", "用户名不能为空");
        assertFieldError(result, "password", "密码不能为空");
        assertThat(errorsOf(result)).hasSize(2);
    }

    @Test
    void csrfEndpointReturnsReadableCsrfTokenAndNoStoreHeaders() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/csrf"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.headerName").value("X-XSRF-TOKEN"))
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn();
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(result.getResponse().getHeader(HttpHeaders.SET_COOKIE)).contains("XSRF-TOKEN=");
    }

    @Test
    void loginRejectsMissingCsrfTokenAndUnapprovedOrigin() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .header("Origin", "http://localhost:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"whatever\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        MvcResult csrf = mockMvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        Cookie csrfCookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        String csrfValue = JsonPath.read(csrf.getResponse().getContentAsString(), "$.token");
        mockMvc.perform(post("/api/auth/login")
                        .cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfValue)
                        .header("Origin", "https://attacker.example")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"whatever\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));
    }

    @Test
    void failedRoleLookupReturns503WithoutConsumingCookieAndTheSameCookieWorksAfterRecovery() throws Exception {
        AppUser user = insertUser("refresh_roles_failure", "ENABLED", RAW_PASSWORD);
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        String rawRefresh = refreshCookieValue(login);
        AuthRefreshToken first = refreshTokens.findByHash(AuthService.hashRefreshToken(rawRefresh));

        // An actual PostgreSQL read failure after the token/session lookup, before rotation.
        jdbc.execute("ALTER TABLE user_role RENAME TO auth_test_unavailable_user_role");
        try {
            MvcResult failed = mockMvc.perform(csrfPost("/api/auth/refresh")
                            .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("AUTH_TEMPORARY_FAILURE"))
                    .andReturn();
            assertThat(failed.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
            assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
            assertThat(sessions.selectById(first.getSessionId()).getRotationCounter()).isEqualTo(1L);
            assertThat(refreshTokens.findRecentHistory(first.getSessionId(), 10)).hasSize(1);
        } finally {
            jdbc.execute("ALTER TABLE auth_test_unavailable_user_role RENAME TO user_role");
        }

        MvcResult recovered = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                .andExpect(status().isOk()).andReturn();
        assertThat(jwtService.parseToken(JsonPath.read(recovered.getResponse().getContentAsString(), "$.accessToken"))
                .roles()).containsExactly("CUSTOMER");
        AuthRefreshToken successor = refreshTokens.findByHash(AuthService.hashRefreshToken(refreshCookieValue(recovered)));
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.USED);
        assertThat(successor.getState()).isEqualTo(AuthRefreshToken.ACTIVE);
        assertThat(successor.getGeneration()).isEqualTo(2L);
    }

    @Test
    void failedSuccessAuditRollsBackLoginReplacementAndRefreshAndAllowsRetry() throws Exception {
        AppUser user = insertUser("auth_audit_failure", "ENABLED", RAW_PASSWORD);
        String loginBody = "{\"username\":\"%s\",\"password\":\"%s\"}"
                .formatted(user.getUsername(), RAW_PASSWORD);
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                .andExpect(status().isOk()).andReturn();
        String rawRefresh = refreshCookieValue(login);
        AuthRefreshToken first = refreshTokens.findByHash(AuthService.hashRefreshToken(rawRefresh));

        jdbc.execute("""
                CREATE FUNCTION reject_test_auth_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'forced authentication audit failure'; END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER test_reject_auth_audit BEFORE INSERT ON audit_log FOR EACH ROW
                WHEN (NEW.action IN ('LOGIN', 'REFRESH_SESSION') AND NEW.outcome = 'SUCCESS')
                EXECUTE FUNCTION reject_test_auth_audit()
                """);
        try {
            MvcResult failedLogin = mockMvc.perform(csrfPost("/api/auth/login")
                            .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh))
                            .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("AUTH_TEMPORARY_FAILURE")).andReturn();
            assertThat(failedLogin.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE user_id = ?",
                    Integer.class, user.getId())).isEqualTo(1);
            assertThat(sessions.selectById(first.getSessionId()).getRevokedAt()).isNull();

            MvcResult failedRefresh = mockMvc.perform(csrfPost("/api/auth/refresh")
                            .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("AUTH_TEMPORARY_FAILURE")).andReturn();
            assertThat(failedRefresh.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
            assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);
            assertThat(sessions.selectById(first.getSessionId()).getRotationCounter()).isEqualTo(1L);
            assertThat(refreshTokens.findRecentHistory(first.getSessionId(), 10)).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE actor_id = ?",
                    Integer.class, user.getId())).isEqualTo(1);
        } finally {
            jdbc.execute("DROP TRIGGER test_reject_auth_audit ON audit_log");
            jdbc.execute("DROP FUNCTION reject_test_auth_audit()");
        }

        MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                .andExpect(status().isOk()).andReturn();
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.USED);
        mockMvc.perform(csrfPost("/api/auth/login")
                        .cookie(new Cookie("__Host-zhishu_refresh", refreshCookieValue(refreshed)))
                        .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                .andExpect(status().isOk());
        assertThat(sessions.selectById(first.getSessionId()).getRevokeReason()).isEqualTo("LOGIN_REPLACED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE actor_id = ? AND outcome = 'SUCCESS'",
                Integer.class, user.getId())).isEqualTo(3);
    }

    @Test
    void refreshRollsSevenDaysAndOldCredentialSurvivesFailedRotation() throws Exception {
        AppUser user = insertUser("refresh_pending", "ENABLED", RAW_PASSWORD);
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        String rawRefresh = refreshCookieValue(login);
        UUID sessionId = jwtService.parseToken(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"))
                .sessionId();
        AuthSession session = sessions.selectById(sessionId);
        AuthRefreshToken first = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
        assertThat(Duration.between(session.getCreatedAt(), session.getAbsoluteExpiresAt())).isEqualTo(Duration.ofDays(30));
        assertThat(Duration.between(first.getCreatedAt(), first.getExpiresAt())).isEqualTo(Duration.ofDays(7));
        assertThat(login.getResponse().getCookie("__Host-zhishu_refresh").getMaxAge())
                .isBetween(604790, 604800);

        AuthRefreshToken failedSuccessor = new AuthRefreshToken();
        failedSuccessor.setId(UUID.randomUUID());
        failedSuccessor.setSessionId(sessionId);
        failedSuccessor.setTokenHash(first.getTokenHash());
        failedSuccessor.setHashVersion((short) 1);
        failedSuccessor.setGeneration(2L);
        failedSuccessor.setExpiresAt(OffsetDateTime.now(ZoneOffset.UTC).plusDays(7));
        failedSuccessor.setState(AuthRefreshToken.ACTIVE);
        assertThatThrownBy(() -> persistence.rotateRefreshToken(user.getId(), sessionId, first.getTokenHash(),
                OffsetDateTime.now(ZoneOffset.UTC), failedSuccessor))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(refreshTokens.selectById(first.getId()).getState()).isEqualTo(AuthRefreshToken.ACTIVE);

        MvcResult refreshed = mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresInSeconds").value(28800))
                .andReturn();

        String rotatedRawToken = refreshCookieValue(refreshed);
        assertThat(refreshed.getResponse().getContentAsString()).doesNotContain(rotatedRawToken, "refreshToken");
        assertThat(refreshed.getResponse().getCookie("__Host-zhishu_refresh").getMaxAge())
                .isBetween(604790, 604800);
        AuthRefreshToken next = refreshTokens.findRecentHistory(sessionId, 1).getFirst();
        assertThat(next.getGeneration()).isEqualTo(2L);
        assertThat(Duration.between(next.getCreatedAt(), next.getExpiresAt())).isEqualTo(Duration.ofDays(7));
        assertThat(next.getExpiresAt()).isBefore(session.getAbsoluteExpiresAt());
        assertThat(jwtService.parseToken(JsonPath.read(refreshed.getResponse().getContentAsString(), "$.accessToken"))
                .expiresAt()).isBeforeOrEqualTo(session.getAbsoluteExpiresAt().toInstant());
        assertThat(sessions.selectById(sessionId).getRevokedAt()).isNull();
    }

    @Test
    void businessApiDoesNotAuthenticateFromRefreshCookieAndExpiredBearerHasStableCode() throws Exception {
        mockMvc.perform(get("/api/users/me")
                        .cookie(new Cookie("__Host-zhishu_refresh", "not-an-access-token")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        AppUser user = insertUser("expired_bearer", "ENABLED", RAW_PASSWORD);
        String expired = jwtService.issueToken(user, List.of("CUSTOMER"),
                java.time.Instant.now().minusSeconds(1));
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("ACCESS_TOKEN_EXPIRED"));
    }

    @Test
    void logoutRevokesTheCookieSessionAndClearsItsCookie() throws Exception {
        AppUser user = insertUser("logout", "ENABLED", RAW_PASSWORD);
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        String rawRefresh = refreshCookieValue(login);
        String accessToken = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        UUID sessionId = jwtService.parseToken(accessToken).sessionId();

        MvcResult logout = mockMvc.perform(csrfPost("/api/auth/logout")
                        .cookie(new Cookie("__Host-zhishu_refresh", rawRefresh)))
                .andExpect(status().isNoContent())
                .andReturn();

        assertThat(logout.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anySatisfy(header -> assertThat(header).contains("__Host-zhishu_refresh=").contains("Max-Age=0"));
        assertThat(sessions.selectById(sessionId).getRevokedAt()).isNotNull();
        assertThat(refreshTokens.findRecentHistory(sessionId, 10))
                .singleElement().extracting(AuthRefreshToken::getState).isEqualTo(AuthRefreshToken.REVOKED);
    }

    @Test
    void reusedRefreshGenerationRevokesItsSessionBeforeReturningUnauthorized() throws Exception {
        AppUser user = insertUser("reuse", "ENABLED", RAW_PASSWORD);
        MvcResult login = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk()).andReturn();
        String oldRefresh = refreshCookieValue(login);
        UUID sessionId = jwtService.parseToken(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"))
                .sessionId();
        AuthSession session = sessions.selectById(sessionId);
        AuthRefreshToken successor = new AuthRefreshToken();
        successor.setId(UUID.randomUUID());
        successor.setSessionId(sessionId);
        successor.setTokenHash(AuthService.hashRefreshToken("test-successor-" + UUID.randomUUID()));
        successor.setHashVersion((short) 1);
        successor.setGeneration(2L);
        successor.setExpiresAt(session.getAbsoluteExpiresAt().minusDays(1));
        successor.setState(AuthRefreshToken.ACTIVE);
        assertThat(persistence.rotateRefreshToken(user.getId(), sessionId,
                AuthService.hashRefreshToken(oldRefresh), OffsetDateTime.now(ZoneOffset.UTC), successor))
                .isEqualTo(AuthSessionPersistence.RotationResult.ROTATED);

        mockMvc.perform(csrfPost("/api/auth/refresh")
                        .cookie(new Cookie("__Host-zhishu_refresh", oldRefresh)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REFRESH_INVALID"));

        assertThat(sessions.selectById(sessionId).getRevokedAt()).isNotNull();
        assertThat(refreshTokens.selectById(successor.getId()).getState()).isEqualTo(AuthRefreshToken.REVOKED);
    }

    /** 按 field 核对 errors 中对应的 message，不依赖 errors 数组的顺序。 */
    private static void assertFieldError(MvcResult result, String field, String message) throws Exception {
        assertThat(errorsOf(result))
                .as("errors 必须包含字段 " + field + " 的提示")
                .anySatisfy(error -> {
                    assertThat(error.get("field")).isEqualTo(field);
                    assertThat(error.get("message")).isEqualTo(message);
                });
    }

    private static List<Map<String, Object>> errorsOf(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.errors");
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        MvcResult csrf = mockMvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        Cookie csrfCookie = csrf.getResponse().getCookie("XSRF-TOKEN");
        String csrfValue = JsonPath.read(csrf.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.token");
        return post(path)
                .cookie(csrfCookie)
                .header("X-XSRF-TOKEN", csrfValue)
                .header("Origin", "http://localhost:5173");
    }

    private static String refreshCookieValue(MvcResult result) {
        String setCookie = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(value -> value.startsWith("__Host-zhishu_refresh="))
                .findFirst().orElseThrow();
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }

    private AppUser insertUser(String scenario, String status, String rawPassword) {
        AppUser user = new AppUser();
        user.setUsername("login_" + scenario + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setStatus(status);
        appUserMapper.insert(user);
        return user;
    }
}
