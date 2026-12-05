package dev.orderplatform.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CatalogIT extends IntegrationTestBase {

    private String admin;

    @BeforeEach
    void login() {
        admin = api.adminToken();
    }

    @Test
    void adminCreatesProductAndAnyoneCanReadIt() {
        String sku = uniqueSku();
        Response created = api.post("/api/products", admin, Map.of(
                "sku", sku, "name", "Synthetic Widget", "description", "Test data",
                "priceCents", 1299, "initialQuantity", 25));

        assertThat(created.status()).isEqualTo(201);
        long id = created.body().get("id").asLong();
        assertThat(created.headers().getLocation()).hasPath("/api/products/" + id);

        Response fetched = api.get("/api/products/" + id, null);
        assertThat(fetched.status()).isEqualTo(200);
        assertThat(fetched.body().get("sku").asString()).isEqualTo(sku);
        assertThat(fetched.body().get("priceCents").asLong()).isEqualTo(1299);
        assertThat(api.stockOf(id)).isEqualTo(25);
    }

    @Test
    void duplicateSkuIsRejected() {
        String sku = uniqueSku();
        Map<String, Object> body = Map.of("sku", sku, "name", "A", "priceCents", 1, "initialQuantity", 1);
        api.post("/api/products", admin, body);

        Response duplicate = api.post("/api/products", admin, body);

        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.code()).isEqualTo("duplicate-sku");
    }

    @Test
    void invalidProductReturnsFieldErrors() {
        Response response = api.post("/api/products", admin, Map.of(
                "sku", "has spaces", "name", "", "priceCents", -1, "initialQuantity", 1));

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.body().get("errors").findValuesAsString("field"))
                .contains("sku", "name", "priceCents");
    }

    @Test
    void updateChangesProduct() {
        long id = api.createProduct(admin, 500, 1);

        Response updated = api.put("/api/products/" + id, admin, Map.of(
                "name", "Renamed", "priceCents", 750, "active", false));

        assertThat(updated.status()).isEqualTo(200);
        Response fetched = api.get("/api/products/" + id, null);
        assertThat(fetched.body().get("name").asString()).isEqualTo("Renamed");
        assertThat(fetched.body().get("priceCents").asLong()).isEqualTo(750);
        assertThat(fetched.body().get("active").asBoolean()).isFalse();
    }

    @Test
    void stockAdjustmentsCannotGoNegative() {
        long id = api.createProduct(admin, 100, 5);
        String path = "/api/products/" + id + "/inventory/adjustments";

        assertThat(api.post(path, admin, Map.of("delta", 10)).body().get("availableQuantity").asInt()).isEqualTo(15);
        assertThat(api.post(path, admin, Map.of("delta", -15)).body().get("availableQuantity").asInt()).isZero();

        Response negative = api.post(path, admin, Map.of("delta", -1));
        assertThat(negative.status()).isEqualTo(409);
        assertThat(negative.code()).isEqualTo("insufficient-stock");
        assertThat(api.stockOf(id)).isZero();
    }

    @Test
    void unknownProductReturns404() {
        assertThat(api.get("/api/products/999999999", null).status()).isEqualTo(404);
        assertThat(api.get("/api/products/999999999/inventory", null).status()).isEqualTo(404);
        assertThat(api.post("/api/products/999999999/inventory/adjustments", admin, Map.of("delta", 1)).status())
                .isEqualTo(404);
    }

    @Test
    void listIsPagedAndRejectsUnknownSortFields() {
        api.createProduct(admin, 100, 1);

        Response page = api.get("/api/products?page=0&size=1", null);
        assertThat(page.status()).isEqualTo(200);
        assertThat(page.body().get("content").size()).isEqualTo(1);
        assertThat(page.body().get("size").asInt()).isEqualTo(1);

        Response badSort = api.get("/api/products?sort=passwordHash", null);
        assertThat(badSort.status()).isEqualTo(400);
    }
}
