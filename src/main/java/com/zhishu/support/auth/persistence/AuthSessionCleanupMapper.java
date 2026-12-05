package com.zhishu.support.auth.persistence;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
public interface AuthSessionCleanupMapper {
    /** The database clock, not a possibly skewed application clock, determines retention. */
    @Select("SELECT statement_timestamp() - INTERVAL '24 hours'")
    OffsetDateTime retentionCutoff();

    @Select("""
            SELECT id, user_id
            FROM auth_session
            WHERE absolute_expires_at <= #{cutoff}
            ORDER BY user_id, id
            LIMIT #{batchSize}
            """)
    List<Candidate> candidates(@Param("cutoff") OffsetDateTime cutoff, @Param("batchSize") int batchSize);

    /** Must precede every session lock, matching login/refresh/account mutation ordering. */
    @Select("SELECT id FROM app_user WHERE id = #{userId} FOR NO KEY UPDATE SKIP LOCKED")
    Long lockOwner(@Param("userId") long userId);

    @Select("""
            SELECT id FROM auth_session
            WHERE id = #{id} AND user_id = #{userId}
              AND absolute_expires_at <= #{cutoff}
              AND absolute_expires_at <= statement_timestamp() - INTERVAL '24 hours'
            FOR UPDATE SKIP LOCKED
            """)
    UUID lockRetainedOutSession(@Param("id") UUID id, @Param("userId") long userId,
                                @Param("cutoff") OffsetDateTime cutoff);

    /** Delete the parent only: its FK cascade removes all generations in this transaction. */
    @Delete("""
            DELETE FROM auth_session
            WHERE id = #{id} AND user_id = #{userId}
              AND absolute_expires_at <= #{cutoff}
              AND absolute_expires_at <= statement_timestamp() - INTERVAL '24 hours'
            """)
    int deleteWholeChain(@Param("id") UUID id, @Param("userId") long userId,
                         @Param("cutoff") OffsetDateTime cutoff);

    record Candidate(UUID id, long userId) { }
}
