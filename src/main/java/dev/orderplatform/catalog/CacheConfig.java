package dev.orderplatform.catalog;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.cache.RedisCacheWriter.RedisCacheWriterConfigurer;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

@Configuration(proxyBeanMethods = false)
// Keep cache advice outside the service transaction so post-commit Redis failures reach the error handler.
@EnableCaching(order = Ordered.LOWEST_PRECEDENCE - 1)
class CacheConfig implements CachingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CacheConfig.class);

    @Bean
    RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory, CacheProperties properties) {
        // Default typing adds a deserialization security risk and is unnecessary for a cache with one value type.
        var serializer = new JacksonJsonRedisSerializer<>(ProductResponse.class);
        var products = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(properties.productTtl())
                .disableCachingNullValues()
                .serializeValuesWith(SerializationPair.fromSerializer(serializer));

        // Wait for Redis writes so the error handler sees failures and eviction completes before the PUT returns.
        var writer = RedisCacheWriter.create(connectionFactory, RedisCacheWriterConfigurer::immediateWrites);
        return RedisCacheManager.builder(writer)
                .withCacheConfiguration("products", products)
                .disableCreateOnMissingCache()
                .transactionAware()
                .build();
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                logFailure("get", cache, key, exception);
            }

            @Override
            public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
                logFailure("put", cache, key, exception);
            }

            @Override
            public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                logFailure("evict", cache, key, exception);
            }

            @Override
            public void handleCacheClearError(RuntimeException exception, Cache cache) {
                logFailure("clear", cache, "<all>", exception);
            }
        };
    }

    private static void logFailure(String operation, Cache cache, Object key, RuntimeException exception) {
        log.warn("Redis cache {} failed for cache '{}' and key '{}': {}",
                operation, cache.getName(), key, exception.getMessage());
    }

    @ConfigurationProperties("app.cache")
    record CacheProperties(@DefaultValue("10m") Duration productTtl) {
    }
}
