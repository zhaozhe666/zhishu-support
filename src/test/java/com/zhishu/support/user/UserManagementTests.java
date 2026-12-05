package com.zhishu.support.user;

import com.zhishu.support.auth.PostgresTestTarget;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.Option;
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
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@EnabledIf(value = "postgresAvailable", disabledReason = "No explicit local PostgreSQL target and Docker is unavailable")
class UserManagementTests {

    // 64 个随机十六进制字符，仅存在内存和一次性容器中
    private static final String JWT_SECRET = UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    private static final String SETUP_PASSWORD = "manage-user-pass-123";
    private static final String USER_PASSWORD = "customer-password";
    /** 读取 OpenAPI 文档时，缺失的字段返回 null 而不是抛异常。 */
    private static final Configuration JSONPATH_MISSING_AS_NULL = Configuration.defaultConfiguration()
            .addOptions(Option.DEFAULT_PATH_LEAF_TO_NULL);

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

    @Test
    void setRolesRevokesOldSessionsAndNewLoginReflectsNewRoles() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser customer = createCustomerViaApi(admin);
        // 客户在改角色之前登录。
        String customerToken = login(customer.getUsername(), USER_PASSWORD);
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(containsInAnyOrder("CUSTOMER")));

        MvcResult result = mockMvc.perform(setRoles(customer.getId(), "[\"AGENT\"]").with(admin))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(customer.getId()))
                .andExpect(jsonPath("$.username").value(customer.getUsername()))
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("AGENT"))
                .andReturn();
        assertPublicFieldsOnly(result);
        assertThat(roleCodesOf(customer.getId())).containsExactly("AGENT");

        // 实际角色变更撤销原会话，必须重新登录。
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isUnauthorized());
        String agentToken = login(customer.getUsername(), USER_PASSWORD);
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + agentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value("AGENT"));

        // 客服角色不能创建用户
        mockMvc.perform(post("/api/users")
                        .with(bearer(agentToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + uniqueUsername("mgmt_agent_create") + "\",\"password\":\"" + USER_PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // 提升管理员同样撤销旧会话，新登录才获得管理员权限。
        mockMvc.perform(setRoles(customer.getId(), "[\"ADMIN\"]").with(admin))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + agentToken))
                .andExpect(status().isUnauthorized());
        String promotedToken = login(customer.getUsername(), USER_PASSWORD);
        mockMvc.perform(post("/api/users")
                        .with(bearer(promotedToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + uniqueUsername("mgmt_admin_create") + "\",\"password\":\"" + USER_PASSWORD + "\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void setRolesAcceptsMultipleRolesAndKeepsOnlyOneCopyOfDuplicates() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser user = createCustomerViaApi(admin);

        mockMvc.perform(setRoles(user.getId(), "[\"AGENT\",\"ADMIN\",\"AGENT\"]").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").value(containsInAnyOrder("AGENT", "ADMIN")));

        assertThat(roleCodesOf(user.getId())).containsExactlyInAnyOrder("AGENT", "ADMIN");
    }

    @Test
    void setRolesRejectsInvalidInputAndKeepsExistingRoles() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser user = createCustomerViaApi(admin);

        assertProblem(mockMvc.perform(setRoles(user.getId(), "[\"SUPERUSER\"]").with(admin)).andReturn(),
                400, "角色不存在：SUPERUSER");

        // 参数校验失败使用统一的 errors 格式：列表字段保留框架给出的索引路径
        MvcResult emptyRoles = mockMvc.perform(setRoles(user.getId(), "[]").with(admin)).andReturn();
        assertProblem(emptyRoles, 400, "角色列表不能为空");
        assertFieldError(emptyRoles, "roles", "角色列表不能为空");

        MvcResult nullElement = mockMvc.perform(setRoles(user.getId(), "[\"AGENT\",null]").with(admin)).andReturn();
        assertProblem(nullElement, 400, "角色编码不能为空");
        assertFieldError(nullElement, "roles[1]", "角色编码不能为空");

        MvcResult blankElement = mockMvc.perform(setRoles(user.getId(), "[\"AGENT\",\"  \"]").with(admin)).andReturn();
        assertProblem(blankElement, 400, "角色编码不能为空");
        assertFieldError(blankElement, "roles[1]", "角色编码不能为空");

        MvcResult missingRoles = mockMvc.perform(putJson(rolesPath(user.getId()), "{}").with(admin)).andReturn();
        assertProblem(missingRoles, 400, "角色列表不能为空");
        assertFieldError(missingRoles, "roles", "角色列表不能为空");

        // 所有失败的请求都不能改动原有角色
        assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");
    }

    @Test
    void setRolesReturns404ForUnknownUserAnd400ForNonNumericId() throws Exception {
        RequestPostProcessor admin = bearerAdmin();

        assertProblem(mockMvc.perform(setRoles(9_999_999L, "[\"AGENT\"]").with(admin)).andReturn(),
                404, "用户不存在");
        assertProblem(mockMvc.perform(setRoles(0L, "[\"AGENT\"]").with(admin)).andReturn(),
                404, "用户不存在");

        MvcResult nonNumeric = mockMvc.perform(putJson("/api/users/abc/roles", "{\"roles\":[\"AGENT\"]}").with(admin)).andReturn();
        assertThat(nonNumeric.getResponse().getStatus()).isEqualTo(400);
        assertThat(nonNumeric.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    }

    @Test
    void setRolesAndStatusRequireAdmin() throws Exception {
        AppUser user = createCustomerViaApi(bearerAdmin());
        String customerToken = login(insertUser("mgmt_self_c", "CUSTOMER").getUsername(), SETUP_PASSWORD);
        String agentToken = login(insertUser("mgmt_self_a", "AGENT").getUsername(), SETUP_PASSWORD);

        assertProblem(mockMvc.perform(setRoles(user.getId(), "[\"AGENT\"]")).andReturn(),
                401, "未认证：请在 Authorization 头中携带 Bearer 访问令牌");
        assertProblem(mockMvc.perform(setStatus(user.getId(), "DISABLED")).andReturn(),
                401, "未认证：请在 Authorization 头中携带 Bearer 访问令牌");

        for (String token : List.of(customerToken, agentToken)) {
            assertProblem(mockMvc.perform(setRoles(user.getId(), "[\"ADMIN\"]")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn(),
                    403, "无权限访问");
            assertProblem(mockMvc.perform(setStatus(user.getId(), "DISABLED")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn(),
                    403, "无权限访问");
        }

        assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");
        assertThat(appUserMapper.selectById(user.getId()).getStatus()).isEqualTo("ENABLED");
    }

    @Test
    void disablingAccountBlocksExistingTokenAndNewLogin() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser user = createCustomerViaApi(admin);
        String oldToken = login(user.getUsername(), USER_PASSWORD);
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken))
                .andExpect(status().isOk());

        MvcResult result = mockMvc.perform(setStatus(user.getId(), "DISABLED").with(admin))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(user.getId()))
                .andExpect(jsonPath("$.username").value(user.getUsername()))
                .andExpect(jsonPath("$.status").value("DISABLED"))
                .andExpect(jsonPath("$.roles").value("CUSTOMER"))
                .andReturn();
        assertPublicFieldsOnly(result);

        // 停用后，之前签发的令牌不能再访问 /me
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken)).andReturn(),
                401, "账号不存在或已停用");
        // 也不能重新登录，即使密码正确
        assertProblem(loginResult(user.getUsername(), USER_PASSWORD), 401, "账号已被禁用");
        assertProblem(loginResult(user.getUsername(), "wrong-password"), 401, "用户名或密码错误");

        // 停用只改状态：用户名、密码哈希和角色都保持不变
        AppUser disabled = appUserMapper.selectById(user.getId());
        assertThat(disabled.getUsername()).isEqualTo(user.getUsername());
        assertThat(disabled.getPasswordHash()).isEqualTo(user.getPasswordHash());
        assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");
    }

    @Test
    void enablingAccountRestoresLogin() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser user = createCustomerViaApi(admin);
        String oldToken = login(user.getUsername(), USER_PASSWORD);
        mockMvc.perform(setStatus(user.getId(), "DISABLED").with(admin)).andExpect(status().isOk());
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(setStatus(user.getId(), "ENABLED").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("CUSTOMER"));

        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken))
                .andExpect(status().isUnauthorized());

        // 重新启用后可以用原密码登录，角色没有丢
        String newToken = login(user.getUsername(), USER_PASSWORD);
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(user.getUsername()))
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("CUSTOMER"));
        assertThat(appUserMapper.selectById(user.getId()).getPasswordHash()).isEqualTo(user.getPasswordHash());
    }

    @Test
    void setStatusRejectsInvalidStatusAndUnknownUser() throws Exception {
        RequestPostProcessor admin = bearerAdmin();
        AppUser user = createCustomerViaApi(admin);

        MvcResult locked = mockMvc.perform(setStatus(user.getId(), "LOCKED").with(admin)).andReturn();
        assertProblem(locked, 400, "账号状态只能是 ENABLED 或 DISABLED");
        assertFieldError(locked, "status", "账号状态只能是 ENABLED 或 DISABLED");

        MvcResult lowercase = mockMvc.perform(setStatus(user.getId(), "enabled").with(admin)).andReturn();
        assertProblem(lowercase, 400, "账号状态只能是 ENABLED 或 DISABLED");
        assertFieldError(lowercase, "status", "账号状态只能是 ENABLED 或 DISABLED");

        MvcResult emptyStatus = mockMvc.perform(setStatus(user.getId(), "").with(admin)).andReturn();
        assertProblem(emptyStatus, 400, "账号状态只能是 ENABLED 或 DISABLED");
        assertFieldError(emptyStatus, "status", "账号状态只能是 ENABLED 或 DISABLED");

        MvcResult missingStatus = mockMvc.perform(putJson(statusPath(user.getId()), "{}").with(admin)).andReturn();
        assertProblem(missingStatus, 400, "账号状态不能为空");
        assertFieldError(missingStatus, "status", "账号状态不能为空");
        assertProblem(mockMvc.perform(setStatus(9_999_999L, "DISABLED").with(admin)).andReturn(),
                404, "用户不存在");

        assertThat(appUserMapper.selectById(user.getId()).getStatus()).isEqualTo("ENABLED");
    }

    @Test
    void fullFlowCreateAgentLoginAsAgentThenDisable() throws Exception {
        RequestPostProcessor admin = bearerAdmin();

        // 1. 管理员创建账号：默认启用，角色是客户
        AppUser agent = createCustomerViaApi(admin);

        // 2. 管理员把账号设为客服
        mockMvc.perform(setRoles(agent.getId(), "[\"AGENT\"]").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("AGENT"));

        // 3. 客服登录并查看 /me
        String agentToken = login(agent.getUsername(), USER_PASSWORD);
        mockMvc.perform(get("/api/users/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + agentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(agent.getId()))
                .andExpect(jsonPath("$.username").value(agent.getUsername()))
                .andExpect(jsonPath("$.status").value("ENABLED"))
                .andExpect(jsonPath("$.roles").value("AGENT"));

        // 4. 管理员停用客服
        mockMvc.perform(setStatus(agent.getId(), "DISABLED").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));

        // 5. 停用后：旧令牌不能访问 /me，也不能重新登录
        assertProblem(mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + agentToken)).andReturn(),
                401, "账号不存在或已停用");
        assertProblem(loginResult(agent.getUsername(), USER_PASSWORD), 401, "账号已被禁用");
    }

    @Test
    void swaggerDocumentsBearerAuthForProtectedEndpointsOnly() throws Exception {
        MvcResult apiDocs = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn();

        String body = apiDocs.getResponse().getContentAsString(StandardCharsets.UTF_8);
        DocumentContext openApi = JsonPath.using(JSONPATH_MISSING_AS_NULL).parse(body);

        // Authorize 按钮依赖的安全方案：HTTP Bearer，填入的值会作为 Authorization: Bearer <值> 发送
        assertThat((String) openApi.read("$['components']['securitySchemes']['bearer-jwt']['type']")).isEqualTo("http");
        assertThat((String) openApi.read("$['components']['securitySchemes']['bearer-jwt']['scheme']")).isEqualTo("bearer");
        assertThat((String) openApi.read("$['components']['securitySchemes']['bearer-jwt']['bearerFormat']")).isEqualTo("JWT");

        for (List<String> operation : List.of(
                List.of("/api/users/me", "get"),
                List.of("/api/users", "post"),
                List.of("/api/users/{id}/roles", "put"),
                List.of("/api/users/{id}/status", "put"))) {
            String securityPath = "$['paths']['" + operation.get(0) + "']['" + operation.get(1) + "']['security'][*]['bearer-jwt']";
            assertThat((List<Object>) openApi.read(securityPath))
                    .as(operation.get(0) + " " + operation.get(1) + " 应要求 Bearer 令牌")
                    .isNotEmpty();
        }
        for (List<String> operation : List.of(
                List.of("/api/auth/login", "post"),
                List.of("/api/health", "get"))) {
            String securityPath = "$['paths']['" + operation.get(0) + "']['" + operation.get(1) + "']['security']";
            assertThat((Object) openApi.read(securityPath))
                    .as(operation.get(0) + " " + operation.get(1) + " 是公开接口，不应要求令牌")
                    .isNull();
        }
    }

    private MockHttpServletRequestBuilder setRoles(Long userId, String rolesJson) {
        return putJson(rolesPath(userId), "{\"roles\":" + rolesJson + "}");
    }

    private MockHttpServletRequestBuilder setStatus(Long userId, String status) {
        return putJson(statusPath(userId), "{\"status\":\"" + status + "\"}");
    }

    private MockHttpServletRequestBuilder putJson(String path, String json) {
        return put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String rolesPath(Long userId) {
        return "/api/users/" + userId + "/roles";
    }

    private static String statusPath(Long userId) {
        return "/api/users/" + userId + "/status";
    }

    /** 先建立管理员并走真实登录接口拿到令牌，再以该令牌发请求。 */
    private RequestPostProcessor bearerAdmin() throws Exception {
        return bearer(login(insertUser("mgmt_admin", "ADMIN").getUsername(), SETUP_PASSWORD));
    }

    private static RequestPostProcessor bearer(String token) {
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            return request;
        };
    }

    /** 通过创建用户接口建立一个客户账号，密码为 USER_PASSWORD。 */
    private AppUser createCustomerViaApi(RequestPostProcessor admin) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/users")
                        .with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + uniqueUsername("mgmt_user") + "\",\"password\":\"" + USER_PASSWORD + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.id")).longValue();
        return appUserMapper.selectById(id);
    }

    private List<String> roleCodesOf(Long userId) {
        return userRoleMapper.selectRolesByUserId(userId).stream().map(role -> role.getCode()).toList();
    }

    private MvcResult loginResult(String username, String password) throws Exception {
        return mockMvc.perform(csrfPost("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
    }

    private MockHttpServletRequestBuilder csrfPost(String path) throws Exception {
        MvcResult csrf = mockMvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String token = JsonPath.read(csrf.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.token");
        return post(path).cookie(csrf.getResponse().getCookie("XSRF-TOKEN"))
                .header("X-XSRF-TOKEN", token)
                .header("Origin", "http://localhost:5173");
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = loginResult(username, password);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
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

    private static void assertPublicFieldsOnly(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<Set<String>>read(body, "$.keys()"))
                .containsExactlyInAnyOrder("id", "username", "status", "roles");
        assertThat(body).doesNotContain("password", "Password", "passwordHash", "$2", "accessToken", "eyJ");
    }

    /** 按 field 核对 errors 中对应的 message，不依赖 errors 数组的顺序。 */
    private static void assertFieldError(MvcResult result, String field, String message) throws Exception {
        assertThat(errorsOf(result))
                .as("errors 必须包含字段 " + field + " 的提示")
                .anySatisfy(error -> {
                    assertThat(error.get("field")).isEqualTo(field);
                    assertThat(error.get("message")).isEqualTo(message);
                });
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
        assertThat((String) JsonPath.read(body, "$.instance")).isEqualTo(result.getRequest().getRequestURI());
        assertThat(body).doesNotContain(USER_PASSWORD, "customer-password", "passwordHash", "accessToken", "eyJ");
    }
}
