package com.zhishu.support.user.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.user.entity.AppUser;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AppUserMapper extends BaseMapper<AppUser> {

    default AppUser findByUsername(String username) {
        return selectOne(new LambdaQueryWrapper<AppUser>().eq(AppUser::getUsername, username));
    }
}
