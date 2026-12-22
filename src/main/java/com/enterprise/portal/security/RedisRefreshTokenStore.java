package com.enterprise.portal.security;

import com.enterprise.portal.util.RedisKeys;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis-backed {@link RefreshTokenStore} using {@code portal:auth:refresh:{userId}:{tokenId}} keys.
 */
@Component
@RequiredArgsConstructor
public class RedisRefreshTokenStore implements RefreshTokenStore {

    private static final String ACTIVE_MARKER = "ACTIVE";

    private final StringRedisTemplate redisTemplate;

    @Override
    public void store(Long userId, String tokenId, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        String key = RedisKeys.authRefreshTokenKey(userId, tokenId);
        redisTemplate.opsForValue().set(key, ACTIVE_MARKER, ttl);
    }

    @Override
    public boolean consume(Long userId, String tokenId) {
        String key = RedisKeys.authRefreshTokenKey(userId, tokenId);
        // DEL nguyên tử giúp tránh race condition TOCTOU khi hai request refresh chạy song song.
        return Boolean.TRUE.equals(redisTemplate.delete(key));
    }

    @Override
    public void revoke(Long userId, String tokenId) {
        String key = RedisKeys.authRefreshTokenKey(userId, tokenId);
        redisTemplate.delete(key);
    }
}
