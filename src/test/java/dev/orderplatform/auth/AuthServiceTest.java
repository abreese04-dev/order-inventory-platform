package dev.orderplatform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.orderplatform.common.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class AuthServiceTest {

    private final UserRepository users = mock(UserRepository.class);
    // Low cost factor keeps the unit test fast; production uses the default (10).
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final TokenService tokens = mock(TokenService.class);
    private final AuthService service = new AuthService(users, encoder, tokens,
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));

    @Test
    void registerNormalizesEmailAndHashesPassword() {
        when(users.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        User user = service.register("  Alice@Example.TEST ", "password-123", Role.CUSTOMER);

        assertThat(user.getEmail()).isEqualTo("alice@example.test");
        assertThat(user.getPasswordHash()).isNotEqualTo("password-123").startsWith("$2");
        assertThat(encoder.matches("password-123", user.getPasswordHash())).isTrue();
    }

    @Test
    void registerRejectsTakenEmail() {
        when(users.existsByEmail("alice@example.test")).thenReturn(true);

        assertThatThrownBy(() -> service.register("alice@example.test", "password-123", Role.CUSTOMER))
                .extracting("code").isEqualTo("email-taken");
    }

    @Test
    void loginFailsWithSameErrorForUnknownEmailAndWrongPassword() {
        User alice = new User("alice@example.test", encoder.encode("right-password"), Role.CUSTOMER, Instant.now());
        when(users.findByEmail("alice@example.test")).thenReturn(Optional.of(alice));
        when(users.findByEmail("nobody@example.test")).thenReturn(Optional.empty());

        ApiException wrongPassword = catchApi(() -> service.login("alice@example.test", "wrong-password"));
        ApiException unknownUser = catchApi(() -> service.login("nobody@example.test", "whatever"));

        assertThat(wrongPassword.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrongPassword.getMessage()).isEqualTo(unknownUser.getMessage());
        verify(tokens, never()).issue(any());
    }

    @Test
    void loginIssuesTokenForCorrectPassword() {
        User alice = new User("alice@example.test", encoder.encode("right-password"), Role.CUSTOMER, Instant.now());
        when(users.findByEmail("alice@example.test")).thenReturn(Optional.of(alice));
        TokenResponse token = new TokenResponse("jwt", "Bearer", 900);
        when(tokens.issue(alice)).thenReturn(token);

        assertThat(service.login("ALICE@example.test", "right-password")).isSameAs(token);
    }

    private static ApiException catchApi(Runnable call) {
        try {
            call.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("expected ApiException");
    }
}
