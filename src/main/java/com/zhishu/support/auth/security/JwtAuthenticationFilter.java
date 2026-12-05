package com.zhishu.support.auth.security;

import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.service.AuthSessionAuthenticationService;
import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.web.ProblemDetailWriter;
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
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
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
    private static final String ROLE_PREFIX = "ROLE_";

    private final JwtService jwtService;
    private final AuthSessionAuthenticationService sessionAuthentication;
    private final ProblemDetailWriter problemDetailWriter;
    private final SecurityContextHolderStrategy securityContextHolderStrategy =
            SecurityContextHolder.getContextHolderStrategy();

    public JwtAuthenticationFilter(JwtService jwtService,
                                    AuthSessionAuthenticationService sessionAuthentication,
                                    ProblemDetailWriter problemDetailWriter) {
        this.jwtService = jwtService;
        this.sessionAuthentication = sessionAuthentication;
        this.problemDetailWriter = problemDetailWriter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return AuthRequestPaths.PUBLIC.matches(request);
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
            securityContextHolderStrategy.clearContext();
            problemDetailWriter.write(request, response, HttpStatus.UNAUTHORIZED, e.errorCode(), "令牌无效或已过期");
            return;
        }

        LoginUser loginUser;
        try {
            loginUser = sessionAuthentication.authenticate(parsed);
        } catch (AuthException ex) {
            securityContextHolderStrategy.clearContext();
            problemDetailWriter.write(request, response, ex.status(), ex.errorCode(), ex.getMessage());
            return;
        } catch (DataAccessException | TransactionException ex) {
            securityContextHolderStrategy.clearContext();
            problemDetailWriter.write(request, response, HttpStatus.SERVICE_UNAVAILABLE,
                    "AUTH_TEMPORARY_FAILURE", "认证服务暂不可用，请稍后重试");
            return;
        }

        List<GrantedAuthority> authorities = loginUser.roles().stream()
                .map(code -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + code))
                .toList();
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(loginUser, null, authorities);

        SecurityContext context = securityContextHolderStrategy.createEmptyContext();
        context.setAuthentication(authentication);
        securityContextHolderStrategy.setContext(context);
        filterChain.doFilter(request, response);
    }
}
