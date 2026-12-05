package dev.orderplatform.catalog;

import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCache;

class CacheErrorHandlerTest {

    @Test
    void cacheFailuresAreSwallowedForEveryOperation() {
        var handler = new CacheConfig().errorHandler();
        var cache = new ConcurrentMapCache("products");
        var failure = new IllegalStateException("Redis unavailable");
        long id = 42;

        assertThatCode(() -> handler.handleCacheGetError(failure, cache, id)).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCachePutError(failure, cache, id, new Object()))
                .doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCacheEvictError(failure, cache, id)).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleCacheClearError(failure, cache)).doesNotThrowAnyException();
    }
}
