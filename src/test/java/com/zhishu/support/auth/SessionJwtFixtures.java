package com.zhishu.support.auth;

import com.zhishu.support.auth.service.JwtService;
import com.zhishu.support.user.entity.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Session-bound access tokens for integration fixtures that do not exercise password login. */
public final class SessionJwtFixtures {

    private SessionJwtFixtures() {
    }

    public static String issue(JdbcTemplate jdbc, JwtService jwt, AppUser user, List<String> roles) {
        return issue(jdbc, jwt, user, roles, Instant.now().plus(Duration.ofHours(8)));
    }

    public static String issue(JdbcTemplate jdbc, JwtService jwt, AppUser user, List<String> roles,
                               Instant expiresAt) {
        UUID sessionId = createSession(jdbc, user);
        return jwt.issueAccessToken(user, roles, sessionId, expiresAt);
    }

    public static UUID createSession(JdbcTemplate jdbc, AppUser user) {
        UUID sessionId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO auth_session(id, user_id, created_at, last_activity_at, absolute_expires_at,
                                         rotation_counter)
                VALUES (?, ?, statement_timestamp(), statement_timestamp(),
                        statement_timestamp() + INTERVAL '30 days', 0)
                """, sessionId, user.getId());
        return sessionId;
    }
}
