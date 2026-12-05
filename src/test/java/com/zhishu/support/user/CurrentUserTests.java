package com.zhishu.support.user;

import com.zhishu.support.auth.PostgresTestTarget;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@EnabledIf(value = "postgresAvailable", disabledReason = "No explicit local PostgreSQL target and Docker is unavailable")
class CurrentUserTests {

    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String RAW_PASSWORD = "me-test-pass-123";

    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    static boolean postgresAvailable() {
        return PostgresTestTarget.available();
    }

    @AfterAll
    static void stopPostgres() {
        PostgresTestTarget.stop(postgres);
    }

    @DynamicPropertySource
    static void databaseAndJwtProperties(DynamicPropertyRegistry registry) {
        PostgresTestTarget.configure(registry, postgres);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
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
    private JdbcTemplate jdbc;

    @Test
    void meReturnsCurrentUserWithRolesFromDatabase() throws Exception {
        AppUser user = insertUser("me_ok", "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        String token = login(user.getUsername(), RAW_PASSWORD);

        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(user.getId()))
                .andExpect(jsonPath("$.username").value(user.getUsername()))
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value(containsInAnyOrder("CUSTOMER")));
    }

    @Test
    void meRejectsRequestWithoutToken() throws Exception {
        assertProblem(mockMvc.perform(get("/api/users/me")).andReturn(),
                401, "未认证：请在 Authorization 头中携带 Bearer 访问令牌");
    }

    @Test
    void securityChainIsStatelessAndNeverCreatesSession() throws Exception {
        // 默认会话策略下，未认证访问受保护接口会由 HttpSessionRequestCache 创建 Session 保存原请求；无状态配置下不应创建
        MvcResult unauthenticated = mockMvc.perform(get("/api/users/me")).andReturn();
        assertThat(unauthenticated.getResponse().getStatus()).isEqualTo(401);
        assertThat(unauthenticated.getRequest().getSession(false)).isNull();

        // 携带有效 JWT 的请求同样不创建 Session，也不下发 Cookie
        AppUser user = insertUser("me_sess", "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        String token = login(user.getUsername(), RAW_PASSWORD);
        MvcResult authenticated = mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(authenticated.getRequest().getSession(false)).isNull();
        assertThat(authenticated.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    void meRejectsInvalidToken() throws Exception {
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-valid-token"))
                        .andReturn(), 401, "令牌无效或已过期");
    }

    @Test
    void meRejectsExpiredToken() throws Exception {
        AppUser user = insertUser("me_exp", "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        List<String> roles = List.of("CUSTOMER");

        // 对照组：同样的签发逻辑，未过期的令牌可以通过
        String freshToken = SessionJwtFixtures.issue(jdbc, jwtService, user, roles,
                Instant.now().plus(5, ChronoUnit.MINUTES));
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + freshToken))
                .andExpect(status().isOk());

        // 签名和用户都正常，仅过期时间已过，必须返回 401
        String expiredToken = SessionJwtFixtures.issue(jdbc, jwtService, user, roles,
                Instant.now().minus(1, ChronoUnit.MINUTES));
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken))
                        .andReturn(), 401, "令牌无效或已过期");
    }

    @Test
    void meRejectsTokenWithWrongOrMissingIssuer() throws Exception {
        AppUser user = insertUser("me_iss", "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        List<String> roles = List.of("CUSTOMER");

        // 对照组：与下面两个令牌完全相同的构造方式，只有 iss 不同，必须 200
        String ourIssuerToken = signToken(user, roles, "zhishu-support");
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + ourIssuerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(user.getId()))
                .andExpect(jsonPath("$.username").value(user.getUsername()))
                .andExpect(jsonPath("$.roles").value(containsInAnyOrder("CUSTOMER")));

        // 签名有效、未过期，只是 iss 不是本服务
        String foreignIssuerToken = signToken(user, roles, "different-application");
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + foreignIssuerToken))
                        .andReturn(), 401, "令牌无效或已过期");

        // 签名有效、未过期，但缺少 iss
        String noIssuerToken = signToken(user, roles, null);
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + noIssuerToken))
                        .andReturn(), 401, "令牌无效或已过期");
    }

    @Test
    void meRejectsDisabledAccountEvenWithValidToken() throws Exception {
        AppUser user = insertUser("me_dis", "ENABLED");
        String token = login(user.getUsername(), RAW_PASSWORD);

        // 登录后才停用账号，旧令牌也必须失效
        user.setStatus("DISABLED");
        appUserMapper.updateById(user);

        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void meReflectsRoleChangedAfterLogin() throws Exception {
        AppUser user = insertUser("me_role", "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        String token = login(user.getUsername(), RAW_PASSWORD);

        // 登录后追加角色，接口应返回数据库中的最新角色，而不是令牌里的旧值
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("AGENT").getId());

        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(containsInAnyOrder("CUSTOMER", "AGENT")));
    }

    @Test
    void healthCheckAndSwaggerStayOpenWithoutToken() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        MvcResult apiDocs = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(JsonPath.<Set<String>>read(apiDocs.getResponse().getContentAsString(), "$.paths.keys()"))
                .contains("/api/auth/login", "/api/users/me", "/api/health");

        // springdoc 的欢迎页会 302 到实际 UI 地址，浏览器会自动跟随，这里同样跟随并验证最终页面可打开
        MvcResult welcome = mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        mockMvc.perform(get(welcome.getResponse().getRedirectedUrl()))
                .andExpect(status().isOk());
    }

    @Test
    void loginErrorUsesProblemDetailFormat() throws Exception {
        AppUser user = insertUser("me_login", "ENABLED");

        assertProblem(mockMvc.perform(csrfPost("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"wrong-password\"}".formatted(user.getUsername())))
                .andReturn(), 401, "用户名或密码错误");
    }

    /**
     * 在测试里用与生产签发完全相同的算法（HS256）、测试密钥、用户信息有效期自行签名，
     * 只改变是否设置 iss 及其值；不修改令牌文本，也不给生产签发接口增加 issuer 参数。
     * issuer 传 null 表示不写入 iss。
     */
    private String signToken(AppUser user, List<String> roles, String issuer) throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .audience("zhishu-api")
                .subject(user.getUsername())
                .claim("uid", user.getId())
                .claim("roles", roles)
                .claim("sid", SessionJwtFixtures.createSession(jdbc, user).toString())
                .claim("token_use", "access")
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plus(5, ChronoUnit.MINUTES)));
        if (issuer != null) {
            claims.issuer(issuer);
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims.build());
        jwt.sign(new MACSigner(JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private String login(String username, String rawPassword) throws Exception {
        MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, rawPassword)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        MvcResult csrf = mockMvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String token = JsonPath.read(csrf.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.token");
        return post(path).cookie(csrf.getResponse().getCookie("XSRF-TOKEN"))
                .header("X-XSRF-TOKEN", token)
                .header("Origin", "http://localhost:5173");
    }

    private static void assertProblem(MvcResult result, int expectedStatus, String expectedDetail) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(expectedStatus);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        assertThat(result.getResponse().getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((Integer) JsonPath.read(body, "$.status")).isEqualTo(expectedStatus);
        assertThat((String) JsonPath.read(body, "$.detail")).isEqualTo(expectedDetail);
        assertThat((String) JsonPath.read(body, "$.instance")).isNotBlank();
    }

    private AppUser insertUser(String scenario, String status) {
        AppUser user = new AppUser();
        user.setUsername("me_" + scenario + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
        user.setStatus(status);
        appUserMapper.insert(user);
        return user;
    }
}
