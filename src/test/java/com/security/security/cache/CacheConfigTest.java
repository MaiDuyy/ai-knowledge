package com.security.security.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("CacheConfig Redis TTL Configuration Tests")
class CacheConfigTest {

    @Test
    @DisplayName("Configures short 30s TTL for userDepartments and 5m TTL for workspaceDepartment/defaults")
    void configuresBoundedRedisTtlsInsteadOfInfiniteTtl() {
        CacheConfig.RedisCacheTtlConfiguration config = new CacheConfig.RedisCacheTtlConfiguration();
        RedisCacheManagerBuilderCustomizer customizer = config.redisCacheManagerBuilderCustomizer();

        RedisCacheManager.RedisCacheManagerBuilder builder =
                RedisCacheManager.builder(mock(RedisConnectionFactory.class));
        customizer.customize(builder);

        RedisCacheConfiguration userDeptConfig = builder.getCacheConfigurationFor("userDepartments").orElseThrow();
        RedisCacheConfiguration wsDeptConfig = builder.getCacheConfigurationFor("workspaceDepartment").orElseThrow();
        RedisCacheConfiguration defaults = builder.cacheDefaults();

        assertThat(userDeptConfig.getTtlFunction().getTimeToLive("k", "v")).isEqualTo(Duration.ofSeconds(30));
        assertThat(wsDeptConfig.getTtlFunction().getTimeToLive("k", "v")).isEqualTo(Duration.ofMinutes(5));
        assertThat(defaults.getTtlFunction().getTimeToLive("k", "v")).isEqualTo(Duration.ofMinutes(5));
    }
}
