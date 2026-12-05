package com.zhishu.support.auth.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
public interface AuthSessionMapper extends BaseMapper<AuthSession> {

    /** Read after acquiring account/session locks; transaction_timestamp() could predate a lock wait. */
    @Select("SELECT statement_timestamp()")
    OffsetDateTime databaseTime();

    /** Must be called in the transaction that will mutate this session. */
    @Select("""
            SELECT id, user_id, created_at, last_activity_at, absolute_expires_at, revoked_at, revoke_reason,
                   rotation_counter
            FROM auth_session
            WHERE id = #{id}
            FOR NO KEY UPDATE
            """)
    AuthSession lockById(@Param("id") UUID id);

    /** Locks all unrevoked sessions in a stable order, after the owning user row is locked. */
    @Select("""
            SELECT id, user_id, created_at, last_activity_at, absolute_expires_at, revoked_at, revoke_reason,
                   rotation_counter
            FROM auth_session
            WHERE user_id = #{userId} AND revoked_at IS NULL
            ORDER BY id
            FOR NO KEY UPDATE
            """)
    List<AuthSession> lockActiveByUser(@Param("userId") long userId);

    /** Locks the session after its user row, matching the authentication mutation lock order. */
    @Select("""
            SELECT id, user_id, created_at, last_activity_at, absolute_expires_at, revoked_at, revoke_reason,
                   rotation_counter
            FROM auth_session
            WHERE id = #{id} AND user_id = #{userId}
              AND revoked_at IS NULL
              AND absolute_expires_at > statement_timestamp()
              AND last_activity_at > #{idleDeadline}
            FOR NO KEY UPDATE
            """)
    AuthSession lockUsableByIdAndUser(@Param("id") UUID id, @Param("userId") long userId,
                                      @Param("idleDeadline") OffsetDateTime idleDeadline);

    /** Locks a session for refresh; the persistence service rechecks idle and absolute expiry under this lock. */
    @Select("""
            SELECT id, user_id, created_at, last_activity_at, absolute_expires_at, revoked_at, revoke_reason,
                   rotation_counter
            FROM auth_session
            WHERE id = #{id} AND user_id = #{userId}
              AND revoked_at IS NULL
              AND absolute_expires_at > statement_timestamp()
            FOR NO KEY UPDATE
            """)
    AuthSession lockCurrentForRefresh(@Param("id") UUID id, @Param("userId") long userId);

    @Select("""
            SELECT id, user_id, created_at, last_activity_at, absolute_expires_at, revoked_at, revoke_reason,
                   rotation_counter
            FROM auth_session
            WHERE id = #{id} AND user_id = #{userId}
              AND revoked_at IS NULL
              AND absolute_expires_at > statement_timestamp()
              AND last_activity_at > #{idleDeadline}
            """)
    AuthSession findUsableByIdAndUser(@Param("id") UUID id, @Param("userId") long userId,
                                      @Param("idleDeadline") OffsetDateTime idleDeadline);

    /** Extends activity only while the existing session is still within both expiry boundaries. */
    @Update("""
            UPDATE auth_session
            SET last_activity_at = GREATEST(last_activity_at, #{activityAt})
            WHERE id = #{id} AND user_id = #{userId}
              AND revoked_at IS NULL
              AND absolute_expires_at > statement_timestamp()
              AND last_activity_at > #{idleDeadline}
              AND #{activityAt} < absolute_expires_at
            """)
    int touchIfUsable(@Param("id") UUID id, @Param("userId") long userId,
                      @Param("idleDeadline") OffsetDateTime idleDeadline,
                      @Param("activityAt") OffsetDateTime activityAt);

    @Update("""
            UPDATE auth_session
            SET revoked_at = #{revokedAt}, revoke_reason = #{reason}
            WHERE id = #{id} AND revoked_at IS NULL
            """)
    int revokeIfActive(@Param("id") UUID id, @Param("revokedAt") OffsetDateTime revokedAt,
                       @Param("reason") String reason);
}
