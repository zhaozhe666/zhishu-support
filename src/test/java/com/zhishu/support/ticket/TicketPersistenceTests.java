package com.zhishu.support.ticket;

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
import com.zhishu.support.ticket.mapper.TicketMessageMapper;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.profiles.active=test", "app.ticket.auto-close.scan-interval=PT0.25S"})
@Testcontainers(disabledWithoutDocker = true)
class TicketPersistenceTests {

    private static final String LEGACY_TICKET_INSERT = """
            INSERT INTO ticket (product, category, title, description, priority, customer_id)
            VALUES ('产品', ?, '标题', '描述', 'LOW', ?)
            RETURNING id
            """;

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @AfterAll
    static void stopSchedulerBeforeContainer(@Autowired ThreadPoolTaskScheduler scheduler) {
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.shutdown();
    }

    @Autowired
    private Flyway flyway;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AppUserMapper appUserMapper;

    @Autowired
    private TicketMapper ticketMapper;

    @Autowired
    private TicketMessageMapper messageMapper;

    @Autowired
    private TicketHistoryMapper historyMapper;

    @Test
    void emptyDatabaseMigratesThroughV13() {
        assertAppliedVersions(flyway, "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13");
        assertTicketTables(jdbc);
        assertThat(jdbc.queryForObject("""
                SELECT character_maximum_length FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'ticket' AND column_name = 'category_custom_name'
                """, Integer.class)).isEqualTo(100);
    }

    @Test
    void v11OnlyAddsAuditTableToExistingV10Schema() {
        String schema = "audit_upgrade_v11";
        var dataSource = schemaDataSource(schema);
        var v10 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("10").load();
        assertThat(v10.migrate().migrationsExecuted).isEqualTo(10);
        assertAppliedVersions(v10, "1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
        var upgrade = new JdbcTemplate(dataSource);
        long customer = insertLegacyUser(upgrade);
        long ticket = upgrade.queryForObject("""
                INSERT INTO ticket (product, category, title, description, priority, customer_id)
                VALUES ('旧产品', 'ACCOUNT_LOGIN', '旧工单', '旧描述', 'MEDIUM', ?) RETURNING id
                """, Long.class, customer);
        var v11 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("11").load();
        assertThat(v11.migrate().migrationsExecuted).isOne();
        assertAppliedVersions(v11, "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11");
        assertThat(upgrade.queryForObject("SELECT title FROM ticket WHERE id = ?", String.class, ticket)).isEqualTo("旧工单");
        assertThat(upgrade.queryForObject("SELECT count(*) FROM audit_log", Long.class)).isZero();
    }

    @Test
    void v9AddsSuggestionTablesWithoutChangingExistingTicketsOrMessages() {
        String schema = "ticket_ai_upgrade_v9";
        var dataSource = schemaDataSource(schema);
        Flyway v8 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("8").load();
        assertThat(v8.migrate().migrationsExecuted).isEqualTo(8);
        var upgrade = new JdbcTemplate(dataSource);
        long customer = insertLegacyUser(upgrade);
        long ticket = upgrade.queryForObject("""
                INSERT INTO ticket (product, category, title, description, priority, customer_id)
                VALUES ('旧产品', 'ACCOUNT_LOGIN', '旧工单', '旧描述', 'MEDIUM', ?) RETURNING id
                """, Long.class, customer);
        upgrade.update("INSERT INTO ticket_message(ticket_id, sender_type, content) VALUES (?, 'SYSTEM', '旧消息')", ticket);
        Flyway v9 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("9").load();
        assertThat(v9.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.queryForObject("SELECT title FROM ticket WHERE id=?", String.class, ticket)).isEqualTo("旧工单");
        assertThat(upgrade.queryForObject("SELECT content FROM ticket_message WHERE ticket_id=?", String.class, ticket)).isEqualTo("旧消息");
        assertThat(upgrade.queryForObject("SELECT count(*) FROM ai_suggestion", Long.class)).isZero();
        assertThat(upgrade.queryForObject("SELECT count(*) FROM ai_suggestion_citation", Long.class)).isZero();
    }

    @Test
    void v10PreservesExistingSuggestionsAndPlainMessagesAndReusesV3Column() {
        String schema = "ticket_ai_feedback_upgrade_v10";
        var dataSource = schemaDataSource(schema);
        var v9 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("9").load();
        assertThat(v9.migrate().migrationsExecuted).isEqualTo(9);
        var upgrade = new JdbcTemplate(dataSource);
        long user = insertLegacyUser(upgrade);
        long ticket = upgrade.queryForObject("""
                INSERT INTO ticket (product, category, title, description, priority, customer_id)
                VALUES ('旧产品', 'ACCOUNT_LOGIN', '旧工单', '旧描述', 'MEDIUM', ?) RETURNING id
                """, Long.class, user);
        long message = upgrade.queryForObject("""
                INSERT INTO ticket_message(ticket_id, sender_type, content) VALUES (?, 'SYSTEM', '旧消息') RETURNING id
                """, Long.class, ticket);
        long suggestion = upgrade.queryForObject("""
                INSERT INTO ai_suggestion(ticket_id,generator_id,query_text,content,embedding_model,chat_model,top_k,threshold,result)
                VALUES (?,?,'旧问题','旧草稿','embedding','chat',3,0.68,'GENERATED') RETURNING id
                """, Long.class, ticket, user);
        var v10 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("10").load();
        assertThat(v10.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.queryForMap("SELECT content, suggestion_id FROM ticket_message WHERE id=?", message))
                .containsEntry("content", "旧消息").containsEntry("suggestion_id", null);
        assertThat(upgrade.queryForMap("SELECT content, feedback FROM ai_suggestion WHERE id=?", suggestion))
                .containsEntry("content", "旧草稿").containsEntry("feedback", null);
    }

    @Test
    void scheduledScanAutomaticallyClosesPersistedDueWaitingTicket() throws InterruptedException {
        Ticket ticket = newTicket(insertUser());
        ticket.setStatus(TicketStatus.WAITING_CUSTOMER);
        ticket.setAutoCloseAt(ticketMapper.databaseTime().minusHours(1));
        assertThat(ticketMapper.insert(ticket)).isOne();

        long timeout = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        Ticket stored = ticketMapper.selectById(ticket.getId());
        while (stored.getStatus() != TicketStatus.CLOSED && System.nanoTime() < timeout) {
            Thread.sleep(50);
            stored = ticketMapper.selectById(ticket.getId());
        }
        assertThat(stored.getStatus()).isEqualTo(TicketStatus.CLOSED);
        assertThat(stored.getVersion()).isEqualTo(1);
        assertThat(stored.getAutoCloseAt()).isNull();
        assertThat(historyMapper.findByTicketId(ticket.getId())).singleElement().satisfies(entry -> {
            assertThat(entry.getOperatorSource()).isEqualTo(TicketOperatorSource.SYSTEM);
            assertThat(entry.getOperatorId()).isNull();
        });
    }

    @Test
    void emptySchemaCanStillBeMigratedToV3() {
        String schema = "ticket_empty_v3";
        var dataSource = schemaDataSource(schema);
        Flyway v3 = migrateToV3(dataSource, schema);
        assertAppliedVersions(v3, "1", "2", "3");
        assertTicketTables(new JdbcTemplate(dataSource));
    }

    @Test
    void mappersPersistAnUnassignedTicketMessageAndHistory() {
        Long customerId = insertUser();
        Ticket ticket = newTicket(customerId);
        ticket.setTicketNo("not-from-the-sequence");
        assertThat(ticketMapper.insert(ticket)).isOne();

        Ticket stored = ticketMapper.selectById(ticket.getId());
        assertThat(stored.getTicketNo()).matches("TK-[0-9]{8}-[0-9]{4,}");
        assertThat(stored.getCustomerId()).isEqualTo(customerId);
        assertThat(stored.getAssigneeId()).isNull();
        assertThat(stored.getPriority()).isEqualTo(TicketPriority.MEDIUM);
        assertThat(stored.getCategory()).isEqualTo(TicketCategory.ACCOUNT_LOGIN);
        assertThat(stored.getCategoryCustomName()).isNull();
        assertThat(stored.getStatus()).isEqualTo(TicketStatus.PENDING_ASSIGNMENT);
        assertThat(stored.getVersion()).isZero();
        assertThat(stored.getCreatedAt()).isNotNull().isEqualTo(stored.getUpdatedAt());
        String utcDate = stored.getCreatedAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDate()
                .format(DateTimeFormatter.BASIC_ISO_DATE);
        assertThat(stored.getTicketNo()).startsWith("TK-" + utcDate + "-");

        TicketMessage message = new TicketMessage();
        message.setTicketId(ticket.getId());
        message.setSenderType(TicketSenderType.SYSTEM);
        message.setContent("工单已提交");
        assertThat(messageMapper.insert(message)).isOne();
        TicketMessage storedMessage = messageMapper.selectById(message.getId());
        assertThat(storedMessage.getTicketId()).isEqualTo(ticket.getId());
        assertThat(storedMessage.getSenderType()).isEqualTo(TicketSenderType.SYSTEM);
        assertThat(storedMessage.getSenderId()).isNull();
        assertThat(storedMessage.getSuggestionId()).isNull();
        assertThat(storedMessage.getCreatedAt()).isNotNull();

        TicketHistory history = new TicketHistory();
        history.setTicketId(ticket.getId());
        history.setOperatorId(customerId);
        history.setChangeType(TicketChangeType.STATUS);
        history.setAfterValue(TicketStatus.PENDING_ASSIGNMENT.name());
        assertThat(historyMapper.insert(history)).isOne();
        TicketHistory storedHistory = historyMapper.selectById(history.getId());
        assertThat(storedHistory.getTicketId()).isEqualTo(ticket.getId());
        assertThat(storedHistory.getOperatorId()).isEqualTo(customerId);
        assertThat(storedHistory.getChangeType()).isEqualTo(TicketChangeType.STATUS);
        assertThat(storedHistory.getBeforeValue()).isNull();
        assertThat(storedHistory.getCreatedAt()).isNotNull();

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO ticket (ticket_no, product, category, title, description, priority, customer_id)
                SELECT ticket_no, product, category, title, description, priority, customer_id
                FROM ticket WHERE id = ?
                """, ticket.getId())).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void concurrentInsertsGenerateDistinctTicketNumbers() throws Exception {
        Long customerId = insertUser();
        var inserts = new ArrayList<Callable<String>>();
        for (int i = 0; i < 24; i++) {
            inserts.add(() -> {
                Ticket ticket = newTicket(customerId);
                ticketMapper.insert(ticket);
                return ticketMapper.selectById(ticket.getId()).getTicketNo();
            });
        }

        var ticketNumbers = new ArrayList<String>();
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (var result : executor.invokeAll(inserts, 30, TimeUnit.SECONDS)) {
                ticketNumbers.add(result.get());
            }
        }

        assertThat(ticketNumbers).doesNotHaveDuplicates().allSatisfy(
                number -> assertThat(number).matches("TK-[0-9]{8}-[0-9]{4,}"));
    }

    @Test
    void upgradesPopulatedV2AndDoesNotTruncateSequenceAfter9999() {
        // 在同一临时容器中用独立 schema 构造真实的 V2 历史，不修改默认 schema 的序列。
        String schema = "ticket_v2_upgrade";
        var dataSource = schemaDataSource(schema);
        Flyway v2 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("2").load();
        v2.migrate();
        assertAppliedVersions(v2, "1", "2");

        JdbcTemplate upgradeJdbc = new JdbcTemplate(dataSource);
        Long customerId = insertLegacyUser(upgradeJdbc);
        upgradeJdbc.update("""
                INSERT INTO user_role (user_id, role_id) SELECT ?, id FROM role WHERE code = 'CUSTOMER'
                """, customerId);

        Flyway v3 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("3").load();
        assertThat(v3.migrate().migrationsExecuted).isOne();
        assertAppliedVersions(v3, "1", "2", "3");
        assertThat(upgradeJdbc.queryForList("""
                SELECT r.code FROM app_user u
                JOIN user_role ur ON ur.user_id = u.id JOIN role r ON r.id = ur.role_id
                WHERE u.id = ? AND u.username = 'existing_customer'
                """, String.class, customerId)).containsExactly("CUSTOMER");

        upgradeJdbc.queryForObject("SELECT setval('ticket_no_seq', 9998)", Long.class);
        String insert = """
                INSERT INTO ticket (product, category, title, description, priority, customer_id)
                VALUES ('产品', '分类', '标题', '描述', 'LOW', ?)
                RETURNING ticket_no
                """;
        assertThat(upgradeJdbc.queryForObject(insert, String.class, customerId)).matches("TK-[0-9]{8}-9999");
        assertThat(upgradeJdbc.queryForObject(insert, String.class, customerId)).matches("TK-[0-9]{8}-10000");
        assertThat(upgradeJdbc.queryForObject(insert, String.class, customerId)).matches("TK-[0-9]{8}-10001");

        upgradeJdbc.queryForObject("SELECT setval('ticket_no_seq', 9223372036854775806)", Long.class);
        assertThat(upgradeJdbc.queryForObject(insert, String.class, customerId))
                .matches("TK-[0-9]{8}-9223372036854775807");
    }

    @Test
    void upgradesV3AndPreservesEveryLegacyCategoryAsOriginalText() {
        String schema = "ticket_v3_upgrade";
        var dataSource = schemaDataSource(schema);
        migrateToV3(dataSource, schema);
        JdbcTemplate upgradeJdbc = new JdbcTemplate(dataSource);
        Long customerId = insertLegacyUser(upgradeJdbc);
        String originalCategory = "账号问题";
        String paddedCategory = "\t数据迁移咨询\u3000 ";
        String codeLookingCategory = "ACCOUNT_LOGIN";
        long originalId = upgradeJdbc.queryForObject(LEGACY_TICKET_INSERT, Long.class, originalCategory, customerId);
        long paddedId = upgradeJdbc.queryForObject(LEGACY_TICKET_INSERT, Long.class, paddedCategory, customerId);
        long codeLookingId = upgradeJdbc.queryForObject(LEGACY_TICKET_INSERT, Long.class, codeLookingCategory, customerId);
        String readOriginalFields = """
                SELECT id, ticket_no, product, title, description, priority, status, customer_id, assignee_id, version,
                       created_at, updated_at FROM ticket ORDER BY id
                """;
        var originalFields = upgradeJdbc.queryForList(readOriginalFields);

        Flyway v4 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("4").load();
        assertThat(v4.migrate().migrationsExecuted).isOne();
        assertAppliedVersions(v4, "1", "2", "3", "4");
        assertThat(upgradeJdbc.queryForList(readOriginalFields)).isEqualTo(originalFields);
        assertLegacyCategory(upgradeJdbc, originalId, originalCategory);
        assertLegacyCategory(upgradeJdbc, paddedId, paddedCategory);
        assertLegacyCategory(upgradeJdbc, codeLookingId, codeLookingCategory);
    }

    @Test
    void blankLegacyCategoryAbortsMigrationWithoutChangingExistingRows() {
        String schema = "ticket_v3_blank_category";
        var dataSource = schemaDataSource(schema);
        Flyway v3 = migrateToV3(dataSource, schema);
        JdbcTemplate upgradeJdbc = new JdbcTemplate(dataSource);
        Long customerId = insertLegacyUser(upgradeJdbc);
        String normalCategory = "账号问题";
        String blankCategory = " \t\n\u00a0\u3000";
        upgradeJdbc.queryForObject(LEGACY_TICKET_INSERT, Long.class, normalCategory, customerId);
        long invalidId = upgradeJdbc.queryForObject(LEGACY_TICKET_INSERT, Long.class, blankCategory, customerId);
        Flyway v4 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("4").load();

        assertThatThrownBy(v4::migrate).isInstanceOf(FlywayException.class)
                .hasMessageContaining("blank legacy category for ticket id " + invalidId);
        assertAppliedVersions(v3, "1", "2", "3");
        assertThat(upgradeJdbc.queryForList("SELECT category FROM ticket ORDER BY id", String.class))
                .containsExactly(normalCategory, blankCategory);
        assertThat(upgradeJdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'ticket' AND column_name = 'category_custom_name'
                """, Long.class)).isZero();

        upgradeJdbc.update("UPDATE ticket SET category = ? WHERE id = ?", "权限咨询", invalidId);
        assertThat(v4.migrate().migrationsExecuted).isOne();
        assertLegacyCategory(upgradeJdbc, invalidId, "权限咨询");
    }

    @Test
    void databaseRejectsInvalidCategoryAndNameCombinations() {
        Long customerId = insertUser();
        String insert = """
                INSERT INTO ticket (product, category, category_custom_name, title, description, priority, customer_id)
                VALUES ('产品', ?, ?, '标题', '描述', 'LOW', ?)
                """;
        assertThatThrownBy(() -> jdbc.update(insert, "UNKNOWN", null, customerId))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_ticket_category");
        assertThatThrownBy(() -> jdbc.update(insert, "OTHER", null, customerId))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_ticket_category_custom_name");
        assertThatThrownBy(() -> jdbc.update(insert, "OTHER", " \t\n\u00a0\u3000", customerId))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_ticket_category_custom_name");
        assertThatThrownBy(() -> jdbc.update(insert, "ACCOUNT_LOGIN", "手填分类", customerId))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_ticket_category_custom_name");
    }

    @Test
    void upgradesV4WithFullGraceForWaitingTicketsAndPreservesUserHistory() {
        String schema = "ticket_v4_upgrade";
        var dataSource = schemaDataSource(schema);
        Flyway v4 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("4").load();
        v4.migrate();
        assertAppliedVersions(v4, "1", "2", "3", "4");
        JdbcTemplate upgrade = new JdbcTemplate(dataSource);
        long userId = insertLegacyUser(upgrade);
        long waitingId = upgrade.queryForObject(LEGACY_TICKET_INSERT, Long.class, "ACCOUNT_LOGIN", userId);
        long otherId = upgrade.queryForObject(LEGACY_TICKET_INSERT, Long.class, "ACCOUNT_LOGIN", userId);
        upgrade.update("""
                UPDATE ticket SET status = 'WAITING_CUSTOMER', version = 7, updated_at = '2020-01-01T12:00:00Z'
                WHERE id = ?
                """, waitingId);
        upgrade.update("""
                INSERT INTO ticket_history (ticket_id, operator_id, change_type, before_value, after_value)
                VALUES (?, ?, 'STATUS', 'IN_PROGRESS', 'WAITING_CUSTOMER')
                """, waitingId, userId);

        OffsetDateTime beforeMigration = upgrade.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        Flyway v5 = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("5").load();
        assertThat(v5.migrate().migrationsExecuted).isOne();
        assertAppliedVersions(v5, "1", "2", "3", "4", "5");
        OffsetDateTime afterMigration = upgrade.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        OffsetDateTime deadline = upgrade.queryForObject("SELECT auto_close_at FROM ticket WHERE id = ?",
                OffsetDateTime.class, waitingId);
        assertThat(deadline.toInstant()).isBetween(beforeMigration.plusHours(72).toInstant(), afterMigration.plusHours(72).toInstant());
        assertThat(upgrade.queryForMap("SELECT status, version FROM ticket WHERE id = ?", waitingId))
                .containsEntry("status", "WAITING_CUSTOMER").containsEntry("version", 7);
        assertThat(upgrade.queryForObject("SELECT updated_at FROM ticket WHERE id = ?", OffsetDateTime.class, waitingId))
                .isEqualTo(OffsetDateTime.parse("2020-01-01T12:00:00Z"));
        assertThat(upgrade.queryForObject("SELECT auto_close_at FROM ticket WHERE id = ?", OffsetDateTime.class, otherId)).isNull();
        assertThat(upgrade.queryForMap("SELECT operator_source, operator_id FROM ticket_history WHERE ticket_id = ?", waitingId))
                .containsEntry("operator_source", "USER").containsEntry("operator_id", userId);
        assertThatThrownBy(() -> upgrade.update("""
                INSERT INTO ticket_history (ticket_id, operator_source, change_type) VALUES (?, 'USER', 'STATUS')
                """, waitingId)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_ticket_history_operator_source");
        assertThatThrownBy(() -> upgrade.update("""
                INSERT INTO ticket_history (ticket_id, operator_source, operator_id, change_type)
                VALUES (?, 'SYSTEM', ?, 'STATUS')
                """, waitingId, userId)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_ticket_history_operator_source");
    }

    private static void assertTicketTables(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForList("""
                SELECT tablename FROM pg_tables
                WHERE schemaname = current_schema() AND tablename LIKE 'ticket%'
                """, String.class)).containsExactlyInAnyOrder("ticket", "ticket_message", "ticket_history");
    }

    private static DriverManagerDataSource schemaDataSource(String schema) {
        String url = postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        return new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway migrateToV3(DriverManagerDataSource dataSource, String schema) {
        Flyway flyway = Flyway.configure().dataSource(dataSource).defaultSchema(schema).target("3").load();
        flyway.migrate();
        return flyway;
    }

    private static Long insertLegacyUser(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (username, password_hash) VALUES (?, ?) RETURNING id
                """, Long.class, "existing_customer", "$2a$10$" + "a".repeat(53));
    }

    private static void assertLegacyCategory(JdbcTemplate jdbc, long id, String original) {
        assertThat(jdbc.queryForMap("SELECT category, category_custom_name FROM ticket WHERE id = ?", id))
                .containsEntry("category", "OTHER").containsEntry("category_custom_name", original);
    }

    private static void assertAppliedVersions(Flyway flyway, String... versions) {
        assertThat(flyway.info().applied())
                .filteredOn(migration -> migration.getVersion() != null) // 不计入 Flyway 的 schema 创建标记
                .extracting(MigrationInfo::getVersion)
                .extracting(MigrationVersion::getVersion).containsExactly(versions);
    }

    private Long insertUser() {
        AppUser user = new AppUser();
        user.setUsername("ticket_customer_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        appUserMapper.insert(user);
        return user.getId();
    }

    private static Ticket newTicket(Long customerId) {
        Ticket ticket = new Ticket();
        ticket.setProduct("知枢");
        ticket.setCategory(TicketCategory.ACCOUNT_LOGIN);
        ticket.setTitle("无法登录");
        ticket.setDescription("登录页面报错");
        ticket.setPriority(TicketPriority.MEDIUM);
        ticket.setCustomerId(customerId);
        return ticket;
    }
}
