package com.zhishu.support.user;

import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 手动数据库测试：直连 Docker 中正在运行的 PostgreSQL 开发库。
 * 使用 application-dev.yml + 根目录 .env（当前地址 127.0.0.1:5433/zhishu）。
 *
 * 类名以 IT 结尾，mvnw test 的 surefire 默认规则不会自动执行本类，
 * 只在 IDEA 中点击方法左侧绿色三角手动运行。
 *
 * 新增的记录会保留在开发库的 app_user 表中，
 * 查询、修改和删除时，直接在各自的方法里填写测试用户 ID。
 */
@SpringBootTest(properties = "spring.profiles.active=dev")
class AppUserManualIT {

    private static final Logger log = LoggerFactory.getLogger(AppUserManualIT.class);

    private static final String MANUAL_USERNAME_PREFIX = "manual_crud_";

    @Autowired
    private AppUserMapper appUserMapper;

    @Test
    void insertManualUser() {
        AppUser user = new AppUser();
        user.setUsername(MANUAL_USERNAME_PREFIX + System.currentTimeMillis());
        // 60 字符的 BCrypt 格式占位哈希，满足列长度约束，非真实密码
        user.setPasswordHash("$2a$10$" + "a".repeat(53));
        user.setStatus("ENABLED");

        assertThat(appUserMapper.insert(user)).isOne();
        assertThat(user.getId()).isNotNull();

        log.info("手动测试用户已新增：id={}, username={}, status={}",
                user.getId(), user.getUsername(), user.getStatus());
    }

    @Test
    void selectManualUserById() {
        long userId = 1; // 填入要查询的测试用户 ID
        AppUser user = findManualUser(userId);

        log.info("查到手动测试用户：id={}, username={}, status={}",
                user.getId(), user.getUsername(), user.getStatus());
    }

    @Test
    void updateManualUserStatus() {
        long userId = 2; // 把 0 改成要修改的测试用户 ID，例如 12L
        AppUser user = findManualUser(userId);

        AppUser update = new AppUser();
        update.setId(userId);
        update.setStatus("DISABLED");
        assertThat(appUserMapper.updateById(update)).isOne();
        assertThat(appUserMapper.selectById(userId))
                .isNotNull()
                .extracting(AppUser::getStatus)
                .isEqualTo("DISABLED");

        log.info("手动测试用户状态已修改：id={}, username={}, status={}",
                userId, user.getUsername(), update.getStatus());
    }

    @Test
    void deleteManualUserById() {
        long userId = 5; // 把 0 改成要删除的测试用户 ID，例如 12L
        AppUser user = findManualUser(userId);

        assertThat(appUserMapper.deleteById(userId)).isOne();
        assertThat(appUserMapper.selectById(userId)).isNull();

        log.info("手动测试用户已删除：id={}, username={}", userId, user.getUsername());
    }

    private AppUser findManualUser(long userId) {
        assertThat(userId).as("请在当前测试方法中填写测试用户 ID").isPositive();

        AppUser user = appUserMapper.selectById(userId);
        assertThat(user)
                .as("ID 为 %s 的用户不存在", userId)
                .isNotNull();
        assertThat(user.getUsername())
                .as("用户名应以 %s 开头", MANUAL_USERNAME_PREFIX)
                .startsWith(MANUAL_USERNAME_PREFIX);
        return user;
    }
}
