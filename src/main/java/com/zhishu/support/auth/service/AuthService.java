package com.zhishu.support.auth.service;

import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditService.LoginFailure;
import com.zhishu.support.auth.dto.LoginResponse;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Service
public class AuthService {

    private static final String STATUS_ENABLED = "ENABLED";

    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;

    public AuthService(AppUserMapper appUserMapper,
                       UserRoleMapper userRoleMapper,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService,
                       AuditService auditService) {
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
    }

    public LoginResponse login(String username, String password) {
        AppUser user = appUserMapper.findByUsername(username);
        // 用户不存在与密码错误返回同一提示，避免暴露账号是否存在
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            // 登录失败审计：actorId 为 null（未知账号）
            auditService.logLoginFailure(user == null ? null : user.getId(), LoginFailure.INVALID_CREDENTIALS);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        if (!STATUS_ENABLED.equals(user.getStatus())) {
            // 账号禁用审计
            auditService.logLoginFailure(user.getId(), LoginFailure.ACCOUNT_DISABLED);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号已被禁用");
        }

        List<String> roleCodes = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();

        var response = new LoginResponse("Bearer", jwtService.issueToken(user, roleCodes), jwtService.expiresInSeconds());
        auditService.logLoginSuccess(user.getId());
        return response;
    }
}
