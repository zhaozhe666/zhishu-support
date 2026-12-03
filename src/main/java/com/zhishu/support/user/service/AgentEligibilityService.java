package com.zhishu.support.user.service;

import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.stereotype.Service;

@Service
public class AgentEligibilityService {

    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;

    public AgentEligibilityService(AppUserMapper appUserMapper, UserRoleMapper userRoleMapper) {
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
    }

    /** 在调用方事务中持有用户行共享锁，使账号状态和角色在业务操作期间保持稳定。 */
    public boolean isEnabledAgentForShare(long userId) {
        AppUser user = appUserMapper.selectByIdForShare(userId);
        if (user == null || !"ENABLED".equals(user.getStatus())) {
            return false;
        }
        return userRoleMapper.selectRolesByUserId(userId).stream()
                .anyMatch(role -> "AGENT".equals(role.getCode()));
    }
}
