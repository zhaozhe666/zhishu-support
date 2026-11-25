package com.zhishu.support.user;

import com.jayway.jsonpath.JsonPath;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
@Testcontainers(disabledWithoutDocker = true)
class CurrentUserTests {

    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String RAW_PASSWORD = "me-test-pass-123";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseAndJwtProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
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
        String freshToken = jwtService.issueToken(user, roles, Instant.now().plus(5, ChronoUnit.MINUTES));
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + freshToken))
                .andExpect(status().isOk());

        // 签名和用户都正常，仅过期时间已过，必须返回 401
        String expiredToken = jwtService.issueToken(user, roles, Instant.now().minus(1, ChronoUnit.MINUTES));
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken))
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

        assertProblem(mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"wrong-password\"}".formatted(user.getUsername())))
                .andReturn(), 401, "用户名或密码错误");
    }

    private String login(String username, String rawPassword) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, rawPassword)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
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
