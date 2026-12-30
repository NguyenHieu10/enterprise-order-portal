package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.ProductSearchRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductResponse;

/**
 * Application service contract for catalog product management and inventory adjustments.
 */
public interface ProductService {

    PageResponse<ProductResponse> search(ProductSearchRequest request);

    ProductResponse getById(Long id);

    ProductResponse create(CreateProductRequest request);

    default ProductResponse update(Long id, UpdateProductRequest request) {
        return update(id, request, false);
    }

    ProductResponse update(Long id, UpdateProductRequest request, boolean adminActor);

    ProductResponse adjustStock(Long id, AdjustStockRequest request);

    ProductResponse discontinue(Long id);
}
