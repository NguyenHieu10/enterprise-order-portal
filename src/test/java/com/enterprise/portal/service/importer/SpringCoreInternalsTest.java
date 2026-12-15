package com.enterprise.portal.service.importer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * Spring Core verification tests covering Bean Lifecycle, Singleton vs Prototype scope with ObjectProvider,
 * Constructor Injection, JDK Dynamic Proxy vs CGLIB Proxy, and AOP self-invocation behavior.
 */
class SpringCoreInternalsTest {

    @Test
    @DisplayName("Executes Spring Bean Lifecycle in exact order: Constructor -> BeforeInit -> PostConstruct -> AfterInit -> PreDestroy")
    void shouldExecuteBeanLifecycleInExpectedOrder() {
        ProductBatchImportService service;
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(
                    LifecycleTrackingPostProcessor.class,
                    DefaultProductCsvRowValidator.class,
                    ProductImportContext.class,
                    ProductBatchImportService.class);
            context.refresh();

            service = context.getBean(ProductBatchImportService.class);
            assertEquals(
                    List.of("CONSTRUCTOR", "BEFORE_INIT", "POST_CONSTRUCT", "AFTER_INIT"),
                    service.getLifecycleEvents());
        }

        // Ra khỏi try-with-resources, Spring tự gọi context.close() và kích hoạt @PreDestroy trên Singleton Bean
        assertEquals(
                List.of("CONSTRUCTOR", "BEFORE_INIT", "POST_CONSTRUCT", "AFTER_INIT", "PRE_DESTROY"),
                service.getLifecycleEvents());
    }

    @Test
    @DisplayName("Isolates Prototype ProductImportContext per import call via ObjectProvider inside Singleton service")
    void shouldIsolatePrototypeContextAcrossCallsUsingObjectProvider() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(
                DefaultProductCsvRowValidator.class,
                ProductImportContext.class,
                ProductBatchImportService.class)) {

            ProductBatchImportService firstRef = context.getBean(ProductBatchImportService.class);
            ProductBatchImportService secondRef = context.getBean(ProductBatchImportService.class);
            assertSame(firstRef, secondRef);

            assertThrows(IllegalArgumentException.class, () -> firstRef.importRows(null));

            // Lô 1: 1 hợp lệ, 1 dòng trắng, 1 sai số cột, 1 lỗi số, 1 giá âm, 1 name rỗng
            ProductImportSummary batch1 = firstRef.importRows(Arrays.asList(
                    "SKU-001,Laptop Pro,TECH,25000000.00,10",
                    "   ",
                    "SKU-002,Mouse,TECH,500000",
                    "SKU-003,Keyboard,TECH,abc,5",
                    "SKU-004,Monitor,TECH,-100,2",
                    "SKU-005,   ,TECH,1000,5"));

            // Lô 2: 2 dòng hợp lệ (kể cả giá 0đ) -> phải độc lập hoàn toàn với Lô 1
            ProductImportSummary batch2 = firstRef.importRows(List.of(
                    "SKU-010,Gift Item,PROMO,0.00,50",
                    "SKU-011,Headset,TECH,1200000.00,8"));

            assertNotEquals(batch1.batchId(), batch2.batchId());
            assertEquals(6, batch1.totalRows());
            assertEquals(1, batch1.successCount());
            assertEquals(5, batch1.failureCount());
            assertEquals(5, batch1.errors().size());

            assertEquals(2, batch2.totalRows());
            assertEquals(2, batch2.successCount());
            assertEquals(0, batch2.failureCount());
            assertTrue(batch2.errors().isEmpty());

            assertThrows(UnsupportedOperationException.class, () -> batch1.errors().add("hack"));
        }
    }

    @Test
    @DisplayName("Creates JDK Dynamic Proxy for interface when proxyTargetClass=false and CGLIB Proxy when proxyTargetClass=true")
    void shouldDistinguishJdkDynamicProxyAndCglibProxy() {
        AtomicInteger adviceCalls = new AtomicInteger();
        MethodInterceptor countingAdvice = invocation -> {
            adviceCalls.incrementAndGet();
            return invocation.proceed();
        };
        // 1. Có interface + proxyTargetClass=false -> JDK Dynamic Proxy (chỉ implement interface, không kế thừa class thật)
        ProxyFactory jdkFactory = new ProxyFactory(new DefaultProductCsvRowValidator());
        jdkFactory.setProxyTargetClass(false);
        jdkFactory.addAdvice(countingAdvice);
        ProductCsvRowValidator jdkProxy = (ProductCsvRowValidator) jdkFactory.getProxy();

        assertTrue(AopUtils.isJdkDynamicProxy(jdkProxy));
        assertFalse(AopUtils.isCglibProxy(jdkProxy));
        assertTrue(Proxy.isProxyClass(jdkProxy.getClass()));
        assertFalse(jdkProxy instanceof DefaultProductCsvRowValidator);
        assertTrue(jdkProxy.isValidRow("SKU-1", BigDecimal.TEN, 5));
        assertEquals(1, adviceCalls.get());

        // 2. proxyTargetClass=true (mặc định của Spring Boot) -> CGLIB Proxy (tạo subclass kế thừa class thật)
        ProxyFactory cglibFactory = new ProxyFactory(new DefaultProductCsvRowValidator());
        cglibFactory.setProxyTargetClass(true);
        cglibFactory.addAdvice(countingAdvice);
        Object cglibProxy = cglibFactory.getProxy();

        assertTrue(AopUtils.isCglibProxy(cglibProxy));
        assertFalse(AopUtils.isJdkDynamicProxy(cglibProxy));
        assertTrue(cglibProxy instanceof DefaultProductCsvRowValidator);
        assertTrue(((ProductCsvRowValidator) cglibProxy).isValidRow("SKU-2", BigDecimal.ONE, 1));
        assertEquals(2, adviceCalls.get());

        // 3. Class không implement interface -> kể cả proxyTargetClass=false, Spring vẫn tự fallback sang CGLIB
        ProxyFactory noInterfaceFactory = new ProxyFactory(new NoInterfaceTarget());
        noInterfaceFactory.setProxyTargetClass(false);
        noInterfaceFactory.addAdvice(countingAdvice);
        NoInterfaceTarget fallbackProxy = (NoInterfaceTarget) noInterfaceFactory.getProxy();

        assertTrue(AopUtils.isCglibProxy(fallbackProxy));
        assertEquals("ok", fallbackProxy.ping());
        assertEquals(3, adviceCalls.get());
    }

    @Test
    @DisplayName("Demonstrates that internal self-invocation bypasses Spring AOP Proxy advice")
    void shouldDemonstrateSelfInvocationBypassingProxy() {
        AtomicInteger adviceCount = new AtomicInteger();
        ProxyFactory factory = new ProxyFactory(new SelfInvocationTarget());
        factory.setProxyTargetClass(true);
        factory.addAdvice((MethodInterceptor) invocation -> {
            adviceCount.incrementAndGet();
            return invocation.proceed();
        });

        SelfInvocationTarget proxy = (SelfInvocationTarget) factory.getProxy();

        // Gọi outer() đi qua Proxy (+1), nhưng bên trong this.inner() gọi thẳng object thật -> bỏ qua Proxy
        assertEquals("inner-result", proxy.outer());
        assertEquals(1, adviceCount.get());

        // Gọi inner() từ bên ngoài đi qua Proxy -> advice chạy (+1 -> tổng 2)
        assertEquals("inner-result", proxy.inner());
        assertEquals(2, adviceCount.get());
    }

    static class LifecycleTrackingPostProcessor implements BeanPostProcessor {

        @Override
        public Object postProcessBeforeInitialization(Object bean, String beanName) {
            if (bean instanceof ProductBatchImportService service) {
                service.recordLifecycleEvent("BEFORE_INIT");
            }
            // Luôn trả về bean để không cắt đứt chuỗi BeanPostProcessor phía sau của Spring
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof ProductBatchImportService service) {
                service.recordLifecycleEvent("AFTER_INIT");
            }
            return bean;
        }
    }

    static class NoInterfaceTarget {

        public String ping() {
            return "ok";
        }
    }

    static class SelfInvocationTarget {

        public String outer() {
            return this.inner();
        }

        public String inner() {
            return "inner-result";
        }
    }
}
