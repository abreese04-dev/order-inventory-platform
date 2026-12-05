package dev.orderplatform.order;

import static dev.orderplatform.support.ApiClient.line;
import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class OrderIT extends IntegrationTestBase {

    private String admin;
    private String customer;

    @BeforeEach
    void setUp() {
        admin = api.adminToken();
        customer = api.newCustomer();
    }

    @Test
    void placingAnOrderReservesStockAndSnapshotsPrices() {
        long widget = api.createProduct(admin, 250, 10);
        long gadget = api.createProduct(admin, 1000, 3);

        Response response = api.placeOrder(customer, key(), List.of(line(gadget, 1), line(widget, 4)));

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body().get("status").asString()).isEqualTo("PENDING");
        assertThat(response.body().get("totalCents").asLong()).isEqualTo(4 * 250 + 1000);
        assertThat(response.headers().getLocation()).hasPath("/api/orders/" + response.body().get("id").asString());
        assertThat(api.stockOf(widget)).isEqualTo(6);
        assertThat(api.stockOf(gadget)).isEqualTo(2);

        // A later price change does not rewrite the order.
        api.put("/api/products/" + widget, admin, Map.of("name", "Widget", "priceCents", 999, "active", true));
        Response fetched = api.get("/api/orders/" + response.body().get("id").asString(), customer);
        assertThat(fetched.body().get("totalCents").asLong()).isEqualTo(2000);
    }

    @Test
    void orderIsAllOrNothingWhenOneLineLacksStock() {
        long plenty = api.createProduct(admin, 100, 50);
        long scarce = api.createProduct(admin, 100, 1);

        Response response = api.placeOrder(customer, key(), List.of(line(plenty, 5), line(scarce, 2)));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("insufficient-stock");
        assertThat(api.stockOf(plenty)).as("first line rolled back").isEqualTo(50);
        assertThat(api.stockOf(scarce)).isEqualTo(1);
        assertThat(api.get("/api/orders", customer).body().get("totalElements").asLong()).isZero();
    }

    @Test
    void unknownAndInactiveProductsAreUnprocessable() {
        long inactive = api.createProduct(admin, 100, 5);
        api.put("/api/products/" + inactive, admin, Map.of("name", "Old", "priceCents", 100, "active", false));

        Response response = api.placeOrder(customer, key(), List.of(line(inactive, 1), line(999_999_999L, 1)));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.code()).isEqualTo("product-unavailable");
        assertThat(api.stockOf(inactive)).isEqualTo(5);
    }

    @Test
    void invalidOrdersAreRejectedBeforeTouchingStock() {
        long product = api.createProduct(admin, 100, 5);

        Response emptyItems = api.placeOrder(customer, key(), List.of());
        Response zeroQuantity = api.placeOrder(customer, key(), List.of(line(product, 0)));
        Response duplicateLine = api.placeOrder(customer, key(), List.of(line(product, 1), line(product, 1)));
        Response missingKey = api.request(HttpMethod.POST, "/api/orders", customer,
                Map.of("items", List.of(line(product, 1))), Map.of());
        Response badKey = api.placeOrder(customer, "has spaces", List.of(line(product, 1)));

        assertThat(emptyItems.status()).isEqualTo(400);
        assertThat(zeroQuantity.status()).isEqualTo(400);
        assertThat(duplicateLine.code()).isEqualTo("duplicate-product");
        assertThat(missingKey.status()).isEqualTo(400);
        assertThat(badKey.code()).isEqualTo("invalid-idempotency-key");
        assertThat(api.stockOf(product)).isEqualTo(5);
    }

    @Test
    void retryWithSameIdempotencyKeyReturnsOriginalOrderWithoutReservingTwice() {
        long product = api.createProduct(admin, 100, 10);
        String key = key();

        Response first = api.placeOrder(customer, key, List.of(line(product, 3)));
        Response retry = api.placeOrder(customer, key, List.of(line(product, 3)));

        assertThat(first.status()).isEqualTo(201);
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(retry.body().get("id")).isEqualTo(first.body().get("id"));
        assertThat(api.stockOf(product)).isEqualTo(7);
    }

    @Test
    void reusingIdempotencyKeyWithDifferentBodyIsRejected() {
        long product = api.createProduct(admin, 100, 10);
        String key = key();
        api.placeOrder(customer, key, List.of(line(product, 1)));

        Response reused = api.placeOrder(customer, key, List.of(line(product, 2)));

        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.code()).isEqualTo("idempotency-key-reused");
        assertThat(api.stockOf(product)).isEqualTo(9);
    }

    @Test
    void idempotencyKeysAreScopedPerUser() {
        long product = api.createProduct(admin, 100, 10);
        String sharedKey = key();

        Response mine = api.placeOrder(customer, sharedKey, List.of(line(product, 1)));
        Response theirs = api.placeOrder(api.newCustomer(), sharedKey, List.of(line(product, 1)));

        assertThat(mine.status()).isEqualTo(201);
        assertThat(theirs.status()).isEqualTo(201);
        assertThat(theirs.body().get("id")).isNotEqualTo(mine.body().get("id"));
    }

    @Test
    void customersCannotSeeOtherCustomersOrdersButAdminsCan() {
        long product = api.createProduct(admin, 100, 10);
        String orderId = api.placeOrder(customer, key(), List.of(line(product, 1))).body().get("id").asString();

        assertThat(api.get("/api/orders/" + orderId, api.newCustomer()).status()).isEqualTo(404);
        assertThat(api.get("/api/orders/" + orderId, admin).status()).isEqualTo(200);
        assertThat(api.get("/api/orders/" + orderId, customer).status()).isEqualTo(200);
        assertThat(api.post("/api/orders/" + orderId + "/cancel", api.newCustomer(), null).status()).isEqualTo(404);
    }

    @Test
    void cancellingReleasesStockExactlyOnce() {
        long product = api.createProduct(admin, 100, 10);
        String orderId = api.placeOrder(customer, key(), List.of(line(product, 4))).body().get("id").asString();
        assertThat(api.stockOf(product)).isEqualTo(6);

        Response cancelled = api.post("/api/orders/" + orderId + "/cancel", customer, null);
        Response again = api.post("/api/orders/" + orderId + "/cancel", customer, null);

        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.body().get("status").asString()).isEqualTo("CANCELLED");
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("order-not-cancellable");
        assertThat(api.stockOf(product)).isEqualTo(10);
    }

    @Test
    void listReturnsOnlyCallersOrdersNewestFirst() {
        long product = api.createProduct(admin, 100, 10);
        String first = api.placeOrder(customer, key(), List.of(line(product, 1))).body().get("id").asString();
        String second = api.placeOrder(customer, key(), List.of(line(product, 1))).body().get("id").asString();
        api.placeOrder(api.newCustomer(), key(), List.of(line(product, 1)));

        Response page = api.get("/api/orders", customer);

        assertThat(page.body().get("totalElements").asLong()).isEqualTo(2);
        assertThat(page.body().get("content").findValuesAsString("id")).containsExactly(second, first);
        assertThat(page.body().get("content").get(0).get("items").size()).isEqualTo(1);
    }

    @Test
    void malformedOrderIdReturns400() {
        assertThat(api.get("/api/orders/not-a-uuid", customer).status()).isEqualTo(400);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
