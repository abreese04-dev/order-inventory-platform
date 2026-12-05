package dev.orderplatform.support;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Thin HTTP client for integration tests. Never throws on 4xx/5xx so tests can assert on error responses. */
public class ApiClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RestClient http;

    public ApiClient(String baseUrl) {
        this.http = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    public record Response(int status, JsonNode body, HttpHeaders headers) {

        public String code() {
            return body.path("code").asString();
        }
    }

    public Response request(HttpMethod method, String path, String token, Object body, Map<String, String> headers) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path)
                .accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON);
        if (token != null) {
            spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        headers.forEach(spec::header);
        if (body != null) {
            spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((request, response) -> {
            byte[] bytes = response.getBody().readAllBytes();
            JsonNode json = bytes.length == 0 ? JSON.missingNode() : JSON.readTree(bytes);
            return new Response(response.getStatusCode().value(), json, response.getHeaders());
        });
    }

    public Response get(String path, String token) {
        return request(HttpMethod.GET, path, token, null, Map.of());
    }

    public Response post(String path, String token, Object body) {
        return request(HttpMethod.POST, path, token, body, Map.of());
    }

    public Response put(String path, String token, Object body) {
        return request(HttpMethod.PUT, path, token, body, Map.of());
    }

    // ---- domain helpers ----

    public Response register(String email, String password) {
        return post("/api/auth/register", null, Map.of("email", email, "password", password));
    }

    public String login(String email, String password) {
        Response response = post("/api/auth/login", null, Map.of("email", email, "password", password));
        if (response.status() != 200) {
            throw new IllegalStateException("login failed: " + response);
        }
        return response.body().get("accessToken").asString();
    }

    /** Registers a fresh customer and returns their access token. */
    public String newCustomer() {
        String email = "user-" + UUID.randomUUID() + "@example.test";
        register(email, "password-123");
        return login(email, "password-123");
    }

    public String adminToken() {
        return login(IntegrationTestBase.ADMIN_EMAIL, IntegrationTestBase.ADMIN_PASSWORD);
    }

    /** Creates a product as admin and returns its id. */
    public long createProduct(String adminToken, long priceCents, int initialQuantity) {
        Response response = post("/api/products", adminToken, Map.of(
                "sku", "SKU-" + UUID.randomUUID().toString().substring(0, 13),
                "name", "Synthetic product",
                "priceCents", priceCents,
                "initialQuantity", initialQuantity));
        if (response.status() != 201) {
            throw new IllegalStateException("product creation failed: " + response);
        }
        return response.body().get("id").asLong();
    }

    public int stockOf(long productId) {
        return get("/api/products/" + productId + "/inventory", null).body().get("availableQuantity").asInt();
    }

    public Response placeOrder(String token, String idempotencyKey, List<Map<String, Object>> items) {
        return request(HttpMethod.POST, "/api/orders", token, Map.of("items", items),
                Map.of("Idempotency-Key", idempotencyKey));
    }

    public static Map<String, Object> line(long productId, int quantity) {
        return Map.of("productId", productId, "quantity", quantity);
    }
}
