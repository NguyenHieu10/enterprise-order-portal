package com.enterprise.portal.aop;

import com.enterprise.portal.util.TraceIdFilter;
import java.util.concurrent.TimeUnit;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * AOP aspect that times {@link LogExecutionTime}-annotated methods and flags slow executions.
 */
@Aspect
@Component
@Order(2)
public class ExecutionTimeAspect {

    private static final Logger log = LoggerFactory.getLogger(ExecutionTimeAspect.class);

    @Around("@annotation(logExecutionTime)")
    public Object measureExecutionTime(
            ProceedingJoinPoint joinPoint,
            LogExecutionTime logExecutionTime)
            throws Throwable {
        long startNanos = System.nanoTime();
        String outcome = "FAILED";
        try {
            Object result = joinPoint.proceed();
            outcome = "SUCCESS";
            return result;
        } finally {
            // Ghi log trong finally để các method chạy chậm rồi ném lỗi vẫn được cảnh báo mà không nuốt exception gốc
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            long thresholdMs = Math.max(0L, logExecutionTime.warnThresholdMs());
            String operation = resolveOperation(joinPoint, logExecutionTime);
            String traceId = MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY);
            if (elapsedMs >= thresholdMs) {
                log.warn("Slow execution: operation={}, elapsedMs={}, thresholdMs={}, outcome={}, traceId={}",
                        operation, elapsedMs, thresholdMs, outcome, traceId);
            } else {
                log.debug("Execution completed: operation={}, elapsedMs={}, thresholdMs={}, outcome={}, traceId={}",
                        operation, elapsedMs, thresholdMs, outcome, traceId);
            }
        }
    }

    private static String resolveOperation(ProceedingJoinPoint joinPoint, LogExecutionTime annotation) {
        if (annotation.operation() != null && !annotation.operation().isBlank()) {
            return annotation.operation().strip();
        }
        String className = joinPoint.getSignature().getDeclaringType().getSimpleName();
        return className + "#" + joinPoint.getSignature().getName();
    }
}
