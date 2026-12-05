package dev.orderplatform.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.jwt")
public record JwtProperties(String secret, Duration ttl) {

    public JwtProperties {
        // HS256 requires a key of at least 256 bits; fail at startup rather than issue weak tokens.
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("app.jwt.secret (APP_JWT_SECRET) must be set and at least 32 bytes long");
        }
        if (ttl == null) {
            ttl = Duration.ofMinutes(15);
        }
    }
}
