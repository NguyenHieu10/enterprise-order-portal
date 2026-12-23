package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.LogExecutionTime;
import com.enterprise.portal.aop.RateLimit;
import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.service.OrderQueryService;
import com.enterprise.portal.service.OrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for placing customer orders idempotently, managing status transitions and atomic cancellations,
 * and querying backoffice order records.
 */
@RestController
@RequestMapping("/api/v1/orders")
@RequiredArgsConstructor
public class OrderController {

    private final OrderQueryService orderQueryService;
    private final OrderService orderService;
    private final OrderIdempotencyService orderIdempotencyService;

    @PostMapping
    @PreAuthorize("hasAnyRole('CUSTOMER', 'STAFF', 'ADMIN')")
    @RateLimit(maxRequests = 30, windowSeconds = 60, key = "orders.place", keyBy = RateLimit.KeyStrategy.USER_OR_IP)
    @LogExecutionTime(warnThresholdMs = 500, operation = "orders.place")
    public ResponseEntity<ApiResponse<OrderResponse>> placeOrder(
            @RequestHeader(name = OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, required = false)
            String idempotencyKey,
            @Valid @RequestBody PlaceOrderRequest request,
            @AuthenticationPrincipal PortalUserDetails principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        // JWT stateless không mang fullName nên fallback về username khi fullName rỗng
        String customerName = !principal.getFullName().isBlank()
                ? principal.getFullName()
                : principal.getUsername();
        OrderResponse created = orderIdempotencyService.placeOrderIdempotently(
                idempotencyKey,
                request,
                principal.getUserId(),
                customerName);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(created, "Order placed successfully"));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @RateLimit(maxRequests = 60, windowSeconds = 60, key = "orders.list", keyBy = RateLimit.KeyStrategy.IP)
    @LogExecutionTime(warnThresholdMs = 300, operation = "orders.search")
    public ApiResponse<PageResponse<OrderResponse>> searchOrders(@Valid @ModelAttribute OrderSearchRequest request) {
        return ApiResponse.ok(orderQueryService.searchOrders(request));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 200, operation = "orders.detail")
    public ApiResponse<OrderResponse> getOrder(@PathVariable Long id) {
        return ApiResponse.ok(orderQueryService.getById(id));
    }

    @GetMapping("/code/{orderCode}")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 200, operation = "orders.detailByCode")
    public ApiResponse<OrderResponse> getOrderByCode(@PathVariable String orderCode) {
        return ApiResponse.ok(orderQueryService.getByOrderCode(orderCode));
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "orders.updateStatus")
    public ApiResponse<OrderResponse> updateOrderStatus(
            @PathVariable Long id,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            @AuthenticationPrincipal PortalUserDetails principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String actorRole = String.join(",", principal.getRoleCodes());
        OrderResponse updated = orderService.updateOrderStatus(id, request, principal.getUsername(), actorRole);
        return ApiResponse.ok(updated, "Order status updated successfully");
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'STAFF', 'ADMIN')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "orders.cancel")
    public ApiResponse<OrderResponse> cancelOrder(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) CancelOrderRequest request,
            @AuthenticationPrincipal PortalUserDetails principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        boolean privilegedActor = principal.getRoleCodes().contains(Role.ROLE_ADMIN)
                || principal.getRoleCodes().contains(Role.ROLE_STAFF);
        String actorRole = String.join(",", principal.getRoleCodes());
        OrderResponse cancelled = orderService.cancelOrder(
                id,
                request,
                principal.getUserId(),
                principal.getUsername(),
                actorRole,
                privilegedActor);
        return ApiResponse.ok(cancelled, "Order cancelled successfully");
    }
}
