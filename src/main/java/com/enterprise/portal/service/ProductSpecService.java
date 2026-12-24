package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.UpsertProductSpecRequest;
import com.enterprise.portal.dto.response.ProductSpecResponse;
import java.util.List;

/**
 * Service managing dynamic category-specific product specifications in MongoDB.
 */
public interface ProductSpecService {

    ProductSpecResponse getByProductId(Long productId);

    ProductSpecResponse upsert(Long productId, UpsertProductSpecRequest request);

    List<ProductSpecResponse> findByCategoryAndTag(String category, String tag);

    void deleteByProductId(Long productId);
}
