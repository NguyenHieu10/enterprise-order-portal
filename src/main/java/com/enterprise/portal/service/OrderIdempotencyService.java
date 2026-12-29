package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.RedisKeys;
import com.enterprise.portal.util.TraceIdFilter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Coordinates idempotent order placement using Redis {@code SET NX EX}, canonical payload hashing,
 * and cached response replay before opening any MySQL transaction.
 */
@Service
@RequiredArgsConstructor
public class OrderIdempotencyService {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final Duration IN_PROGRESS_LOCK_TTL = Duration.ofSeconds(30);

    private static final Logger log = LoggerFactory.getLogger(OrderIdempotencyService.class);
    private static final Pattern VALID_IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    private final OrderIdempotencyStore idempotencyStore;
    private final OrderService orderService;

    /**
     * Executes order placement idempotently for the given user-scoped {@code Idempotency-Key}.
     */
    public OrderResponse placeOrderIdempotently(
            String idempotencyKey,
            PlaceOrderRequest request,
            Long customerId,
            String customerName) {
        // Không đặt @Transactional ở đây để mọi thao tác Redis hoàn tất ngoài kết nối HikariCP của MySQL
        String validatedKey = validateIdempotencyKey(idempotencyKey);
        validateOrderInput(request, customerId, customerName);

        // Gắn customerId vào phạm vi key để cô lập tuyệt đối giữa các khách hàng, chống Cross-User Replay
        String scopedKey = customerId + ":" + validatedKey;
        String requestHash = computeCanonicalRequestHash(customerId, request.items());

        // khóa tạm 30s (IN_PROGRESS) để chặn 2 request trùng key chạy song song trước khi MySQL commit
        boolean acquired = idempotencyStore.tryAcquire(
                scopedKey,
                IdempotencyRecord.inProgress(requestHash),
                IN_PROGRESS_LOCK_TTL);
        if (!acquired) {
            return resolveExistingRecord(scopedKey, requestHash);
        }

        OrderResponse created;
        try {
            created = orderService.placeOrder(request, customerId, customerName);
        } catch (RuntimeException ex) {
            // Giải phóng khóa IN_PROGRESS khi đặt đơn thất bại để khách retry an toàn bằng cùng key
            releaseSafely(scopedKey, customerId);
            throw ex;
        }

        saveCompletedSafely(scopedKey, requestHash, created, customerId);
        return created;
    }

    private OrderResponse resolveExistingRecord(String scopedKey, String requestHash) {
        // key vừa tồn tại lúc tryAcquire nhưng vừa hết TTL hoặc vừa bị release -> báo client thử lại
        IdempotencyRecord existing = idempotencyStore.find(scopedKey)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.DUPLICATE_IDEMPOTENCY_KEY,
                        "Order request with this Idempotency-Key is currently being processed; please retry"));

        // Ưu tiên kiểm tra xung đột payload trước IN_PROGRESS để client biết cần đổi key thay vì retry vô ích
        if (!requestHash.equals(existing.requestHash())) {
            throw new BusinessException(
                    ErrorCode.DUPLICATE_IDEMPOTENCY_KEY,
                    "Idempotency-Key was already used with a different payload");
        }
        if (existing.status() != IdempotencyRecord.Status.COMPLETED) {
            throw new BusinessException(
                    ErrorCode.DUPLICATE_IDEMPOTENCY_KEY,
                    "Order request with this Idempotency-Key is already in progress");
        }
        if (existing.response() == null) {
            throw new BusinessException(
                    ErrorCode.DUPLICATE_IDEMPOTENCY_KEY,
                    "Cached idempotent order response is unavailable");
        }
        return existing.response();
    }

    private void releaseSafely(String scopedKey, Long customerId) {
        try {
            idempotencyStore.release(scopedKey);
        } catch (RuntimeException releaseEx) {
            // Không để lỗi Redis lúc release che mất exception nghiệp vụ gốc từ luồng đặt đơn
            log.warn("Failed to release in-progress idempotency key: customerId={}, traceId={}",
                    customerId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), releaseEx);
        }
    }

    private void saveCompletedSafely(
            String scopedKey,
            String requestHash,
            OrderResponse created,
            Long customerId) {
        try {
            idempotencyStore.saveCompleted(
                    scopedKey,
                    IdempotencyRecord.completed(requestHash, created),
                    RedisKeys.ORDER_IDEMPOTENCY_TTL);
        } catch (RuntimeException ex) {
            // MySQL đã commit đơn thành công nên chỉ log ERROR và vẫn trả kết quả để client không gửi lại đơn trùng
            log.error(
                    "Failed to save completed idempotency record after MySQL commit: orderId={}, customerId={}, traceId={}",
                    created.id(), customerId, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex);
        }
    }

    private static String validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || !VALID_IDEMPOTENCY_KEY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "Idempotency-Key header is required and must be 8-64 characters matching [A-Za-z0-9._-]");
        }
        return idempotencyKey;
    }

    private static void validateOrderInput(PlaceOrderRequest request, Long customerId, String customerName) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order must contain at least one item");
        }
        if (customerId == null || customerId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "customerId must be positive");
        }
        if (customerName == null || customerName.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "customerName must not be blank");
        }
    }

    private static String computeCanonicalRequestHash(Long customerId, List<OrderItemRequest> items) {
        // Gom trùng và sắp xếp productId tăng dần để [A:2, B:1] và [B:1, A:2] luôn sinh ra cùng một dấu vân tay SHA-256
        Map<Long, Integer> sortedItems = new TreeMap<>();
        for (OrderItemRequest item : items) {
            if (item == null || item.productId() == null || item.productId() <= 0) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Product ID must be positive");
            }
            if (item.quantity() == null || item.quantity() <= 0) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Quantity must be positive");
            }
            try {
                sortedItems.merge(item.productId(), item.quantity(), Math::addExact);
            } catch (ArithmeticException ex) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Total quantity exceeds maximum limit", ex);
            }
        }

        StringBuilder canonical = new StringBuilder();
        canonical.append(customerId).append('|');
        boolean first = true;
        for (Map.Entry<Long, Integer> entry : sortedItems.entrySet()) {
            if (!first) {
                canonical.append(';');
            }
            canonical.append(entry.getKey()).append(':').append(entry.getValue());
            first = false;
        }

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", ex);
        }
    }
}
