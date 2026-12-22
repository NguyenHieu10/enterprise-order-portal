package com.enterprise.portal.security;

import java.time.Duration;

/**
 * Stateful store tracking active refresh token IDs ({@code jti}) for single-use rotation and revocation.
 */
public interface RefreshTokenStore {

    /**
     * Persists an active refresh token identifier with its remaining TTL.
     */
    void store(Long userId, String tokenId, Duration ttl);

    /**
     * Atomically consumes (deletes) an active refresh token identifier.
     *
     * @return {@code true} only if the token existed and was consumed by this caller
     */
    boolean consume(Long userId, String tokenId);

    /**
     * Revokes a specific refresh token identifier if present.
     */
    void revoke(Long userId, String tokenId);
}
