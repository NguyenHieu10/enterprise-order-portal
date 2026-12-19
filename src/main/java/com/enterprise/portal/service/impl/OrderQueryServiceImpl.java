package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.service.OrderMapper;
import com.enterprise.portal.service.OrderQueryService;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only {@link OrderQueryService} preventing N+1 queries and Hibernate in-memory pagination.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderQueryServiceImpl implements OrderQueryService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("id", "createdAt", "totalAmount");

    private final OrderRepository orderRepository;
    private final OrderMapper orderMapper;

    @Override
    public PageResponse<OrderResponse> searchOrders(OrderSearchRequest request) {
        OrderSearchRequest safeRequest = request != null
                ? request
                : new OrderSearchRequest(null, null, null, null, null, null, null, null);

        if (safeRequest.customerId() != null && safeRequest.customerId() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "customerId must be positive");
        }
        if (safeRequest.fromDate() != null
                && safeRequest.toDate() != null
                && safeRequest.fromDate().isAfter(safeRequest.toDate())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "fromDate must be before or equal to toDate");
        }

        Pageable pageable = buildPageable(safeRequest);
        Page<Long> idPage = orderRepository.findOrderIds(safeRequest, pageable);

        // Short-circuit trang rỗng để không bắn SQL lỗi cú pháp WHERE id IN () mà vẫn giữ đủ metadata phân trang
        if (idPage.isEmpty()) {
            return toPageResponse(List.of(), idPage);
        }

        // Bước 2: Fetch đầy đủ Order + OrderItem cho đúng các ID trang hiện tại rồi khôi phục đúng thứ tự sort của Bước 1
        Map<Long, Order> ordersById = orderRepository.findAllWithItemsByIds(idPage.getContent()).stream()
                .collect(Collectors.toMap(Order::getId, Function.identity(), (existing, replacement) -> existing));
        List<OrderResponse> orderedItems = idPage.getContent().stream()
                .map(ordersById::get)
                .filter(Objects::nonNull)
                .map(orderMapper::toResponse)
                .toList();

        return toPageResponse(orderedItems, idPage);
    }

    @Override
    public OrderResponse getById(Long id) {
        if (id == null || id <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order id must be positive");
        }
        Order order = orderRepository.findWithItemsById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND, "Order not found with id: " + id));
        return orderMapper.toResponse(order);
    }

    @Override
    public OrderResponse getByOrderCode(String orderCode) {
        if (orderCode == null || orderCode.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order code must not be blank");
        }
        String normalizedCode = orderCode.strip();
        Order order = orderRepository.findByOrderCode(normalizedCode)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.ORDER_NOT_FOUND, "Order not found with code: " + normalizedCode));
        return orderMapper.toResponse(order);
    }

    private static PageResponse<OrderResponse> toPageResponse(List<OrderResponse> items, Page<Long> idPage) {
        return new PageResponse<>(
                items,
                idPage.getNumber(),
                idPage.getSize(),
                idPage.getTotalElements(),
                idPage.getTotalPages(),
                idPage.hasNext(),
                idPage.hasPrevious());
    }

    private static Pageable buildPageable(OrderSearchRequest request) {
        int page = Math.max(0, request.resolvedPage());
        int size = Math.min(MAX_PAGE_SIZE, Math.max(1, request.resolvedSize()));

        String sortBy = (request.sortBy() == null || request.sortBy().isBlank())
                ? OrderSearchRequest.DEFAULT_SORT_BY
                : request.sortBy().strip();
        if (!ALLOWED_SORT_FIELDS.contains(sortBy)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Unsupported sort field: " + sortBy);
        }

        Sort.Direction direction = resolveSortDirection(request.sortDir());
        // Nối thêm cột khóa chính id làm tie-breaker để tránh lặp/sót đơn hàng khi chuyển trang
        Sort sort = "id".equals(sortBy)
                ? Sort.by(direction, "id")
                : Sort.by(direction, sortBy).and(Sort.by(direction, "id"));
        return PageRequest.of(page, size, sort);
    }

    private static Sort.Direction resolveSortDirection(String rawDir) {
        if (rawDir == null || rawDir.isBlank()) {
            return Sort.Direction.DESC;
        }
        String normalized = rawDir.strip().toLowerCase(Locale.ROOT);
        if ("asc".equals(normalized)) {
            return Sort.Direction.ASC;
        }
        if ("desc".equals(normalized)) {
            return Sort.Direction.DESC;
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Invalid sortDir: must be 'asc' or 'desc'");
    }
}
