package com.zhishu.support.user.service;

import com.zhishu.support.user.dto.CurrentUserResponse;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Service
public class UserService {

    private static final String STATUS_ENABLED = "ENABLED";

    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;

    public UserService(AppUserMapper appUserMapper, UserRoleMapper userRoleMapper) {
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
    }

    /**
     * 以数据库中的当前数据为准返回用户信息。
     */
    public CurrentUserResponse getCurrentUser(Long userId) {
        AppUser user = appUserMapper.selectById(userId);
        if (user == null || !STATUS_ENABLED.equals(user.getStatus())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号不存在或已停用");
        }
        List<String> roleCodes = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();
        return new CurrentUserResponse(user.getId(), user.getUsername(), user.getStatus(), roleCodes);
    }
}
