package com.zhishu.support.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * 管理员设置用户角色的请求。roles 是该用户的完整角色列表，会替换原有角色。
 */
public record UpdateUserRolesRequest(

        @NotEmpty(message = "角色列表不能为空")
        @Schema(description = "角色的完整列表，替换原有角色", example = "[\"AGENT\"]")
        List<@NotBlank(message = "角色编码不能为空") String> roles
) {
}
