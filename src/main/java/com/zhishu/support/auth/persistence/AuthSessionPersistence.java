package com.zhishu.support.auth.persistence;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.entity.Role;
import com.zhishu.support.auth.config.AuthSessionProperties;
import org.springframework.stereotype.Repository;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Transactional persistence operations for creating sessions and atomically rotating their stored tokens. */
@Repository
public class AuthSessionPersistence {

    private final AppUserMapper users;
    private final UserRoleMapper userRoles;
    private final AuthSessionMapper sessions;
    private final AuthRefreshTokenMapper refreshTokens;
    private final AuthSessionProperties properties;
    private final Clock clock;
    private final AuditService audit;

    public AuthSessionPersistence(AppUserMapper users, UserRoleMapper userRoles, AuthSessionMapper sessions,
                                  AuthRefreshTokenMapper refreshTokens, AuthSessionProperties properties, Clock clock,
                                  AuditService audit) {
        this.users = users;
        this.userRoles = userRoles;
        this.sessions = sessions;
        this.refreshTokens = refreshTokens;
        this.properties = properties;
        this.clock = clock;
        this.audit = audit;
    }

    /** Locks the user before creating the session and its first token. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void createSession(AuthSession session, AuthRefreshToken firstToken) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(firstToken, "firstToken");
        if (session.getId() == null || session.getUserId() == null
                || !session.getId().equals(firstToken.getSessionId())) {
            throw new IllegalArgumentException("session and initial refresh token must have matching identifiers");
        }
        if (users.selectByIdForMutation(session.getUserId()) == null) {
            throw new IllegalArgumentException("session owner does not exist");
        }
        sessions.insert(session);
        refreshTokens.insert(firstToken);
    }

    /** Locks and rechecks the login account, revokes a verifiable previous-cookie session, and inserts the new chain. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LoginOwner createLoginSession(AuthSession session, AuthRefreshToken firstToken, String previousTokenHash) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(firstToken, "firstToken");
        if (session.getId() == null || session.getUserId() == null
                || !session.getId().equals(firstToken.getSessionId())) {
            throw new IllegalArgumentException("session and initial refresh token must have matching identifiers");
        }

        AuthRefreshToken previous = previousTokenHash == null ? null : refreshTokens.findByHash(previousTokenHash);
        AuthSession previousSession = previous == null ? null : sessions.selectById(previous.getSessionId());
        TreeSet<Long> userIds = new TreeSet<>();
        userIds.add(session.getUserId());
        if (previousSession != null) {
            userIds.add(previousSession.getUserId());
        }
        Map<Long, AppUser> lockedUsers = userIds.stream()
                .map(id -> users.selectByIdForMutation(id))
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(AppUser::getId, user -> user));
        AppUser owner = lockedUsers.get(session.getUserId());
        if (owner == null || !"ENABLED".equals(owner.getStatus())) {
            return null;
        }

        if (previous != null && previousSession != null && !previousSession.getId().equals(session.getId())) {
            AuthSession lockedPrevious = sessions.lockById(previousSession.getId());
            if (lockedPrevious != null && Objects.equals(lockedPrevious.getUserId(), previousSession.getUserId())) {
                AuthRefreshToken lockedPreviousToken = refreshTokens.lockByHashAndSession(
                        previousTokenHash, previousSession.getId());
                if (lockedPreviousToken != null && lockedPrevious.getRevokedAt() == null) {
                    OffsetDateTime now = databaseTime();
                    sessions.revokeIfActive(lockedPrevious.getId(), now, "LOGIN_REPLACED");
                    refreshTokens.revokeActiveBySession(lockedPrevious.getId(), now);
                }
            }
        }

        List<String> roleCodes = userRoles.selectRolesByUserId(owner.getId()).stream()
                .map(Role::getCode)
                .toList();
        sessions.insert(session);
        refreshTokens.insert(firstToken);
        audit.logSuccessInTransaction(owner.getId(), AuditAction.LOGIN, AuditTargetType.USER, owner.getId(),
                Map.of("sessionId", session.getId().toString()));
        return new LoginOwner(owner.getId(), owner.getUsername(), roleCodes);
    }

    /** Performs token rotation in user, session, token lock order. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RotationResult rotateRefreshToken(long userId, UUID sessionId, String currentTokenHash,
                                     OffsetDateTime usedAt,
                                     AuthRefreshToken replacement) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(currentTokenHash, "currentTokenHash");
        Objects.requireNonNull(usedAt, "usedAt");
        Objects.requireNonNull(replacement, "replacement");
        if (!sessionId.equals(replacement.getSessionId()) || replacement.getId() == null) {
            throw new IllegalArgumentException("replacement token must belong to the locked session");
        }

        AppUser owner = users.selectByIdForMutation(userId);
        if (owner == null || !"ENABLED".equals(owner.getStatus())) {
            return RotationResult.INVALID;
        }
        AuthSession session = sessions.lockCurrentForRefresh(sessionId, userId);
        if (session == null) {
            return RotationResult.INVALID;
        }
        AuthRefreshToken current = refreshTokens.lockByHashAndSession(currentTokenHash, sessionId);
        if (current == null) {
            return RotationResult.INVALID;
        }
        if (AuthRefreshToken.USED.equals(current.getState())) {
            return RotationResult.REUSED;
        }
        if (!AuthRefreshToken.ACTIVE.equals(current.getState())) {
            return RotationResult.INVALID;
        }
        OffsetDateTime applicationNow = OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
        OffsetDateTime databaseNow = sessions.databaseTime();
        if (databaseNow == null) {
            throw new DataAccessResourceFailureException("Database time is unavailable");
        }
        OffsetDateTime now = applicationNow.isAfter(databaseNow) ? applicationNow : databaseNow;
        if (!session.getAbsoluteExpiresAt().isAfter(now)
                || !session.getLastActivityAt().isAfter(properties.idleDeadline(now))
                || !current.getExpiresAt().isAfter(now)) {
            return RotationResult.INVALID;
        }
        if (!Objects.equals(replacement.getGeneration(), session.getRotationCounter() + 1)) {
            throw new IllegalArgumentException("replacement generation must follow the session rotation counter");
        }

        OffsetDateTime consumedAt = usedAt.isAfter(databaseNow) ? usedAt : databaseNow;
        if (refreshTokens.markUsed(current.getId(), sessionId, consumedAt, replacement.getId()) != 1) {
            return RotationResult.INVALID;
        }
        refreshTokens.insert(replacement);
        audit.logSuccessInTransaction(userId, AuditAction.REFRESH_SESSION, AuditTargetType.USER, userId,
                Map.of("sessionId", sessionId.toString()));
        return RotationResult.ROTATED;
    }

    /** Commits strict reuse revocation separately from the later 401 response. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean revokeAfterReuse(long userId, UUID sessionId, String usedTokenHash) {
        AppUser owner = users.selectByIdForMutation(userId);
        if (owner == null) {
            return false;
        }
        AuthSession session = sessions.lockById(sessionId);
        if (session == null || !Objects.equals(session.getUserId(), userId)) {
            return false;
        }
        AuthRefreshToken token = refreshTokens.lockByHashAndSession(usedTokenHash, sessionId);
        if (token == null || !AuthRefreshToken.USED.equals(token.getState())) {
            return false;
        }
        if (session.getRevokedAt() == null) {
            OffsetDateTime now = databaseTime();
            sessions.revokeIfActive(sessionId, now, "REFRESH_TOKEN_REUSE");
            refreshTokens.revokeActiveBySession(sessionId, now);
        }
        return true;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RevokeResult revokeSession(long userId, UUID sessionId, String reason) {
        if (users.selectByIdForMutation(userId) == null) {
            return RevokeResult.NOT_FOUND;
        }
        AuthSession session = sessions.lockById(sessionId);
        if (session == null || !Objects.equals(session.getUserId(), userId)) {
            return RevokeResult.NOT_FOUND;
        }
        if (session.getRevokedAt() != null) {
            return RevokeResult.ALREADY_REVOKED;
        }
        OffsetDateTime now = databaseTime();
        sessions.revokeIfActive(sessionId, now, reason);
        refreshTokens.revokeActiveBySession(sessionId, now);
        return RevokeResult.REVOKED;
    }

    /**
     * A historical high-entropy cookie can only revoke its recorded chain, never authenticate or refresh.
     * Recheck the digest under the normal user -> session -> token lock order before confirming logout.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RevokeResult revokeKnownCookieSession(long userId, UUID sessionId, String tokenHash, String reason) {
        if (users.selectByIdForMutation(userId) == null) return RevokeResult.NOT_FOUND;
        AuthSession session = sessions.lockById(sessionId);
        if (session == null || !Objects.equals(session.getUserId(), userId)) return RevokeResult.NOT_FOUND;
        AuthRefreshToken token = refreshTokens.lockByHashAndSession(tokenHash, sessionId);
        if (token == null) return RevokeResult.NOT_FOUND;
        if (session.getRevokedAt() != null) return RevokeResult.ALREADY_REVOKED;
        OffsetDateTime now = databaseTime();
        sessions.revokeIfActive(sessionId, now, reason);
        refreshTokens.revokeActiveBySession(sessionId, now);
        return RevokeResult.REVOKED;
    }

    /** Joins an account mutation so its state and all session revocations commit or roll back together. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int revokeUserSessions(long userId, String reason) {
        if (users.selectByIdForMutation(userId) == null) {
            return 0;
        }
        List<AuthSession> activeSessions = sessions.lockActiveByUser(userId);
        OffsetDateTime now = databaseTime();
        int revoked = 0;
        for (AuthSession session : activeSessions) {
            revoked += sessions.revokeIfActive(session.getId(), now, reason);
            refreshTokens.revokeActiveBySession(session.getId(), now);
        }
        return revoked;
    }

    /** Read only after mutation locks: revocation must not predate database-issued credentials. */
    private OffsetDateTime databaseTime() {
        OffsetDateTime now = sessions.databaseTime();
        if (now == null) throw new DataAccessResourceFailureException("Database time is unavailable");
        return now;
    }

    public enum RotationResult { ROTATED, REUSED, INVALID }
    public enum RevokeResult { REVOKED, ALREADY_REVOKED, NOT_FOUND }

    public record LoginOwner(long userId, String username, List<String> roleCodes) {
        public LoginOwner {
            roleCodes = List.copyOf(roleCodes);
        }
    }
}
