package dev.orderplatform.order;

import static dev.orderplatform.support.ApiClient.line;
import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Concurrency integration tests proving the database-level guarantees under real parallel HTTP load:
 *
 * <ul>
 *   <li><b>No oversell</b>: guarded by a conditional atomic {@code UPDATE inventory SET available_quantity =
 *       available_quantity - :q WHERE product_id = :id AND available_quantity >= :q} (with {@code CHECK
 *       (available_quantity >= 0)} as a backstop). PostgreSQL serializes concurrent updates on the row lock and
 *       re-evaluates the predicate against the committed row.
 *   <li><b>No deadlocks on multi-item orders</b>: guarded by sorting order items in ascending {@code product_id}
 *       order before reserving stock, ensuring every transaction acquires inventory row locks in the same order.
 *   <li><b>Concurrent duplicate {@code Idempotency-Key}</b>: guarded by {@code UNIQUE (user_id, idempotency_key)}
 *       on {@code orders}. Exactly one insert commits; losing transactions roll back on the constraint violation
 *       and replay the winning order with {@code Idempotent-Replayed: true}.
 *   <li><b>Concurrent cancellation</b>: guarded by a compare-and-set status {@code UPDATE orders SET status =
 *       'CANCELLED' WHERE id = :id AND status = 'PENDING'}, ensuring at most one transition out of {@code PENDING}
 *       wins and stock is released at most once.
 *   <li><b>Restock racing with orders</b>: both admin adjustments and order reservations execute conditional atomic
 *       {@code UPDATE} statements on the same {@code inventory} row, preventing lost updates and negative stock.
 * </ul>
 */
class ConcurrencyIT extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    private String admin;
    private String customer;

    @BeforeEach
    void setUp() {
        admin = api.adminToken();
        customer = api.newCustomer();
    }

    @Test
    void concurrentOrdersNeverOversellStock() throws Exception {
        int stock = 10;
        int buyers = 50;
        long product = api.createProduct(admin, 500, stock);
        List<String> customerTokens = IntStream.range(0, buyers)
                .mapToObj(i -> api.newCustomer())
                .toList();

        List<Response> responses = race(buyers,
                i -> api.placeOrder(customerTokens.get(i), key(), List.of(line(product, 1))));

        List<Response> created = responses.stream().filter(r -> r.status() == 201).toList();
        List<Response> conflicts = responses.stream().filter(r -> r.status() == 409).toList();

        assertThat(created).hasSize(stock);
        assertThat(conflicts).hasSize(buyers - stock);
        assertThat(conflicts).extracting(Response::code).containsOnly("insufficient-stock");
        assertThat(api.stockOf(product)).isZero();

        Integer orderedQuantity = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM order_items WHERE product_id = ?",
                Integer.class, product);
        assertThat(orderedQuantity).isEqualTo(stock);
    }

    @Test
    void concurrentMultiItemOrdersInOppositeOrderNeverDeadlock() throws Exception {
        int orderCount = 40;
        int initialStock = 100;
        int qtyA = 1;
        int qtyB = 2;
        long productA = api.createProduct(admin, 300, initialStock);
        long productB = api.createProduct(admin, 400, initialStock);

        List<Response> responses = race(orderCount, i -> {
            List<Map<String, Object>> items = (i % 2 == 0)
                    ? List.of(line(productA, qtyA), line(productB, qtyB))
                    : List.of(line(productB, qtyB), line(productA, qtyA));
            return api.placeOrder(customer, key(), items);
        });

        assertThat(responses).extracting(Response::status).containsOnly(201);
        assertThat(api.stockOf(productA)).isEqualTo(initialStock - orderCount * qtyA);
        assertThat(api.stockOf(productB)).isEqualTo(initialStock - orderCount * qtyB);
    }

    @Test
    void concurrentDuplicateIdempotencyKeyCreatesExactlyOneOrder() throws Exception {
        int attempts = 20;
        int initialStock = 10;
        int quantity = 3;
        long product = api.createProduct(admin, 500, initialStock);
        String idempotencyKey = key();
        List<Map<String, Object>> items = List.of(line(product, quantity));

        List<Response> responses = race(attempts, i -> api.placeOrder(customer, idempotencyKey, items));

        List<Response> created = responses.stream().filter(r -> r.status() == 201).toList();
        List<Response> replayed = responses.stream().filter(r -> r.status() == 200).toList();

        assertThat(created).hasSize(1);
        assertThat(replayed).hasSize(attempts - 1);
        assertThat(replayed)
                .extracting(r -> r.headers().getFirst("Idempotent-Replayed"))
                .containsOnly("true");

        String orderId = created.getFirst().body().get("id").asString();
        assertThat(responses).extracting(r -> r.body().get("id").asString()).containsOnly(orderId);
        assertThat(api.stockOf(product)).isEqualTo(initialStock - quantity);

        Integer orderRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE idempotency_key = ?",
                Integer.class, idempotencyKey);
        assertThat(orderRows).isEqualTo(1);
    }

    @Test
    void concurrentCancellationsRestoreStockAtMostOnce() throws Exception {
        int initialStock = 10;
        int quantity = 3;
        int threads = 10;
        long product = api.createProduct(admin, 500, initialStock);

        Response placed = api.placeOrder(customer, key(), List.of(line(product, quantity)));
        assertThat(placed.status()).isEqualTo(201);
        String orderId = placed.body().get("id").asString();
        assertThat(api.stockOf(product)).isEqualTo(initialStock - quantity);

        List<Response> responses = race(threads,
                i -> api.post("/api/orders/" + orderId + "/cancel", customer, null));

        List<Response> cancelled = responses.stream().filter(r -> r.status() == 200).toList();
        List<Response> rejected = responses.stream().filter(r -> r.status() == 409).toList();

        assertThat(cancelled.size() + rejected.size()).isEqualTo(threads);
        assertThat(rejected).extracting(Response::code).containsOnly("order-not-cancellable");

        // The asynchronous fulfillment consumer may confirm the order (PENDING -> CONFIRMED) before any cancel lands.
        // Assert the invariant covering both outcomes: either one cancel wins and restores stock once, or
        // confirmation already won so all cancels return 409 and stock stays reserved.
        String finalStatus = api.get("/api/orders/" + orderId, customer).body().get("status").asString();
        assertThat(cancelled.size()).isIn(0, 1);
        if (cancelled.size() == 1) {
            assertThat(rejected).hasSize(threads - 1);
            assertThat(cancelled.getFirst().body().get("status").asString()).isEqualTo("CANCELLED");
            assertThat(finalStatus).isEqualTo("CANCELLED");
            assertThat(api.stockOf(product)).isEqualTo(initialStock);
        } else {
            assertThat(rejected).hasSize(threads);
            assertThat(finalStatus).isEqualTo("CONFIRMED");
            assertThat(api.stockOf(product)).isEqualTo(initialStock - quantity);
        }
    }

    @Test
    void concurrentRestocksAndOrdersKeepInventoryConsistent() throws Exception {
        int restocks = 20;
        int orders = 20;
        long product = api.createProduct(admin, 500, 0);

        // Interleave restocks (even indices) and orders (odd indices) behind the same start gate.
        List<Response> responses = race(restocks + orders, i -> {
            if (i % 2 == 0) {
                return api.post("/api/products/" + product + "/inventory/adjustments", admin, Map.of("delta", 1));
            }
            return api.placeOrder(customer, key(), List.of(line(product, 1)));
        });

        List<Response> restockResponses = new ArrayList<>(restocks);
        List<Response> orderResponses = new ArrayList<>(orders);
        for (int i = 0; i < responses.size(); i++) {
            if (i % 2 == 0) {
                restockResponses.add(responses.get(i));
            } else {
                orderResponses.add(responses.get(i));
            }
        }

        assertThat(restockResponses).extracting(Response::status).containsOnly(200);
        assertThat(orderResponses).extracting(Response::status).allMatch(s -> s == 201 || s == 409);
        assertThat(orderResponses.stream().filter(r -> r.status() == 409))
                .allSatisfy(r -> assertThat(r.code()).isEqualTo("insufficient-stock"));

        int succeededOrders = (int) orderResponses.stream().filter(r -> r.status() == 201).count();
        int finalStock = api.stockOf(product);
        assertThat(finalStock).isGreaterThanOrEqualTo(0);
        assertThat(finalStock).isEqualTo(restocks - succeededOrders);
    }

    /** Runs {@code threads} HTTP calls simultaneously using a ready/start latch pair so requests genuinely overlap. */
    private List<Response> race(int threads, IntFunction<Response> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for race start gate");
                    }
                    return task.apply(index);
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).as("all %d threads ready", threads).isTrue();
            start.countDown();

            List<Response> responses = new ArrayList<>(threads);
            for (Future<Response> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
