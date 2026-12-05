package dev.orderplatform.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

class ProductCacheIT extends IntegrationTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private StringRedisTemplate redis;

    private String admin;

    @BeforeEach
    void login() {
        admin = api.adminToken();
    }

    @Test
    void productGetStoresJsonInRedisAndReturnsTheSameBodyOnTheSecondRead() {
        long id = api.createProduct(admin, 500, 5);
        String path = "/api/products/" + id;
        String key = "products::" + id;
        assertThat(redis.hasKey(key)).isFalse();

        Response first = api.get(path, null);

        assertThat(first.status()).isEqualTo(200);
        String cached = redis.opsForValue().get(key);
        assertThat(cached).isNotNull();
        var product = JSON.readTree(cached);
        assertThat(product.path("id").asLong()).isEqualTo(id);
        assertThat(product.path("name")).isEqualTo(first.body().path("name"));

        Response second = api.get(path, null);
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body()).isEqualTo(first.body());
    }

    @Test
    void adminUpdateEvictsTheCachedProduct() {
        long id = api.createProduct(admin, 500, 5);
        String path = "/api/products/" + id;
        String key = "products::" + id;
        assertThat(api.get(path, null).status()).isEqualTo(200);
        assertThat(redis.hasKey(key)).isTrue();

        Response updated = api.put(path, admin, Map.of("name", "Updated product", "priceCents", 750, "active", false));

        assertThat(updated.status()).isEqualTo(200);
        assertThat(redis.hasKey(key)).isFalse();
        Response fetched = api.get(path, null);
        assertThat(fetched.status()).isEqualTo(200);
        assertThat(fetched.body().path("name").asString()).isEqualTo("Updated product");
        assertThat(fetched.body().path("priceCents").asLong()).isEqualTo(750);
        assertThat(fetched.body().path("active").asBoolean()).isFalse();
    }

    @Test
    void inventoryReadReflectsAnAdjustmentImmediately() {
        long id = api.createProduct(admin, 500, 5);
        assertThat(api.get("/api/products/" + id, null).status()).isEqualTo(200);
        assertThat(api.stockOf(id)).isEqualTo(5);

        Response adjusted = api.post("/api/products/" + id + "/inventory/adjustments", admin, Map.of("delta", 3));

        assertThat(adjusted.status()).isEqualTo(200);
        assertThat(api.stockOf(id)).isEqualTo(8);
    }
}
