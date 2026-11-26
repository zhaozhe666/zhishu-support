package com.zhishu.support.user.controller;

import com.zhishu.support.auth.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import com.zhishu.support.user.dto.CreateUserRequest;
import com.zhishu.support.user.dto.CurrentUserResponse;
import com.zhishu.support.user.dto.UserResponse;
import com.zhishu.support.user.dto.UpdateUserRolesRequest;
import com.zhishu.support.user.dto.UpdateUserStatusRequest;
import com.zhishu.support.user.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "用户", description = "当前用户与用户管理")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @Operation(summary = "获取当前登录用户", description = "需要携带 JWT；返回数据库中的当前账号状态和角色")
    @GetMapping("/me")
    public CurrentUserResponse me(@AuthenticationPrincipal LoginUser loginUser) {
        return userService.getCurrentUser(loginUser.userId());
    }

    @Operation(summary = "创建用户", description = "仅管理员可用；新用户默认启用并绑定客户角色，密码以 BCrypt 哈希保存")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse create(@Valid @RequestBody CreateUserRequest request) {
        return userService.createCustomerUser(request);
    }

    @Operation(summary = "设置用户角色", description = "仅管理员可用；用请求中的角色列表替换该用户的全部角色")
    @PutMapping("/{id}/roles")
    public UserResponse setRoles(@PathVariable Long id, @Valid @RequestBody UpdateUserRolesRequest request) {
        return userService.setUserRoles(id, request);
    }

    @Operation(summary = "启用或停用账号", description = "仅管理员可用；停用后该账号无法登录，已签发的令牌也立即失效")
    @PutMapping("/{id}/status")
    public UserResponse setStatus(@PathVariable Long id, @Valid @RequestBody UpdateUserStatusRequest request) {
        return userService.setUserStatus(id, request);
    }
}
