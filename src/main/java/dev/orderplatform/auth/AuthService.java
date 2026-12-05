package dev.orderplatform.auth;

import dev.orderplatform.common.ApiException;
import java.time.Clock;
import java.util.Locale;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokenService;
    private final Clock clock;
    /** Compared against when the email is unknown so both failure paths cost one BCrypt check (no timing oracle). */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder, TokenService tokenService, Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.clock = clock;
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    @Transactional
    public User register(String email, String password, Role role) {
        String normalized = normalize(email);
        if (users.existsByEmail(normalized)) {
            throw ApiException.conflict("email-taken", "Email is already registered");
        }
        try {
            return users.saveAndFlush(new User(normalized, passwordEncoder.encode(password), role, clock.instant()));
        } catch (DataIntegrityViolationException e) {
            // Two concurrent registrations passed the exists-check; the unique constraint decided.
            throw ApiException.conflict("email-taken", "Email is already registered");
        }
    }

    @Transactional(readOnly = true)
    public TokenResponse login(String email, String password) {
        User user = users.findByEmail(normalize(email)).orElse(null);
        String hash = user != null ? user.getPasswordHash() : dummyHash;
        boolean matches = passwordEncoder.matches(password, hash);
        if (user == null || !matches) {
            // Same message for unknown email and wrong password: don't reveal which accounts exist.
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid-credentials", "Invalid email or password");
        }
        return tokenService.issue(user);
    }

    static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
