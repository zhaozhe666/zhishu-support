package com.zhishu.support.auth;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class AuthControllerTests {

    // 64 个随机十六进制字符，仅存在内存和一次性容器中
    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String RAW_PASSWORD = "login-test-pass-123";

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
        registry.add("app.jwt.expiration-minutes", () -> "30");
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
    void loginSucceedsForEnabledUserAndReturnsValidJwt() throws Exception {
        AppUser user = insertUser("ok", "ENABLED", RAW_PASSWORD);
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), RAW_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.expiresInSeconds").value(1800))
                .andReturn();

        String token = com.jayway.jsonpath.JsonPath
                .read(result.getResponse().getContentAsString(), "$.accessToken");
        JwtService.ParsedToken parsed = jwtService.parseToken(token);
        assertThat(parsed.username()).isEqualTo(user.getUsername());
        assertThat(parsed.userId()).isEqualTo(user.getId());
        assertThat(parsed.roles()).containsExactly("CUSTOMER");
    }

    @Test
    void loginFailsWithWrongPassword() throws Exception {
        AppUser user = insertUser("wrong_pass", "ENABLED", RAW_PASSWORD);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"not-the-password\"}"
                                .formatted(user.getUsername())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginFailsForUnknownUser() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"no_such_user\",\"password\":\"whatever\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginFailsForDisabledAccount() throws Exception {
        AppUser user = insertUser("disabled", "DISABLED", RAW_PASSWORD);

        mockMvc.perform(post("/api/auth/login")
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

        mockMvc.perform(post("/api/auth/login")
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

        MvcResult result = mockMvc.perform(post("/api/auth/login")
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

            MvcResult result = mockMvc.perform(post("/api/auth/login")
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
        MvcResult result = mockMvc.perform(post("/api/auth/login")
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

    private AppUser insertUser(String scenario, String status, String rawPassword) {
        AppUser user = new AppUser();
        user.setUsername("login_" + scenario + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setStatus(status);
        appUserMapper.insert(user);
        return user;
    }
}
