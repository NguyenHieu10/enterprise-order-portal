package com.enterprise.portal.config;

import com.enterprise.portal.aop.InMemoryRateLimitStore;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/**
 * Clears {@link InMemoryRateLimitStore} around each Spring test method so shared cached
 * {@code ApplicationContext} instances do not leak IP rate-limit buckets across unrelated tests.
 */
public class RateLimitResetTestExecutionListener extends AbstractTestExecutionListener {

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void beforeTestMethod(TestContext testContext) {
        clearIfPresent(testContext);
    }

    @Override
    public void afterTestMethod(TestContext testContext) {
        clearIfPresent(testContext);
    }

    private static void clearIfPresent(TestContext testContext) {
        if (!testContext.hasApplicationContext()) {
            return;
        }
        ApplicationContext context = testContext.getApplicationContext();
        context.getBeansOfType(InMemoryRateLimitStore.class)
                .values()
                .forEach(InMemoryRateLimitStore::clear);
    }
}
