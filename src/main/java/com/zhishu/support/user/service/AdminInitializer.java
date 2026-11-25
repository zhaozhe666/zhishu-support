package com.zhishu.support.user.service;

import com.zhishu.support.user.config.AdminInitProperties;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

/**
 * 应用启动时按受控配置初始化管理员账号。
 * 仅在管理员不存在时创建；已存在时保留原账号和密码，不做任何修改。
 */
@Component
@EnableConfigurationProperties(AdminInitProperties.class)
public class AdminInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminInitializer.class);

    private static final String ADMIN_ROLE_CODE = "ADMIN";
    private static final String STATUS_ENABLED = "ENABLED";

    private final AppUserMapper appUserMapper;
    private final RoleMapper roleMapper;
    private final UserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;
    private final AdminInitProperties properties;

    public AdminInitializer(AppUserMapper appUserMapper,
                            RoleMapper roleMapper,
                            UserRoleMapper userRoleMapper,
                            PasswordEncoder passwordEncoder,
                            AdminInitProperties properties) {
        this.appUserMapper = appUserMapper;
        this.roleMapper = roleMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!properties.enabled()) {
            return;
        }
        String username = properties.username();
        String rawPassword = properties.password();
        Assert.hasText(username, "app.admin-init.username 不能为空");
        Assert.hasText(rawPassword, "app.admin-init.password 不能为空");

        if (appUserMapper.findByUsername(username) != null) {
            log.info("管理员账号已存在，保留原有账号和密码：{}", username);
            return;
        }

        Role adminRole = roleMapper.findByCode(ADMIN_ROLE_CODE);
        Assert.notNull(adminRole, "内置角色 ADMIN 未初始化，请确认 Flyway V2 迁移已执行");

        AppUser admin = new AppUser();
        admin.setUsername(username);
        admin.setPasswordHash(passwordEncoder.encode(rawPassword));
        admin.setStatus(STATUS_ENABLED);
        appUserMapper.insert(admin);
        userRoleMapper.bindRole(admin.getId(), adminRole.getId());
        log.info("已创建初始管理员：id={}, username={}", admin.getId(), username);
    }
}
