package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.knowledge.embedding.cache.QueryVectorCache;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCacheProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class QueryCacheConfigurationTests {
    @TempDir Path secrets;

    @Test
    void fileSecretsOverrideEmptyYamlDefaultsAndStartupDoesNotNeedRedis() throws Exception {
        Files.writeString(secrets.resolve("app.knowledge.query-cache.redis-password"), "synthetic-password-file");
        Files.writeString(secrets.resolve("app.knowledge.query-cache.hmac-secret"), "synthetic-independent-hmac-file-secret-32");
        context().withPropertyValues("spring.config.import=configtree:" + secrets.toAbsolutePath().toString().replace('\\', '/') + "/",
                "app.knowledge.query-cache.enabled=true", "app.knowledge.query-cache.environment=isolated-test",
                "app.knowledge.query-cache.provider=stub", "app.knowledge.query-cache.redis-port=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var config = context.getBean(QueryVectorCacheProperties.class);
                    assertThat(config.redisPassword()).isEqualTo("synthetic-password-file");
                    assertThat(config.hmacSecret()).isEqualTo("synthetic-independent-hmac-file-secret-32");
                    assertThat(context.getBean(QueryVectorCache.class).enabled()).isTrue();
                });
    }

    @Test
    void normalConfigurationStartsDisabledWithoutSecretsOrRedis() {
        context().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(QueryVectorCache.class).enabled()).isFalse();
            assertThat(context.getBean(QueryVectorCacheProperties.class).hmacSecret()).isEmpty();
        });
    }

    private ApplicationContextRunner context() {
        return new ApplicationContextRunner().withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                    sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of()));
                    new ConfigDataApplicationContextInitializer().initialize(context);
                })
                .withUserConfiguration(Config.class).withPropertyValues("spring.profiles.active=query-cache-config-test");
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties({KnowledgeEmbeddingProperties.class, QueryVectorCacheProperties.class})
    static class Config {
        @Bean QueryVectorCache cache(QueryVectorCacheProperties cache, KnowledgeEmbeddingProperties model) {
            return new QueryVectorCache(cache, model);
        }
    }
}
