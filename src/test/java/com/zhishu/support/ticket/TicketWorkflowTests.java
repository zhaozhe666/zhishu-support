package com.zhishu.support.ticket;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.auth.SessionJwtFixtures;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.ticket.dto.CreateTicketRequest;
import com.zhishu.support.ticket.entity.Ticket;
import com.zhishu.support.ticket.entity.TicketHistory;
import com.zhishu.support.ticket.entity.TicketMessage;
import com.zhishu.support.ticket.enums.TicketCategory;
import com.zhishu.support.ticket.enums.TicketChangeType;
import com.zhishu.support.ticket.enums.TicketOperatorSource;
import com.zhishu.support.ticket.enums.TicketPriority;
import com.zhishu.support.ticket.enums.TicketSenderType;
import com.zhishu.support.ticket.enums.TicketStatus;
import com.zhishu.support.ticket.mapper.TicketHistoryMapper;
import com.zhishu.support.ticket.mapper.TicketMapper;
import com.zhishu.support.ticket.mapper.TicketMapper.AutoCloseCandidate;
import com.zhishu.support.ticket.mapper.TicketMessageMapper;
import com.zhishu.support.ticket.service.TicketAutoCloseScheduler;
import com.zhishu.support.ticket.service.TicketService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {"spring.profiles.active=test", "app.ticket.auto-close.scan-interval=PT24H"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class TicketWorkflowTests {

    private static final String PATH = "/api/tickets/{id}";
    private static final String JWT_SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    private static final String AUTO_CLOSE_REASON = "客户 72 小时未回应，系统自动关闭";
    private static final String VERSION_CONFLICT = "工单已被其他请求更新，请刷新后重试";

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

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AppUserMapper appUserMapper;
    @Autowired private RoleMapper roleMapper;
    @Autowired private UserRoleMapper userRoleMapper;
    @Autowired private TicketMapper ticketMapper;
    @Autowired private TicketHistoryMapper historyMapper;
    @Autowired private TicketMessageMapper messageMapper;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TicketService ticketService;
    @Autowired private TicketAutoCloseScheduler autoCloseScheduler;
    @Autowired private ScheduledTaskHolder scheduledTaskHolder;

    @Test
    void serviceRejectsCreateWithoutCustomerRoleEvenForAValidRequest() {
        AppUser agent = createUser("ENABLED", "AGENT");
        LoginUser caller = new LoginUser(agent.getId(), agent.getUsername(), List.of("AGENT"));
        var request = new CreateTicketRequest("验收产品", TicketCategory.ACCOUNT_LOGIN, null,
                "无法登录", "有效的问题描述", "MEDIUM");
        long beforeCount = ticketMapper.selectCount(null);

        assertThatThrownBy(() -> ticketService.create(caller, request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(ticketMapper.selectCount(null)).isEqualTo(beforeCount);
    }

    @Test
    void serviceRejectsAssignmentByCustomerWhoCanReadTheirOwnUnassignedTicket() {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        LoginUser caller = new LoginUser(customer.getId(), customer.getUsername(), List.of("CUSTOMER"));
        long ticketId = createTicket(customer);
        var visible = ticketService.get(caller, ticketId);
        assertThat(visible.status()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(visible.assigneeId()).isNull();

        assertThatThrownBy(() -> ticketService.assign(caller, ticketId, agent.getId()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> ticketService.assign(caller, Long.MAX_VALUE, agent.getId()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        Ticket unchanged = ticketMapper.selectById(ticketId);
        assertThat(unchanged.getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(unchanged.getAssigneeId()).isNull();
        assertThat(unchanged.getVersion()).isZero();
        assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();
    }

    @Test
    void adminAssignsAndOnlyTheAssignedAgentCanStartWithVisibleHistory() throws Exception {
        AppUser admin = createUser("ENABLED", "ADMIN");
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser outsider = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT", "ADMIN");
        AppUser otherAgent = createUser("ENABLED", "AGENT");
        long ticketId = createTicket(customer);

        mockMvc.perform(get(PATH + "/history", ticketId).with(bearer(customer)))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mockMvc.perform(assign(ticketId, agent.getId()).with(bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assigneeId").value(agent.getId().intValue()))
                .andExpect(jsonPath("$.status").value("PENDING"));
        Ticket assigned = ticketMapper.selectById(ticketId);
        assertThat(assigned.getVersion()).isEqualTo(1);

        assertProblem(post(PATH + "/start", ticketId).with(bearer(admin)), 403);
        assertProblem(post(PATH + "/start", ticketId).with(bearer(otherAgent)), 404);
        assertProblem(post(PATH + "/start", ticketId).with(bearer(customer)), 403);
        mockMvc.perform(post(PATH + "/start", ticketId).with(bearer(agent)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assigneeId").value(agent.getId().intValue()))
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        Ticket started = ticketMapper.selectById(ticketId);
        assertThat(started.getVersion()).isEqualTo(2);

        assertProblem(post(PATH + "/start", ticketId).with(bearer(agent)), 409);
        assertProblem(assign(ticketId, otherAgent.getId()).with(bearer(admin)), 409);
        assertThat(historyMapper.findByTicketId(ticketId))
                .extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType, TicketHistory::getBeforeValue,
                        TicketHistory::getAfterValue, TicketHistory::getCreatedAt)
                .containsExactly(
                        tuple(admin.getId(), TicketChangeType.ASSIGNEE, null, agent.getId().toString(), assigned.getUpdatedAt()),
                        tuple(admin.getId(), TicketChangeType.STATUS, "PENDING_ASSIGNMENT", "PENDING", assigned.getUpdatedAt()),
                        tuple(agent.getId(), TicketChangeType.STATUS, "PENDING", "IN_PROGRESS", started.getUpdatedAt()));

        for (AppUser viewer : List.of(customer, admin, agent)) {
            mockMvc.perform(get(PATH + "/history", ticketId).with(bearer(viewer)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(3))
                    .andExpect(jsonPath("$[0].changeType").value("ASSIGNEE"))
                    .andExpect(jsonPath("$[0].operatorId").value(admin.getId().intValue()))
                    .andExpect(jsonPath("$[0].beforeValue").value(nullValue()))
                    .andExpect(jsonPath("$[0].afterValue").value(agent.getId().toString()))
                    .andExpect(jsonPath("$[1].beforeValue").value("PENDING_ASSIGNMENT"))
                    .andExpect(jsonPath("$[2].afterValue").value("IN_PROGRESS"))
                    .andExpect(jsonPath("$[2].createdAt").isString());
        }
        assertProblem(get(PATH + "/history", ticketId).with(bearer(otherAgent)), 404);
        assertProblem(get(PATH + "/history", ticketId).with(bearer(outsider)), 404);
        assertProblem(get(PATH + "/history", Long.MAX_VALUE).with(bearer(admin)), 404);
    }

    @Test
    void rejectsMissingPermissionsInvalidAssigneesAndInvalidStateWithoutWritingHistory() throws Exception {
        AppUser admin = createUser("ENABLED", "ADMIN");
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser disabledAgent = createUser("DISABLED", "AGENT");
        long ticketId = createTicket(customer);

        assertProblem(assign(ticketId, agent.getId()), 401);
        assertProblem(post(PATH + "/start", ticketId), 401);
        assertProblem(get(PATH + "/history", ticketId), 401);
        assertProblem(assign(ticketId, agent.getId()).with(bearer(customer)), 403);
        assertProblem(assign(ticketId, agent.getId()).with(bearer(agent)), 403);
        assertProblem(assign(Long.MAX_VALUE, agent.getId()).with(bearer(admin)), 404);
        assertProblem(assign(ticketId, Long.MAX_VALUE).with(bearer(admin)), 400);
        assertProblem(assign(ticketId, disabledAgent.getId()).with(bearer(admin)), 400);
        assertProblem(assign(ticketId, customer.getId()).with(bearer(admin)), 400);
        for (String body : List.of("{}", "{\"assigneeId\":0}", "{\"assigneeId\":1.5}")) {
            assertProblem(post(PATH + "/assign", ticketId).contentType(MediaType.APPLICATION_JSON)
                    .content(body).with(bearer(admin)), 400);
        }
        assertThat(ticketMapper.selectById(ticketId).getVersion()).isZero();
        assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();

        // 数据层允许导入状态仍为待分配但已有负责人的工单；业务层必须拒绝接手及重复指派。
        jdbc.update("UPDATE ticket SET assignee_id = ? WHERE id = ?", agent.getId(), ticketId);
        assertProblem(post(PATH + "/start", ticketId).with(bearer(agent)), 409);
        assertProblem(assign(ticketId, agent.getId()).with(bearer(admin)), 409);
        assertThat(ticketMapper.selectById(ticketId).getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(ticketMapper.selectById(ticketId).getVersion()).isZero();
        assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();
    }

    @Test
    void concurrentAssignmentsReadTheSameVersionAndOnlyOneWritesHistory() throws Exception {
        AppUser admin = createUser("ENABLED", "ADMIN");
        AppUser firstAgent = createUser("ENABLED", "AGENT");
        AppUser secondAgent = createUser("ENABLED", "AGENT");
        long ticketId = createTicket(createUser("ENABLED", "CUSTOMER"));
        var adminToken = bearer(admin);

        try (var executor = Executors.newFixedThreadPool(2);
             var gate = jdbc.getDataSource().getConnection()) {
            lockTicket(gate, ticketId);

            // 锁只挡住 UPDATE，两个请求都能先读到 version=0。两个数据库会话到达 UPDATE 后再释放锁。
            var first = executor.submit(() -> mockMvc.perform(assign(ticketId, firstAgent.getId()).with(adminToken)).andReturn());
            var second = executor.submit(() -> mockMvc.perform(assign(ticketId, secondAgent.getId()).with(adminToken)).andReturn());
            try {
                awaitBlockedStatements("UPDATE ticket%", 2);
            } finally {
                gate.rollback();
            }
            var responses = List.of(first.get(15, TimeUnit.SECONDS).getResponse(), second.get(15, TimeUnit.SECONDS).getResponse());
            assertThat(responses).extracting(response -> response.getStatus()).containsExactlyInAnyOrder(200, 409);
            var conflict = responses.stream().filter(response -> response.getStatus() == 409).findFirst().orElseThrow();
            assertThat(conflict.getContentAsString()).contains(VERSION_CONFLICT);
            Ticket saved = ticketMapper.selectById(ticketId);
            assertThat(saved.getStatus()).isEqualTo(TicketStatus.PENDING);
            assertThat(saved.getVersion()).isEqualTo(1);
            assertThat(saved.getAssigneeId()).isEqualTo(responses.get(0).getStatus() == 200
                    ? firstAgent.getId() : secondAgent.getId());
            assertThat(historyMapper.findByTicketId(ticketId))
                    .extracting(TicketHistory::getChangeType, TicketHistory::getAfterValue)
                    .containsExactly(tuple(TicketChangeType.ASSIGNEE, saved.getAssigneeId().toString()),
                            tuple(TicketChangeType.STATUS, "PENDING"));
        }
    }

    @Test
    void assignmentWaitsForAnInFlightAccountDisableAndThenRejectsTheAssignee() throws Exception {
        AppUser admin = createUser("ENABLED", "ADMIN");
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createTicket(createUser("ENABLED", "CUSTOMER"));

        try (var executor = Executors.newSingleThreadExecutor();
             var disable = jdbc.getDataSource().getConnection()) {
            disable.setAutoCommit(false);
            try (var update = disable.prepareStatement("UPDATE app_user SET status = 'DISABLED' WHERE id = ?")) {
                update.setLong(1, agent.getId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var assignment = executor.submit(() -> mockMvc.perform(assign(ticketId, agent.getId()).with(bearer(admin)))
                    .andExpect(status().isBadRequest()));
            try {
                awaitBlockedStatements("SELECT id, username, password_hash, status, created_at%FOR SHARE%", 1);
            } finally {
                disable.commit();
            }
            assignment.get(15, TimeUnit.SECONDS);
        }

        Ticket saved = ticketMapper.selectById(ticketId);
        assertThat(saved.getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(saved.getAssigneeId()).isNull();
        assertThat(saved.getVersion()).isZero();
        assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();
    }

    @Test
    void failureWritingStatusHistoryRollsBackTicketAndAssigneeHistory() throws Exception {
        AppUser admin = createUser("ENABLED", "ADMIN");
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createTicket(createUser("ENABLED", "CUSTOMER"));
        jdbc.execute("""
                ALTER TABLE ticket_history ADD CONSTRAINT test_reject_status_history
                CHECK (ticket_id <> %d OR change_type <> 'STATUS') NOT VALID
                """.formatted(ticketId));
        try {
            assertProblem(assign(ticketId, agent.getId()).with(bearer(admin)), 500);
            Ticket saved = ticketMapper.selectById(ticketId);
            assertThat(saved.getAssigneeId()).isNull();
            assertThat(saved.getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
            assertThat(saved.getVersion()).isZero();
            assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE ticket_history DROP CONSTRAINT test_reject_status_history");
        }
    }

    @Test
    void agentAndCustomerCanAlternateMessagesAndReadThemInOrder() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser admin = createUser("ENABLED", "ADMIN");
        long ticketId = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);
        mockMvc.perform(get(PATH + "/messages", ticketId).with(bearer(customer)))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());

        expectMessageCreated(ticketId, agent, "AGENT", "请重试。");
        expectTicketState(ticketId, TicketStatus.WAITING_CUSTOMER, 1);
        expectMessageCreated(ticketId, customer, "CUSTOMER", "重试后仍然报错。\n报错代码 E01");
        expectTicketState(ticketId, TicketStatus.IN_PROGRESS, 2);
        expectMessageCreated(ticketId, agent, "AGENT", "请先退出再重新登录。");
        expectTicketState(ticketId, TicketStatus.WAITING_CUSTOMER, 3);

        var messages = messageMapper.findByTicketId(ticketId);
        var history = historyMapper.findByTicketId(ticketId);
        assertThat(history).extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType,
                        TicketHistory::getBeforeValue, TicketHistory::getAfterValue)
                .containsExactly(tuple(agent.getId(), TicketChangeType.STATUS, "IN_PROGRESS", "WAITING_CUSTOMER"),
                        tuple(customer.getId(), TicketChangeType.STATUS, "WAITING_CUSTOMER", "IN_PROGRESS"),
                        tuple(agent.getId(), TicketChangeType.STATUS, "IN_PROGRESS", "WAITING_CUSTOMER"));
        assertThat(messages).extracting(TicketMessage::getCreatedAt)
                .containsExactlyElementsOf(history.stream().map(TicketHistory::getCreatedAt).toList());
        assertThat(messages).allSatisfy(message -> assertThat(message.getSuggestionId()).isNull());

        // 刻意构造相同时间，验证 ID 是稳定的次排序键。
        jdbc.update("""
                UPDATE ticket_message SET created_at = (SELECT created_at FROM ticket_message WHERE id = ?)
                WHERE id = ?
                """, messages.getFirst().getId(), messages.get(1).getId());
        for (AppUser viewer : List.of(customer, agent, admin)) {
            mockMvc.perform(get(PATH + "/messages", ticketId).with(bearer(viewer)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[*].id", contains(messages.get(0).getId().intValue(),
                            messages.get(1).getId().intValue(), messages.get(2).getId().intValue())))
                    .andExpect(jsonPath("$[*].senderType", contains("AGENT", "CUSTOMER", "AGENT")))
                    .andExpect(jsonPath("$[*].content", contains("请重试。", "重试后仍然报错。\n报错代码 E01", "请先退出再重新登录。")));
        }
        assertProblem(get(PATH + "/messages", ticketId).with(bearer(createUser("ENABLED", "CUSTOMER"))), 404);
        assertProblem(get(PATH + "/messages", ticketId).with(bearer(createUser("ENABLED", "AGENT"))), 404);
    }

    @Test
    void userWhoIsBothCreatorAndAssignedAgentUsesTheRoleAllowedByTheState() throws Exception {
        AppUser user = createUser("ENABLED", "CUSTOMER", "AGENT");
        long ticketId = createAssignedTicket(user, user, TicketStatus.IN_PROGRESS);
        expectMessageCreated(ticketId, user, "AGENT", "客服回复");
        expectTicketState(ticketId, TicketStatus.WAITING_CUSTOMER, 1);
        expectMessageCreated(ticketId, user, "CUSTOMER", "客户补充");
        expectTicketState(ticketId, TicketStatus.IN_PROGRESS, 2);
    }

    @Test
    void rejectsMessageAccessAndInvalidStateWithoutWrites() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser otherCustomer = createUser("ENABLED", "CUSTOMER");
        AppUser otherAgent = createUser("ENABLED", "AGENT");
        AppUser admin = createUser("ENABLED", "ADMIN");
        long active = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);
        long waiting = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);
        long pending = createAssignedTicket(customer, agent, TicketStatus.PENDING);

        assertProblem(sendMessage(active, "测试消息"), 401);
        assertProblem(get(PATH + "/messages", active), 401);
        for (AppUser outsider : List.of(otherCustomer, otherAgent)) {
            assertProblem(sendMessage(active, "测试消息").with(bearer(outsider)), 404);
            assertProblem(get(PATH + "/messages", active).with(bearer(outsider)), 404);
            assertProblem(sendMessage(waiting, "测试消息").with(bearer(outsider)), 404);
            assertProblem(get(PATH + "/messages", waiting).with(bearer(outsider)), 404);
        }
        assertProblem(sendMessage(active, "测试消息").with(bearer(admin)), 403);
        assertProblem(sendMessage(active, "测试消息").with(bearer(customer)), 409);
        assertProblem(sendMessage(waiting, "测试消息").with(bearer(agent)), 409);
        assertProblem(sendMessage(pending, "测试消息").with(bearer(agent)), 409);
        for (long ticketId : List.of(active, waiting, pending)) {
            assertThat(messageMapper.findByTicketId(ticketId)).isEmpty();
            assertThat(historyMapper.findByTicketId(ticketId)).isEmpty();
            assertThat(ticketMapper.selectById(ticketId).getVersion()).isZero();
        }
    }

    @Test
    void rejectsInvalidContentAndClientProvidedSenderOrSuggestion() throws Exception {
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.IN_PROGRESS);
        for (String body : List.of("{}", "{\"content\":null}", "{\"content\":\"\"}", "{\"content\":\" \\n\\t\\u00a0\\u3000\"}",
                "{\"content\":\"故障\\u0000信息\"}", "{\"content\":123}", "{\"content\":\"" + "长".repeat(10001) + "\"}",
                "{\"content\":\"回复\",\"senderId\":9}", "{\"content\":\"回复\",\"senderType\":\"CUSTOMER\"}",
                "{\"content\":\"回复\",\"suggestionId\":0}", "{\"content\":\"回复\",\"suggestionId\":\"9\"}",
                "{\"content\":\"回复\",\"suggestionId\":9.5}")) {
            assertProblem(messageRequest(ticketId, body).with(bearer(agent)), 400);
        }
        expectNoMessageChange(ticketId);
        expectMessageCreated(ticketId, agent, "AGENT", "长".repeat(10000));
    }

    @Test
    void concurrentRepliesReadTheSameVersionAndOnlyOneSavesAMessageAndHistory() throws Exception {
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.IN_PROGRESS);
        var agentToken = bearer(agent);

        try (var executor = Executors.newFixedThreadPool(2);
             var gate = jdbc.getDataSource().getConnection()) {
            lockTicket(gate, ticketId);
            var first = executor.submit(() -> mockMvc.perform(sendMessage(ticketId, "回复一").with(agentToken)).andReturn());
            var second = executor.submit(() -> mockMvc.perform(sendMessage(ticketId, "回复二").with(agentToken)).andReturn());
            try {
                // 两个不同连接都已读到相同版本并到达 UPDATE，才允许竞争写入。
                awaitBlockedStatements("UPDATE ticket%", 2);
            } finally {
                gate.rollback();
            }
            var responses = List.of(first.get(15, TimeUnit.SECONDS).getResponse(), second.get(15, TimeUnit.SECONDS).getResponse());
            assertThat(responses).extracting(response -> response.getStatus()).containsExactlyInAnyOrder(201, 409);
            var conflict = responses.stream().filter(response -> response.getStatus() == 409).findFirst().orElseThrow();
            assertThat(conflict.getContentAsString()).contains(VERSION_CONFLICT);
            assertThat(messageMapper.findByTicketId(ticketId)).extracting(TicketMessage::getContent)
                    .containsExactly(responses.get(0).getStatus() == 201 ? "回复一" : "回复二");
        }
        expectTicketState(ticketId, TicketStatus.WAITING_CUSTOMER, 1);
        assertThat(historyMapper.findByTicketId(ticketId))
                .extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType,
                        TicketHistory::getBeforeValue, TicketHistory::getAfterValue)
                .containsExactly(tuple(agent.getId(), TicketChangeType.STATUS, "IN_PROGRESS", "WAITING_CUSTOMER"));
    }

    @Test
    void failureWritingMessageRollsBackStatusAndAlreadyWrittenHistory() throws Exception {
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.IN_PROGRESS);
        jdbc.execute("""
                ALTER TABLE ticket_message ADD CONSTRAINT test_reject_ticket_message
                CHECK (ticket_id <> %d) NOT VALID
                """.formatted(ticketId));
        try {
            assertProblem(sendMessage(ticketId, "测试消息").with(bearer(agent)), 500);
            expectNoMessageChange(ticketId);
        } finally {
            jdbc.execute("ALTER TABLE ticket_message DROP CONSTRAINT test_reject_ticket_message");
        }
    }

    @Test
    void failureWritingMessageStatusHistoryRollsBackTheStatusAndLeavesNoMessage() throws Exception {
        AppUser agent = createUser("ENABLED", "AGENT");
        long ticketId = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.IN_PROGRESS);
        jdbc.execute("""
                ALTER TABLE ticket_history ADD CONSTRAINT test_reject_message_status_history
                CHECK (ticket_id <> %d) NOT VALID
                """.formatted(ticketId));
        try {
            assertProblem(sendMessage(ticketId, "测试消息").with(bearer(agent)), 500);
            expectNoMessageChange(ticketId);
        } finally {
            jdbc.execute("ALTER TABLE ticket_history DROP CONSTRAINT test_reject_message_status_history");
        }
    }

    @Test
    void swaggerDocumentsMessageReadAndBothSendExamples() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/messages'].get.security[0]['bearer-jwt']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/messages'].get.responses['200']"
                        + ".content['application/json'].examples['消息列表'].value[0].senderType").value("AGENT"))
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/messages'].post.responses['201']").exists())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/messages'].post.requestBody.content['application/json']"
                        + ".examples['客服回复'].value.content").isString())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/messages'].post.requestBody.content['application/json']"
                        + ".examples['客户补充'].value.content").isString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customerConfirmsAndAssignedAgentOrAdminCloses(boolean closeAsAdmin) throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser closer = closeAsAdmin ? createUser("ENABLED", "ADMIN") : agent;
        long id = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);

        expectAction(id, "confirm", customer, TicketStatus.RESOLVED, agent);
        expectTicketState(id, TicketStatus.RESOLVED, 1);
        expectAction(id, "close", closer, TicketStatus.CLOSED, agent);
        expectTicketState(id, TicketStatus.CLOSED, 2);
        assertProblem(reopenRequest(id).with(bearer(customer)), 409);
        assertProblem(post(PATH + "/close", id).with(bearer(closer)), 409);
        expectTicketState(id, TicketStatus.CLOSED, 2);
        assertThat(historyMapper.findByTicketId(id))
                .extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType,
                        TicketHistory::getBeforeValue, TicketHistory::getAfterValue)
                .containsExactly(tuple(customer.getId(), TicketChangeType.STATUS, "WAITING_CUSTOMER", "RESOLVED"),
                        tuple(closer.getId(), TicketChangeType.STATUS, "RESOLVED", "CLOSED"));
        assertThat(messageMapper.findByTicketId(id)).isEmpty();
    }

    @Test
    void creatorReopensAndAgentRepliesAgainBeforeSecondConfirmationAndClose() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);

        expectMessageCreated(id, agent, "AGENT", "首次回复");
        expectAction(id, "confirm", customer, TicketStatus.RESOLVED, agent);
        expectAction(id, "reopen", customer, TicketStatus.IN_PROGRESS, agent);
        expectTicketState(id, TicketStatus.IN_PROGRESS, 3);
        assertProblem(sendMessage(id, "处理中不能补充普通消息").with(bearer(customer)), 409);
        mockMvc.perform(get(PATH + "/messages", id).with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].senderType").value("CUSTOMER"))
                .andExpect(jsonPath("$[1].senderId").value(customer.getId().intValue()))
                .andExpect(jsonPath("$[1].content").value("原问题再次出现"));
        expectMessageCreated(id, agent, "AGENT", "重新处理后的回复");
        expectAction(id, "confirm", customer, TicketStatus.RESOLVED, agent);
        expectAction(id, "close", agent, TicketStatus.CLOSED, agent);

        expectTicketState(id, TicketStatus.CLOSED, 6);
        assertThat(messageMapper.findByTicketId(id)).extracting(TicketMessage::getContent)
                .containsExactly("首次回复", "原问题再次出现", "重新处理后的回复");
        assertThat(historyMapper.findByTicketId(id))
                .extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType,
                        TicketHistory::getBeforeValue, TicketHistory::getAfterValue)
                .containsExactly(tuple(agent.getId(), TicketChangeType.STATUS, "IN_PROGRESS", "WAITING_CUSTOMER"),
                        tuple(customer.getId(), TicketChangeType.STATUS, "WAITING_CUSTOMER", "RESOLVED"),
                        tuple(customer.getId(), TicketChangeType.STATUS, "RESOLVED", "IN_PROGRESS"),
                        tuple(agent.getId(), TicketChangeType.STATUS, "IN_PROGRESS", "WAITING_CUSTOMER"),
                        tuple(customer.getId(), TicketChangeType.STATUS, "WAITING_CUSTOMER", "RESOLVED"),
                        tuple(agent.getId(), TicketChangeType.STATUS, "RESOLVED", "CLOSED"));
    }

    @Test
    void rejectsUnauthorizedActionsAndActionsInTheWrongStatusWithoutWritingHistory() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER", "AGENT");
        AppUser otherCustomer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser otherAgent = createUser("ENABLED", "AGENT");
        AppUser admin = createUser("ENABLED", "ADMIN");
        long waiting = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);
        long resolved = createAssignedTicket(customer, agent, TicketStatus.RESOLVED);

        assertProblem(post(PATH + "/confirm", waiting), 401);
        assertProblem(reopenRequest(resolved), 401);
        assertProblem(post(PATH + "/close", resolved), 401);
        assertProblem(post(PATH + "/confirm", waiting).with(bearer(otherCustomer)), 404);
        assertProblem(reopenRequest(resolved).with(bearer(otherCustomer)), 404);
        assertProblem(post(PATH + "/confirm", waiting).with(bearer(agent)), 403);
        assertProblem(reopenRequest(resolved).with(bearer(agent)), 403);
        assertProblem(post(PATH + "/confirm", waiting).with(bearer(admin)), 403);
        assertProblem(reopenRequest(resolved).with(bearer(admin)), 403);
        assertProblem(post(PATH + "/close", resolved).with(bearer(otherAgent)), 404);
        assertProblem(post(PATH + "/close", resolved).with(bearer(customer)), 403);
        assertProblem(post(PATH + "/close", waiting).with(bearer(agent)), 409);
        assertProblem(post(PATH + "/close", waiting).with(bearer(admin)), 409);
        assertProblem(reopenRequest(waiting).with(bearer(customer)), 409);
        assertProblem(post(PATH + "/confirm", resolved).with(bearer(customer)), 409);

        expectTicketState(waiting, TicketStatus.WAITING_CUSTOMER, 0);
        expectTicketState(resolved, TicketStatus.RESOLVED, 0);
        assertThat(historyMapper.findByTicketId(waiting)).isEmpty();
        assertThat(historyMapper.findByTicketId(resolved)).isEmpty();
    }

    @Test
    void concurrentReopenAndCloseReadTheSameVersionAndOnlyTheWinnerWritesHistory() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(customer, agent, TicketStatus.RESOLVED);

        try (var executor = Executors.newFixedThreadPool(2);
             var gate = jdbc.getDataSource().getConnection()) {
            lockTicket(gate, id);
            var reopen = executor.submit(() -> mockMvc.perform(reopenRequest(id).with(bearer(customer))).andReturn());
            var close = executor.submit(() -> mockMvc.perform(post(PATH + "/close", id).with(bearer(agent))).andReturn());
            try {
                // 两个事务均已读到旧版本并尝试 UPDATE，再释放数据库行锁。
                awaitBlockedStatements("UPDATE ticket%", 2);
            } finally {
                gate.rollback();
            }

            var reopenResponse = reopen.get(15, TimeUnit.SECONDS).getResponse();
            var closeResponse = close.get(15, TimeUnit.SECONDS).getResponse();
            assertThat(List.of(reopenResponse.getStatus(), closeResponse.getStatus())).containsExactlyInAnyOrder(200, 409);
            boolean reopened = reopenResponse.getStatus() == 200;
            var conflict = reopened ? closeResponse : reopenResponse;
            assertThat(conflict.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            assertThat(objectMapper.readTree(conflict.getContentAsString()).get("detail").asString()).isEqualTo(VERSION_CONFLICT);

            TicketStatus expectedStatus = reopened ? TicketStatus.IN_PROGRESS : TicketStatus.CLOSED;
            var success = reopened ? reopenResponse : closeResponse;
            assertThat(objectMapper.readTree(success.getContentAsString()).get("status").asString()).isEqualTo(expectedStatus.name());
            expectTicketState(id, expectedStatus, 1);
            assertThat(ticketMapper.selectById(id).getAssigneeId()).isEqualTo(agent.getId());
            assertThat(historyMapper.findByTicketId(id))
                    .extracting(TicketHistory::getOperatorId, TicketHistory::getChangeType,
                            TicketHistory::getBeforeValue, TicketHistory::getAfterValue)
                    .containsExactly(tuple(reopened ? customer.getId() : agent.getId(), TicketChangeType.STATUS,
                            "RESOLVED", expectedStatus.name()));
            assertThat(messageMapper.findByTicketId(id)).extracting(TicketMessage::getContent)
                    .hasSize(reopened ? 1 : 0).allMatch("原问题再次出现"::equals);
        }
    }

    @Test
    void swaggerDistinguishesConfirmReopenAndClose() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/confirm'].post.summary").value("客户确认解决"))
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/reopen'].post.summary").value("客户重新打开工单"))
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/reopen'].post.requestBody.required").value(true))
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/reopen'].post.requestBody.content['application/json']"
                        + ".examples['客户重开说明'].value.content").isString())
                .andExpect(jsonPath("$.paths['/api/tickets/{id}/close'].post.summary").value("客服或管理员关闭工单"));
    }

    @Test
    void reopenRequiresAValidContentOnlyRequestAndRollsBackIfTheMessageFails() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(customer, agent, TicketStatus.RESOLVED);
        assertProblem(post(PATH + "/reopen", id).with(bearer(customer)), 400);
        for (String body : List.of("{}", "{\"content\":null}", "{\"content\":123}", "{\"content\":\" \\t\\u3000\"}",
                "{\"content\":\"问题\\u0000\"}", "{\"content\":\"" + "长".repeat(10001) + "\"}",
                "{\"content\":\"原问题再次出现\",\"senderType\":\"AGENT\"}")) {
            assertProblem(post(PATH + "/reopen", id).contentType(MediaType.APPLICATION_JSON).content(body)
                    .with(bearer(customer)), 400);
        }
        jdbc.execute("""
                ALTER TABLE ticket_message ADD CONSTRAINT test_reject_reopen_message
                CHECK (ticket_id <> %d) NOT VALID
                """.formatted(id));
        try {
            assertProblem(reopenRequest(id).with(bearer(customer)), 500);
            expectTicketState(id, TicketStatus.RESOLVED, 0);
            assertThat(ticketMapper.selectById(id).getAssigneeId()).isEqualTo(agent.getId());
            assertThat(historyMapper.findByTicketId(id)).isEmpty();
            assertThat(messageMapper.findByTicketId(id)).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE ticket_message DROP CONSTRAINT test_reject_reopen_message");
        }
    }

    @Test
    void schedulerClosesOnlyDueWaitingTicketsAndWritesOneSystemHistory() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        AppUser admin = createUser("ENABLED", "ADMIN");
        long due = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);
        long notDue = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);
        expectMessageCreated(due, agent, "AGENT", "等待反馈");
        expectMessageCreated(notDue, agent, "AGENT", "请继续验证");
        makeDue(due);
        assertProblem(post(PATH + "/close", due).with(bearer(agent)), 409);
        assertProblem(post(PATH + "/close", due).with(bearer(admin)), 409);
        assertThat(scheduledTaskHolder.getScheduledTasks())
                .extracting(Object::toString)
                .containsOnlyOnce(TicketAutoCloseScheduler.class.getName() + ".closeDueTickets");

        autoCloseScheduler.closeDueTickets();
        autoCloseScheduler.closeDueTickets();
        expectTicketState(due, TicketStatus.CLOSED, 2);
        expectTicketState(notDue, TicketStatus.WAITING_CUSTOMER, 1);
        assertThat(ticketMapper.selectById(due).getAutoCloseAt()).isNull();
        assertThat(messageMapper.findByTicketId(due)).hasSize(1);
        assertProblem(reopenRequest(due).with(bearer(customer)), 409);
        assertProblem(post(PATH + "/confirm", due).with(bearer(customer)), 409);
        mockMvc.perform(get(PATH + "/history", due).with(bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].operatorSource").value("USER"))
                .andExpect(jsonPath("$[0].operatorId").value(agent.getId().intValue()))
                .andExpect(jsonPath("$[1].operatorSource").value("SYSTEM"))
                .andExpect(jsonPath("$[1].operatorId").value(nullValue()))
                .andExpect(jsonPath("$[1].beforeValue").value("WAITING_CUSTOMER"))
                .andExpect(jsonPath("$[1].afterValue").value("CLOSED"))
                .andExpect(jsonPath("$[1].remark").value(AUTO_CLOSE_REASON));
    }

    @Test
    void supplementClearsDeadlineAndNewReplyStartsAFresh72HoursUntilConfirmation() throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(customer, agent, TicketStatus.IN_PROGRESS);
        expectMessageCreated(id, agent, "AGENT", "首次回复");
        assert72HourDeadline(id);
        makeDue(id);
        AutoCloseCandidate old = candidate(id);
        expectMessageCreated(id, customer, "CUSTOMER", "补充说明");
        expectTicketState(id, TicketStatus.IN_PROGRESS, 2);
        assertThat(ticketMapper.selectById(id).getAutoCloseAt()).isNull();
        assertThat(ticketService.autoClose(old)).isFalse();

        expectMessageCreated(id, agent, "AGENT", "再次回复");
        assert72HourDeadline(id);
        assertThat(ticketMapper.selectById(id).getAutoCloseAt()).isAfter(old.autoCloseAt());
        assertThat(ticketService.autoClose(old)).isFalse();
        autoCloseScheduler.closeDueTickets();
        expectTicketState(id, TicketStatus.WAITING_CUSTOMER, 3);

        makeDue(id);
        AutoCloseCandidate secondRound = candidate(id);
        expectAction(id, "confirm", customer, TicketStatus.RESOLVED, agent);
        assertThat(ticketMapper.selectById(id).getAutoCloseAt()).isNull();
        assertThat(ticketService.autoClose(secondRound)).isFalse();
        autoCloseScheduler.closeDueTickets();
        expectTicketState(id, TicketStatus.RESOLVED, 4);
        assertThat(historyMapper.findByTicketId(id)).hasSize(4)
                .allMatch(history -> history.getOperatorSource() == TicketOperatorSource.USER);
    }

    @Test
    void scanIncludesTheExactDeadlineAndConditionalUpdateRejectsAChangedDeadline() {
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.WAITING_CUSTOMER);
        AutoCloseCandidate future = candidate(id);
        assertThat(ticketMapper.findDueForAutoClose(future.autoCloseAt().minusNanos(1_000), null, 1000))
                .noneMatch(row -> row.id() == id);
        assertThat(ticketMapper.findDueForAutoClose(future.autoCloseAt(), null, 1000)).contains(future);
        assertThat(ticketService.autoClose(future)).isFalse();
        makeDue(id);
        AutoCloseCandidate old = candidate(id);
        jdbc.update("UPDATE ticket SET auto_close_at = auto_close_at - INTERVAL '1 second' WHERE id = ?", id);
        assertThat(ticketService.autoClose(old)).isFalse();
        assertThat(ticketService.autoClose(candidate(id))).isTrue();
        assertThat(historyMapper.findByTicketId(id)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void autoCloseAndCustomerActionCompeteForTheSameVersion(boolean confirm) throws Exception {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);
        makeDue(id);
        AutoCloseCandidate candidate = candidate(id);
        TicketStatus customerStatus = confirm ? TicketStatus.RESOLVED : TicketStatus.IN_PROGRESS;
        var request = confirm ? post(PATH + "/confirm", id) : sendMessage(id, "补充信息");

        try (var executor = Executors.newFixedThreadPool(2); var gate = jdbc.getDataSource().getConnection()) {
            lockTicket(gate, id);
            var system = executor.submit(() -> ticketService.autoClose(candidate));
            var action = executor.submit(() -> mockMvc.perform(request.with(bearer(customer))).andReturn());
            try {
                awaitBlockedStatements("UPDATE ticket%", 2);
            } finally {
                gate.rollback();
            }
            boolean systemWon = system.get(15, TimeUnit.SECONDS);
            var response = action.get(15, TimeUnit.SECONDS).getResponse();
            assertThat(response.getStatus()).isEqualTo(systemWon ? 409 : (confirm ? 200 : 201));
            if (systemWon) {
                assertThat(response.getContentAsString()).contains(VERSION_CONFLICT);
            }
            TicketStatus winner = systemWon ? TicketStatus.CLOSED : customerStatus;
            expectTicketState(id, winner, 1);
            assertThat(ticketMapper.selectById(id).getAutoCloseAt()).isNull();
            assertThat(historyMapper.findByTicketId(id)).extracting(TicketHistory::getOperatorSource,
                            TicketHistory::getOperatorId, TicketHistory::getBeforeValue, TicketHistory::getAfterValue, TicketHistory::getRemark)
                    .containsExactly(tuple(systemWon ? TicketOperatorSource.SYSTEM : TicketOperatorSource.USER,
                            systemWon ? null : customer.getId(), "WAITING_CUSTOMER", winner.name(),
                            systemWon ? AUTO_CLOSE_REASON : null));
            assertThat(messageMapper.findByTicketId(id)).hasSize(!systemWon && !confirm ? 1 : 0);
        }
    }

    @Test
    void simultaneousAutoClosersWriteOnlyOneSystemHistory() throws Exception {
        AppUser agent = createUser("ENABLED", "AGENT");
        long id = createAssignedTicket(createUser("ENABLED", "CUSTOMER"), agent, TicketStatus.WAITING_CUSTOMER);
        makeDue(id);
        AutoCloseCandidate candidate = candidate(id);
        try (var executor = Executors.newFixedThreadPool(2); var gate = jdbc.getDataSource().getConnection()) {
            lockTicket(gate, id);
            var first = executor.submit(() -> ticketService.autoClose(candidate));
            var second = executor.submit(() -> ticketService.autoClose(candidate));
            try {
                awaitBlockedStatements("UPDATE ticket%", 2);
            } finally {
                gate.rollback();
            }
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        expectTicketState(id, TicketStatus.CLOSED, 1);
        assertThat(historyMapper.findByTicketId(id)).hasSize(1);
    }

    @Test
    void autoCloseHistoryFailureRollsBackAndDoesNotBlockTheNextTicketInTheScan() {
        AppUser customer = createUser("ENABLED", "CUSTOMER");
        AppUser agent = createUser("ENABLED", "AGENT");
        long failing = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);
        long healthy = createAssignedTicket(customer, agent, TicketStatus.WAITING_CUSTOMER);
        makeDue(failing);
        makeDue(healthy);
        AutoCloseCandidate beforeFailure = candidate(failing);
        jdbc.execute("""
                ALTER TABLE ticket_history ADD CONSTRAINT test_reject_system_history
                CHECK (ticket_id <> %d OR operator_source <> 'SYSTEM') NOT VALID
                """.formatted(failing));
        try {
            // 批大小设为 1，验证扫描即使在最早的工单写入失败也会推进到下一页。
            new TicketAutoCloseScheduler(ticketMapper, ticketService, 1).closeDueTickets();
            expectTicketState(failing, TicketStatus.WAITING_CUSTOMER, 0);
            assertThat(candidate(failing)).isEqualTo(beforeFailure);
            assertThat(historyMapper.findByTicketId(failing)).isEmpty();
            expectTicketState(healthy, TicketStatus.CLOSED, 1);
        } finally {
            jdbc.execute("ALTER TABLE ticket_history DROP CONSTRAINT test_reject_system_history");
        }
        autoCloseScheduler.closeDueTickets();
        expectTicketState(failing, TicketStatus.CLOSED, 1);
        assertThat(historyMapper.findByTicketId(failing)).hasSize(1);
        assertThat(historyMapper.findByTicketId(healthy)).hasSize(1);
    }

    private AutoCloseCandidate candidate(long id) {
        Ticket row = ticketMapper.selectById(id);
        return new AutoCloseCandidate(id, row.getVersion(), row.getAutoCloseAt());
    }

    private void makeDue(long id) {
        jdbc.update("UPDATE ticket SET auto_close_at = statement_timestamp() - INTERVAL '1 second' WHERE id = ?", id);
    }

    private void assert72HourDeadline(long id) {
        Ticket row = ticketMapper.selectById(id);
        assertThat(row.getAutoCloseAt().toInstant()).isEqualTo(row.getUpdatedAt().plusHours(72).toInstant());
    }

    private void expectAction(long id, String action, AppUser actor, TicketStatus expectedStatus,
                              AppUser assignee) throws Exception {
        var request = action.equals("reopen") ? reopenRequest(id) : post(PATH + "/" + action, id);
        mockMvc.perform(request.with(bearer(actor)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(expectedStatus.name()))
                .andExpect(jsonPath("$.assigneeId").value(assignee.getId().intValue()));
    }

    private void expectNoMessageChange(long id) {
        expectTicketState(id, TicketStatus.IN_PROGRESS, 0);
        assertThat(messageMapper.findByTicketId(id)).isEmpty();
        assertThat(historyMapper.findByTicketId(id)).isEmpty();
    }

    private void expectTicketState(long id, TicketStatus expectedStatus, int version) {
        Ticket ticket = ticketMapper.selectById(id);
        assertThat(ticket.getStatus()).isEqualTo(expectedStatus);
        assertThat(ticket.getVersion()).isEqualTo(version);
    }

    private void expectMessageCreated(long id, AppUser user, String senderType, String text) throws Exception {
        mockMvc.perform(sendMessage(id, text).with(bearer(user)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.senderId").value(user.getId().intValue()))
                .andExpect(jsonPath("$.senderType").value(senderType))
                .andExpect(jsonPath("$.content").value(text))
                .andExpect(jsonPath("$.createdAt").isString());
    }

    private MockHttpServletRequestBuilder sendMessage(long id, String text) {
        return messageRequest(id, objectMapper.writeValueAsString(Map.of("content", text)));
    }

    private static MockHttpServletRequestBuilder messageRequest(long id, String body) {
        return post(PATH + "/messages", id).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private long createAssignedTicket(AppUser customer, AppUser agent, TicketStatus status) {
        long ticketId = createTicket(customer);
        jdbc.update("""
                UPDATE ticket SET assignee_id = ?, status = ?, auto_close_at =
                    CASE WHEN ? = 'WAITING_CUSTOMER' THEN statement_timestamp() + INTERVAL '72 hours' END
                WHERE id = ?
                """, agent.getId(), status.name(), status.name(), ticketId);
        return ticketId;
    }

    private static void lockTicket(Connection connection, long ticketId) throws SQLException {
        connection.setAutoCommit(false);
        try (var lock = connection.prepareStatement("SELECT id FROM ticket WHERE id = ? FOR UPDATE")) {
            lock.setLong(1, ticketId);
            try (var row = lock.executeQuery()) {
                assertThat(row.next()).isTrue();
            }
        }
    }

    private void awaitBlockedStatements(String queryPattern, int expectedCount) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            int waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE ?
                    """, Integer.class, queryPattern);
            if (waiting == expectedCount) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("未观察到 %d 个语句同时等待锁：%s".formatted(expectedCount, queryPattern));
    }

    private void assertProblem(MockHttpServletRequestBuilder request, int statusCode) throws Exception {
        mockMvc.perform(request).andExpect(status().is(statusCode))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(statusCode));
    }

    private static MockHttpServletRequestBuilder reopenRequest(long id) {
        return post(PATH + "/reopen", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"原问题再次出现\"}");
    }

    private static MockHttpServletRequestBuilder assign(long id, long assigneeId) {
        return post(PATH + "/assign", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"assigneeId\":%d}".formatted(assigneeId));
    }

    private AppUser createUser(String status, String... roles) {
        AppUser user = new AppUser();
        user.setUsername("workflow_" + UUID.randomUUID());
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus(status);
        appUserMapper.insert(user);
        for (String role : roles) {
            userRoleMapper.bindRole(user.getId(), roleMapper.findByCode(role).getId());
        }
        return user;
    }

    private RequestPostProcessor bearer(AppUser user) {
        String token = SessionJwtFixtures.issue(jdbc, jwtService, user, List.of());
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            return request;
        };
    }

    private long createTicket(AppUser customer) {
        Ticket ticket = new Ticket();
        ticket.setProduct("知枢");
        ticket.setCategory(TicketCategory.ACCOUNT_LOGIN);
        ticket.setTitle("派单测试");
        ticket.setDescription("测试内容");
        ticket.setPriority(TicketPriority.LOW);
        ticket.setCustomerId(customer.getId());
        ticketMapper.insert(ticket);
        return ticket.getId();
    }
}
