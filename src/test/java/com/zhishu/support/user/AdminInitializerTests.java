package com.zhishu.support.user;

import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.AdminInitializer;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.profiles.active=test")
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdminInitializerTests {

    private static final String ADMIN_USERNAME = "init_admin_" + UUID.randomUUID();
    // 测试专用密码，仅存在内存和一次性容器中
    private static final String RAW_PASSWORD = "admin-init-test-pass-123";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void databaseAndAdminProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("app.admin-init.enabled", () -> "true");
        registry.add("app.admin-init.username", () -> ADMIN_USERNAME);
        registry.add("app.admin-init.password", () -> RAW_PASSWORD);
    }

    @Autowired
    private AppUserMapper appUserMapper;

    @Autowired
    private UserRoleMapper userRoleMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private AdminInitializer adminInitializer;

    @Test
    @Order(1)
    void createsAdminWithBcryptHashAndAdminRoleOnFirstStartup() {
        AppUser admin = appUserMapper.findByUsername(ADMIN_USERNAME);

        assertThat(admin).isNotNull();
        assertThat(admin.getStatus()).isEqualTo("ENABLED");
        assertThat(admin.getPasswordHash()).startsWith("$2").hasSize(60);
        assertThat(admin.getPasswordHash()).doesNotContain(RAW_PASSWORD);
        assertThat(passwordEncoder.matches(RAW_PASSWORD, admin.getPasswordHash())).isTrue();

        List<Role> roles = userRoleMapper.selectRolesByUserId(admin.getId());
        assertThat(roles).extracting(Role::getCode).containsExactly("ADMIN");
    }

    @Test
    @Order(2)
    void keepsExistingAccountAndPasswordOnRestart() {
        // 模拟管理员在首次创建后修改过密码
        AppUser admin = appUserMapper.findByUsername(ADMIN_USERNAME);
        admin.setPasswordHash(passwordEncoder.encode("changed-password-456"));
        appUserMapper.updateById(admin);

        // 模拟应用第二次启动
        adminInitializer.run(null);

        AppUser reloaded = appUserMapper.findByUsername(ADMIN_USERNAME);
        assertThat(passwordEncoder.matches("changed-password-456", reloaded.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(RAW_PASSWORD, reloaded.getPasswordHash())).isFalse();
        assertThat(reloaded.getStatus()).isEqualTo("ENABLED");
        assertThat(userRoleMapper.selectRolesByUserId(reloaded.getId()))
                .extracting(Role::getCode)
                .containsExactly("ADMIN");
    }
}
