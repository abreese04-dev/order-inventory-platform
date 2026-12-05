package dev.orderplatform.fulfillment;

import static dev.orderplatform.support.ApiClient.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.orderplatform.order.OrderEvent;
import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end event flow against real PostgreSQL and Kafka: outbox → Kafka → fulfillment consumer → order status.
 */
class OutboxFulfillmentIT extends IntegrationTestBase {

    private static final String TOPIC = "order-events";
    private static final String DLT = TOPIC + ".DLT";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private KafkaListenerEndpointRegistry listeners;
    @Autowired private FulfillmentService fulfillment;
    @Autowired private ConsumerFactory<String, String> consumerFactory;
    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private JsonMapper json;

    private String admin;
    private String customer;

    @BeforeEach
    void setUp() {
        admin = api.adminToken();
        customer = api.newCustomer();
    }

    @Test
    void placedOrderIsPublishedAndConfirmedAsynchronously() {
        long product = api.createProduct(admin, 100, 10);

        Response placed = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 2)));
        String orderId = placed.body().get("id").asString();
        assertThat(placed.body().get("status").asString()).as("API returns before fulfillment").isEqualTo("PENDING");

        awaitStatus(orderId, "CONFIRMED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events
                 WHERE aggregate_id = ? AND event_type = 'OrderPlaced' AND published_at IS NOT NULL
                """, Integer.class, orderId)).isEqualTo(1);
        assertThat(api.stockOf(product)).isEqualTo(8);
    }

    @Test
    void orderCancelledBeforeFulfillmentIsNeverConfirmed() {
        long product = api.createProduct(admin, 100, 10);
        String orderId;

        // Hold fulfillment back so the customer's cancel definitely happens first.
        stopFulfillment();
        try {
            orderId = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 4)))
                    .body().get("id").asString();
            assertThat(api.post("/api/orders/" + orderId + "/cancel", customer, null).status()).isEqualTo(200);
        } finally {
            startFulfillment();
        }

        // Both events are delivered and processed; OrderPlaced arrives for an order that is no longer PENDING.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(processedEventsFor(orderId)).isEqualTo(2));
        assertThat(statusOf(orderId)).isEqualTo("CANCELLED");
        assertThat(api.stockOf(product)).isEqualTo(10);
    }

    @Test
    void redeliveredEventIsProcessedOnlyOnce() {
        long product = api.createProduct(admin, 100, 10);
        String orderId = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 1)))
                .body().get("id").asString();
        awaitStatus(orderId, "CONFIRMED");

        OrderEvent placed = placedEventOf(orderId);

        assertThat(fulfillment.handle(placed)).as("duplicate delivery").isFalse();
        assertThat(processedEventsFor(orderId)).isEqualTo(1);
        assertThat(statusOf(orderId)).isEqualTo("CONFIRMED");
    }

    @Test
    void concurrentCancelAndConfirmHaveExactlyOneWinner() throws Exception {
        int orders = 10;
        long product = api.createProduct(admin, 100, orders);
        List<String> orderIds = new ArrayList<>();
        List<OrderEvent> events = new ArrayList<>();
        List<Integer> cancelStatuses = new ArrayList<>();

        stopFulfillment();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < orders; i++) {
                String orderId = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 1)))
                        .body().get("id").asString();
                orderIds.add(orderId);
                events.add(placedEventOf(orderId));
            }
            for (int i = 0; i < orders; i++) {
                String orderId = orderIds.get(i);
                OrderEvent event = events.get(i);
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> cancel = pool.submit(() -> {
                    start.await();
                    return api.post("/api/orders/" + orderId + "/cancel", customer, null).status();
                });
                Future<Boolean> confirm = pool.submit(() -> {
                    start.await();
                    return fulfillment.handle(event);
                });
                start.countDown();
                cancelStatuses.add(cancel.get(30, TimeUnit.SECONDS));
                assertThat(confirm.get(30, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            pool.shutdownNow();
            startFulfillment(); // the same events then arrive from Kafka and are skipped as duplicates
        }

        int cancelled = 0;
        for (int i = 0; i < orders; i++) {
            String status = statusOf(orderIds.get(i));
            if (status.equals("CANCELLED")) {
                assertThat(cancelStatuses.get(i)).isEqualTo(200);
                cancelled++;
            } else {
                assertThat(status).isEqualTo("CONFIRMED");
                assertThat(cancelStatuses.get(i)).isEqualTo(409);
            }
        }
        // Stock reflects exactly the cancellations that won: never released twice, never released for a confirmed order.
        assertThat(api.stockOf(product)).isEqualTo(cancelled);
    }

    @Test
    void malformedMessageGoesToDeadLetterTopicAndConsumptionContinues() throws Exception {
        String key = "poison-" + UUID.randomUUID();

        kafka.send(TOPIC, key, "{this is not json").get(10, TimeUnit.SECONDS);

        ConsumerRecord<String, String> dead = awaitDeadLetter(key);
        assertThat(dead.value()).isEqualTo("{this is not json");
        assertThat(header(dead, "kafka_dlt-exception-message")).isNotBlank();
        assertConsumerStillWorks();
    }

    @Test
    void eventForUnknownOrderIsRetriedWithBackoffThenDeadLettered() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID unknownOrder = UUID.randomUUID();
        OrderEvent event = new OrderEvent(eventId, OrderEvent.ORDER_PLACED, Instant.now(), unknownOrder, 1L, 100,
                List.of(new OrderEvent.Item(1L, 1, 100)));

        long start = System.nanoTime();
        kafka.send(TOPIC, unknownOrder.toString(), json.writeValueAsString(event)).get(10, TimeUnit.SECONDS);
        awaitDeadLetter(unknownOrder.toString());
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        // 3 retries sleeping 200 + 400 + 800 ms must have happened before the record was dead-lettered.
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(1400));
        // Each failed attempt rolled back, including its processed_events insert.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?",
                Integer.class, eventId)).isZero();
        assertConsumerStillWorks();
    }

    // ---- helpers ----

    private void assertConsumerStillWorks() {
        long product = api.createProduct(admin, 100, 1);
        String orderId = api.placeOrder(customer, UUID.randomUUID().toString(), List.of(line(product, 1)))
                .body().get("id").asString();
        awaitStatus(orderId, "CONFIRMED");
    }

    private void awaitStatus(String orderId, String expected) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(statusOf(orderId)).isEqualTo(expected));
    }

    private String statusOf(String orderId) {
        return api.get("/api/orders/" + orderId, customer).body().get("status").asString();
    }

    private int processedEventsFor(String orderId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM processed_events p JOIN outbox_events o ON o.id = p.event_id
                 WHERE o.aggregate_id = ?
                """, Integer.class, orderId);
    }

    private OrderEvent placedEventOf(String orderId) {
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = 'OrderPlaced'",
                String.class, orderId);
        return json.readValue(payload, OrderEvent.class);
    }

    private void stopFulfillment() {
        listeners.getListenerContainer(FulfillmentConsumer.LISTENER_ID).stop();
    }

    private void startFulfillment() {
        listeners.getListenerContainer(FulfillmentConsumer.LISTENER_ID).start();
    }

    private ConsumerRecord<String, String> awaitDeadLetter(String key) {
        try (Consumer<String, String> consumer =
                     consumerFactory.createConsumer("dlt-reader-" + UUID.randomUUID(), "dlt-reader")) {
            consumer.subscribe(List.of(DLT));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(record.key())) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("No dead-letter record with key " + key + " within 30s");
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
