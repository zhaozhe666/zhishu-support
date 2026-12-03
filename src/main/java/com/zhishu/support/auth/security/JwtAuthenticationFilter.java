package com.zhishu.support.auth.security;

import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.web.ProblemDetailWriter;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 解析 Authorization: Bearer &lt;JWT&gt;，并以数据库中的账号状态和角色为准建立认证。
 * 未携带令牌时放行，由后续授权规则决定是否返回 401。
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String STATUS_ENABLED = "ENABLED";
    private static final String ROLE_PREFIX = "ROLE_";

    private final JwtService jwtService;
    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;
    private final ProblemDetailWriter problemDetailWriter;
    private final SecurityContextHolderStrategy securityContextHolderStrategy =
            SecurityContextHolder.getContextHolderStrategy();

    public JwtAuthenticationFilter(JwtService jwtService,
                                    AppUserMapper appUserMapper,
                                    UserRoleMapper userRoleMapper,
                                    ProblemDetailWriter problemDetailWriter) {
        this.jwtService = jwtService;
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
        this.problemDetailWriter = problemDetailWriter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            filterChain.doFilter(request, response);
            return;
        }

        JwtService.ParsedToken parsed;
        try {
            parsed = jwtService.parseToken(header.substring(BEARER_PREFIX.length()).trim());
        } catch (JwtException e) {
            problemDetailWriter.write(request, response, HttpStatus.UNAUTHORIZED, "令牌无效或已过期");
            return;
        }

        AppUser user = appUserMapper.selectById(parsed.userId());
        if (user == null || !STATUS_ENABLED.equals(user.getStatus())) {
            problemDetailWriter.write(request, response, HttpStatus.UNAUTHORIZED, "账号不存在或已停用");
            return;
        }

        List<String> roleCodes = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();
        LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), roleCodes);
        List<GrantedAuthority> authorities = roleCodes.stream()
                .map(code -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + code))
                .toList();
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(loginUser, null, authorities);

        SecurityContext context = securityContextHolderStrategy.createEmptyContext();
        context.setAuthentication(authentication);
        securityContextHolderStrategy.setContext(context);
        filterChain.doFilter(request, response);
    }
}
