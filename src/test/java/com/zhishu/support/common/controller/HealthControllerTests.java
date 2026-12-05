package com.zhishu.support.common.controller;

import com.zhishu.support.auth.security.JwtAuthenticationFilter;
import com.zhishu.support.auth.security.AuthOriginValidationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 切片测试不加载安全配置：排除认证过滤器并跳过过滤器链，只验证控制器本身；
// 安全链下健康检查的可访问性由 CurrentUserTests 覆盖
@WebMvcTest(value = HealthController.class, properties = "spring.profiles.active=test", excludeFilters = @Filter(
        type = FilterType.ASSIGNABLE_TYPE,
        classes = {JwtAuthenticationFilter.class, AuthOriginValidationFilter.class}))
@AutoConfigureMockMvc(addFilters = false)
class HealthControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void healthReturnsUp() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
