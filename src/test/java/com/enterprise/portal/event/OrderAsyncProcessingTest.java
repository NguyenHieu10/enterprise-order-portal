package com.enterprise.portal.event;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.config.AsyncConfig;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * Unit and concurrency tests for custom ThreadPoolExecutor configuration
 * and {@link OrderPostProcessDispatcher}.
 */
class OrderAsyncProcessingTest {

    @Test
    @DisplayName("Validates ThreadPoolExecutor parameters and verifies core -> queue -> max -> reject expansion order")
    void shouldExpandThreadPoolInExpectedOrderAndTriggerRejection() throws Exception {
        ThreadPoolExecutor.AbortPolicy abortPolicy = new ThreadPoolExecutor.AbortPolicy();
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(0, 2, 2, Duration.ofSeconds(10), "portal-async",
                        abortPolicy));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(3, 2, 2, Duration.ofSeconds(10), "portal-async",
                        abortPolicy));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(2, 4, 0, Duration.ofSeconds(10), "portal-async",
                        abortPolicy));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(2, 4, 2, Duration.ofSeconds(-1), "portal-async",
                        abortPolicy));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(2, 4, 2, Duration.ofSeconds(10), "   ", abortPolicy));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncConfig.createOrderAsyncExecutor(2, 4, 2, Duration.ofSeconds(10), "portal-async", null));

        ThreadPoolExecutor pool = AsyncConfig.createOrderAsyncExecutor(
                2, 4, 2, Duration.ofSeconds(30), "portal-async", abortPolicy);
        CountDownLatch runningLatch = new CountDownLatch(4);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        Set<String> workerNames = ConcurrentHashMap.newKeySet();

        try {
            // Bắn 6 task: 2 vào core, 2 vào queue, 2 mở rộng lên max = 4
            for (int i = 0; i < 6; i++) {
                pool.execute(() -> {
                    workerNames.add(Thread.currentThread().getName());
                    runningLatch.countDown();
                    try {
                        releaseLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            assertTrue(runningLatch.await(5, TimeUnit.SECONDS));
            assertEquals(4, pool.getPoolSize());
            assertEquals(2, pool.getQueue().size());
            assertTrue(workerNames.stream().allMatch(name -> name.startsWith("portal-async-")));

            // Task thứ 7 vượt cả maxPoolSize lẫn queueCapacity -> kích hoạt AbortPolicy
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
        } finally {
            releaseLatch.countDown();
            assertTrue(AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2)));
        }
    }

    @Test
    @DisplayName("Propagates SLF4J MDC traceId to worker threads and clears it after task finishes")
    void shouldPropagateAndClearMdcContextAcrossPooledThreads() throws Exception {
        ThreadPoolExecutor singleThreadPool = AsyncConfig.createOrderAsyncExecutor(
                1, 1, 4, Duration.ofSeconds(30), "portal-mdc", new ThreadPoolExecutor.AbortPolicy());
        try {
            AtomicReference<String> firstTrace = new AtomicReference<>();
            AtomicReference<String> secondTrace = new AtomicReference<>();
            CountDownLatch firstDone = new CountDownLatch(1);
            CountDownLatch secondDone = new CountDownLatch(1);

            MDC.put("traceId", "trace-order-001");
            singleThreadPool.execute(AsyncConfig.wrapWithMdc(() -> {
                firstTrace.set(MDC.get("traceId"));
                firstDone.countDown();
            }));
            assertTrue(firstDone.await(5, TimeUnit.SECONDS));

            // Xóa MDC ở caller thread và bắn task mới để chứng minh worker thread không rò rỉ traceId cũ
            MDC.clear();
            singleThreadPool.execute(AsyncConfig.wrapWithMdc(() -> {
                secondTrace.set(MDC.get("traceId"));
                secondDone.countDown();
            }));
            assertTrue(secondDone.await(5, TimeUnit.SECONDS));

            assertEquals("trace-order-001", firstTrace.get());
            assertNull(secondTrace.get());

            // Mô phỏng CallerRunsPolicy chạy trên chính HTTP thread: phải khôi phục lại MDC cũ sau khi task xong
            MDC.put("traceId", "task-trace-002");
            Runnable wrapped = AsyncConfig.wrapWithMdc(() -> assertEquals("task-trace-002", MDC.get("traceId")));
            MDC.put("traceId", "http-caller-trace");
            wrapped.run();
            assertEquals("http-caller-trace", MDC.get("traceId"));
        } finally {
            MDC.clear();
            AsyncConfig.shutdownGracefully(singleThreadPool, Duration.ofSeconds(2));
        }
    }

    @Test
    @DisplayName("Isolates failures between audit writing and notification sending and handles pool rejection safely")
    void shouldIsolateTaskFailuresAndHandleRejectedExecution() throws Exception {
        ThreadPoolExecutor pool = AsyncConfig.createOrderAsyncExecutor(
                2, 2, 4, Duration.ofSeconds(30), "portal-dispatch", new ThreadPoolExecutor.AbortPolicy());
        try {
            CountDownLatch notificationDone = new CountDownLatch(1);
            OrderAuditWriter failingAuditWriter = event -> {
                throw new RuntimeException("Mongo timeout");
            };
            OrderNotificationSender workingNotifier = event -> notificationDone.countDown();

            OrderPostProcessDispatcher dispatcher = new OrderPostProcessDispatcher(pool, failingAuditWriter,
                    workingNotifier);
            OrderCreatedEvent sampleEvent = new OrderCreatedEvent(
                    101L, "ORD-20261214-000101", 10L, "Nguyen Van A",
                    new BigDecimal("1500000.00"), "customer1", "ROLE_CUSTOMER",
                    "127.0.0.1", "trace-101", Instant.now());

            assertThrows(IllegalArgumentException.class, () -> dispatcher.dispatchOrderCreated(null));

            // Lỗi ở auditWriter không được làm gián đoạn notificationSender
            dispatcher.dispatchOrderCreated(sampleEvent);
            assertTrue(notificationDone.await(5, TimeUnit.SECONDS));

            // Khi pool đã tắt (ném RejectedExecutionException), dispatcher chỉ log lỗi chứ không làm sập caller
            pool.shutdownNow();
            assertDoesNotThrow(() -> dispatcher.dispatchOrderCreated(sampleEvent));
        } finally {
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    @Test
    @DisplayName("Graceful shutdown waits for in-flight tasks and force-stops stuck tasks after timeout")
    void shouldShutdownGracefullyAndForceStopStuckTasksOnTimeout() throws Exception {
        // Case A: Task chạy nhanh hoàn tất trong hạn -> shutdownGracefully trả true
        ThreadPoolExecutor fastPool = AsyncConfig.createOrderAsyncExecutor(
                1, 1, 2, Duration.ofSeconds(30), "portal-fast", new ThreadPoolExecutor.AbortPolicy());
        CountDownLatch fastStarted = new CountDownLatch(1);
        AtomicBoolean fastCompleted = new AtomicBoolean(false);
        fastPool.execute(() -> {
            fastStarted.countDown();
            try {
                Thread.sleep(50);
                fastCompleted.set(true);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(fastStarted.await(5, TimeUnit.SECONDS));
        assertTrue(AsyncConfig.shutdownGracefully(fastPool, Duration.ofSeconds(2)));
        assertTrue(fastCompleted.get());

        // Case B: Task bị treo quá timeout -> trả false và nhận tín hiệu interrupt từ shutdownNow()
        ThreadPoolExecutor stuckPool = AsyncConfig.createOrderAsyncExecutor(
                1, 1, 2, Duration.ofSeconds(30), "portal-stuck", new ThreadPoolExecutor.AbortPolicy());
        CountDownLatch stuckStarted = new CountDownLatch(1);
        CountDownLatch interruptedLatch = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean(false);
        stuckPool.execute(() -> {
            stuckStarted.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException ex) {
                wasInterrupted.set(true);
                Thread.currentThread().interrupt();
                interruptedLatch.countDown();
            }
        });
        assertTrue(stuckStarted.await(5, TimeUnit.SECONDS));
        assertFalse(AsyncConfig.shutdownGracefully(stuckPool, Duration.ofMillis(100)));
        assertTrue(interruptedLatch.await(2, TimeUnit.SECONDS));
        assertTrue(wasInterrupted.get());
    }
}
