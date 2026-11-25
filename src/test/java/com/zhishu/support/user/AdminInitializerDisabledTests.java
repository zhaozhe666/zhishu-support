package com.zhishu.support.user;

import com.zhishu.support.user.config.AdminInitProperties;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.RoleMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import com.zhishu.support.user.service.AdminInitializer;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AdminInitializerDisabledTests {

    @Test
    void disabledSwitchCreatesNothingEvenIfUsernameAndPasswordAreConfigured() {
        AppUserMapper appUserMapper = mock(AppUserMapper.class);
        RoleMapper roleMapper = mock(RoleMapper.class);
        UserRoleMapper userRoleMapper = mock(UserRoleMapper.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        AdminInitializer initializer = new AdminInitializer(
                appUserMapper, roleMapper, userRoleMapper, passwordEncoder,
                new AdminInitProperties(false, "admin", "some-password"));

        initializer.run(null);

        verifyNoInteractions(appUserMapper, roleMapper, userRoleMapper, passwordEncoder);
    }
}
