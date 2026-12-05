package dev.orderplatform.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient;
import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import dev.orderplatform.support.TestcontainersConfiguration;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.jwt.secret=integration-test-secret-at-least-32-bytes-long",
                "app.bootstrap-admin.email=" + IntegrationTestBase.ADMIN_EMAIL,
                "app.bootstrap-admin.password=" + IntegrationTestBase.ADMIN_PASSWORD,
                "spring.data.redis.host=localhost",
                "spring.data.redis.port=1",
        })
@Import({TestcontainersConfiguration.Postgres.class, TestcontainersConfiguration.Kafka.class})
@ExtendWith(OutputCaptureExtension.class)
class RedisUnavailableIT {

    @LocalServerPort
    private int port;

    private ApiClient api;

    @BeforeEach
    void setUpClient() {
        api = new ApiClient("http://localhost:" + port);
    }

    @Test
    void readsAndUpdatesSucceedWhenRedisIsUnavailable(CapturedOutput output) {
        String admin = api.adminToken();
        long id = api.createProduct(admin, 500, 5);
        String path = "/api/products/" + id;

        assertThat(getWithinTwoSeconds(path).body().path("priceCents").asLong()).isEqualTo(500);

        Response updated = api.put(path, admin, Map.of("name", "Updated product", "priceCents", 750, "active", true));
        assertThat(updated.status()).isEqualTo(200);

        Response fetched = getWithinTwoSeconds(path);
        assertThat(fetched.body().path("name").asString()).isEqualTo("Updated product");
        assertThat(fetched.body().path("priceCents").asLong()).isEqualTo(750);
        assertThat(output.getOut()).contains(
                "Redis cache get failed for cache 'products' and key '" + id + "'",
                "Redis cache put failed for cache 'products' and key '" + id + "'",
                "Redis cache evict failed for cache 'products' and key '" + id + "'");
    }

    private Response getWithinTwoSeconds(String path) {
        long start = System.nanoTime();
        Response fetched = api.get(path, null);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(fetched.status()).isEqualTo(200);
        return fetched;
    }
}
