package com.enterprise.portal.security;

import java.time.Instant;
import java.util.List;

/**
 * Verified JWT claims extracted from a signed access or refresh token.
 */
public record JwtClaimsPayload(
        Long userId,
        String username,
        String fullName,
        List<String> roles,
        String tokenId,
        Instant issuedAt,
        Instant expiresAt) {

    public JwtClaimsPayload {
        fullName = fullName == null ? "" : fullName.strip();
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
