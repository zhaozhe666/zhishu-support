package com.zhishu.support.user.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.user.entity.AppUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AppUserMapper extends BaseMapper<AppUser> {

    default AppUser findByUsername(String username) {
        return selectOne(new LambdaQueryWrapper<AppUser>().eq(AppUser::getUsername, username));
    }

    /**
     * 按主键查询并锁住 app_user 中对应的用户行（SELECT ... FOR UPDATE）。
     * 用于让同一用户的角色整体替换串行执行：锁的是用户行而不是 user_role 关联行，
     * 因为用户原本可能一条角色关联都没有。
     * 必须在事务中调用，行锁由数据库在事务提交或回滚时自动释放。
     */
    @Select("""
            SELECT id, username, password_hash, status, created_at
            FROM app_user
            WHERE id = #{id}
            FOR UPDATE
            """)
    AppUser selectByIdForUpdate(@Param("id") Long id);

    /** 在事务内固定用户资格，允许其他事务读取用户和插入以该用户为外键的记录。 */
    @Select("""
            SELECT id, username, password_hash, status, created_at
            FROM app_user
            WHERE id = #{id}
            FOR SHARE
            """)
    AppUser selectByIdForShare(@Param("id") Long id);
}
