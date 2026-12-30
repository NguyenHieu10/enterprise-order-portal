package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.LogExecutionTime;
import com.enterprise.portal.aop.RateLimit;
import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.ProductSearchRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.ProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for catalog product management, search, and stock adjustments.
 */
@RestController
@RequestMapping("/api/v1/products")
@Tag(name = "Products", description = "Catalog product search, CRUD, Redis Cache-Aside detail lookup, and atomic stock adjustments")
@RequiredArgsConstructor
public class ProductController {

    private final ProductService productService;

    @GetMapping
    @RateLimit(maxRequests = 60, windowSeconds = 60, key = "products.list", keyBy = RateLimit.KeyStrategy.IP)
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.search")
    @Operation(summary = "Search and paginate products")
    public ApiResponse<PageResponse<ProductResponse>> searchProducts(@Valid @ModelAttribute ProductSearchRequest request) {
        return ApiResponse.ok(productService.search(request));
    }

    @GetMapping("/{id}")
    @LogExecutionTime(warnThresholdMs = 200, operation = "products.detail")
    @Operation(summary = "Get product detail by ID", description = "Served via Redis Cache-Aside with anti-penetration, TTL jitter, and single-flight protection.")
    public ApiResponse<ProductResponse> getProduct(@PathVariable Long id) {
        return ApiResponse.ok(productService.getById(id));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @RateLimit(maxRequests = 20, windowSeconds = 60, key = "products.create", keyBy = RateLimit.KeyStrategy.USER_OR_IP)
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.create")
    @Operation(summary = "Create a new product")
    public ResponseEntity<ApiResponse<ProductResponse>> createProduct(@Valid @RequestBody CreateProductRequest request) {
        ProductResponse created = productService.create(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(created, "Product created successfully"));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.update")
    @Operation(summary = "Update product metadata")
    public ApiResponse<ProductResponse> updateProduct(
            @PathVariable Long id,
            @Valid @RequestBody UpdateProductRequest request,
            @AuthenticationPrincipal PortalUserDetails principal) {
        boolean adminActor = principal != null && principal.getRoleCodes().contains(Role.ROLE_ADMIN);
        return ApiResponse.ok(productService.update(id, request, adminActor), "Product updated successfully");
    }

    @PatchMapping("/{id}/stock")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @RateLimit(maxRequests = 30, windowSeconds = 60, key = "products.adjustStock", keyBy = RateLimit.KeyStrategy.USER_OR_IP)
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.adjustStock")
    @Operation(summary = "Adjust product stock atomically")
    public ApiResponse<ProductResponse> adjustStock(
            @PathVariable Long id,
            @Valid @RequestBody AdjustStockRequest request) {
        return ApiResponse.ok(productService.adjustStock(id, request), "Product stock adjusted successfully");
    }

    // Chỉ ADMIN mới được phép ngừng kinh doanh (soft-delete) sản phẩm
    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.discontinue")
    @Operation(summary = "Discontinue a product", description = "ADMIN-only soft-delete transitioning product status to DISCONTINUED.")
    public ApiResponse<ProductResponse> discontinueProduct(@PathVariable Long id) {
        return ApiResponse.ok(productService.discontinue(id), "Product discontinued successfully");
    }
}
