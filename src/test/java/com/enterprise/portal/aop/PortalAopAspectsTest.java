package com.enterprise.portal.aop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.config.AsyncConfig;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.TraceIdFilter;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Spring AOP tests verifying {@link LogExecutionTime}, {@link RateLimit}, aspect ordering,
 * concurrency safety, and self-invocation behavior.
 */
class PortalAopAspectsTest {

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
    }

    @Test
    void logExecutionTimePreservesReturnValueAndRethrowsOriginalException() {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-aop-01");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TestAopConfig.class)) {
            SampleAopService sampleService = context.getBean(SampleAopService.class);

            // Xác nhận Spring đã bọc bean bằng AOP Proxy và giữ nguyên giá trị trả về
            assertTrue(AopUtils.isAopProxy(sampleService));
            assertEquals("echo:ok", sampleService.fastOperation("ok"));

            // Khi method ném lỗi, ExecutionTimeAspect vẫn đo/log trong finally và không nuốt ngoại lệ gốc
            IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    sampleService::failingSlowOperation);
            assertEquals("simulated failure", ex.getMessage());
        }
    }

    @Test
    void rateLimitEnforcesPerIpQuotaAndIsolatesDifferentClients() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TestAopConfig.class)) {
            SampleAopService sampleService = context.getBean(SampleAopService.class);

            // Client 1 (192.168.1.10): 2 lần đầu thành công, lần 3 bị chặn HTTP 429
            bindHttpRequest("192.168.1.10", null, null);
            assertEquals(1, sampleService.ipLimitedEndpoint());
            assertEquals(2, sampleService.ipLimitedEndpoint());

            BusinessException rejected = assertThrows(BusinessException.class, sampleService::ipLimitedEndpoint);
            assertEquals(ErrorCode.RATE_LIMIT_EXCEEDED, rejected.getErrorCode());
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, rejected.getErrorCode().getHttpStatus());

            // Giả mạo X-Forwarded-For từ cùng remoteAddr (192.168.1.10) KHÔNG thể vượt qua rate limit
            bindHttpRequest("192.168.1.10", " 203.0.113.5 , 10.0.0.1 ", null);
            BusinessException spoofRejected = assertThrows(BusinessException.class, sampleService::ipLimitedEndpoint);
            assertEquals(ErrorCode.RATE_LIMIT_EXCEEDED, spoofRejected.getErrorCode());

            // Client 2 với remoteAddr thật khác biệt (203.0.113.5) -> có quota độc lập
            bindHttpRequest("203.0.113.5", null, null);
            assertEquals(3, sampleService.ipLimitedEndpoint());

            // Client 3 dùng địa chỉ IPv6 chứa dấu ':' -> sanitize sạch, không làm vỡ RedisKeys.rateLimitKey()
            bindHttpRequest("0:0:0:0:0:0:0:1", null, null);
            assertEquals(4, sampleService.ipLimitedEndpoint());

            // Khi gọi ngoài ngữ cảnh HTTP (RequestContextHolder rỗng) -> fallback clientKey = "system"
            RequestContextHolder.resetRequestAttributes();
            assertEquals(5, sampleService.ipLimitedEndpoint());
            assertEquals(6, sampleService.ipLimitedEndpoint());
            assertThrows(BusinessException.class, sampleService::ipLimitedEndpoint);

            // Kiểm tra Fail-Fast khi inject store null hoặc cấu hình annotation sai (maxRequests <= 0)
            assertThrows(IllegalArgumentException.class, () -> new RateLimitAspect(null));
            assertThrows(IllegalArgumentException.class, sampleService::misconfiguredRateLimit);
        }
    }

    @Test
    void rateLimitUserOrIpStrategyIsolatesUsersSharingSameIpAndFallsBackWhenAnonymous() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TestAopConfig.class)) {
            SampleAopService sampleService = context.getBean(SampleAopService.class);

            // User alice trên IP văn phòng dùng chung 10.0.0.1: chạm hạn mức sau 2 lần gọi
            bindHttpRequest("10.0.0.1", null, "alice");
            assertEquals("created", sampleService.userLimitedEndpoint());
            assertEquals("created", sampleService.userLimitedEndpoint());
            BusinessException aliceRejected = assertThrows(BusinessException.class, sampleService::userLimitedEndpoint);
            assertEquals(ErrorCode.RATE_LIMIT_EXCEEDED, aliceRejected.getErrorCode());

            // User bob ngồi cùng IP 10.0.0.1 nhưng có Principal riêng -> vẫn gọi thành công 2 lần độc lập
            bindHttpRequest("10.0.0.1", null, "bob");
            assertEquals("created", sampleService.userLimitedEndpoint());
            assertEquals("created", sampleService.userLimitedEndpoint());

            // Request ẩn danh (không có Principal) -> fallback tính hạn mức theo IP 10.0.0.99
            bindHttpRequest("10.0.0.99", null, null);
            assertEquals("created", sampleService.userLimitedEndpoint());
            assertEquals("created", sampleService.userLimitedEndpoint());
            BusinessException anonRejected = assertThrows(BusinessException.class, sampleService::userLimitedEndpoint);
            assertEquals(ErrorCode.RATE_LIMIT_EXCEEDED, anonRejected.getErrorCode());
        }
    }

    @Test
    void inMemoryRateLimitStoreResetsAfterWindowAndEvictsExpiredBuckets() {
        // Kiểm tra Fail-Fast khi cấu hình/tham số không hợp lệ
        assertThrows(IllegalArgumentException.class, () -> new InMemoryRateLimitStore(null));

        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        InMemoryRateLimitStore store = new InMemoryRateLimitStore(fakeClock::get);

        assertThrows(IllegalArgumentException.class, () -> store.tryAcquire("  ", 2, Duration.ofSeconds(10)));
        assertThrows(IllegalArgumentException.class, () -> store.tryAcquire("k", 0, Duration.ofSeconds(10)));
        assertThrows(IllegalArgumentException.class, () -> store.tryAcquire("k", 2, Duration.ZERO));

        String key = "portal:ratelimit:orders.create:ip-1.2.3.4";
        Duration window = Duration.ofSeconds(10);

        // Trong cửa sổ 10s đầu tiên: cho phép tối đa 2 request, request thứ 3 bị từ chối
        assertTrue(store.tryAcquire(key, 2, window));
        assertTrue(store.tryAcquire(key, 2, window));
        assertFalse(store.tryAcquire(key, 2, window));

        // Tua đồng hồ giả đúng 10s (0ms thực tế, không dùng Thread.sleep) -> mở cửa sổ mới
        fakeClock.addAndGet(Duration.ofSeconds(10).toNanos());
        assertTrue(store.tryAcquire(key, 2, window));

        // Tua thêm 11s cho hết hạn rồi dọn rác -> xác nhận đã xóa đúng 1 bucket
        fakeClock.addAndGet(Duration.ofSeconds(11).toNanos());
        assertEquals(1, store.evictExpired());
        assertEquals(0, store.evictExpired());

        // Kiểm tra store.clear() reset toàn bộ quota ngay lập tức
        assertTrue(store.tryAcquire(key, 1, window));
        assertFalse(store.tryAcquire(key, 1, window));
        store.clear();
        assertTrue(store.tryAcquire(key, 1, window));
    }

    @Test
    void inMemoryRateLimitStoreIsAtomicUnderConcurrentLoad() throws Exception {
        InMemoryRateLimitStore store = new InMemoryRateLimitStore();
        int totalThreads = 20;
        int maxRequests = 5;
        ThreadPoolExecutor pool = AsyncConfig.createOrderAsyncExecutor(
                totalThreads, totalThreads, totalThreads, Duration.ofSeconds(10),
                "rate-limit-stress", new ThreadPoolExecutor.AbortPolicy());

        CountDownLatch readyLatch = new CountDownLatch(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalThreads);
        AtomicInteger allowedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();

        try {
            // Đợi đủ 20 luồng vào vị trí rồi đồng loạt phóng để kiểm chứng không dính Race Condition TOCTOU
            for (int i = 0; i < totalThreads; i++) {
                pool.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await(5, TimeUnit.SECONDS);
                        if (store.tryAcquire("portal:ratelimit:stress:ip-1", maxRequests, Duration.ofSeconds(60))) {
                            allowedCount.incrementAndGet();
                        } else {
                            rejectedCount.incrementAndGet();
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
            startLatch.countDown();
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS));

            // Đúng 5 luồng được phép qua và 15 luồng bị chặn
            assertEquals(maxRequests, allowedCount.get());
            assertEquals(totalThreads - maxRequests, rejectedCount.get());
        } finally {
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    @Test
    void rateLimitRunsBeforeTargetAndSelfInvocationBypassesProxy() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TestAopConfig.class)) {
            SampleAopService sampleService = context.getBean(SampleAopService.class);
            bindHttpRequest("172.16.0.5", null, null);

            // Chạy đủ 2 lần hợp lệ
            assertEquals(1, sampleService.ipLimitedEndpoint());
            assertEquals(2, sampleService.ipLimitedEndpoint());

            // Lần 3 bị RateLimitAspect (@Order(1)) chặn trước khi vào target -> bộ đếm target vẫn giữ nguyên 2
            assertThrows(BusinessException.class, sampleService::ipLimitedEndpoint);
            assertEquals(2, sampleService.getLimitedInvocationCount());

            // Gọi nội bộ this.ipLimitedEndpoint() bỏ qua AOP Proxy -> vẫn lọt qua dù đang vượt ngưỡng 429
            assertEquals(3, sampleService.bypassViaSelfInvocation());
            assertEquals(3, sampleService.getLimitedInvocationCount());
        }
    }

    private static void bindHttpRequest(String remoteAddr, String forwardedFor, String username) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        if (username != null) {
            request.setUserPrincipal(() -> username);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Configuration
    @EnableAspectJAutoProxy
    static class TestAopConfig {

        @Bean
        RateLimitStore rateLimitStore() {
            return new InMemoryRateLimitStore();
        }

        @Bean
        RateLimitAspect rateLimitAspect(RateLimitStore rateLimitStore) {
            return new RateLimitAspect(rateLimitStore);
        }

        @Bean
        ExecutionTimeAspect executionTimeAspect() {
            return new ExecutionTimeAspect();
        }

        @Bean
        SampleAopService sampleAopService() {
            return new SampleAopService();
        }
    }

    static class SampleAopService {

        private int limitedInvocationCount;

        @LogExecutionTime(warnThresholdMs = 500, operation = "sample.fast")
        public String fastOperation(String input) {
            return "echo:" + input;
        }

        @LogExecutionTime(warnThresholdMs = 0, operation = "sample.fail")
        public void failingSlowOperation() {
            throw new IllegalStateException("simulated failure");
        }

        @RateLimit(maxRequests = 2, windowSeconds = 60, key = "products.list", keyBy = RateLimit.KeyStrategy.IP)
        @LogExecutionTime(warnThresholdMs = 0)
        public int ipLimitedEndpoint() {
            return ++limitedInvocationCount;
        }

        @RateLimit(maxRequests = 2, windowSeconds = 60, key = "orders.create", keyBy = RateLimit.KeyStrategy.USER_OR_IP)
        public String userLimitedEndpoint() {
            return "created";
        }

        public int bypassViaSelfInvocation() {
            return this.ipLimitedEndpoint();
        }

        @RateLimit(maxRequests = 0, windowSeconds = 60, key = "invalid.config")
        public void misconfiguredRateLimit() {
            // Chưa kịp chạy vì RateLimitAspect phải Fail-Fast chặn maxRequests <= 0
        }

        int getLimitedInvocationCount() {
            return limitedInvocationCount;
        }
    }
}
