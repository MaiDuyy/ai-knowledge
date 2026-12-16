package com.security.security.cache;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Configuration
public class CacheConfig {

    private static final Duration DEFAULT_REDIS_TTL = Duration.ofMinutes(5);
    private static final Duration USER_DEPARTMENTS_TTL = Duration.ofSeconds(30);
    private static final Duration WORKSPACE_DEPARTMENT_TTL = Duration.ofMinutes(5);

    @Bean //(name = {"userloginCache"})
    public CacheStore<String , Integer> userCache() {
        return new CacheStore<>(900, TimeUnit.SECONDS);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({RedisCacheManager.class, RedisCacheManagerBuilderCustomizer.class})
    @ConditionalOnBean(RedisConnectionFactory.class)
    static class RedisCacheTtlConfiguration {

        @Bean
        public RedisCacheManagerBuilderCustomizer redisCacheManagerBuilderCustomizer() {
            return builder -> {
                RedisCacheConfiguration defaultConfig = builder.cacheDefaults().entryTtl(DEFAULT_REDIS_TTL);
                builder.cacheDefaults(defaultConfig)
                        .withCacheConfiguration("userDepartments", defaultConfig.entryTtl(USER_DEPARTMENTS_TTL))
                        .withCacheConfiguration("workspaceDepartment", defaultConfig.entryTtl(WORKSPACE_DEPARTMENT_TTL));
            };
        }
    }

//    @Bean(name = {"registerationCache"})
//    public CacheStore<String , Integer> anotherCache() {
//        return new CacheStore<>(900, TimeUnit.SECONDS);
//    }
}
