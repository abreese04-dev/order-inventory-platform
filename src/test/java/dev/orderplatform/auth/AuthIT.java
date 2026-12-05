package dev.orderplatform.auth;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderplatform.support.ApiClient.Response;
import dev.orderplatform.support.IntegrationTestBase;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class AuthIT extends IntegrationTestBase {

    @Test
    void registerThenLoginReturnsUsableToken() {
        String email = uniqueEmail();

        Response registered = api.register(email, "password-123");
        assertThat(registered.status()).isEqualTo(201);
        assertThat(registered.body().get("role").asString()).isEqualTo("CUSTOMER");
        assertThat(registered.body().has("password")).isFalse();
        assertThat(registered.body().has("passwordHash")).isFalse();

        String token = api.login(email, "password-123");
        assertThat(api.get("/api/orders", token).status()).isEqualTo(200);
    }

    @Test
    void emailIsCaseInsensitiveAndUnique() {
        String email = uniqueEmail();
        api.register(email, "password-123");

        Response duplicate = api.register(email.toUpperCase(), "password-456");

        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.code()).isEqualTo("email-taken");
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSameAnswer() {
        String email = uniqueEmail();
        api.register(email, "password-123");

        Response wrongPassword = api.post("/api/auth/login", null, Map.of("email", email, "password", "nope-nope"));
        Response unknownEmail = api.post("/api/auth/login", null, Map.of("email", uniqueEmail(), "password", "x"));

        assertThat(wrongPassword.status()).isEqualTo(401);
        assertThat(unknownEmail.status()).isEqualTo(401);
        assertThat(wrongPassword.body().get("detail")).isEqualTo(unknownEmail.body().get("detail"));
    }

    @Test
    void invalidRegistrationReturnsFieldErrors() {
        Response response = api.register("not-an-email", "short");

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.code()).isEqualTo("validation-failed");
        assertThat(response.body().get("errors").findValuesAsString("field"))
                .containsExactlyInAnyOrder("email", "password");
    }

    @Test
    void protectedEndpointWithoutTokenReturns401ProblemDetails() {
        Response response = api.get("/api/orders", null);

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.code()).isEqualTo("unauthorized");
        assertThat(response.headers().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = api.newCustomer();
        String tampered = token.substring(0, token.length() - 4) + "AAAA";

        assertThat(api.get("/api/orders", tampered).status()).isEqualTo(401);
    }

    @Test
    void customerCannotUseAdminEndpoints() {
        String customer = api.newCustomer();

        Response response = api.post("/api/products", customer, Map.of(
                "sku", uniqueSku(), "name", "x", "priceCents", 100, "initialQuantity", 1));

        assertThat(response.status()).isEqualTo(403);
        assertThat(response.code()).isEqualTo("forbidden");
    }

    @Test
    void healthProbesArePublicButMetricsAreAdminOnly() {
        assertThat(api.get("/actuator/health/readiness", null).status()).isEqualTo(200);
        assertThat(api.get("/actuator/health/liveness", null).status()).isEqualTo(200);
        assertThat(api.get("/actuator/metrics", api.newCustomer()).status()).isEqualTo(403);
        assertThat(api.get("/actuator/metrics", api.adminToken()).status()).isEqualTo(200);
    }
}
