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
public interface AuthRefreshTokenMapper extends BaseMapper<AuthRefreshToken> {

    @Select("""
            SELECT id, session_id, token_hash, hash_version, generation, created_at, expires_at,
                   state, used_at, revoked_at, replaced_by_id
            FROM auth_refresh_token
            WHERE token_hash = #{tokenHash}
            """)
    AuthRefreshToken findByHash(@Param("tokenHash") String tokenHash);

    /** Must be called after locking the owning user and session in a rotation transaction. */
    @Select("""
            SELECT id, session_id, token_hash, hash_version, generation, created_at, expires_at,
                   state, used_at, revoked_at, replaced_by_id
            FROM auth_refresh_token
            WHERE token_hash = #{tokenHash} AND session_id = #{sessionId}
            FOR UPDATE
            """)
    AuthRefreshToken lockByHashAndSession(@Param("tokenHash") String tokenHash,
                                          @Param("sessionId") UUID sessionId);

    /**
     * Marks one active, unexpired generation as used. The caller inserts its successor in the same
     * transaction; the deferred self-reference and replacement trigger verify the generation link at commit.
     */
    @Update("""
            UPDATE auth_refresh_token
            SET state = 'USED', used_at = #{usedAt}, replaced_by_id = #{replacementId}
            WHERE id = #{id} AND session_id = #{sessionId} AND state = 'ACTIVE'
              AND expires_at > statement_timestamp()
            """)
    int markUsed(@Param("id") UUID id, @Param("sessionId") UUID sessionId,
                 @Param("usedAt") OffsetDateTime usedAt, @Param("replacementId") UUID replacementId);

    @Update("""
            UPDATE auth_refresh_token
            SET state = 'REVOKED', revoked_at = #{revokedAt}
            WHERE session_id = #{sessionId} AND state = 'ACTIVE'
            """)
    int revokeActiveBySession(@Param("sessionId") UUID sessionId,
                              @Param("revokedAt") OffsetDateTime revokedAt);

    @Select("""
            SELECT id, session_id, token_hash, hash_version, generation, created_at, expires_at,
                   state, used_at, revoked_at, replaced_by_id
            FROM auth_refresh_token
            WHERE session_id = #{sessionId}
            ORDER BY generation DESC
            LIMIT #{limit}
            """)
    List<AuthRefreshToken> findRecentHistory(@Param("sessionId") UUID sessionId, @Param("limit") int limit);
}
