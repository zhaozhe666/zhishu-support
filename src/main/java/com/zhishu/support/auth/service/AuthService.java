package com.zhishu.support.auth.service;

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

    public AuthService(AppUserMapper appUserMapper,
                       UserRoleMapper userRoleMapper,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService) {
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public LoginResponse login(String username, String password) {
        AppUser user = appUserMapper.findByUsername(username);
        // 用户不存在与密码错误返回同一提示，避免暴露账号是否存在
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        if (!STATUS_ENABLED.equals(user.getStatus())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号已被禁用");
        }

        List<String> roleCodes = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();
        return new LoginResponse("Bearer", jwtService.issueToken(user, roleCodes), jwtService.expiresInSeconds());
    }
}
