package com.zhishu.support.user.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.user.entity.Role;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RoleMapper extends BaseMapper<Role> {

    /** 两条用户写入路径共用的事务锁；不修改角色键，保留外键 KEY SHARE 的兼容性。 */
    @Select("SELECT id FROM role WHERE code = 'ADMIN' FOR NO KEY UPDATE")
    Long lockAdminRole();

    default Role findByCode(String code) {
        return selectOne(new LambdaQueryWrapper<Role>().eq(Role::getCode, code));
    }
}
