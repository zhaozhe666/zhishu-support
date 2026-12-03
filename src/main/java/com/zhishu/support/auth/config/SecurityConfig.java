package com.zhishu.support.auth.config;

import com.zhishu.support.auth.security.JwtAuthenticationFilter;
import com.zhishu.support.common.web.ProblemDetailWriter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 无状态安全配置：登录、健康检查和 Swagger 公开，其余接口需要携带有效 JWT。
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    public static final String[] PUBLIC_PATHS = {
            "/api/auth/login",
            "/api/health",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/swagger-ui.html"
    };

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtAuthenticationFilter jwtAuthenticationFilter,
                                                   ProblemDetailWriter problemDetailWriter) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_PATHS).permitAll()
                        // MVC 的 GET 处理方法也处理 HEAD；按整个路径鉴权。
                        .requestMatchers("/api/audit-logs", "/api/users/assignable-agents").hasRole("ADMIN")
                        // 创建用户、设置角色、启用和停用账号仅管理员可用；JwtAuthenticationFilter 把数据库中的角色映射为 ROLE_ 前缀的权限
                        .requestMatchers("/api/knowledge/documents", "/api/knowledge/documents/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/users", "/api/tickets/*/assign").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/tickets", "/api/customer-assistant/ask").hasRole("CUSTOMER")
                        .requestMatchers("/api/customer-assistant/conversations/**").hasRole("CUSTOMER")
                        .requestMatchers(HttpMethod.PUT, "/api/users/*/roles", "/api/users/*/status").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, authException) ->
                                problemDetailWriter.write(request, response, HttpStatus.UNAUTHORIZED,
                                        "未认证：请在 Authorization 头中携带 Bearer 访问令牌"))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                problemDetailWriter.write(request, response, HttpStatus.FORBIDDEN, "无权限访问")))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /** 仅由 Spring Security 过滤链调用，避免 Boot 再把该过滤器重复注册到 Servlet 容器。 */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtAuthenticationFilterRegistration(
            JwtAuthenticationFilter jwtAuthenticationFilter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>(jwtAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }
}
