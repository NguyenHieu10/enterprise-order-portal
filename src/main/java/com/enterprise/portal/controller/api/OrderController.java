package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.LogExecutionTime;
import com.enterprise.portal.aop.RateLimit;
import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.service.OrderQueryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST read endpoints for querying customer orders and line items.
 */
@RestController
@RequestMapping("/api/v1/orders")
@PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
@RequiredArgsConstructor
public class OrderController {

    private final OrderQueryService orderQueryService;

    @GetMapping
    @RateLimit(maxRequests = 60, windowSeconds = 60, key = "orders.list", keyBy = RateLimit.KeyStrategy.IP)
    @LogExecutionTime(warnThresholdMs = 300, operation = "orders.search")
    public ApiResponse<PageResponse<OrderResponse>> searchOrders(@Valid @ModelAttribute OrderSearchRequest request) {
        return ApiResponse.ok(orderQueryService.searchOrders(request));
    }

    @GetMapping("/{id}")
    @LogExecutionTime(warnThresholdMs = 200, operation = "orders.detail")
    public ApiResponse<OrderResponse> getOrder(@PathVariable Long id) {
        return ApiResponse.ok(orderQueryService.getById(id));
    }

    @GetMapping("/code/{orderCode}")
    @LogExecutionTime(warnThresholdMs = 200, operation = "orders.detailByCode")
    public ApiResponse<OrderResponse> getOrderByCode(@PathVariable String orderCode) {
        return ApiResponse.ok(orderQueryService.getByOrderCode(orderCode));
    }
}
