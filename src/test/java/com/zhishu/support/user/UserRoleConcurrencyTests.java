package com.zhishu.support.user;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UserResponse;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 并发整体替换同一用户的角色：必须串行执行，最终角色只能是其中一组，不能合并。
 * 使用独立的 Testcontainers PostgreSQL，不接触开发数据库。
 *
 * <p>并发时序不靠 sleep 或重复运行碰运气：第一个事务在插入新角色时被数据库触发器挡住（闸门），
 * 测试通过 pg_stat_activity 确认它已经完成删除、尚未提交，再启动第二个调用，并确认第二个调用
 * 已经阻塞（或已经结束）后才放行闸门，因此两个事务的交叉顺序是固定的。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.profiles.active=test")
@Testcontainers(disabledWithoutDocker = true)
class UserRoleConcurrencyTests {

    /** 单个调用/等待条件的上限，避免测试挂死。 */
    private static final long WAIT_TIMEOUT_SECONDS = 20;
    /** 轮询数据库状态时的间隔，只用于等待条件成立，不用于制造交叉顺序。 */
    private static final long POLL_INTERVAL_MILLIS = 20;
    /** 闸门触发器内部的等待上限，超时直接报错而不是无限等待。 */
    private static final int GATE_MAX_POLLS = 500;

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

    @Autowired
    private UserService userService;

    @Autowired
    private AppUserMapper appUserMapper;

    @Autowired
    private RoleMapper roleMapper;

    @Autowired
    private UserRoleMapper userRoleMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ObjectMapper json;

    private LoginUser operator;

    @BeforeEach
    void createOperator() {
        var admin = insertUser("audit_admin", "ADMIN");
        operator = new LoginUser(admin.getId(), admin.getUsername(), List.of("ADMIN"));
    }

    @Test
    void concurrentReplacementOfExistingRolesEndsWithExactlyOneSet() throws Exception {
        AppUser user = insertUser("concurrency_existing", "CUSTOMER");
        assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");

        List<List<String>> responses = replaceWithFixedOverlap(user.getId());

        // 每个调用都完整写入了自己那一组，没有半途而废
        assertThat(responses).containsExactly(List.of("AGENT"), List.of("ADMIN"));
        // 第二个调用必然在第一个之后执行，因此最终只能是 [ADMIN]
        assertThat(roleCodesOf(user.getId()))
                .as("并发整体替换后只能是后一组，不能合并成 [ADMIN, AGENT]")
                .containsExactly("ADMIN");
        assertAuditChain(user.getId(), List.of("CUSTOMER"));
    }

    @Test
    void concurrentReplacementWorksWhenUserHasNoRolesInitially() throws Exception {
        AppUser user = insertUser("concurrency_no_roles");
        assertThat(roleCodesOf(user.getId())).isEmpty();

        List<List<String>> responses = replaceWithFixedOverlap(user.getId());

        assertThat(responses).containsExactly(List.of("AGENT"), List.of("ADMIN"));
        assertThat(roleCodesOf(user.getId()))
                .as("用户原本没有角色时，后一组角色也必须完整替换前一组")
                .containsExactly("ADMIN");
        assertAuditChain(user.getId(), List.of());
    }

    @Test
    void failedReplacementKeepsOldRolesAndReleasesLockForLaterReplacement() throws Exception {
        AppUser user = insertUser("concurrency_rollback", "CUSTOMER");
        installRejectingTrigger();
        try {
            assertThatThrownBy(() -> userService.setUserRoles(operator, user.getId(), new UpdateUserRolesRequest(List.of("AGENT"))))
                    .isInstanceOf(DataAccessException.class);
            // 插入新角色失败，删除旧角色必须一起回滚，旧角色不能丢失
            assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");
        } finally {
            dropRejectingTrigger();
        }

        // 失败事务结束后行锁已自动释放：后续替换必须能在超时内完成，而不是一直等待
        UserResponse response = replaceWithTimeout(user.getId(), List.of("ADMIN"));

        assertThat(response.roles()).containsExactly("ADMIN");
        assertThat(roleCodesOf(user.getId())).containsExactly("ADMIN");
    }

    /**
     * 另一个事务持有 app_user 行锁时，替换请求必须被挡在入口的 SELECT ... FOR NO KEY UPDATE，
     * 而不是被挡在后面的 user_role 写入（插入角色关联的外键检查同样会申请用户行的锁）。
     * 直接读取被阻塞会话当前执行的语句来证明阻塞位置。
     */
    @Test
    void replacementBlocksAtEntryRowLockNotAtRoleWrite() throws Exception {
        AppUser user = insertUser("concurrency_entry_lock", "CUSTOMER");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            try (Connection lockHolder = dataSource.getConnection()) {
                lockHolder.setAutoCommit(false);
                int lockHolderPid = backendPidOf(lockHolder);
                lockUserRow(lockHolder, user.getId());

                Future<UserResponse> waiting = executor.submit(() -> userService.setUserRoles(
                        operator, user.getId(), new UpdateUserRolesRequest(List.of("AGENT"))));

                String blockedStatement = awaitStatementBlockedBy(lockHolderPid);
                assertThat(blockedStatement.toLowerCase())
                        .as("请求必须阻塞在入口的用户行锁查询上，而不是后面的角色写入")
                        .contains("from app_user")
                        .contains("for no key update")
                        .doesNotContain("insert into user_role")
                        .doesNotContain("delete from user_role");

                // 被挡住期间没有任何写入落地
                assertThat(roleCodesOf(user.getId())).containsExactly("CUSTOMER");

                // 释放锁（回滚）后等待者的替换立即完成
                lockHolder.rollback();

                assertThat(waiting.get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS).roles()).containsExactly("AGENT");
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertThat(roleCodesOf(user.getId())).containsExactly("AGENT");
    }

    /**
     * 按固定顺序制造两个真实 Service 调用的交叉：
     * <ol>
     *   <li>启动 AGENT 调用，通过 pg_stat_activity 确认它已经执行完删除、正卡在插入（触发器闸门，未提交）；</li>
     *   <li>再启动 ADMIN 调用，确认它已被挡住（或对无角色用户已经跑完）；</li>
     *   <li>放行闸门，让第一个事务提交。</li>
     * </ol>
     * 因此 ADMIN 调用必然在 AGENT 之后完成整体替换。
     */
    private List<List<String>> replaceWithFixedOverlap(Long userId) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        installGate();
        try {
            Future<UserResponse> agentCall = executor.submit(() -> userService.setUserRoles(
                    operator, userId, new UpdateUserRolesRequest(List.of("AGENT"))));
            awaitCondition("第一个替换事务进入角色插入（删除已完成、尚未提交）",
                    () -> countActiveBackends("query LIKE 'INSERT INTO user_role%'") > 0);

            Future<UserResponse> adminCall = executor.submit(() -> userService.setUserRoles(
                    operator, userId, new UpdateUserRolesRequest(List.of("ADMIN"))));
            awaitCondition("第二个替换调用被行锁挡住或已经结束",
                    () -> adminCall.isDone() || countActiveBackends("cardinality(pg_blocking_pids(pid)) > 0") > 0);

            openGate();

            UserResponse agentResponse = agentCall.get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            UserResponse adminResponse = adminCall.get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return List.of(agentResponse.roles(), adminResponse.roles());
        } finally {
            openGateQuietly();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            dropGate();
        }
    }

    /**
     * 闸门：BEFORE INSERT ON user_role 的触发器只拦截 AGENT 的插入，一直等到测试放行，
     * 从而让第一个事务在“已删除旧角色、已插入新角色、尚未提交”的状态停留任意长时间。
     */
    private void installGate() {
        dropGate();
        jdbcTemplate.execute("""
                CREATE TABLE test_concurrency_gate (
                    id INT PRIMARY KEY,
                    opened BOOLEAN NOT NULL DEFAULT FALSE
                )
                """);
        jdbcTemplate.execute("INSERT INTO test_concurrency_gate (id, opened) VALUES (1, FALSE)");
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION test_gate_user_role_insert() RETURNS trigger AS $$
                DECLARE
                    polls INTEGER := 0;
                BEGIN
                    IF NEW.role_id = (SELECT id FROM role WHERE code = 'AGENT') THEN
                        LOOP
                            IF (SELECT opened FROM test_concurrency_gate WHERE id = 1) THEN
                                EXIT;
                            END IF;
                            PERFORM pg_sleep(0.02);
                            polls := polls + 1;
                            IF polls > %d THEN
                                RAISE EXCEPTION 'test gate waited too long to be opened';
                            END IF;
                        END LOOP;
                    END IF;
                    RETURN NEW;
                END
                $$ LANGUAGE plpgsql
                """.formatted(GATE_MAX_POLLS));
        jdbcTemplate.execute("""
                CREATE TRIGGER test_gate_user_role_insert
                BEFORE INSERT ON user_role
                FOR EACH ROW EXECUTE FUNCTION test_gate_user_role_insert()
                """);
    }

    private void openGate() {
        jdbcTemplate.update("UPDATE test_concurrency_gate SET opened = TRUE WHERE id = 1");
    }

    private void openGateQuietly() {
        try {
            openGate();
        } catch (RuntimeException ignored) {
            // 表可能已被清理，忽略即可
        }
    }

    private void dropGate() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS test_gate_user_role_insert ON user_role");
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_gate_user_role_insert()");
        jdbcTemplate.execute("DROP TABLE IF EXISTS test_concurrency_gate");
    }

    /** 等待某个条件成立；条件由数据库状态或 Future 状态给出，不做固定 sleep。 */
    private void awaitCondition(String description, BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(WAIT_TIMEOUT_SECONDS);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(POLL_INTERVAL_MILLIS);
        }
        fail("等待超时：" + description);
    }

    private int countActiveBackends(String predicate) {
        String sql = """
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database()
                  AND state = 'active'
                  AND pid <> pg_backend_pid()
                  AND %s
                """.formatted(predicate);
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class);
        return count == null ? 0 : count;
    }

    /** 返回被 blockingPid 这个后端阻塞的会话当前正在执行的语句。 */
    private String awaitStatementBlockedBy(int blockingPid) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(WAIT_TIMEOUT_SECONDS);
        while (Instant.now().isBefore(deadline)) {
            List<String> statements = jdbcTemplate.queryForList("""
                    SELECT a.query FROM pg_stat_activity a
                    WHERE a.datname = current_database()
                      AND a.state = 'active'
                      AND a.pid <> pg_backend_pid()
                      AND ? = ANY (pg_blocking_pids(a.pid))
                    """, String.class, blockingPid);
            if (!statements.isEmpty()) {
                return statements.get(0);
            }
            Thread.sleep(POLL_INTERVAL_MILLIS);
        }
        fail("等待超时：没有观察到被后端 " + blockingPid + " 阻塞的语句");
        return null;
    }

    private UserResponse replaceWithTimeout(Long userId, List<String> roles) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> userService.setUserRoles(operator, userId, new UpdateUserRolesRequest(roles)))
                    .get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static int backendPidOf(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    private static void lockUserRow(Connection connection, Long userId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM app_user WHERE id = ? FOR UPDATE")) {
            statement.setLong(1, userId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
            }
        }
    }

    private void installRejectingTrigger() {
        // 在数据库层让角色插入失败：删除旧角色已经执行，才能验证整个事务回滚
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION test_reject_role_insert() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'simulated role binding failure';
                END
                $$ LANGUAGE plpgsql
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER test_reject_role_insert
                BEFORE INSERT ON user_role
                FOR EACH ROW EXECUTE FUNCTION test_reject_role_insert()
                """);
    }

    private void dropRejectingTrigger() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS test_reject_role_insert ON user_role");
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_reject_role_insert()");
    }

    private void assertAuditChain(long userId, List<String> initialRoles) {
        var details = jdbcTemplate.queryForList("""
                SELECT detail FROM audit_log WHERE actor_id = ? AND action = 'CHANGE_USER_ROLES'
                  AND target_type = 'USER' AND target_id = ? AND outcome = 'SUCCESS' ORDER BY id
                """, String.class, operator.userId(), userId).stream().map(json::readTree).toList();
        assertThat(details).containsExactly(
                json.valueToTree(Map.of("fromRoles", initialRoles, "toRoles", List.of("AGENT"))),
                json.valueToTree(Map.of("fromRoles", List.of("AGENT"), "toRoles", List.of("ADMIN"))));
    }

    private List<String> roleCodesOf(Long userId) {
        return userRoleMapper.selectRolesByUserId(userId).stream().map(role -> role.getCode()).toList();
    }

    private AppUser insertUser(String scenario) {
        return insertUser(scenario, null);
    }

    private AppUser insertUser(String scenario, String roleCode) {
        AppUser user = new AppUser();
        user.setUsername(scenario + "_" + UUID.randomUUID().toString().substring(0, 8));
        // 60 字符的 BCrypt 格式占位哈希，满足列长度约束，非真实密码
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus("ENABLED");
        appUserMapper.insert(user);
        if (roleCode != null) {
            userRoleMapper.bindRole(user.getId(), roleMapper.findByCode(roleCode).getId());
        }
        return user;
    }
}
