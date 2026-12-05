package com.zhishu.support.user.service;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.dto.AssignableAgent;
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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class UserService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String DEFAULT_ROLE_CODE = "CUSTOMER";
    private static final String ADMIN_ROLE_CODE = "ADMIN";
    private static final String LAST_ADMIN_CONFLICT = "必须保留至少一名启用的管理员";

    private final AppUserMapper appUserMapper;
    private final RoleMapper roleMapper;
    private final UserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final AuthSessionPersistence authSessions;

    public UserService(AppUserMapper appUserMapper,
                       RoleMapper roleMapper,
                       UserRoleMapper userRoleMapper,
                       PasswordEncoder passwordEncoder,
                       AuditService auditService,
                       AuthSessionPersistence authSessions) {
        this.appUserMapper = appUserMapper;
        this.roleMapper = roleMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.authSessions = authSessions;
    }

    public List<AssignableAgent> listAssignableAgents() {
        return appUserMapper.selectAssignableAgents();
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
    public UserResponse createCustomerUser(LoginUser admin, CreateUserRequest request) {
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
        if (userRoleMapper.bindRole(user.getId(), customerRole.getId()) != 1) {
            throw new IllegalStateException("未能绑定新用户的默认角色");
        }
        var saved = toUserResponse(appUserMapper.selectById(user.getId()));
        auditService.logSuccessInTransaction(admin.userId(), AuditAction.CREATE_USER, AuditTargetType.USER,
                user.getId(), Map.of("roles", saved.roles(), "status", saved.status()));
        return saved;
    }

    /**
     * 由管理员把用户的角色整体替换为请求中的列表；删除旧关联和写入新关联在同一事务中。
     * 列表中的重复角色只保留一个，否则会撞上 user_role 的复合主键。
     * 按共享 ADMIN 角色行、目标用户行的顺序加锁；事务完成前不会放行另一笔角色或状态变更。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UserResponse setUserRoles(LoginUser admin, Long userId, UpdateUserRolesRequest request) {
        long adminRoleId = lockAdminMutations();
        AppUser user = requireLockedUser(userId);
        var before = toUserResponse(user);

        Map<String, Role> roles = new LinkedHashMap<>();
        for (String code : request.roles()) {
            Role role = roleMapper.findByCode(code);
            if (role == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "角色不存在：" + code);
            }
            roles.putIfAbsent(code, role);
        }

        Set<String> previousRoles = Set.copyOf(before.roles());
        if (previousRoles.equals(roles.keySet())) {
            return before;
        }
        requireRemainingEnabledAdmin(adminRoleId, before, before.status(), roles.keySet());
        userRoleMapper.deleteByUserId(userId);
        for (Role role : roles.values()) {
            if (userRoleMapper.bindRole(userId, role.getId()) != 1) {
                throw new IllegalStateException("未能写入用户角色");
            }
        }
        var saved = toUserResponse(user);
        if (!previousRoles.equals(Set.copyOf(saved.roles()))) {
            authSessions.revokeUserSessions(userId, "USER_ROLES_CHANGED");
            auditService.logSuccessInTransaction(admin.userId(), AuditAction.CHANGE_USER_ROLES, AuditTargetType.USER,
                    userId, Map.of("fromRoles", before.roles(), "toRoles", saved.roles()));
        }
        return saved;
    }

    /**
     * 由管理员启用或停用账号。停用后登录会被拒绝，已签发的令牌也无法再通过认证。
     * 只更新 status 一列，不回写用户名和密码哈希。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UserResponse setUserStatus(LoginUser admin, Long userId, UpdateUserStatusRequest request) {
        long adminRoleId = lockAdminMutations();
        var before = toUserResponse(requireLockedUser(userId));
        if (before.status().equals(request.status())) {
            return before;
        }
        requireRemainingEnabledAdmin(adminRoleId, before, request.status(), before.roles());

        AppUser update = new AppUser();
        update.setId(userId);
        update.setStatus(request.status());
        appUserMapper.updateById(update);

        var saved = toUserResponse(appUserMapper.selectById(userId));
        if (!before.status().equals(saved.status())) {
            if (STATUS_ENABLED.equals(before.status()) && "DISABLED".equals(saved.status())) {
                authSessions.revokeUserSessions(userId, "USER_DISABLED");
            }
            auditService.logSuccessInTransaction(admin.userId(), AuditAction.CHANGE_USER_STATUS, AuditTargetType.USER,
                    userId, Map.of("fromStatus", before.status(), "toStatus", saved.status()));
        }
        return saved;
    }

    private long lockAdminMutations() {
        Long adminRoleId = roleMapper.lockAdminRole();
        if (adminRoleId == null) {
            throw new IllegalStateException("内置角色 ADMIN 未初始化，请确认 Flyway V2 迁移已执行");
        }
        return adminRoleId;
    }

    private void requireRemainingEnabledAdmin(long adminRoleId, UserResponse before, String nextStatus,
                                              Collection<String> nextRoles) {
        boolean wasEnabledAdmin = STATUS_ENABLED.equals(before.status()) && before.roles().contains(ADMIN_ROLE_CODE);
        boolean remainsEnabledAdmin = STATUS_ENABLED.equals(nextStatus) && nextRoles.contains(ADMIN_ROLE_CODE);
        // 独立 SQL 在 READ COMMITTED 下读取等待共享锁期间已提交的变化。检查通过后才允许写入。
        if (wasEnabledAdmin && !remainsEnabledAdmin && !appUserMapper.existsOtherEnabledAdmin(adminRoleId, before.id())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, LAST_ADMIN_CONFLICT);
        }
    }

    private AppUser requireLockedUser(Long userId) {
        AppUser user = appUserMapper.selectByIdForMutation(userId);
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
