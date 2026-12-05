package dev.orderplatform.auth;

import org.springframework.security.oauth2.jwt.Jwt;

/** The caller, as stated by a validated access token. */
public record AuthenticatedUser(long id, Role role) {

    public static AuthenticatedUser from(Jwt jwt) {
        return new AuthenticatedUser(Long.parseLong(jwt.getSubject()),
                Role.valueOf(jwt.getClaimAsString(SecurityConfig.ROLE_CLAIM)));
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
