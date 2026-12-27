package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.LogExecutionTime;
import com.enterprise.portal.dto.request.UpsertProductSpecRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.ProductSpecResponse;
import com.enterprise.portal.service.ProductSpecService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints managing dynamic category-specific product specifications stored in MongoDB.
 */
@RestController
@RequestMapping("/api/v1/products")
@Tag(name = "Product Specifications", description = "Dynamic category-specific product attributes stored in MongoDB")
@RequiredArgsConstructor
public class ProductSpecController {

    private final ProductSpecService productSpecService;

    @GetMapping("/{productId}/specs")
    @LogExecutionTime(warnThresholdMs = 200, operation = "products.specs.get")
    @Operation(summary = "Get dynamic product specifications by product ID")
    public ApiResponse<ProductSpecResponse> getProductSpec(@PathVariable Long productId) {
        return ApiResponse.ok(productSpecService.getByProductId(productId));
    }

    @PutMapping("/{productId}/specs")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.specs.upsert")
    @Operation(summary = "Upsert dynamic product specifications atomically")
    public ApiResponse<ProductSpecResponse> upsertProductSpec(
            @PathVariable Long productId,
            @Valid @RequestBody UpsertProductSpecRequest request) {
        return ApiResponse.ok(productSpecService.upsert(productId, request), "Product specifications saved");
    }

    @GetMapping("/specs")
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.specs.search")
    @Operation(summary = "Search product specifications by category and optional tag")
    public ApiResponse<List<ProductSpecResponse>> findSpecsByCategory(
            @RequestParam String category,
            @RequestParam(required = false) String tag) {
        return ApiResponse.ok(productSpecService.findByCategoryAndTag(category, tag));
    }

    @DeleteMapping("/{productId}/specs")
    @PreAuthorize("hasRole('ADMIN')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "products.specs.delete")
    @Operation(summary = "Delete product specifications", description = "ADMIN-only deletion of MongoDB specifications document.")
    public ApiResponse<Void> deleteProductSpec(@PathVariable Long productId) {
        productSpecService.deleteByProductId(productId);
        return ApiResponse.ok(null, "Product specifications deleted");
    }
}
