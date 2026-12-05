package com.zhishu.support.auth.persistence;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.zhishu.support.auth.config.AuthCookieProperties;
import com.zhishu.support.auth.config.AuthRefreshTokenProperties;
import com.zhishu.support.auth.config.AuthRefreshRateLimitProperties;
import com.zhishu.support.auth.config.AuthSessionProperties;
import com.zhishu.support.auth.config.JwtProperties;
import org.apache.ibatis.type.JdbcType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.time.Clock;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({JwtProperties.class, AuthSessionProperties.class, AuthRefreshTokenProperties.class,
        AuthRefreshRateLimitProperties.class, AuthCookieProperties.class})
public class AuthPersistenceConfiguration {

    @Bean
    Clock authClock() {
        return Clock.systemUTC();
    }

    @Bean
    ConfigurationCustomizer postgresUuidTypeHandlerCustomizer() {
        return configuration -> configuration.getTypeHandlerRegistry()
                .register(UUID.class, JdbcType.OTHER, new PostgreSqlUuidTypeHandler());
    }
}
