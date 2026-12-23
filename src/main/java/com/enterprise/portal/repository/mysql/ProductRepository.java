package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.dto.response.ProductCatalogProjection;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Spring Data JPA repository for transactional {@link Product} records in MySQL.
 */
public interface ProductRepository extends JpaRepository<Product, Long>, JpaSpecificationExecutor<Product> {

    boolean existsBySku(String sku);

    Optional<Product> findBySku(String sku);

    // Đặt p.status trước p.stock vì MySQL đánh giá UPDATE SET từ trái sang phải (vế sau đọc giá trị đã sửa ở vế trước)
    // clearAutomatically xóa stale entity khỏi Persistence Context sau câu UPDATE trực tiếp
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Product p
               SET p.status = CASE
                       WHEN p.status = :discontinued THEN p.status
                       WHEN (p.stock + :delta) = 0 THEN :outOfStock
                       ELSE :active
                   END,
                   p.stock = p.stock + :delta,
                   p.version = p.version + 1,
                   p.updatedAt = :updatedAt
             WHERE p.id = :id
               AND (p.stock + :delta) >= 0
            """)
    int adjustStockAtomically(
            @Param("id") Long id,
            @Param("delta") int delta,
            @Param("active") ProductStatus active,
            @Param("outOfStock") ProductStatus outOfStock,
            @Param("discontinued") ProductStatus discontinued,
            @Param("updatedAt") LocalDateTime updatedAt);

    // Đặt p.status trước p.stock vì MySQL đánh giá UPDATE SET từ trái sang phải (vế sau đọc giá trị đã sửa ở vế trước)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Product p
               SET p.status = CASE
                       WHEN (p.stock - :quantity) = 0 THEN :outOfStock
                       ELSE p.status
                   END,
                   p.stock = p.stock - :quantity,
                   p.version = p.version + 1,
                   p.updatedAt = :updatedAt
             WHERE p.id = :id
               AND p.status = :active
               AND p.stock >= :quantity
            """)
    int deductStockAtomically(
            @Param("id") Long id,
            @Param("quantity") int quantity,
            @Param("active") ProductStatus active,
            @Param("outOfStock") ProductStatus outOfStock,
            @Param("updatedAt") LocalDateTime updatedAt);

    // Khóa hàng độc quyền (SELECT ... FOR UPDATE) theo thứ tự id tăng dần để phá điều kiện Circular Wait chống Deadlock
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Product p WHERE p.id IN :ids ORDER BY p.id ASC")
    List<Product> findAllByIdInForUpdate(@Param("ids") Collection<Long> ids);

    @Query("SELECT p.sku FROM Product p WHERE p.sku IN :skus")
    Set<String> findExistingSkus(@Param("skus") Collection<String> skus);

    @Query("""
            SELECT new com.enterprise.portal.dto.response.ProductCatalogProjection(
                p.id, p.sku, p.name, p.category, p.price, p.stock, p.status)
              FROM Product p
             WHERE p.category = :category
               AND p.status = :status
             ORDER BY p.price ASC, p.id ASC
            """)
    Page<ProductCatalogProjection> findCatalogProjectionByCategoryAndStatus(
            @Param("category") String category,
            @Param("status") ProductStatus status,
            Pageable pageable);
}
