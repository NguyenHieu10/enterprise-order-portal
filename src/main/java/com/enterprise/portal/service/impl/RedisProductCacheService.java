package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.service.ProductCacheService;
import com.enterprise.portal.util.RedisKeys;
import com.enterprise.portal.util.TraceIdFilter;
import java.time.Duration;
import java.util.ArrayList;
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
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis-backed Cache-Aside service for product details implementing:
 * <ul>
 *     <li>Single-RTT {@code MGET} lookup for data, null-marker, and invalidation epoch keys</li>
 *     <li>Short-TTL null-object caching against Cache Penetration</li>
 *     <li>Random TTL jitter against Cache Avalanche</li>
 *     <li>In-JVM {@link CompletableFuture} single-flight deduplication against Cache Stampede</li>
 *     <li>Atomic Lua version-guarded writes preventing slow read-miss from overwriting newer invalidations</li>
 *     <li>Fail-Open graceful degradation when Redis is unavailable</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class RedisProductCacheService implements ProductCacheService {

    public static final String NULL_MARKER_VALUE = "NULL";
    public static final long MAX_JITTER_SECONDS = 60L;

    private static final Logger log = LoggerFactory.getLogger(RedisProductCacheService.class);
    private static final String DEFAULT_VERSION = "0";
    private static final long VERSION_KEY_TTL_SECONDS = Duration.ofHours(24).toSeconds();

    // Chỉ ghi cache nếu versionKey không bị tăng trong lúc luồng đọc đang query MySQL (chống stale cache race)
    private static final DefaultRedisScript<Long> WRITE_IF_VERSION_MATCHES_SCRIPT = new DefaultRedisScript<>(
            """
            local cur = redis.call('GET', KEYS[3])
            if not cur then
                cur = '0'
            end
            if cur ~= ARGV[1] then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', tonumber(ARGV[3]))
            redis.call('DEL', KEYS[2])
            return 1
            """,
            Long.class);

    // Xóa đồng thời dataKey + nullKey và tăng versionKey trong 1 RTT để vô hiệu hóa các lượt đọc chậm đang bay
    private static final DefaultRedisScript<Long> EVICT_AND_BUMP_VERSION_SCRIPT = new DefaultRedisScript<>(
            """
            local ttlSec = tonumber(ARGV[1])
            for i = 1, #KEYS, 3 do
                redis.call('DEL', KEYS[i], KEYS[i + 1])
                redis.call('INCR', KEYS[i + 2])
                redis.call('EXPIRE', KEYS[i + 2], ttlSec)
            end
            return 1
            """,
            Long.class);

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

        // Fast Path: đọc đồng thời data key, null-marker key và version key trong đúng 1 RTT (MGET)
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
        String expectedVersion = fastLookup.version();
        try {
            if (!redisDegraded) {
                // Kiểm tra lại Redis sau khi nhận quyền leader và chụp mốc version ngay trước khi query MySQL
                CacheLookup recheck = tryReadFromRedis(productId);
                if (recheck.state() == CacheLookupState.HIT) {
                    newFuture.complete(recheck.value());
                    return recheck.value();
                }
                redisDegraded = recheck.state() == CacheLookupState.DEGRADED;
                expectedVersion = recheck.version();
            }

            Optional<ProductResponse> loaded = normalizeLoaderResult(dbLoader.get());
            if (!redisDegraded) {
                writeToRedisSafely(productId, loaded, expectedVersion);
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
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long productId : productIds) {
            if (productId != null && productId > 0) {
                uniqueIds.add(productId);
            }
        }
        if (uniqueIds.isEmpty()) {
            return;
        }

        List<String> keys = new ArrayList<>(uniqueIds.size() * 3);
        for (Long productId : uniqueIds) {
            keys.add(RedisKeys.productCacheKey(productId));
            keys.add(RedisKeys.productNullCacheKey(productId));
            keys.add(RedisKeys.productCacheVersionKey(productId));
        }

        try {
            redisTemplate.execute(
                    EVICT_AND_BUMP_VERSION_SCRIPT,
                    keys,
                    String.valueOf(VERSION_KEY_TTL_SECONDS));
        } catch (DataAccessException ex) {
            // Lỗi xóa cache Redis sau khi MySQL commit chỉ log WARN degraded, không làm hỏng HTTP response
            log.warn("Failed to evict product cache keys on Redis (degraded): productCount={}, traceId={}, reason={}",
                    uniqueIds.size(), MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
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
        String versionKey = RedisKeys.productCacheVersionKey(productId);
        List<String> values;
        try {
            values = redisTemplate.opsForValue().multiGet(List.of(dataKey, nullKey, versionKey));
        } catch (DataAccessException ex) {
            log.warn("Redis product cache lookup failed (Fail-Open): productId={}, traceId={}, reason={}",
                    productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex.getMessage());
            return CacheLookup.degraded();
        }

        if (values == null || values.size() < 2) {
            return CacheLookup.miss(DEFAULT_VERSION);
        }

        String currentVersion = (values.size() >= 3 && values.get(2) != null && !values.get(2).isBlank())
                ? values.get(2).strip()
                : DEFAULT_VERSION;

        String rawData = values.get(0);
        if (rawData != null && !rawData.isBlank()) {
            try {
                ProductResponse parsed = objectMapper.readValue(rawData, ProductResponse.class);
                if (parsed != null) {
                    return CacheLookup.hit(Optional.of(parsed), currentVersion);
                }
                // Tự dọn nếu Redis chứa JSON literal "null" thay vì để tồn tại đến hết TTL
                log.warn("Unexpected null JSON payload in product cache, evicting key: productId={}, traceId={}",
                        productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                deleteKeySilently(dataKey, productId);
                return CacheLookup.miss(currentVersion);
            } catch (JacksonException ex) {
                // Tự chữa lành khi gặp JSON rác trên Redis: xóa key hỏng và rơi về MySQL nạp lại
                log.warn("Corrupted product cache JSON detected, evicting key: productId={}, traceId={}",
                        productId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                deleteKeySilently(dataKey, productId);
                return CacheLookup.miss(currentVersion);
            }
        }

        String nullMarker = values.get(1);
        if (NULL_MARKER_VALUE.equals(nullMarker)) {
            // trúng null-marker -> trả HIT(empty) ngay không rơi về MySQL (chống Cache Penetration)
            return CacheLookup.hit(Optional.empty(), currentVersion);
        }
        return CacheLookup.miss(currentVersion);
    }

    private void writeToRedisSafely(Long productId, Optional<ProductResponse> loaded, String expectedVersion) {
        String dataKey = RedisKeys.productCacheKey(productId);
        String nullKey = RedisKeys.productNullCacheKey(productId);
        String versionKey = RedisKeys.productCacheVersionKey(productId);
        String safeExpectedVersion = (expectedVersion == null || expectedVersion.isBlank())
                ? DEFAULT_VERSION
                : expectedVersion;
        try {
            // Lua CAS chỉ ghi khi versionKey chưa bị luồng ghi tăng lên trong lúc đọc MySQL, đồng thời xóa key đối xứng
            if (loaded.isPresent()) {
                String serialized = objectMapper.writeValueAsString(loaded.get());
                long ttlMs = computePositiveTtlWithJitter().toMillis();
                redisTemplate.execute(
                        WRITE_IF_VERSION_MATCHES_SCRIPT,
                        List.of(dataKey, nullKey, versionKey),
                        safeExpectedVersion,
                        serialized,
                        String.valueOf(ttlMs));
            } else {
                long ttlMs = RedisKeys.PRODUCT_NULL_CACHE_TTL.toMillis();
                redisTemplate.execute(
                        WRITE_IF_VERSION_MATCHES_SCRIPT,
                        List.of(nullKey, dataKey, versionKey),
                        safeExpectedVersion,
                        NULL_MARKER_VALUE,
                        String.valueOf(ttlMs));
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

    private record CacheLookup(CacheLookupState state, Optional<ProductResponse> value, String version) {

        private static CacheLookup hit(Optional<ProductResponse> value, String version) {
            return new CacheLookup(CacheLookupState.HIT, value, version);
        }

        private static CacheLookup miss(String version) {
            return new CacheLookup(CacheLookupState.MISS, Optional.empty(), version);
        }

        private static CacheLookup degraded() {
            return new CacheLookup(CacheLookupState.DEGRADED, Optional.empty(), DEFAULT_VERSION);
        }
    }
}
