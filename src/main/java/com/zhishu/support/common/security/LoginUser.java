package com.zhishu.support.common.security;

import java.util.List;

/**
 * 认证通过后放入 SecurityContext 的当前用户主体，角色和状态均来自数据库。
 */
public record LoginUser(
        Long userId,
        String username,
        List<String> roles
) {
}
