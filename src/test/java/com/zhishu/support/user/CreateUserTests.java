package com.zhishu.support.user;

import com.zhishu.support.auth.PostgresTestTarget;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.jayway.jsonpath.JsonPath;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@EnabledIf(value = "postgresAvailable", disabledReason = "No explicit local PostgreSQL target and Docker is unavailable")
class CreateUserTests {

    // 64 个随机十六进制字符，仅存在内存和一次性容器中
    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String SETUP_PASSWORD = "create-user-pass-123";
    private static final String NEW_PASSWORD = "customer-password";
    private static final int PASSWORD_MAX_BYTES = 72;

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
    private JdbcTemplate jdbcTemplate;

    @Test
    void adminCreatesEnabledCustomerUserAndReturns201WithPublicInfoOnly() throws Exception {
        String username = uniqueUsername("create_ok");

        MvcResult result = mockMvc.perform(createUser("   " + username + "  ", NEW_PASSWORD).with(bearerAdmin()))
                .andExpect(status().isCreated())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.username").value(username))
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("CUSTOMER"))
                .andReturn();

        // 响应只包含公开字段，不包含密码、密码哈希和管理员自己的令牌
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<Set<String>>read(body, "$.keys()"))
                .containsExactlyInAnyOrder("id", "username", "status", "roles");
        assertThat(body).doesNotContain("password", "Password", "passwordHash", "$2", "accessToken", "eyJ");

        AppUser saved = appUserMapper.selectById(((Number) JsonPath.read(body, "$.id")).longValue());
        assertThat(saved).isNotNull();
        assertThat(saved.getUsername()).isEqualTo(username);
    }

    @Test
    void createdUserPasswordIsStoredAsBcryptHashInsteadOfPlainText() throws Exception {
        AppUser saved = createAndLoadUser("create_hash");

        assertThat(saved.getPasswordHash())
                .isNotEqualTo(NEW_PASSWORD)
                .doesNotContain(NEW_PASSWORD)
                .startsWith("$2")
                .hasSize(60);
        assertThat(passwordEncoder.matches(NEW_PASSWORD, saved.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches("wrong-password", saved.getPasswordHash())).isFalse();

        // 同一接口创建的两个用户哈希互不相同（BCrypt 每次使用随机盐）
        AppUser another = createAndLoadUser("create_hash2");
        assertThat(another.getPasswordHash()).isNotEqualTo(saved.getPasswordHash());
    }

    @Test
    void createdUserHasOnlyCustomerRoleAndCanLoginWithTheNewPassword() throws Exception {
        AppUser created = createAndLoadUser("create_login");
        assertThat(created.getStatus()).isEqualTo("ENABLED");
        assertThat(userRoleMapper.selectRolesByUserId(created.getId()))
                .extracting(role -> role.getCode())
                .containsExactly("CUSTOMER");

        // 新账号用刚设置的密码走真实登录接口
        MvcResult loginResult = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(created.getUsername(), NEW_PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(loginResult.getResponse().getContentAsString(), "$.accessToken");

        JwtService.ParsedToken parsed = jwtService.parseToken(token);
        assertThat(parsed.userId()).isEqualTo(created.getId());
        assertThat(parsed.roles()).containsExactly("CUSTOMER");

        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(created.getUsername()))
                .andExpect(jsonPath("$.status").value("ENABLED"));

        // 新账号是客户角色，拿到的令牌不能继续创建用户
        mockMvc.perform(createUser(uniqueUsername("create_nested"), NEW_PASSWORD)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    void duplicateUsernameReturns409() throws Exception {
        String viaApi = uniqueUsername("create_dup_api");
        mockMvc.perform(createUser(viaApi, NEW_PASSWORD).with(bearerAdmin()))
                .andExpect(status().isCreated());

        // 首尾空格不同也算重复
        assertProblem(mockMvc.perform(createUser("  " + viaApi + "  ", NEW_PASSWORD).with(bearerAdmin())).andReturn(),
                409, "用户名已存在");
        assertThat(countUsers(viaApi)).isOne();

        // 不是通过接口创建、直接存在于数据库中的用户名同样返回 409，原有角色关联不受影响
        AppUser existing = insertUser("create_dup_db", "CUSTOMER");
        assertProblem(mockMvc.perform(createUser(existing.getUsername(), NEW_PASSWORD).with(bearerAdmin())).andReturn(),
                409, "用户名已存在");
        assertThat(countUsers(existing.getUsername())).isOne();
        assertThat(userRoleMapper.selectRolesByUserId(existing.getId())).hasSize(1);
    }

    @Test
    void blankOrMissingUsernameOrPasswordReturns400() throws Exception {
        Map<String, String> cases = Map.ofEntries(
                Map.entry("{\"username\":\"\",\"password\":\"some-pass\"}", "用户名不能为空"),
                Map.entry("{\"password\":\"some-pass\"}", "用户名不能为空"),
                Map.entry("{\"username\":\"   \\t \",\"password\":\"some-pass\"}", "用户名不能为空"),
                Map.entry("{\"username\":null,\"password\":\"some-pass\"}", "用户名不能为空"),
                Map.entry("{\"username\":\"create_blank\",\"password\":\"\"}", "密码不能为空"),
                Map.entry("{\"username\":\"create_blank\"}", "密码不能为空"),
                Map.entry("{\"username\":\"create_blank\",\"password\":\"   \"}", "密码不能为空"));

        Map<String, String> fieldByMessage = Map.of(
                "用户名不能为空", "username",
                "密码不能为空", "password");
        for (Map.Entry<String, String> testCase : cases.entrySet()) {
            MvcResult result = mockMvc.perform(post("/api/users")
                            .with(bearerAdmin())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(testCase.getKey()))
                    .andReturn();
            assertProblem(result, 400, testCase.getValue());
            assertFieldError(result, fieldByMessage.get(testCase.getValue()), testCase.getValue());
        }

        // 两个字段都不合法时，两条提示都会返回；Bean Validation 不保证多个错误的先后顺序
        MvcResult bothBlank = mockMvc.perform(post("/api/users")
                        .with(bearerAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail", containsString("用户名不能为空")))
                .andExpect(jsonPath("$.detail", containsString("密码不能为空")))
                .andExpect(jsonPath("$.instance").value("/api/users"))
                .andReturn();
        // 两个字段的错误各自保留，按 field 核对提示
        assertFieldError(bothBlank, "username", "用户名不能为空");
        assertFieldError(bothBlank, "password", "密码不能为空");
        assertThat(errorsOf(bothBlank)).hasSize(2);
        assertThat(bothBlank.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("some-pass", "accessToken", "eyJ", "rejectedValue");

        // 这些请求里唯一出现的用户名不能被创建
        assertThat(appUserMapper.findByUsername("create_blank")).isNull();
    }

    @Test
    void usernameLongerThanDatabaseLimitReturns400() throws Exception {
        MvcResult tooLong = mockMvc.perform(createUser("u".repeat(51), NEW_PASSWORD).with(bearerAdmin())).andReturn();
        assertProblem(tooLong, 400, "用户名长度不能超过 50 个字符");
        assertFieldError(tooLong, "username", "用户名长度不能超过 50 个字符");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE char_length(username) > 50", Long.class)).isZero();

        // 50 个字符是上限；长度在去除首尾空格后计算（41 位前缀 + 下划线 + 8 位随机串）
        String atLimit = uniqueUsername("x".repeat(41));
        assertThat(atLimit.length()).isEqualTo(50);
        mockMvc.perform(createUser("  " + atLimit + "  ", NEW_PASSWORD).with(bearerAdmin()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value(atLimit));
    }

    @Test
    void passwordUpTo72Utf8BytesIsAccepted() throws Exception {
        RequestPostProcessor admin = bearerAdmin();

        // 恰好 72 字节：单字节字符
        String asciiAtLimit = "a".repeat(PASSWORD_MAX_BYTES);
        assertThat(asciiAtLimit.getBytes(StandardCharsets.UTF_8)).hasSize(PASSWORD_MAX_BYTES);
        AppUser ascii = createAndLoadUser("create_pw_ascii", asciiAtLimit, admin);
        assertThat(passwordEncoder.matches(asciiAtLimit, ascii.getPasswordHash())).isTrue();

        // 恰好 72 字节：每个汉字 3 字节，只有 24 个字符，按字符数无法正确限制
        String multibyteAtLimit = "密".repeat(24);
        assertThat(multibyteAtLimit.getBytes(StandardCharsets.UTF_8)).hasSize(PASSWORD_MAX_BYTES);
        AppUser multibyte = createAndLoadUser("create_pw_cjk", multibyteAtLimit, admin);
        assertThat(passwordEncoder.matches(multibyteAtLimit, multibyte.getPasswordHash())).isTrue();
    }

    @Test
    void passwordLongerThan72Utf8BytesReturns400() throws Exception {
        RequestPostProcessor admin = bearerAdmin();

        // 73 字节的单字节字符
        String asciiOverLimit = "b".repeat(PASSWORD_MAX_BYTES + 1);
        String asciiUsername = uniqueUsername("create_pw_over_ascii");
        MvcResult asciiResult = mockMvc.perform(createUser(asciiUsername, asciiOverLimit).with(admin)).andReturn();
        assertProblem(asciiResult, 400, "密码不能超过 72 个 UTF-8 字节");
        assertFieldError(asciiResult, "password", "密码不能超过 72 个 UTF-8 字节");
        assertThat(appUserMapper.findByUsername(asciiUsername)).isNull();

        // 比上限多 1 个字节的汉字：24 个汉字加 1 个字母
        String multibyteOverLimit = "密".repeat(24) + "a";
        assertThat(multibyteOverLimit.getBytes(StandardCharsets.UTF_8)).hasSize(PASSWORD_MAX_BYTES + 1);
        String multibyteUsername = uniqueUsername("create_pw_over_cjk");
        MvcResult multibyteResult = mockMvc.perform(createUser(multibyteUsername, multibyteOverLimit).with(admin)).andReturn();
        assertProblem(multibyteResult, 400, "密码不能超过 72 个 UTF-8 字节");
        assertFieldError(multibyteResult, "password", "密码不能超过 72 个 UTF-8 字节");
        assertThat(appUserMapper.findByUsername(multibyteUsername)).isNull();

        // 36 个表情符号：只有 36 个字符，但每个占 4 字节，共 144 字节
        String emojiOverLimit = "\uD83D\uDE00".repeat(36);
        assertThat(emojiOverLimit.codePointCount(0, emojiOverLimit.length())).isEqualTo(36);
        assertThat(emojiOverLimit.getBytes(StandardCharsets.UTF_8)).hasSize(144);
        String emojiUsername = uniqueUsername("create_pw_over_emoji");
        MvcResult emojiResult = mockMvc.perform(createUser(emojiUsername, emojiOverLimit).with(admin)).andReturn();
        assertProblem(emojiResult, 400, "密码不能超过 72 个 UTF-8 字节");
        assertFieldError(emojiResult, "password", "密码不能超过 72 个 UTF-8 字节");
        assertThat(appUserMapper.findByUsername(emojiUsername)).isNull();
    }

    @Test
    void passwordIsUsedExactlyAsSubmittedWithoutTrimming() throws Exception {
        String paddedPassword = "  " + NEW_PASSWORD + "  ";
        AppUser created = createAndLoadUser("create_pw_trim", paddedPassword, bearerAdmin());

        assertThat(passwordEncoder.matches(paddedPassword, created.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(NEW_PASSWORD, created.getPasswordHash())).isFalse();

        // 带首尾空格的原密码可以登录，去掉空格后的密码不能
        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(("{\"username\":\"" + created.getUsername() + "\",\"password\":"
                                + "\"" + paddedPassword + "\"}").getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(created.getUsername(), NEW_PASSWORD)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void unauthenticatedRequestReturns401() throws Exception {
        assertProblem(mockMvc.perform(createUser(uniqueUsername("create_anon"), NEW_PASSWORD)).andReturn(),
                401, "未认证：请在 Authorization 头中携带 Bearer 访问令牌");
        assertProblem(mockMvc.perform(createUser(uniqueUsername("create_bad"), NEW_PASSWORD)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-valid-token"))
                        .andReturn(), 401, "令牌无效或已过期");
    }

    @Test
    void customerAndAgentAreForbidden() throws Exception {
        String customerToken = login(insertUser("create_forbid_c", "CUSTOMER"));
        String agentToken = login(insertUser("create_forbid_a", "AGENT"));
        String attemptedUsername = uniqueUsername("create_forbid_new");

        for (String token : List.of(customerToken, agentToken)) {
            MvcResult result = mockMvc.perform(createUser(attemptedUsername, NEW_PASSWORD)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                    .andReturn();
            assertProblem(result, 403, "无权限访问");
            // 403 不是认证失败，不应带 WWW-Authenticate
            assertThat(result.getResponse().getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
        }

        assertThat(appUserMapper.findByUsername(attemptedUsername)).isNull();
    }

    @Test
    void failureWhileBindingRoleRollsBackAndLeavesNoUserBehind() throws Exception {
        String username = uniqueUsername("create_rollback");
        RequestPostProcessor admin = bearerAdmin();
        long usersBefore = appUserMapper.selectCount(null);

        // 在数据库层让角色绑定失败：它在用户插入之后才触发，才能验证事务确实回滚
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION test_reject_user_role_insert() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'simulated role binding failure';
                END
                $$ LANGUAGE plpgsql
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER test_reject_user_role_insert
                BEFORE INSERT ON user_role
                FOR EACH ROW EXECUTE FUNCTION test_reject_user_role_insert()
                """);
        try {
            MvcResult result = mockMvc.perform(createUser(username, NEW_PASSWORD).with(admin)).andReturn();
            assertProblem(result, 500, "服务器内部错误");
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .doesNotContain("simulated", "$2");
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS test_reject_user_role_insert ON user_role");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_reject_user_role_insert()");
        }

        // 用户记录不能残留，也不能留下指向已回滚用户的角色关联
        assertThat(appUserMapper.findByUsername(username)).isNull();
        assertThat(appUserMapper.selectCount(null)).isEqualTo(usersBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_role ur LEFT JOIN app_user u ON u.id = ur.user_id WHERE u.id IS NULL",
                Long.class)).isZero();
    }

    @Test
    void malformedJsonReturns400WithoutEchoingPassword() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/users")
                        .with(bearerAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"create_malformed\",\"password\":\"Secret-Pass-987654\",\"extra\":"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("Secret-Pass-987654", "accessToken", "eyJ");
        assertThat(appUserMapper.findByUsername("create_malformed")).isNull();
    }

    /** 先建立管理员并走真实登录接口拿到令牌，再以该令牌发请求。 */
    private RequestPostProcessor bearerAdmin() throws Exception {
        String token = login(insertUser("create_admin", "ADMIN"));
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            return request;
        };
    }

    /** 显式按 UTF-8 编码请求体，保证中文和表情符号原样送达。 */
    private MockHttpServletRequestBuilder createUser(String username, String password) {
        String json = "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password);
        return post("/api/users")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.getBytes(StandardCharsets.UTF_8));
    }

    private AppUser createAndLoadUser(String scenario) throws Exception {
        return createAndLoadUser(scenario, NEW_PASSWORD, bearerAdmin());
    }

    private AppUser createAndLoadUser(String scenario, String password, RequestPostProcessor admin) throws Exception {
        MvcResult result = mockMvc.perform(createUser(uniqueUsername(scenario), password).with(admin))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.id")).longValue();
        return appUserMapper.selectById(id);
    }

    private long countUsers(String username) {
        return appUserMapper.selectCount(new LambdaQueryWrapper<AppUser>().eq(AppUser::getUsername, username));
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        MvcResult csrf = mockMvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String token = JsonPath.read(csrf.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.token");
        return post(path).cookie(csrf.getResponse().getCookie("XSRF-TOKEN"))
                .header("X-XSRF-TOKEN", token)
                .header("Origin", "http://localhost:5173");
    }

    private String login(AppUser user) throws Exception {
        MvcResult result = mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}"
                                .formatted(user.getUsername(), SETUP_PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
    }

    private AppUser insertUser(String scenario, String roleCode) {
        AppUser user = new AppUser();
        user.setUsername(uniqueUsername(scenario));
        user.setPasswordHash(passwordEncoder.encode(SETUP_PASSWORD));
        user.setStatus("ENABLED");
        appUserMapper.insert(user);
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode(roleCode).getId());
        return user;
    }

    private static String uniqueUsername(String scenario) {
        return scenario + "_" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** 按 field 核对 errors 中对应的 message，不依赖 errors 数组的顺序。 */
    private static void assertFieldError(MvcResult result, String field, String message) throws Exception {
        assertThat(errorsOf(result))
                .as("errors 必须包含字段 " + field + " 的提示")
                .anySatisfy(error -> {
                    assertThat(error.get("field")).isEqualTo(field);
                    assertThat(error.get("message")).isEqualTo(message);
                });
        // 每个错误项只有 field 和 message，不含 Bean Validation 的 rejectedValue 等内部字段
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("rejectedValue");
    }

    private static List<Map<String, Object>> errorsOf(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.errors");
    }

    /** 校验统一 ProblemDetail 格式，并确认错误响应不回显密码、密码哈希和令牌。 */
    private static void assertProblem(MvcResult result, int expectedStatus, String expectedDetail) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(expectedStatus);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((Integer) JsonPath.read(body, "$.status")).isEqualTo(expectedStatus);
        assertThat((String) JsonPath.read(body, "$.detail")).isEqualTo(expectedDetail);
        assertThat((String) JsonPath.read(body, "$.instance")).isEqualTo("/api/users");
        assertThat(body).doesNotContain(NEW_PASSWORD, "some-pass", "passwordHash", "accessToken", "eyJ");
    }
}
