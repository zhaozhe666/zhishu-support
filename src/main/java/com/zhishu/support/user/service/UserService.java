package com.zhishu.support.user.service;

import com.zhishu.support.user.dto.CreateUserRequest;
import com.zhishu.support.user.dto.CurrentUserResponse;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.dto.UserResponse;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class UserService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String DEFAULT_ROLE_CODE = "CUSTOMER";

    private final AppUserMapper appUserMapper;
    private final RoleMapper roleMapper;
    private final UserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;

    public UserService(AppUserMapper appUserMapper,
                       RoleMapper roleMapper,
                       UserRoleMapper userRoleMapper,
                       PasswordEncoder passwordEncoder) {
        this.appUserMapper = appUserMapper;
        this.roleMapper = roleMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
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

    /**
     * 由管理员创建用户：账号默认启用并绑定客户角色，密码只以 BCrypt 哈希形式保存。
     * 用户不存在检查通过后，并发请求仍可能撞上唯一约束 uk_app_user_username，因此插入时同样按用户名重复处理。
     * 插入用户和绑定角色在同一事务中，任一步失败都不会留下半条数据。
     */
    @Transactional
    public UserResponse createCustomerUser(CreateUserRequest request) {
        String username = request.username();
        if (appUserMapper.findByUsername(username) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已存在");
        }
        Role customerRole = roleMapper.findByCode(DEFAULT_ROLE_CODE);
        if (customerRole == null) {
            throw new IllegalStateException("内置角色 CUSTOMER 未初始化，请确认 Flyway V2 迁移已执行");
        }

        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setStatus(STATUS_ENABLED);
        try {
            appUserMapper.insert(user);
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已存在");
        }
        userRoleMapper.bindRole(user.getId(), customerRole.getId());

        return toUserResponse(user);
    }

    /**
     * 由管理员把用户的角色整体替换为请求中的列表；删除旧关联和写入新关联在同一事务中。
     * 列表中的重复角色只保留一个，否则会撞上 user_role 的复合主键。
     * 替换前先用 SELECT ... FOR UPDATE 锁住 app_user 中该用户的行，让同一用户的并发整体替换串行执行，
     * 避免两个事务的删除/插入交错后把两组角色合并；锁在事务提交或回滚时由数据库自动释放。
     */
    @Transactional
    public UserResponse setUserRoles(Long userId, UpdateUserRolesRequest request) {
        AppUser user = appUserMapper.selectByIdForUpdate(userId);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        }

        Map<String, Role> roles = new LinkedHashMap<>();
        for (String code : request.roles()) {
            Role role = roleMapper.findByCode(code);
            if (role == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "角色不存在：" + code);
            }
            roles.putIfAbsent(code, role);
        }

        userRoleMapper.deleteByUserId(userId);
        for (Role role : roles.values()) {
            userRoleMapper.bindRole(userId, role.getId());
        }
        return toUserResponse(user);
    }

    /**
     * 由管理员启用或停用账号。停用后登录会被拒绝，已签发的令牌也无法再通过认证。
     * 只更新 status 一列，不回写用户名和密码哈希。
     */
    public UserResponse setUserStatus(Long userId, UpdateUserStatusRequest request) {
        requireUser(userId);

        AppUser update = new AppUser();
        update.setId(userId);
        update.setStatus(request.status());
        appUserMapper.updateById(update);

        return toUserResponse(appUserMapper.selectById(userId));
    }

    private AppUser requireUser(Long userId) {
        AppUser user = appUserMapper.selectById(userId);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        }
        return user;
    }

    /** 以数据库中的角色为准组装用户的公开信息。 */
    private UserResponse toUserResponse(AppUser user) {
        List<String> roleCodes = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();
        return new UserResponse(user.getId(), user.getUsername(), user.getStatus(), roleCodes);
    }
}
