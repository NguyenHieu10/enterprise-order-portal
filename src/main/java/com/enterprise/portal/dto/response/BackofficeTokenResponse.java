package com.enterprise.portal.dto.response;

import java.util.List;

/**
 * Short-lived access token minted from an authenticated Backoffice session for in-memory jQuery AJAX calls.
 */
public record BackofficeTokenResponse(
        String accessToken,
        long expiresInSeconds,
        String username,
        List<String> roles) {

    public BackofficeTokenResponse {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
