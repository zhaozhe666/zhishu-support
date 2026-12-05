package com.zhishu.support.auth.service;

import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Commits session validation and activity together before the security context is established. */
@Service
public class AuthSessionAuthenticationService {
    private final AppUserMapper users;
    private final UserRoleMapper userRoles;
    private final AuthSessionMapper sessions;
    private final AuthSessionProperties properties;
    private final Clock clock;

    public AuthSessionAuthenticationService(AppUserMapper users, UserRoleMapper userRoles,
                                             AuthSessionMapper sessions, AuthSessionProperties properties, Clock clock) {
        this.users = users;
        this.userRoles = userRoles;
        this.sessions = sessions;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LoginUser authenticate(JwtService.ParsedToken token) {
        if (token.sessionId() == null || !"access".equals(token.tokenUse())) {
            throw rejected("ACCESS_TOKEN_INVALID", "访问令牌缺少登录会话或用途");
        }
        properties.requiredIdleLifetime();
        // User -> session is shared by login, refresh, logout and account mutations.
        AppUser user = users.selectByIdForShare(token.userId());
        if (user == null || !"ENABLED".equals(user.getStatus())) {
            throw rejected("ACCOUNT_DISABLED", "账号不存在或已停用");
        }
        AuthSession session = sessions.lockById(token.sessionId());
        if (session == null || !user.getId().equals(session.getUserId())) {
            throw rejected("SESSION_INVALID", "登录会话不存在或归属不匹配");
        }
        if (session.getRevokedAt() != null) {
            throw rejected("SESSION_REVOKED", "登录会话已撤销");
        }
        OffsetDateTime applicationNow = OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime databaseNow = sessions.databaseTime();
        if (databaseNow == null) {
            throw new DataAccessResourceFailureException("Database time is unavailable");
        }
        // Neither a slow application clock nor a slow database clock may extend a credential.
        OffsetDateTime now = applicationNow.isAfter(databaseNow) ? applicationNow : databaseNow;
        if (token.expiresAt() == null || !token.expiresAt().isAfter(now.toInstant())) {
            throw rejected("ACCESS_TOKEN_EXPIRED", "访问令牌已到期");
        }
        OffsetDateTime idleDeadline = properties.idleDeadline(now);
        if (!session.getAbsoluteExpiresAt().isAfter(now) || !session.getLastActivityAt().isAfter(idleDeadline)) {
            throw rejected("SESSION_EXPIRED", "登录会话已到期");
        }
        List<String> roles = userRoles.selectRolesByUserId(user.getId()).stream().map(Role::getCode).toList();
        // Record actual database-observed activity instead of projecting an advanced app clock forward.
        if (sessions.touchIfUsable(session.getId(), user.getId(), idleDeadline, databaseNow) != 1) {
            throw rejected("SESSION_EXPIRED", "登录会话已到期");
        }
        return new LoginUser(user.getId(), user.getUsername(), roles);
    }

    private static AuthException rejected(String code, String message) {
        return new AuthException(HttpStatus.UNAUTHORIZED, code, message);
    }
}
