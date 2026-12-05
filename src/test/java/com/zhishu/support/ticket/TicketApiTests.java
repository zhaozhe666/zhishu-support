package com.zhishu.support.ticket;

import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.ticket.entity.Ticket;
import com.zhishu.support.ticket.enums.TicketCategory;
import com.zhishu.support.ticket.enums.TicketPriority;
import com.zhishu.support.ticket.enums.TicketStatus;
import com.zhishu.support.ticket.mapper.TicketMapper;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = "spring.profiles.active=test")
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Transactional
class TicketApiTests {

    private static final String PATH = "/api/tickets";
    private static final String JWT_SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    private static final String CREATE_BODY = """
            {"product":"知枢智能服务","category":"ACCOUNT_LOGIN","title":"无法登录","description":"登录页面报错","priority":"MEDIUM"}
            """;
    private static final String FIXED_CATEGORY_JSON = "\"category\":\"ACCOUNT_LOGIN\",";
    private static final String OTHER_CATEGORY_JSON = "\"category\":\"OTHER\",";
    private static final OffsetDateTime FIXED_TIME = OffsetDateTime.parse("2026-01-01T12:00:00Z");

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
    private RoleMapper roleMapper;
    @Autowired
    private UserRoleMapper userRoleMapper;
    @Autowired
    private TicketMapper ticketMapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void customerCreatesAndReadsOwnTicketButOtherCustomerCannot() throws Exception {
        AppUser customerA = createUser("CUSTOMER");
        AppUser customerB = createUser("CUSTOMER");
        var created = mockMvc.perform(create(CREATE_BODY).with(bearer(customerA)))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, matchesPattern("/api/tickets/[0-9]+")))
                .andExpect(jsonPath("$.ticketNo", matchesPattern("TK-[0-9]{8}-[0-9]{4,}")))
                .andExpect(jsonPath("$.customerId").value(customerA.getId().intValue()))
                .andExpect(jsonPath("$.assigneeId").value(nullValue()))
                .andExpect(jsonPath("$.category").value("ACCOUNT_LOGIN"))
                .andExpect(jsonPath("$.categoryCustomName").value(nullValue()))
                .andExpect(jsonPath("$.status").value("PENDING_ASSIGNMENT"))
                .andExpect(jsonPath("$.description").value("登录页面报错"))
                .andExpect(jsonPath("$.priority").value("MEDIUM"))
                .andExpect(jsonPath("$.version").doesNotHaveJsonPath())
                .andReturn();
        String detailPath = created.getResponse().getHeader(HttpHeaders.LOCATION);
        long id = Long.parseLong(detailPath.substring((PATH + "/").length()));
        Ticket saved = ticketMapper.selectById(id);
        assertThat(saved.getCustomerId()).isEqualTo(customerA.getId());
        assertThat(saved.getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(saved.getAssigneeId()).isNull();

        mockMvc.perform(get(PATH).with(bearer(customerA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].id", contains(Math.toIntExact(id))))
                .andExpect(jsonPath("$.items[0].ticketNo").value(saved.getTicketNo()))
                .andExpect(jsonPath("$.items[0].category").value("ACCOUNT_LOGIN"))
                .andExpect(jsonPath("$.items[0].categoryCustomName").value(nullValue()))
                .andExpect(jsonPath("$.items[0].description").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get(detailPath).with(bearer(customerA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").value("登录页面报错"))
                .andExpect(jsonPath("$.category").value("ACCOUNT_LOGIN"))
                .andExpect(jsonPath("$.categoryCustomName").value(nullValue()));
        mockMvc.perform(get(PATH).with(bearer(customerB)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(0));
        assertTicketNotFound(customerB, id);
        assertTicketNotFound(customerB, Long.MAX_VALUE);
    }

    @Test
    void onlyAdminCanReadEnabledAgentsOrderedByNonClosedWorkload() throws Exception {
        String path = "/api/users/assignable-agents";
        AppUser admin = createUser("ADMIN");
        AppUser customer = createUser("CUSTOMER");
        AppUser mixed = createUser("AGENT", "CUSTOMER");
        AppUser firstIdle = createUser("AGENT");
        AppUser secondIdle = createUser("AGENT");
        AppUser disabled = createUser("AGENT");
        disabled.setStatus("DISABLED");
        appUserMapper.updateById(disabled);
        for (TicketStatus status : List.of(TicketStatus.IN_PROGRESS, TicketStatus.RESOLVED, TicketStatus.CLOSED)) {
            Ticket ticket = ticketMapper.selectById(seedTicket(customer, mixed, FIXED_TIME));
            ticket.setStatus(status);
            ticketMapper.updateById(ticket);
        }

        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        for (AppUser user : List.of(customer, firstIdle)) {
            mockMvc.perform(get(path).with(bearer(user))).andExpect(status().isForbidden());
        }
        mockMvc.perform(get(path).with(bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", contains(firstIdle.getId().intValue(), secondIdle.getId().intValue(),
                        mixed.getId().intValue())))
                .andExpect(jsonPath("$[*].username", contains(firstIdle.getUsername(), secondIdle.getUsername(),
                        mixed.getUsername())))
                .andExpect(jsonPath("$[*].openTicketCount", contains(0, 0, 2)))
                .andExpect(jsonPath("$[0].length()").value(3));
    }

    @Test
    void agentSeesOnlyAssignedTicketsAndAdminSeesAll() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        AppUser agent = createUser("AGENT");
        AppUser otherAgent = createUser("AGENT");
        AppUser admin = createUser("ADMIN");
        int assigned = seedTicket(customer, agent, FIXED_TIME);
        int assignedElsewhere = seedTicket(customer, otherAgent, FIXED_TIME);
        int unassigned = seedTicket(customer, null, FIXED_TIME);
        int createdByAgentWithoutCustomerRole = seedTicket(agent, null, FIXED_TIME);

        mockMvc.perform(get(PATH).with(bearer(agent)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].id", contains(assigned)))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get(PATH + "/{id}", assigned).with(bearer(agent))).andExpect(status().isOk());
        assertTicketNotFound(agent, assignedElsewhere);
        assertTicketNotFound(agent, unassigned);
        assertTicketNotFound(agent, createdByAgentWithoutCustomerRole);

        mockMvc.perform(get(PATH).with(bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].id", contains(createdByAgentWithoutCustomerRole, unassigned,
                        assignedElsewhere, assigned)))
                .andExpect(jsonPath("$.total").value(4));
        mockMvc.perform(get(PATH + "/{id}", unassigned).with(bearer(admin))).andExpect(status().isOk());
    }

    @Test
    void customerAndAgentScopeIsAUnionAndAdminStillSeesAll() throws Exception {
        AppUser both = createUser("CUSTOMER", "AGENT");
        AppUser customer = createUser("CUSTOMER");
        AppUser adminCustomer = createUser("ADMIN", "CUSTOMER");
        int created = seedTicket(both, null, FIXED_TIME);
        int assigned = seedTicket(customer, both, FIXED_TIME);
        int bothMatch = seedTicket(both, both, FIXED_TIME);
        int unrelated = seedTicket(customer, null, FIXED_TIME);
        int customerOnlyWasAssigned = seedTicket(both, customer, FIXED_TIME);

        mockMvc.perform(get(PATH).with(bearer(both)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].id", contains(customerOnlyWasAssigned, bothMatch, assigned, created)))
                .andExpect(jsonPath("$.total").value(4));
        mockMvc.perform(get(PATH + "/{id}", created).with(bearer(both))).andExpect(status().isOk());
        mockMvc.perform(get(PATH + "/{id}", assigned).with(bearer(both))).andExpect(status().isOk());
        assertTicketNotFound(both, unrelated);
        assertTicketNotFound(customer, customerOnlyWasAssigned);

        mockMvc.perform(get(PATH).with(bearer(adminCustomer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(5));
        mockMvc.perform(create(CREATE_BODY).with(bearer(adminCustomer)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(adminCustomer.getId().intValue()));
    }

    @Test
    void authenticatedUserWithoutTicketRolesHasAnEmptyReadScope() throws Exception {
        AppUser noRoles = createUser();
        int ticket = seedTicket(noRoles, noRoles, FIXED_TIME);
        mockMvc.perform(get(PATH).with(bearer(noRoles)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items").isEmpty());
        assertTicketNotFound(noRoles, ticket);
        assertProblem(create(CREATE_BODY).with(bearer(noRoles)), 403);
    }

    @Test
    void allEndpointsRequireAuthenticationAndCreationRequiresCustomerRole() throws Exception {
        var agent = createUser("AGENT");
        var admin = createUser("ADMIN");
        assertProblem(create(CREATE_BODY), 401);
        assertProblem(get(PATH), 401);
        assertProblem(get(PATH + "/1"), 401);
        assertProblem(create(CREATE_BODY).with(bearer(agent)), 403);
        assertProblem(create(CREATE_BODY).with(bearer(admin)), 403);
        assertThat(ticketMapper.selectCount(null)).isZero();
    }

    @Test
    void rejectsInvalidCreateBodyPaginationAndId() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        AppUser other = createUser("CUSTOMER");
        mockMvc.perform(create("""
                        {"product":"  ","category":"ACCOUNT_LOGIN","title":" ","description":" ","priority":null}
                        """).with(bearer(customer)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.errors[*].field", containsInAnyOrder("product", "title", "description", "priority")));
        assertProblem(create(CREATE_BODY.replace("无法登录", "长".repeat(201))).with(bearer(customer)), 400);
        assertProblem(create(CREATE_BODY.replace("无法登录", "无法\\u0000登录")).with(bearer(customer)), 400);
        assertProblem(create(CREATE_BODY.replace("MEDIUM", "NOT_A_PRIORITY")).with(bearer(customer)), 400);
        assertProblem(create(CREATE_BODY.replace("\"MEDIUM\"", "0")).with(bearer(customer)), 400);
        assertProblem(create(CREATE_BODY.strip().replace("}", ",\"customerId\":" + other.getId() + "}"))
                .with(bearer(customer)), 400);
        assertThat(ticketMapper.selectCount(null)).isZero();

        assertProblem(get(PATH).param("page", "0").with(bearer(customer)), 400);
        assertProblem(get(PATH).param("size", "0").with(bearer(customer)), 400);
        assertProblem(get(PATH).param("size", "101").with(bearer(customer)), 400);
        assertProblem(get(PATH).param("page", "x").with(bearer(customer)), 400);
        assertProblem(get(PATH + "/0").with(bearer(customer)), 400);
        assertProblem(get(PATH + "/not-a-number").with(bearer(customer)), 400);
    }

    @Test
    void fixedCategoriesAcceptExplicitNullCustomName() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        for (TicketCategory category : List.of(TicketCategory.ACCOUNT_LOGIN, TicketCategory.ACCESS_PERMISSION,
                TicketCategory.FUNCTIONAL_ISSUE, TicketCategory.USAGE_QUESTION, TicketCategory.SUGGESTION_FEEDBACK)) {
            String fields = "\"category\":\"" + category.name() + "\",\"categoryCustomName\":null,";
            mockMvc.perform(createWithCategoryFields(fields).with(bearer(customer)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.category").value(category.name()))
                    .andExpect(jsonPath("$.categoryCustomName").value(nullValue()));
        }
    }

    @Test
    void otherCategoryNameIsTrimmedAndReturnedByCreateListAndDetail() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        var created = mockMvc.perform(createWithCategoryFields(
                        OTHER_CATEGORY_JSON + "\"categoryCustomName\":\" \\t数据迁移咨询\\u00a0\\u3000\",").with(bearer(customer)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.category").value("OTHER"))
                .andExpect(jsonPath("$.categoryCustomName").value("数据迁移咨询"))
                .andExpect(jsonPath("$.description").value("登录页面报错"))
                .andReturn();

        mockMvc.perform(get(PATH).with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].category").value("OTHER"))
                .andExpect(jsonPath("$.items[0].categoryCustomName").value("数据迁移咨询"));
        String detailPath = created.getResponse().getHeader(HttpHeaders.LOCATION);
        mockMvc.perform(get(detailPath).with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("OTHER"))
                .andExpect(jsonPath("$.categoryCustomName").value("数据迁移咨询"));
    }

    @Test
    void categoryAndCustomNameRejectInvalidInputs() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        for (String fields : List.of(
                "",
                "\"category\":null,",
                "\"category\":\"账号问题\",",
                "\"category\":\"UNKNOWN\",",
                "\"category\":0,",
                "\"category\":\"0\",",
                "\"category\":[\"ACCOUNT_LOGIN\",\"USAGE_QUESTION\"],",
                OTHER_CATEGORY_JSON,
                OTHER_CATEGORY_JSON + "\"categoryCustomName\":null,",
                OTHER_CATEGORY_JSON + "\"categoryCustomName\":\" \\t\\n\\u00a0\\u3000\",",
                OTHER_CATEGORY_JSON + "\"categoryCustomName\":\"有\\u0000空字符\",",
                OTHER_CATEGORY_JSON + "\"categoryCustomName\":123,",
                OTHER_CATEGORY_JSON + "\"categoryCustomName\":\"" + "长".repeat(101) + "\",",
                FIXED_CATEGORY_JSON + "\"categoryCustomName\":\"手填分类\",",
                FIXED_CATEGORY_JSON + "\"categoryCustomName\":\"\",")) {
            assertProblem(createWithCategoryFields(fields).with(bearer(customer)), 400);
        }
        String noDescription = CREATE_BODY.replace(FIXED_CATEGORY_JSON,
                        OTHER_CATEGORY_JSON + "\"categoryCustomName\":\"数据迁移咨询\",")
                .replace("\"description\":\"登录页面报错\",", "");
        assertProblem(create(noDescription).with(bearer(customer)), 400);
        assertThat(ticketMapper.selectCount(null)).isZero();
    }

    @Test
    void customNameAcceptsExactly100CharactersAfterTrimming() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        String name = "🚀".repeat(100);
        mockMvc.perform(createWithCategoryFields(OTHER_CATEGORY_JSON + "\"categoryCustomName\":\" " + name + " \",")
                        .with(bearer(customer)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.categoryCustomName").value(name));
    }

    @Test
    void paginationFiltersBeforeApplyingStableSortAndOffset() throws Exception {
        AppUser customer = createUser("CUSTOMER");
        AppUser other = createUser("CUSTOMER");
        int second = seedTicket(customer, null, FIXED_TIME);
        int first = seedTicket(customer, null, FIXED_TIME);
        int third = seedTicket(customer, null, FIXED_TIME.minusDays(1));
        seedTicket(other, null, FIXED_TIME.plusDays(1));

        mockMvc.perform(get(PATH).param("page", "1").param("size", "2").with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", contains(first, second)));
        mockMvc.perform(get(PATH).param("page", "2").param("size", "2").with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", contains(third)));
        mockMvc.perform(get(PATH).param("page", "2147483647").param("size", "100").with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(3));
    }

    @Test
    void swaggerDocumentsAllThreeOperationsWithBearerSecurity() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/tickets'].post.responses['201']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets'].post.requestBody.content['application/json']"
                        + ".examples['固定分类'].value.category").value("ACCOUNT_LOGIN"))
                .andExpect(jsonPath("$.paths['/api/tickets'].post.requestBody.content['application/json']"
                        + ".examples['固定分类'].value.categoryCustomName").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.paths['/api/tickets'].post.requestBody.content['application/json']"
                        + ".examples['自定义分类'].value.category").value("OTHER"))
                .andExpect(jsonPath("$.paths['/api/tickets'].post.requestBody.content['application/json']"
                        + ".examples['自定义分类'].value.categoryCustomName").value("数据迁移咨询"))
                .andExpect(jsonPath("$.components.schemas.TicketCategory.enum", contains("ACCOUNT_LOGIN",
                        "ACCESS_PERMISSION", "FUNCTIONAL_ISSUE", "USAGE_QUESTION", "SUGGESTION_FEEDBACK", "OTHER")))
                .andExpect(jsonPath("$.components.schemas.TicketCategory.description").isNotEmpty())
                .andExpect(jsonPath("$.paths['/api/tickets'].post.security[0]['bearer-jwt']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets'].get.parameters[*].name", containsInAnyOrder("page", "size")))
                .andExpect(jsonPath("$.paths['/api/tickets'].get.security[0]['bearer-jwt']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}'].get.responses['404']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}'].get.security[0]['bearer-jwt']").exists());
    }

    private static MockHttpServletRequestBuilder createWithCategoryFields(String fields) {
        return create(CREATE_BODY.replace(FIXED_CATEGORY_JSON, fields));
    }

    private static MockHttpServletRequestBuilder create(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private void assertProblem(MockHttpServletRequestBuilder request, int statusCode) throws Exception {
        mockMvc.perform(request)
                .andExpect(status().is(statusCode))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(statusCode));
    }

    private void assertTicketNotFound(AppUser user, long id) throws Exception {
        mockMvc.perform(get(PATH + "/{id}", id).with(bearer(user)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("工单不存在"));
    }

    private AppUser createUser(String... roles) {
        AppUser user = new AppUser();
        user.setUsername("ticket_" + UUID.randomUUID());
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        appUserMapper.insert(user);
        for (String role : roles) {
            userRoleMapper.bindRole(user.getId(), roleMapper.findByCode(role).getId());
        }
        return user;
    }

    private RequestPostProcessor bearer(AppUser user) {
        // 过滤器读取数据库角色，而不是依赖 token 内的角色声明。
        String token = SessionJwtFixtures.issue(jdbc, jwtService, user, List.of());
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            return request;
        };
    }

    private int seedTicket(AppUser customer, AppUser assignee, OffsetDateTime createdAt) {
        Ticket ticket = new Ticket();
        ticket.setProduct("知枢");
        ticket.setCategory(TicketCategory.ACCOUNT_LOGIN);
        ticket.setTitle("测试工单");
        ticket.setDescription("测试内容");
        ticket.setPriority(TicketPriority.LOW);
        ticket.setCustomerId(customer.getId());
        if (assignee != null) {
            ticket.setAssigneeId(assignee.getId());
            ticket.setStatus(TicketStatus.PENDING);
        }
        ticket.setCreatedAt(createdAt);
        ticketMapper.insert(ticket);
        return ticket.getId().intValue();
    }
}
