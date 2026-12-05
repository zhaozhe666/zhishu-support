package com.zhishu.support.auth.service;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditOutcome;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditService.LoginFailure;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.dto.LoginResponse;
import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.exception.JwtException;
import com.zhishu.support.auth.persistence.AuthRefreshToken;
import com.zhishu.support.auth.persistence.AuthRefreshTokenMapper;
import com.zhishu.support.auth.persistence.AuthSession;
import com.zhishu.support.auth.persistence.AuthSessionMapper;
import com.zhishu.support.auth.persistence.AuthSessionPersistence;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class AuthService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final short HASH_VERSION = 1;
    private static final String LOGOUT_REASON = "LOGOUT";

    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;
    private final AuthSessionMapper sessions;
    private final AuthRefreshTokenMapper refreshTokens;
    private final AuthSessionPersistence sessionPersistence;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;
    private final AuthSessionProperties sessionProperties;
    private final ObjectProvider<RefreshTokenExpiryPolicy> refreshExpiryPolicy;
    private final Clock clock;
    private final AuthRefreshRateLimiter refreshRateLimiter;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthService(AppUserMapper appUserMapper,
                       UserRoleMapper userRoleMapper,
                       AuthSessionMapper sessions,
                       AuthRefreshTokenMapper refreshTokens,
                       AuthSessionPersistence sessionPersistence,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService,
                       AuditService auditService,
                       AuthSessionProperties sessionProperties,
                       ObjectProvider<RefreshTokenExpiryPolicy> refreshExpiryPolicy,
                       Clock clock,
                       AuthRefreshRateLimiter refreshRateLimiter) {
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
        this.sessions = sessions;
        this.refreshTokens = refreshTokens;
        this.sessionPersistence = sessionPersistence;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
        this.sessionProperties = sessionProperties;
        this.refreshExpiryPolicy = refreshExpiryPolicy;
        this.clock = clock;
        this.refreshRateLimiter = refreshRateLimiter;
    }

    public LoginResult login(String username, String password, String previousRefreshToken) {
        AppUser user = appUserMapper.findByUsername(username);
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            auditService.logLoginFailure(user == null ? null : user.getId(), LoginFailure.INVALID_CREDENTIALS);
            throw new AuthException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "用户名或密码错误");
        }
        if (!STATUS_ENABLED.equals(user.getStatus())) {
            auditService.logLoginFailure(user.getId(), LoginFailure.ACCOUNT_DISABLED);
            throw new AuthException(HttpStatus.UNAUTHORIZED, "ACCOUNT_DISABLED", "账号已被禁用");
        }

        Duration absoluteLifetime = requiredAbsoluteLifetime();
        jwtService.validateSigningConfiguration();
        long sampledAtNanos = System.nanoTime();
        OffsetDateTime issuedAt = databaseTime();
        // Validate the complete session policy, including date arithmetic, before persisting a login.
        sessionProperties.idleDeadline(issuedAt);
        OffsetDateTime absoluteExpiresAt;
        try {
            absoluteExpiresAt = issuedAt.plus(absoluteLifetime);
        } catch (DateTimeException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "登录会话期限配置不可用", ex);
        }
        UUID sessionId = UUID.randomUUID();

        AuthSession session = new AuthSession();
        session.setId(sessionId);
        session.setUserId(user.getId());
        session.setCreatedAt(issuedAt);
        session.setLastActivityAt(issuedAt);
        session.setAbsoluteExpiresAt(absoluteExpiresAt);

        OffsetDateTime firstRefreshExpiresAt = expiryFromPolicy(session, issuedAt);
        OffsetDateTime accessExpiresAt = accessExpiry(issuedAt, absoluteExpiresAt);
        String rawRefreshToken = newRefreshToken();

        AuthRefreshToken firstToken = new AuthRefreshToken();
        firstToken.setId(UUID.randomUUID());
        firstToken.setSessionId(sessionId);
        firstToken.setTokenHash(hashRefreshToken(rawRefreshToken));
        firstToken.setHashVersion(HASH_VERSION);
        firstToken.setGeneration(1L);
        firstToken.setCreatedAt(issuedAt);
        firstToken.setExpiresAt(firstRefreshExpiresAt);
        firstToken.setState(AuthRefreshToken.ACTIVE);

        String previousHash = previousRefreshToken == null || previousRefreshToken.isBlank()
                ? null : hashRefreshToken(previousRefreshToken);
        AuthSessionPersistence.LoginOwner owner = sessionPersistence.createLoginSession(session, firstToken, previousHash);
        if (owner == null) {
            auditService.logLoginFailure(user.getId(), LoginFailure.ACCOUNT_DISABLED);
            throw new AuthException(HttpStatus.UNAUTHORIZED, "ACCOUNT_DISABLED", "账号已被禁用");
        }

        AppUser tokenOwner = new AppUser();
        tokenOwner.setId(owner.userId());
        tokenOwner.setUsername(owner.username());
        String accessToken = jwtService.issueAccessToken(tokenOwner, owner.roleCodes(), sessionId,
                issuedAt.toInstant(), accessExpiresAt.toInstant());

        return new LoginResult(new LoginResponse("Bearer", accessToken,
                Duration.between(issuedAt, accessExpiresAt).toSeconds()), rawRefreshToken,
                firstRefreshExpiresAt.toInstant(), issuedAt.toInstant(), sampledAtNanos);
    }

    public LoginResult refresh(String rawRefreshToken, String remoteAddress) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            auditService.logAuthSessionEvent(null, AuditAction.REFRESH_SESSION, null,
                    AuditOutcome.FAILURE, "invalid_refresh");
            throw invalidRefresh();
        }
        String tokenHash = hashRefreshToken(rawRefreshToken);
        AuthRefreshToken current = refreshTokens.findByHash(tokenHash);
        if (current == null) {
            auditService.logAuthSessionEvent(null, AuditAction.REFRESH_SESSION, null,
                    AuditOutcome.FAILURE, "invalid_refresh");
            throw invalidRefresh();
        }
        AuthSession session = sessions.selectById(current.getSessionId());
        if (session == null) {
            auditService.logAuthSessionEvent(null, AuditAction.REFRESH_SESSION, null,
                    AuditOutcome.FAILURE, "invalid_refresh");
            throw invalidRefresh();
        }

        if (AuthRefreshToken.USED.equals(current.getState())) {
            boolean revoked = sessionPersistence.revokeAfterReuse(session.getUserId(), session.getId(), tokenHash);
            if (revoked) {
                auditService.logAuthSessionEvent(session.getUserId(), AuditAction.REFRESH_SESSION,
                        session.getId(), AuditOutcome.FAILURE, "token_reuse");
            }
            throw invalidRefresh();
        }

        // A known replay must still revoke its chain after an account/session quota is exhausted.
        // The controller's source quota remains the pre-database denial-of-service boundary.
        refreshRateLimiter.checkIdentity(session.getUserId(), session.getId());

        long sampledAtNanos = System.nanoTime();
        OffsetDateTime issuedAt = databaseTime();
        OffsetDateTime applicationNow = OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
        OffsetDateTime now = applicationNow.isAfter(issuedAt) ? applicationNow : issuedAt;
        AppUser user = appUserMapper.selectById(session.getUserId());
        if (!AuthRefreshToken.ACTIVE.equals(current.getState())
                || !STATUS_ENABLED.equals(user == null ? null : user.getStatus())
                || session.getRevokedAt() != null
                || !session.getAbsoluteExpiresAt().isAfter(now)
                || !session.getLastActivityAt().isAfter(sessionProperties.idleDeadline(now))
                || !current.getExpiresAt().isAfter(now)) {
            auditService.logAuthSessionEvent(session.getUserId(), AuditAction.REFRESH_SESSION,
                    session.getId(), AuditOutcome.FAILURE, "invalid_refresh");
            throw invalidRefresh();
        }

        OffsetDateTime nextExpiresAt = expiryFromPolicy(session, issuedAt);
        OffsetDateTime accessExpiresAt = accessExpiry(issuedAt, min(nextExpiresAt, session.getAbsoluteExpiresAt()));

        String nextRawToken = newRefreshToken();
        AuthRefreshToken next = new AuthRefreshToken();
        next.setId(UUID.randomUUID());
        next.setSessionId(session.getId());
        next.setTokenHash(hashRefreshToken(nextRawToken));
        next.setHashVersion(HASH_VERSION);
        next.setGeneration(current.getGeneration() + 1);
        next.setCreatedAt(issuedAt);
        next.setExpiresAt(nextExpiresAt);
        next.setState(AuthRefreshToken.ACTIVE);

        jwtService.validateSigningConfiguration();
        // Resolve response data before consuming the cookie. Concurrent role changes revoke
        // this session under the same user lock that rotation rechecks below.
        List<String> roles = userRoleMapper.selectRolesByUserId(user.getId()).stream()
                .map(Role::getCode)
                .toList();
        AuthSessionPersistence.RotationResult result = sessionPersistence.rotateRefreshToken(
                session.getUserId(), session.getId(), tokenHash, issuedAt, next);
        if (result == AuthSessionPersistence.RotationResult.REUSED) {
            boolean revoked = sessionPersistence.revokeAfterReuse(session.getUserId(), session.getId(), tokenHash);
            if (revoked) {
                auditService.logAuthSessionEvent(session.getUserId(), AuditAction.REFRESH_SESSION,
                        session.getId(), AuditOutcome.FAILURE, "token_reuse");
            }
            throw invalidRefresh();
        }
        if (result != AuthSessionPersistence.RotationResult.ROTATED) {
            auditService.logAuthSessionEvent(session.getUserId(), AuditAction.REFRESH_SESSION,
                    session.getId(), AuditOutcome.FAILURE, "invalid_refresh");
            throw invalidRefresh();
        }

        String accessToken = jwtService.issueAccessToken(user, roles, session.getId(), issuedAt.toInstant(), accessExpiresAt.toInstant());
        return new LoginResult(new LoginResponse("Bearer", accessToken,
                Duration.between(issuedAt, accessExpiresAt).toSeconds()), nextRawToken,
                nextExpiresAt.toInstant(), issuedAt.toInstant(), sampledAtNanos);
    }

    /** Returns true only when the supplied credential's session was confirmed revoked. */
    public boolean logout(String rawRefreshToken, String authorizationHeader) {
        if ((rawRefreshToken == null || rawRefreshToken.isBlank())
                && (authorizationHeader == null || authorizationHeader.isBlank())) return false;
        OffsetDateTime now = OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
        OffsetDateTime databaseNow = sessions.databaseTime();
        if (databaseNow == null) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_TEMPORARY_FAILURE", "认证时间暂不可用");
        }
        if (databaseNow.isAfter(now)) now = databaseNow;
        AuthSession cookieSession = validLogoutCookieSession(rawRefreshToken, now);
        AuthSession bearerSession = validLogoutBearerSession(authorizationHeader, now);
        if (cookieSession != null && bearerSession != null
                && !cookieSession.getId().equals(bearerSession.getId())) {
            throw new AuthException(HttpStatus.CONFLICT, "AUTH_SESSION_MISMATCH",
                    "访问令牌与刷新凭证属于不同登录会话");
        }
        AuthSession target = cookieSession != null ? cookieSession : bearerSession;
        if (target == null) {
            if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
                AuthRefreshToken history = refreshTokens.findByHash(hashRefreshToken(rawRefreshToken));
                AuthSession knownSession = history == null ? null : sessions.selectById(history.getSessionId());
                if (knownSession != null) {
                    AuthSessionPersistence.RevokeResult result = sessionPersistence.revokeKnownCookieSession(
                            knownSession.getUserId(), knownSession.getId(), history.getTokenHash(), LOGOUT_REASON);
                    requireConfirmedLogout(result);
                    if (result == AuthSessionPersistence.RevokeResult.REVOKED) {
                        auditService.logAuthSessionEvent(knownSession.getUserId(), AuditAction.LOGOUT_SESSION,
                                knownSession.getId(), AuditOutcome.SUCCESS, "logout");
                    }
                    return true;
                }
                throw unconfirmedLogout();
            }
            if (authorizationHeader != null && !authorizationHeader.isBlank()) throw unconfirmedLogout();
            return false; // Anonymous no-op is not evidence that a previously claimed chain was revoked.
        }
        AuthSessionPersistence.RevokeResult result = sessionPersistence.revokeSession(
                target.getUserId(), target.getId(), LOGOUT_REASON);
        requireConfirmedLogout(result);
        if (result == AuthSessionPersistence.RevokeResult.REVOKED) {
            auditService.logAuthSessionEvent(target.getUserId(), AuditAction.LOGOUT_SESSION, target.getId(),
                    AuditOutcome.SUCCESS, "logout");
        }
        return true;
    }

    private static void requireConfirmedLogout(AuthSessionPersistence.RevokeResult result) {
        if (result != AuthSessionPersistence.RevokeResult.REVOKED
                && result != AuthSessionPersistence.RevokeResult.ALREADY_REVOKED) throw unconfirmedLogout();
    }

    private static AuthException unconfirmedLogout() {
        return new AuthException(HttpStatus.CONFLICT, "AUTH_LOGOUT_UNCONFIRMED", "无法确认登录会话已撤销，请保留退出状态并重试");
    }

    public static String hashRefreshToken(String rawToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private Duration requiredAbsoluteLifetime() {
        Duration lifetime;
        try {
            lifetime = sessionProperties.absoluteLifetimeDuration();
        } catch (IllegalArgumentException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "登录会话最长期限配置无效", ex);
        }
        if (lifetime == null || lifetime.isZero() || lifetime.isNegative()) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "登录会话最长期限配置不可用");
        }
        return lifetime;
    }

    private OffsetDateTime databaseTime() {
        OffsetDateTime now = sessions.databaseTime();
        if (now == null) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_TEMPORARY_FAILURE", "认证时间暂不可用");
        }
        return now.withOffsetSameInstant(ZoneOffset.UTC);
    }

    private OffsetDateTime expiryFromPolicy(AuthSession session, OffsetDateTime issuedAt) {
        RefreshTokenExpiryPolicy policy = refreshExpiryPolicy.getIfAvailable();
        if (policy == null) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "刷新令牌期限策略不可用");
        }
        try {
            OffsetDateTime expiry = policy.expiryFrom(session, issuedAt);
            if (expiry == null || !expiry.isAfter(issuedAt)
                    || expiry.isAfter(session.getAbsoluteExpiresAt())) {
                throw new IllegalArgumentException("刷新令牌期限策略返回的截止时间无效");
            }
            return expiry;
        } catch (IllegalArgumentException | DateTimeException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "刷新令牌期限配置无效", ex);
        }
    }

    private OffsetDateTime accessExpiry(OffsetDateTime issuedAt, OffsetDateTime absoluteDeadline) {
        try {
            return min(issuedAt.plus(Duration.ofMinutes(jwtService.expirationMinutes())), absoluteDeadline);
        } catch (ArithmeticException | DateTimeException ex) {
            throw new AuthException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_POLICY_UNCONFIGURED",
                    "访问令牌期限配置无效", ex);
        }
    }

    private AuthSession validLogoutCookieSession(String rawRefreshToken, OffsetDateTime now) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return null;
        }
        AuthRefreshToken token = refreshTokens.findByHash(hashRefreshToken(rawRefreshToken));
        if (token == null || !AuthRefreshToken.ACTIVE.equals(token.getState())
                || !token.getExpiresAt().isAfter(now)) {
            return null;
        }
        AuthSession session = sessions.selectById(token.getSessionId());
        return isUsableLogoutSession(session, now) ? session : null;
    }

    private AuthSession validLogoutBearerSession(String authorizationHeader, OffsetDateTime now) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        try {
            JwtService.ParsedToken token = jwtService.parseToken(authorizationHeader.substring(7).trim());
            if (token.sessionId() == null || token.expiresAt() == null || !token.expiresAt().isAfter(now.toInstant())) {
                return null;
            }
            AuthSession session = sessions.selectById(token.sessionId());
            return session != null && token.userId().equals(session.getUserId())
                    && isUsableLogoutSession(session, now) ? session : null;
        } catch (JwtException ignored) {
            // An expired/invalid access token must not block revocation via the refresh cookie.
            return null;
        }
    }

    /** Uses the same expiry boundaries when choosing the logout credential. */
    private boolean isUsableLogoutSession(AuthSession session, OffsetDateTime now) {
        if (session == null || session.getRevokedAt() != null || !session.getAbsoluteExpiresAt().isAfter(now)) {
            return false;
        }
        if (!session.getLastActivityAt().isAfter(sessionProperties.idleDeadline(now))) {
            return false;
        }
        AppUser owner = appUserMapper.selectById(session.getUserId());
        return owner != null && STATUS_ENABLED.equals(owner.getStatus());
    }

    private String newRefreshToken() {
        byte[] random = new byte[32];
        secureRandom.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    private static OffsetDateTime min(OffsetDateTime first, OffsetDateTime second) {
        return first.isBefore(second) ? first : second;
    }

    private static AuthException invalidRefresh() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "REFRESH_INVALID", "刷新凭证无效或已失效");
    }

    /** Plain refresh value is internal-only and redacted from accidental object logging. */
    public static final class LoginResult {
        private final LoginResponse response;
        private final String refreshCookieValue;
        private final Instant refreshCookieExpiresAt;
        private final Instant databaseTimeSample;
        private final long sampledAtNanos;

        public LoginResult(LoginResponse response, String refreshCookieValue, Instant refreshCookieExpiresAt) {
            this(response, refreshCookieValue, refreshCookieExpiresAt, null, 0);
        }

        public LoginResult(LoginResponse response, String refreshCookieValue, Instant refreshCookieExpiresAt,
                           Instant databaseTimeSample, long sampledAtNanos) {
            this.response = response;
            this.refreshCookieValue = refreshCookieValue;
            this.refreshCookieExpiresAt = refreshCookieExpiresAt;
            this.databaseTimeSample = databaseTimeSample;
            this.sampledAtNanos = sampledAtNanos;
        }

        public LoginResponse response() { return response; }
        public String refreshCookieValue() { return refreshCookieValue; }
        public Instant refreshCookieExpiresAt() { return refreshCookieExpiresAt; }
        /** Query-start elapsed time conservatively includes the database round trip; no post-commit read. */
        public Instant refreshCookieNow() {
            return databaseTimeSample == null ? null
                    : databaseTimeSample.plusNanos(Math.max(0, System.nanoTime() - sampledAtNanos));
        }

        @Override
        public String toString() {
            return "LoginResult[response=" + response + ", refreshCookieValue=<redacted>, refreshCookieExpiresAt="
                    + refreshCookieExpiresAt + "]";
        }
    }
}
