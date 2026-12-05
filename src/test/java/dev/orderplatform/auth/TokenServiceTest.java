package dev.orderplatform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.test.util.ReflectionTestUtils;

/** Round-trips tokens through the real encoder/decoder beans' configuration. */
class TokenServiceTest {

    private final SecurityConfig config = new SecurityConfig();
    private final JwtProperties properties =
            new JwtProperties("unit-test-secret-that-is-at-least-32-bytes", Duration.ofMinutes(15));
    private final JwtDecoder decoder = config.jwtDecoder(properties);

    @Test
    void issuedTokenCarriesUserIdAndRole() {
        TokenService tokens = new TokenService(config.jwtEncoder(properties), properties, Clock.systemUTC());

        TokenResponse response = tokens.issue(user(42L, Role.ADMIN));
        Jwt jwt = decoder.decode(response.accessToken());

        assertThat(response.expiresInSeconds()).isEqualTo(900);
        assertThat(AuthenticatedUser.from(jwt)).isEqualTo(new AuthenticatedUser(42L, Role.ADMIN));
        assertThat(jwt.getClaimAsString("iss")).isEqualTo(SecurityConfig.ISSUER);
    }

    @Test
    void expiredTokenIsRejected() {
        Clock anHourAgo = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);
        TokenService tokens = new TokenService(config.jwtEncoder(properties), properties, anHourAgo);

        String token = tokens.issue(user(1L, Role.CUSTOMER)).accessToken();

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtValidationException.class);
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() {
        JwtProperties other = new JwtProperties("a-completely-different-secret-of-32-bytes", Duration.ofMinutes(15));
        String forged = new TokenService(config.jwtEncoder(other), other, Clock.systemUTC())
                .issue(user(1L, Role.ADMIN)).accessToken();

        assertThatThrownBy(() -> decoder.decode(forged)).hasMessageContaining("signature");
    }

    @Test
    void shortSecretsAreRefusedAtStartup() {
        assertThatThrownBy(() -> new JwtProperties("too-short", Duration.ofMinutes(15)))
                .isInstanceOf(IllegalStateException.class);
    }

    private static User user(long id, Role role) {
        User user = new User("u@example.test", "hash", role, Instant.now());
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}
