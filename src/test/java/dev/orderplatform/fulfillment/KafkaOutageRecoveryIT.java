package dev.orderplatform.fulfillment;

import static dev.orderplatform.support.ApiClient.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.orderplatform.support.ApiClient;
import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import dev.orderplatform.support.TestcontainersConfiguration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Kafka outage: the broker container is frozen with {@code docker pause} (connections hang, like a network partition),
 * then resumed. Runs in its own application context with its own containers so the outage cannot affect other tests.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.jwt.secret=integration-test-secret-at-least-32-bytes-long",
                "app.bootstrap-admin.email=" + IntegrationTestBase.ADMIN_EMAIL,
                "app.bootstrap-admin.password=" + IntegrationTestBase.ADMIN_PASSWORD,
                "app.outbox.poll-interval=200ms",
        })
@Import(TestcontainersConfiguration.class)
class KafkaOutageRecoveryIT {

    @LocalServerPort private int port;
    @Autowired private KafkaContainer kafkaContainer;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void ordersKeepSucceedingDuringKafkaOutageAndEventsAreDeliveredAfterRecovery() {
        ApiClient api = new ApiClient("http://localhost:" + port);
        String admin = api.adminToken();
        String customer = api.newCustomer();
        long product = api.createProduct(admin, 100, 100);

        // Sanity: the pipeline works before the outage.
        String before = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 1)))
                .body().get("id").asString();
        await().atMost(Duration.ofSeconds(30)).until(() -> status(api, customer, before).equals("CONFIRMED"));

        List<String> duringOutage = new ArrayList<>();
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(kafkaContainer.getContainerId()).exec();
        try {
            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                Response placed = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 1)));
                Duration latency = Duration.ofNanos(System.nanoTime() - start);

                assertThat(placed.status()).as("order placement does not depend on Kafka").isEqualTo(201);
                assertThat(latency).isLessThan(Duration.ofSeconds(2));
                duringOutage.add(placed.body().get("id").asString());
            }
            // The publisher keeps trying and records its failures; nothing is lost or marked published.
            await().atMost(Duration.ofSeconds(60)).until(() -> failedAttemptsFor(duringOutage.getFirst()) >= 1);
            assertThat(unpublishedCount(duringOutage)).isEqualTo(duringOutage.size());
            for (String orderId : duringOutage) {
                assertThat(status(api, customer, orderId)).isEqualTo("PENDING");
            }
        } finally {
            docker.unpauseContainerCmd(kafkaContainer.getContainerId()).exec();
        }

        // Recovery: the backlog drains and every order is confirmed, with no manual intervention.
        await().atMost(Duration.ofSeconds(120)).untilAsserted(() -> {
            assertThat(unpublishedCount(duringOutage)).isZero();
            for (String orderId : duringOutage) {
                assertThat(status(api, customer, orderId)).isEqualTo("CONFIRMED");
            }
        });
        assertThat(api.stockOf(product)).isEqualTo(100 - 6);
    }

    private static String status(ApiClient api, String token, String orderId) {
        return api.get("/api/orders/" + orderId, token).body().get("status").asString();
    }

    private int failedAttemptsFor(String orderId) {
        return jdbc.queryForObject("SELECT coalesce(max(attempts), 0) FROM outbox_events WHERE aggregate_id = ?",
                Integer.class, orderId);
    }

    private int unpublishedCount(List<String> orderIds) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE published_at IS NULL AND aggregate_id = ANY (?)",
                Integer.class, (Object) orderIds.toArray(String[]::new));
    }
}
