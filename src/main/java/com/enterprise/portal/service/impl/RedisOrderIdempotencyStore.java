package com.enterprise.portal.service.impl;

import com.enterprise.portal.service.IdempotencyRecord;
import com.enterprise.portal.service.OrderIdempotencyStore;
import com.enterprise.portal.util.RedisKeys;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis-backed {@link OrderIdempotencyStore} leveraging atomic {@code SET NX EX} ({@code setIfAbsent})
 * and a Lua compare-and-delete script for owner-safe lock release.
 */
@Component
@RequiredArgsConstructor
public class RedisOrderIdempotencyStore implements OrderIdempotencyStore {

    // Chỉ xóa khóa IN_PROGRESS khi còn khớp đúng ownerToken để request chậm không xóa nhầm khóa hoặc bản ghi COMPLETED của request khác
    private static final DefaultRedisScript<Long> RELEASE_IF_OWNER_SCRIPT = new DefaultRedisScript<>(
            """
            local val = redis.call('GET', KEYS[1])
            if not val then
                return 0
            end
            local ok, decoded = pcall(cjson.decode, val)
            if ok and decoded['status'] == 'IN_PROGRESS' and decoded['ownerToken'] == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """,
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Override
    public boolean tryAcquire(String scopedKey, IdempotencyRecord inProgressRecord, Duration lockTtl) {
        if (inProgressRecord == null) {
            throw new IllegalArgumentException("inProgressRecord must not be null");
        }
        // Chặn TTL dưới 1ms để tránh Redis trả lỗi PX 0 khi duration làm tròn xuống 0
        if (lockTtl == null || lockTtl.toMillis() <= 0L) {
            throw new IllegalArgumentException("lockTtl must be at least 1 millisecond");
        }
        String key = RedisKeys.orderIdempotencyKey(scopedKey);
        String payload = objectMapper.writeValueAsString(inProgressRecord);
        // dùng setIfAbsent (atomic SET NX EX) thay vì hasKey() + set() để triệt tiêu TOCTOU race condition
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key, payload, lockTtl));
    }

    @Override
    public Optional<IdempotencyRecord> find(String scopedKey) {
        String key = RedisKeys.orderIdempotencyKey(scopedKey);
        String raw = redisTemplate.opsForValue().get(key);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(objectMapper.readValue(raw, IdempotencyRecord.class));
    }

    @Override
    public void saveCompleted(String scopedKey, IdempotencyRecord completedRecord, Duration retentionTtl) {
        if (completedRecord == null) {
            throw new IllegalArgumentException("completedRecord must not be null");
        }
        if (retentionTtl == null || retentionTtl.toMillis() <= 0L) {
            throw new IllegalArgumentException("retentionTtl must be at least 1 millisecond");
        }
        String key = RedisKeys.orderIdempotencyKey(scopedKey);
        String payload = objectMapper.writeValueAsString(completedRecord);
        // ghi đè bản ghi IN_PROGRESS sang COMPLETED với TTL 24h để phục vụ idempotent replay
        redisTemplate.opsForValue().set(key, payload, retentionTtl);
    }

    @Override
    public boolean releaseIfOwner(String scopedKey, String expectedOwnerToken) {
        if (expectedOwnerToken == null || expectedOwnerToken.isBlank()) {
            throw new IllegalArgumentException("expectedOwnerToken must not be blank");
        }
        String key = RedisKeys.orderIdempotencyKey(scopedKey);
        Long deleted = redisTemplate.execute(RELEASE_IF_OWNER_SCRIPT, List.of(key), expectedOwnerToken);
        return deleted != null && deleted > 0L;
    }

    @Override
    public void release(String scopedKey) {
        redisTemplate.delete(RedisKeys.orderIdempotencyKey(scopedKey));
    }
}
