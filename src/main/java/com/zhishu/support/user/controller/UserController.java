package com.zhishu.support.user.controller;

import com.zhishu.support.auth.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import com.zhishu.support.user.dto.CurrentUserResponse;
import com.zhishu.support.user.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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
}
