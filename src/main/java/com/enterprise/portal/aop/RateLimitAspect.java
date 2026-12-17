package com.enterprise.portal.aop;

import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.RedisKeys;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.time.Duration;
import java.util.regex.Pattern;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * AOP aspect enforcing {@link RateLimit} before method execution and translating breaches to HTTP 429.
 */
@Aspect
@Component
@Order(1)
public class RateLimitAspect {

    private static final int MAX_SEGMENT_LENGTH = 64;
    private static final Pattern UNSAFE_SEGMENT_CHARS = Pattern.compile("[^A-Za-z0-9._-]+");
    private final RateLimitStore rateLimitStore;

    public RateLimitAspect(RateLimitStore rateLimitStore) {
        if (rateLimitStore == null) {
            throw new IllegalArgumentException("rateLimitStore must not be null");
        }
        this.rateLimitStore = rateLimitStore;
    }

    @Around("@annotation(rateLimit)")
    public Object enforceRateLimit(
            ProceedingJoinPoint joinPoint,
            RateLimit rateLimit)
            throws Throwable {
        if (rateLimit.maxRequests() <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        if (rateLimit.windowSeconds() <= 0) {
            throw new IllegalArgumentException("windowSeconds must be positive");
        }

        String endpointKey = resolveEndpointKey(joinPoint, rateLimit);
        String clientKey = resolveClientKey(rateLimit.keyBy());
        String redisKey = RedisKeys.rateLimitKey(endpointKey, clientKey);

        boolean allowed = this.rateLimitStore.tryAcquire(
                redisKey,
                rateLimit.maxRequests(),
                Duration.ofSeconds(rateLimit.windowSeconds()));
        if (!allowed) {
            // Không ghi log tại đây để tránh log-and-rethrow; GlobalExceptionHandler sẽ log WARN tập trung 1 lần
            throw new BusinessException(
                    ErrorCode.RATE_LIMIT_EXCEEDED,
                    "Rate limit exceeded for endpoint '" + endpointKey + "'");
        }
        return joinPoint.proceed();
    }

    private static String resolveEndpointKey(ProceedingJoinPoint joinPoint, RateLimit rateLimit) {
        if (rateLimit.key() != null && !rateLimit.key().isBlank()) {
            return sanitizeSegment(rateLimit.key());
        }
        String className = joinPoint.getSignature().getDeclaringType().getSimpleName();
        return sanitizeSegment(className + "." + joinPoint.getSignature().getName());
    }

    private static String resolveClientKey(RateLimit.KeyStrategy strategy) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return "system";
        }
        HttpServletRequest request = servletAttributes.getRequest();
        if (strategy == RateLimit.KeyStrategy.USER_OR_IP) {
            Principal principal = request.getUserPrincipal();
            if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
                return "user-" + sanitizeSegment(principal.getName());
            }
        }
        return "ip-" + sanitizeSegment(extractClientIp(request));
    }

    private static String extractClientIp(HttpServletRequest request) {
        // Giả định ứng dụng chạy sau Reverse Proxy tin cậy (Nginx đã ghi đè X-Forwarded-For) để tránh IP spoofing
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int commaIndex = forwardedFor.indexOf(',');
            String firstHop = commaIndex >= 0 ? forwardedFor.substring(0, commaIndex) : forwardedFor;
            if (!firstHop.isBlank()) {
                return firstHop;
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr;
    }

    private static String sanitizeSegment(String raw) {
        // Thay mọi ký tự lạ/khoảng trắng/dấu ':' (IPv6) thành '_' để không làm vỡ RedisKeys.rateLimitKey()
        String cleaned = UNSAFE_SEGMENT_CHARS.matcher(raw.strip()).replaceAll("_");
        if (cleaned.length() > MAX_SEGMENT_LENGTH) {
            cleaned = cleaned.substring(0, MAX_SEGMENT_LENGTH);
        }
        return cleaned.isBlank() ? "unknown" : cleaned;
    }
}
