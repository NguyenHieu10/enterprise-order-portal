package com.enterprise.portal.security;

import com.enterprise.portal.util.RedisKeys;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis-backed {@link TokenBlacklistService} storing per-token {@code jti} blacklist entries
 * with remaining TTL and per-user {@code revoked-before} epoch-millisecond cutoffs.
 */
@Component
@RequiredArgsConstructor
public class RedisTokenBlacklistService implements TokenBlacklistService {

    private static final Logger log = LoggerFactory.getLogger(RedisTokenBlacklistService.class);
    private static final String REVOKED_MARKER = "REVOKED";

    private final StringRedisTemplate redisTemplate;

    @Override
    public void blacklistToken(String tokenId, Instant expiresAt) {
        if (expiresAt == null) {
            throw new IllegalArgumentException("expiresAt must not be null");
        }
        String key = RedisKeys.authBlacklistKey(tokenId);
        Duration remaining = Duration.between(Instant.now(), expiresAt);
        // Kiểm tra theo millisecond (<= 0ms) để chặn luôn trường hợp sub-millisecond bị làm tròn thành PX 0 trên Redis
        if (remaining.toMillis() <= 0L) {
            return;
        }
        redisTemplate.opsForValue().set(key, REVOKED_MARKER, remaining);
    }

    @Override
    public boolean isTokenBlacklisted(String tokenId) {
        String key = RedisKeys.authBlacklistKey(tokenId);
        return Boolean.TRUE.equals(redisTemplate.hasKey(key));
    }

    @Override
    public void revokeAllUserTokensBefore(Long userId, Instant revokedAt, Duration maxAccessTokenTtl) {
        if (revokedAt == null) {
            throw new IllegalArgumentException("revokedAt must not be null");
        }
        if (maxAccessTokenTtl == null || maxAccessTokenTtl.toMillis() <= 0L) {
            throw new IllegalArgumentException("maxAccessTokenTtl must be at least 1 millisecond");
        }
        String key = RedisKeys.authUserRevokedBeforeKey(userId);
        // Lưu epochMilli vì JWT iat (RFC 7519) làm tròn xuống giây nguyên -> khóa tức thì ngay trong cùng 1 giây
        redisTemplate.opsForValue().set(key, String.valueOf(revokedAt.toEpochMilli()), maxAccessTokenTtl);
    }

    @Override
    public boolean isUserTokenRevoked(Long userId, Instant issuedAt) {
        String key = RedisKeys.authUserRevokedBeforeKey(userId);
        String rawCutoff = redisTemplate.opsForValue().get(key);
        return isCutoffTriggered(userId, issuedAt, rawCutoff);
    }

    @Override
    public boolean isRevoked(String tokenId, Long userId, Instant issuedAt) {
        String blacklistKey = RedisKeys.authBlacklistKey(tokenId);
        String revokedBeforeKey = RedisKeys.authUserRevokedBeforeKey(userId);
        // Gom 2 kiểm tra vào 1 lệnh MGET duy nhất để giảm 50% network RTT tới Redis trên mọi HTTP request
        List<String> values = redisTemplate.opsForValue().multiGet(List.of(blacklistKey, revokedBeforeKey));
        if (values == null || values.size() < 2) {
            return true;
        }
        if (values.get(0) != null) {
            return true;
        }
        return isCutoffTriggered(userId, issuedAt, values.get(1));
    }

    private static boolean isCutoffTriggered(Long userId, Instant issuedAt, String rawCutoff) {
        if (rawCutoff == null || rawCutoff.isBlank()) {
            return false;
        }
        if (issuedAt == null) {
            return true;
        }
        try {
            Instant revokedBefore = Instant.ofEpochMilli(Long.parseLong(rawCutoff.strip()));
            // dùng !isAfter (issuedAt <= revokedBefore) để thu hồi cả token phát hành cùng thời điểm lệnh khóa
            return !issuedAt.isAfter(revokedBefore);
        } catch (NumberFormatException ex) {
            // Fail-Closed nếu dữ liệu mốc thu hồi trong Redis bị hỏng
            log.warn("Corrupted revocation timestamp in Redis for userId={}", userId);
            return true;
        }
    }
}
