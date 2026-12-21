package com.enterprise.portal.security;

import java.time.Instant;
import java.util.List;

/**
 * Verified JWT claims extracted from a signed access token.
 */
public record JwtClaimsPayload(
        Long userId,
        String username,
        List<String> roles,
        String tokenId,
        Instant expiresAt) {

    public JwtClaimsPayload {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
