package dev.orderplatform.support;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * Boots the whole application on a random port against real containers and talks to it over HTTP, so security
 * filters, JSON mapping, transactions and the database behave exactly as in production.
 *
 * <p>Tests never clean the database: each test creates its own users and products with unique values, so test order
 * does not matter.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.jwt.secret=integration-test-secret-at-least-32-bytes-long",
                "app.bootstrap-admin.email=" + IntegrationTestBase.ADMIN_EMAIL,
                "app.bootstrap-admin.password=" + IntegrationTestBase.ADMIN_PASSWORD,
        })
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTestBase {

    public static final String ADMIN_EMAIL = "admin@example.test";
    public static final String ADMIN_PASSWORD = "admin-password-123";

    @LocalServerPort
    private int port;

    protected ApiClient api;

    @BeforeEach
    void setUpClient() {
        api = new ApiClient("http://localhost:" + port);
    }

    protected static String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@example.test";
    }

    protected static String uniqueSku() {
        return "SKU-" + UUID.randomUUID().toString().substring(0, 13);
    }
}
