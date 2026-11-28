package com.zhishu.support.ticket.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.ticket.entity.Ticket;
import com.zhishu.support.ticket.enums.TicketStatus;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

@Mapper
public interface TicketMapper extends BaseMapper<Ticket> {

    // 计数与分页共用同一可见范围；客户和客服权限取并集，不会重复返回同一行。
    String READ_SCOPE = """
            <if test="!admin">
                WHERE
                <choose>
                    <when test="customer and agent">(customer_id = #{userId} OR assignee_id = #{userId})</when>
                    <when test="customer">customer_id = #{userId}</when>
                    <when test="agent">assignee_id = #{userId}</when>
                    <otherwise>FALSE</otherwise>
                </choose>
            </if>
            """;

    @Select("<script>SELECT COUNT(*) FROM ticket " + READ_SCOPE + "</script>")
    long countVisible(@Param("userId") long userId, @Param("admin") boolean admin,
                      @Param("customer") boolean customer, @Param("agent") boolean agent);

    @Select("""
            <script>
            SELECT id, ticket_no, product, category, category_custom_name, title, priority, status,
                   customer_id, assignee_id, created_at, updated_at
            FROM ticket
            """ + READ_SCOPE + """
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Ticket> selectVisiblePage(@Param("userId") long userId, @Param("admin") boolean admin,
                                   @Param("customer") boolean customer, @Param("agent") boolean agent,
                                   @Param("limit") int limit, @Param("offset") long offset);

    @Update("""
            <script>
            UPDATE ticket
            SET status = #{status}, assignee_id = #{assigneeId,jdbcType=BIGINT},
                version = version + 1, updated_at = statement_timestamp(),
                auto_close_at = CASE WHEN #{status} = 'WAITING_CUSTOMER'
                                     THEN statement_timestamp() + INTERVAL '72 hours' ELSE NULL END
            WHERE id = #{id} AND version = #{expectedVersion} AND status = #{expectedStatus}
            <if test="expectedDeadline != null">
                AND auto_close_at = #{expectedDeadline}
                AND auto_close_at &lt;= statement_timestamp()
            </if>
            </script>
            """)
    int updateWorkflow(@Param("id") long id, @Param("expectedVersion") int expectedVersion,
                       @Param("expectedStatus") TicketStatus expectedStatus, @Param("status") TicketStatus status,
                       @Param("assigneeId") Long assigneeId, @Param("expectedDeadline") OffsetDateTime expectedDeadline);

    @Select("SELECT statement_timestamp()")
    OffsetDateTime databaseTime();

    @Select("""
            <script>
            SELECT id, version, auto_close_at
            FROM ticket
            WHERE status = 'WAITING_CUSTOMER' AND auto_close_at &lt;= #{cutoff}
            <if test="after != null">
                AND (auto_close_at, id) &gt; (#{after.autoCloseAt}, #{after.id})
            </if>
            ORDER BY auto_close_at, id
            LIMIT #{batchSize}
            </script>
            """)
    List<AutoCloseCandidate> findDueForAutoClose(@Param("cutoff") OffsetDateTime cutoff,
                                                @Param("after") AutoCloseCandidate after,
                                                @Param("batchSize") int batchSize);

    record AutoCloseCandidate(long id, int version, OffsetDateTime autoCloseAt) {
        public AutoCloseCandidate {
            Objects.requireNonNull(autoCloseAt, "autoCloseAt");
        }
    }
}
