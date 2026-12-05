package com.zhishu.support.user;

import com.zhishu.support.auth.PostgresTestTarget;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.profiles.active=test")
@EnabledIf(value = "postgresAvailable", disabledReason = "No explicit local PostgreSQL target and Docker is unavailable")
class UserRoleMapperTests {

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
    static void databaseProperties(DynamicPropertyRegistry registry) {
        PostgresTestTarget.configure(registry, postgres);
    }

    @Autowired
    private Flyway flyway;

    @Autowired
    private AppUserMapper appUserMapper;

    @Autowired
    private RoleMapper roleMapper;

    @Autowired
    private UserRoleMapper userRoleMapper;

    @Test
    void flywaySeedsBuiltInRoles() {
        Flyway seedMigrations = PostgresTestTarget.localConfigured()
                ? PostgresTestTarget.createBuiltInRolesMigrationProbe() : flyway;
        try {
            assertThat(seedMigrations.info().applied())
                    .extracting(MigrationInfo::getVersion)
                    .contains(MigrationVersion.fromVersion("2"));

            assertThat(roleMapper.findByCode("CUSTOMER")).extracting(Role::getName).isEqualTo("客户");
            assertThat(roleMapper.findByCode("AGENT")).extracting(Role::getName).isEqualTo("客服");
            assertThat(roleMapper.findByCode("ADMIN")).extracting(Role::getName).isEqualTo("管理员");
        } finally {
            if (seedMigrations != flyway) {
                seedMigrations.clean();
            }
        }
    }

    @Test
    void findByUsernameReturnsInsertedUser() {
        String username = "mapper_user_" + UUID.randomUUID();
        AppUser user = insertUser(username, "ENABLED");

        AppUser found = appUserMapper.findByUsername(username);

        assertThat(found).isNotNull();
        assertThat(found.getId()).isEqualTo(user.getId());
        assertThat(found.getStatus()).isEqualTo("ENABLED");
        assertThat(found.getCreatedAt()).isNotNull();
        assertThat(appUserMapper.findByUsername("no_such_user")).isNull();
    }

    @Test
    void bindRolesAndQueryRolesByUserId() {
        String username = "mapper_roles_" + UUID.randomUUID();
        AppUser user = insertUser(username, "ENABLED");

        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("ADMIN").getId());

        List<Role> roles = userRoleMapper.selectRolesByUserId(user.getId());

        assertThat(roles).extracting(Role::getCode).containsExactly("ADMIN", "CUSTOMER");
    }

    @Test
    void duplicateBindingRejectedByCompositePrimaryKey() {
        String username = "mapper_dup_" + UUID.randomUUID();
        AppUser user = insertUser(username, "ENABLED");
        Long roleId = roleMapper.findByCode("AGENT").getId();

        userRoleMapper.bindRole(user.getId(), roleId);

        assertThatThrownBy(() -> userRoleMapper.bindRole(user.getId(), roleId))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void deleteByUserIdRemovesAllBindings() {
        String username = "mapper_del_" + UUID.randomUUID();
        AppUser user = insertUser(username, "ENABLED");
        userRoleMapper.bindRole(user.getId(), roleMapper.findByCode("CUSTOMER").getId());

        int deleted = userRoleMapper.deleteByUserId(user.getId());

        assertThat(deleted).isOne();
        assertThat(userRoleMapper.selectRolesByUserId(user.getId())).isEmpty();
    }

    private AppUser insertUser(String username, String status) {
        AppUser user = new AppUser();
        user.setUsername(username);
        // 60 字符的 BCrypt 格式占位哈希，满足列长度约束，非真实密码
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus(status);
        appUserMapper.insert(user);
        return user;
    }
}
