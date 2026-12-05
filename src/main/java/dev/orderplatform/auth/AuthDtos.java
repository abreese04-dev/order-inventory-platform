package dev.orderplatform.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

record RegisterRequest(
        @NotBlank @Email @Size(max = 254) String email,
        // BCrypt only uses the first 72 bytes, so longer passwords would silently be truncated.
        @NotBlank @Size(min = 8, max = 72) String password) {
}

record LoginRequest(@NotBlank String email, @NotBlank String password) {
}

record UserResponse(Long id, String email, Role role) {

    static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getEmail(), user.getRole());
    }
}

record TokenResponse(String accessToken, String tokenType, long expiresInSeconds) {
}
