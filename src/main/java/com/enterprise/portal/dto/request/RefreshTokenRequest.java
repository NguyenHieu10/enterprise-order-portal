package com.enterprise.portal.dto.request;

import jakarta.validation.constraints.NotBlank;

/**
 * Payload carrying a refresh token to rotate into a new access and refresh token pair.
 */
public record RefreshTokenRequest(
        @NotBlank(message = "Refresh token is required")
        String refreshToken) {
}
