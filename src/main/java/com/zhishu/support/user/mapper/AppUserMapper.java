package com.zhishu.support.user.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.user.dto.AssignableAgent;
import com.zhishu.support.user.entity.AppUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AppUserMapper extends BaseMapper<AppUser> {

    @Select("""
            SELECT u.id, u.username, COUNT(t.id) AS open_ticket_count
            FROM app_user u
            JOIN user_role ur ON ur.user_id = u.id
            JOIN role r ON r.id = ur.role_id AND r.code = 'AGENT'
            LEFT JOIN ticket t ON t.assignee_id = u.id AND t.status <> 'CLOSED'
            WHERE u.status = 'ENABLED'
            GROUP BY u.id, u.username
            ORDER BY open_ticket_count, u.id
            """)
    List<AssignableAgent> selectAssignableAgents();

    default AppUser findByUsername(String username) {
        return selectOne(new LambdaQueryWrapper<AppUser>().eq(AppUser::getUsername, username));
    }

    /**
     * 角色替换和启停共用用户行锁：即使没有角色关联，也能串行读写同一账号。
     * 不修改用户键，使用 FOR NO KEY UPDATE，允许审计外键对操作者获取 KEY SHARE。
     * 必须在事务中调用，行锁由数据库在事务提交或回滚时自动释放。
     */
    @Select("""
            SELECT id, username, password_hash, status, created_at
            FROM app_user
            WHERE id = #{id}
            FOR NO KEY UPDATE
            """)
    AppUser selectByIdForMutation(@Param("id") Long id);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM user_role ur
                JOIN app_user u ON u.id = ur.user_id
                WHERE ur.role_id = #{adminRoleId} AND u.status = 'ENABLED' AND u.id <> #{targetId}
            )
            """)
    boolean existsOtherEnabledAdmin(@Param("adminRoleId") long adminRoleId, @Param("targetId") long targetId);

    /** 在事务内固定用户资格，允许其他事务读取用户和插入以该用户为外键的记录。 */
    @Select("""
            SELECT id, username, password_hash, status, created_at
            FROM app_user
            WHERE id = #{id}
            FOR SHARE
            """)
    AppUser selectByIdForShare(@Param("id") Long id);
}
