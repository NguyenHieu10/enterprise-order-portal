package com.enterprise.portal.entity.mongo;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * Dynamic category-specific product attributes stored in MongoDB collection {@code product_specifications}.
 */
@Document(collection = "product_specifications")
@CompoundIndex(name = "idx_product_spec_cat_tags_updated", def = "{'category': 1, 'tags': 1, 'updatedAt': -1}")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProductSpecDocument {

    @Id
    private String id;

    @Indexed(unique = true)
    private Long productId;

    @Indexed
    private String sku;

    @Indexed
    private String category;

    private Map<String, Object> attributes;

    private List<String> tags;

    private Instant updatedAt;
}
