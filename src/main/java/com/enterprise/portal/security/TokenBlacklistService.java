package com.enterprise.portal.security;

import java.time.Duration;
import java.time.Instant;

/**
 * Manages immediate revocation of stateless JWT access tokens by token ID ({@code jti})
 * and by user-level cutoff timestamp.
 */
public interface TokenBlacklistService {

    /**
     * Blacklists a single access token ID for its remaining lifetime until {@code expiresAt}.
     */
    void blacklistToken(String tokenId, Instant expiresAt);

    /**
     * Checks whether a specific access token ID has been blacklisted.
     */
    boolean isTokenBlacklisted(String tokenId);

    /**
     * Records a cutoff timestamp for a user so all access tokens issued at or before {@code revokedAt}
     * are immediately rejected for the duration of {@code maxAccessTokenTtl}.
     */
    void revokeAllUserTokensBefore(Long userId, Instant revokedAt, Duration maxAccessTokenTtl);

    /**
     * Checks whether a token issued at {@code issuedAt} for {@code userId} predates an active user-level revocation.
     */
    boolean isUserTokenRevoked(Long userId, Instant issuedAt);

    /**
     * Checks both per-token blacklist and user-level cutoff in a single store round-trip where supported.
     */
    default boolean isRevoked(String tokenId, Long userId, Instant issuedAt) {
        return isTokenBlacklisted(tokenId) || isUserTokenRevoked(userId, issuedAt);
    }
}
