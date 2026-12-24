package com.enterprise.portal.repository.mongo;

import com.enterprise.portal.entity.mongo.ProductSpecDocument;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.repository.MongoRepository;

/**
 * Spring Data MongoDB repository for dynamic {@code product_specifications}.
 */
public interface ProductSpecRepository extends MongoRepository<ProductSpecDocument, String> {

    Optional<ProductSpecDocument> findByProductId(Long productId);

    List<ProductSpecDocument> findByCategoryOrderByUpdatedAtDesc(String category);

    List<ProductSpecDocument> findByCategoryAndTagsContainingOrderByUpdatedAtDesc(String category, String tag);

    long deleteByProductId(Long productId);
}
