package com.enterprise.portal.util;

import java.time.Duration;

/**
 * Centralized Redis key conventions and default TTLs following {@code portal:{domain}:{entity}:{identifier}}.
 */
public final class RedisKeys {

    public static final String PREFIX = "portal";

    public static final Duration PRODUCT_CACHE_TTL = Duration.ofMinutes(10);
    public static final Duration PRODUCT_NULL_CACHE_TTL = Duration.ofSeconds(60);
    public static final Duration ORDER_IDEMPOTENCY_TTL = Duration.ofHours(24);
    public static final Duration AUTH_REFRESH_TOKEN_TTL = Duration.ofDays(7);
    public static final Duration DEFAULT_RATE_LIMIT_WINDOW = Duration.ofSeconds(60);

    private RedisKeys() {
        throw new UnsupportedOperationException("RedisKeys is a utility class and cannot be instantiated");
    }

    public static String productCacheKey(Long productId) {
        return PREFIX + ":cache:product:" + requirePositiveId(productId, "productId");
    }

    public static String productNullCacheKey(Long productId) {
        return PREFIX + ":cache:product:null:" + requirePositiveId(productId, "productId");
    }

    public static String productCacheVersionKey(Long productId) {
        return PREFIX + ":cache:product:ver:" + requirePositiveId(productId, "productId");
    }

    public static String orderIdempotencyKey(String idempotencyKey) {
        return PREFIX + ":order:idempotency:" + requireValidSegment(idempotencyKey, "idempotencyKey");
    }

    public static String authBlacklistKey(String jti) {
        return PREFIX + ":auth:blacklist:" + requireValidSegment(jti, "jti");
    }

    public static String authUserRevokedBeforeKey(Long userId) {
        return PREFIX + ":auth:revoked-before:" + requirePositiveId(userId, "userId");
    }

    public static String authRefreshTokenKey(Long userId, String tokenId) {
        return PREFIX + ":auth:refresh:"
                + requirePositiveId(userId, "userId") + ":"
                + requireValidSegment(tokenId, "tokenId");
    }

    public static String rateLimitKey(String endpointKey, String clientKey) {
        return PREFIX + ":ratelimit:"
                + requireValidSegment(endpointKey, "endpointKey") + ":"
                + requireValidSegment(clientKey, "clientKey");
    }

    private static Long requirePositiveId(Long id, String fieldName) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException(fieldName + " must be a positive number");
        }
        return id;
    }

    private static String requireValidSegment(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        String normalized = value.strip();
        // chặn khoảng trắng bên trong để key an toàn cho redis-cli và Lua script
        if (normalized.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(fieldName + " must not contain whitespace");
        }
        return normalized;
    }
}
