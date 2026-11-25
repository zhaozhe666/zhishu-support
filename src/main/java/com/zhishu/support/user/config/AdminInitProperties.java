package com.zhishu.support.user.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 管理员初始化受控配置，默认关闭。
 * 开启后首次启动创建管理员，重复启动保留原有账号和密码。
 */
@ConfigurationProperties("app.admin-init")
public record AdminInitProperties(
        boolean enabled,
        String username,
        String password
) {
}
