package com.zhishu.support.user.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.user.entity.Role;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface RoleMapper extends BaseMapper<Role> {

    default Role findByCode(String code) {
        return selectOne(new LambdaQueryWrapper<Role>().eq(Role::getCode, code));
    }
}
