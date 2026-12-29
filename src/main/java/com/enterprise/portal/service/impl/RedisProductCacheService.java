package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.service.ProductCacheService;
import com.enterprise.portal.util.RedisKeys;
import com.enterprise.portal.util.TraceIdFilter;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis-backed Cache-Aside service for product details implementing:
 * <ul>
 *     <li>Single-RTT {@code MGET} lookup for data + null-marker keys</li>
 *     <li>Short-TTL null-object caching against Cache Penetration</li>
 *     <li>Random TTL jitter against Cache Avalanche</li>
 *     <li>In-JVM {@link CompletableFuture} single-flight deduplication against Cache Stampede</li>
 *     <li>Fail-Open graceful degradation when Redis is unavailable</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class RedisProductCacheService implements ProductCacheService {

    public static final String NULL_MARKER_VALUE = "NULL";
    public static final long MAX_JITTER_SECONDS = 60L;

    private static final Logger log = LoggerFactory.getLogger(RedisProductCacheService.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<Long, CompletableFuture<Optional<ProductResponse>>> inFlightLoads =
            new ConcurrentHashMap<>();

    @Override
    public Optional<ProductResponse> getOrLoad(Long productId, Supplier<Optional<ProductResponse>> dbLoader) {
        if (productId == null || productId <= 0) {
            throw new IllegalArgumentException("productId must be a positive number");
        }
        if (dbLoader == null) {
            throw new IllegalArgumentException("dbLoader must not be null");
        }

        // Fast Path: đọc đồng thời data key và null-marker key trong đúng 1 RTT (MGET)
        CacheLookup fastLookup = tryReadFromRedis(productId);
        if (fastLookup.state() == CacheLookupState.HIT) {
            return fastLookup.value();
        }

        // Cả MISS lẫn DEGRADED (Redis sập) đều đi qua Single-Flight để tránh hiệu ứng domino đánh sập MySQL
        // putIfAbsent chọn đúng 1 luồng leader query MySQL, các follower chờ chung kết quả trên existing future
        CompletableFuture<Optional<ProductResponse>> newFuture = new CompletableFuture<>();
        CompletableFuture<Optional<ProductResponse>> existing = inFlightLoads.putIfAbsent(productId, newFuture);
        if (existing != null) {
            return awaitLeaderFuture(existing);
        }

        boolean redisDegraded = fastLookup.state() == CacheLookupState.DEGRADED;
        try {
            if (!redisDegraded) {
                // Kiểm tra lại Redis sau khi nhận quyền leader phòng trường hợp leader ngay trước vừa kịp nạp cache
                CacheLookup recheck = tryReadFromRedis(productId);
                if (recheck.state() == CacheLookupState.HIT) {
                    newFuture.complete(recheck.value());
                    return recheck.value();
                }
                redisDegraded = recheck.state() == CacheLookupState.DEGRADED;
            }

            Optional<ProductResponse> loaded = normalizeLoaderResult(dbLoader.get());
            if (!redisDegraded) {
                writeToRedisSafely(productId, loaded);
            }
            newFuture.complete(loaded);
            return loaded;
        } catch (RuntimeException ex) {
            newFuture.completeExceptionally(ex);
            throw ex;
        } finally {
            // Bảo đảm follower không bao giờ bị treo vô hạn kể cả khi leader dừng bất thường
            if (!newFuture.isDone()) {
                newFuture.completeExceptionally(
                        new IllegalStateException("Single-flight product cache load terminated abnormally"));
            }
            // xóa có điều kiện (compare-and-remove) để không xóa nhầm future của đợt single-flight mới hơn
            inFlightLoads.remove(productId, newFuture);
        }
    }

    @Override
    public void evict(Long productId) {
        if (productId == null || productId <= 0) {
            return;
        }
        evictAll(List.of(productId));
    }

    @Override
    public void evictAll(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return;
        }
        // xóa đồng thời cả data key và null-marker key trong 1 lệnh DEL batch (1 RTT) tránh dính cache âm 60s
        Set<String> keys = new LinkedHashSet<>(productIds.size() * 2);
        for (Long productId : productIds) {
            if (productId != null && productId > 0) {
                keys.add(RedisKeys.productCacheKey(productId));
                keys.add(RedisKeys.productNullCacheKey(productId));
            }
        }
        if (keys.isEmpty()) {
            return;
        }
        try {
            redisTemplate.delete(keys);
        } catch (DataAccessException ex) {
            // Lỗi xóa cache Redis sau khi MySQL commit chỉ log WARN degraded, không làm hỏng HTTP response
            log.warn("Failed to evict product cache keys on Redis (degraded): keyCount={}, traceId={}, reason={}",
                    keys.size(), MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
        }
    }

    /**
     * Computes positive cache TTL with bounded random jitter to prevent synchronized Cache Avalanche expiry.
     */
    Duration computePositiveTtlWithJitter() {
        // cộng random jitter 0..60s bằng ThreadLocalRandom để tản thời điểm hết hạn, tránh Cache Avalanche
        long jitterSeconds = ThreadLocalRandom.current().nextLong(0L, MAX_JITTER_SECONDS + 1L);
        return RedisKeys.PRODUCT_CACHE_TTL.plusSeconds(jitterSeconds);
    }

    private CacheLookup tryReadFromRedis(Long productId) {
        String dataKey = RedisKeys.productCacheKey(productId);
        String nullKey = RedisKeys.productNullCacheKey(productId);
        List<String> values;
        try {
            values = redisTemplate.opsForValue().multiGet(List.of(dataKey, nullKey));
        } catch (DataAccessException ex) {
            log.warn("Redis product cache lookup failed (Fail-Open): productId={}, traceId={}, reason={}",
                    productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
            return CacheLookup.degraded();
        }

        if (values == null || values.size() < 2) {
            return CacheLookup.miss();
        }

        String rawData = values.get(0);
        if (rawData != null && !rawData.isBlank()) {
            try {
                ProductResponse parsed = objectMapper.readValue(rawData, ProductResponse.class);
                if (parsed != null) {
                    return CacheLookup.hit(Optional.of(parsed));
                }
                // Tự dọn nếu Redis chứa JSON literal "null" thay vì để tồn tại đến hết TTL
                log.warn("Unexpected null JSON payload in product cache, evicting key: productId={}, traceId={}",
                        productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                deleteKeySilently(dataKey, productId);
                return CacheLookup.miss();
            } catch (JacksonException ex) {
                // Tự chữa lành khi gặp JSON rác trên Redis: xóa key hỏng và rơi về MySQL nạp lại
                log.warn("Corrupted product cache JSON detected, evicting key: productId={}, traceId={}",
                        productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                deleteKeySilently(dataKey, productId);
                return CacheLookup.miss();
            }
        }

        String nullMarker = values.get(1);
        if (NULL_MARKER_VALUE.equals(nullMarker)) {
            // trúng null-marker -> trả HIT(empty) ngay không rơi về MySQL (chống Cache Penetration)
            return CacheLookup.hit(Optional.empty());
        }
        return CacheLookup.miss();
    }

    private void writeToRedisSafely(Long productId, Optional<ProductResponse> loaded) {
        String dataKey = RedisKeys.productCacheKey(productId);
        String nullKey = RedisKeys.productNullCacheKey(productId);
        try {
            // luôn xóa key đối xứng (nullKey hoặc dataKey) để Redis không giữ song song 2 trạng thái mâu thuẫn
            if (loaded.isPresent()) {
                String serialized = objectMapper.writeValueAsString(loaded.get());
                redisTemplate.opsForValue().set(dataKey, serialized, computePositiveTtlWithJitter());
                redisTemplate.delete(nullKey);
            } else {
                redisTemplate.opsForValue().set(nullKey, NULL_MARKER_VALUE, RedisKeys.PRODUCT_NULL_CACHE_TTL);
                redisTemplate.delete(dataKey);
            }
        } catch (DataAccessException | JacksonException ex) {
            log.warn("Failed to populate product cache on Redis (degraded): productId={}, traceId={}, reason={}",
                    productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
        }
    }

    private void deleteKeySilently(String key, Long productId) {
        try {
            redisTemplate.delete(key);
        } catch (DataAccessException ex) {
            log.warn("Failed to delete corrupted product cache key: productId={}, traceId={}, reason={}",
                    productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
        }
    }

    private static Optional<ProductResponse> awaitLeaderFuture(
            CompletableFuture<Optional<ProductResponse>> leaderFuture) {
        try {
            return leaderFuture.join();
        } catch (CompletionException ex) {
            // bóc CompletionException trả nguyên exception nghiệp vụ gốc (vd BusinessException) cho follower
            if (ex.getCause() instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw ex;
        }
    }

    private static Optional<ProductResponse> normalizeLoaderResult(Optional<ProductResponse> loaded) {
        return loaded == null ? Optional.empty() : loaded;
    }

    private enum CacheLookupState {
        HIT,
        MISS,
        DEGRADED
    }

    private record CacheLookup(CacheLookupState state, Optional<ProductResponse> value) {

        private static CacheLookup hit(Optional<ProductResponse> value) {
            return new CacheLookup(CacheLookupState.HIT, value);
        }

        private static CacheLookup miss() {
            return new CacheLookup(CacheLookupState.MISS, Optional.empty());
        }

        private static CacheLookup degraded() {
            return new CacheLookup(CacheLookupState.DEGRADED, Optional.empty());
        }
    }
}
