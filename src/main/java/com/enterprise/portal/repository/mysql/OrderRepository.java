package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.dto.response.OrderStatusSummaryProjection;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderStatus;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Spring Data JPA repository for transactional {@link Order} aggregates in MySQL.
 */
public interface OrderRepository extends JpaRepository<Order, Long>, OrderRepositoryCustom {

    // Dùng LEFT JOIN FETCH để nạp đủ Order + OrderItem trong 1 câu SQL và giữ cả đơn hàng có 0 item
    @Query("SELECT o FROM Order o LEFT JOIN FETCH o.orderItems WHERE o.id = :id")
    Optional<Order> findWithItemsById(@Param("id") Long id);

    // Khóa hàng độc quyền (SELECT ... FOR UPDATE) trước khi đổi trạng thái hoặc hủy đơn để chống hoàn kho đúp
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") Long id);

    @EntityGraph(attributePaths = "orderItems")
    Optional<Order> findByOrderCode(String orderCode);

    // Tra cứu đơn đã commit theo (customer_id, idempotency_key) để phục hồi replay khi Redis mất khóa hoặc gặp sự cố
    @Query("SELECT o FROM Order o LEFT JOIN FETCH o.orderItems WHERE o.customerId = :customerId AND o.idempotencyKey = :idempotencyKey")
    Optional<Order> findWithItemsByCustomerIdAndIdempotencyKey(
            @Param("customerId") Long customerId,
            @Param("idempotencyKey") String idempotencyKey);

    // Bước 2 của Two-Step Pagination: chỉ fetch collection cho đúng các ID đã cắt trang ở Bước 1
    @Query("SELECT DISTINCT o FROM Order o LEFT JOIN FETCH o.orderItems WHERE o.id IN :ids")
    List<Order> findAllWithItemsByIds(@Param("ids") List<Long> ids);

    @Query("""
            SELECT new com.enterprise.portal.dto.response.OrderStatusSummaryProjection(
                o.status, COUNT(o.id), COALESCE(SUM(o.totalAmount), 0))
              FROM Order o
             WHERE o.status <> :excludedStatus
             GROUP BY o.status
             ORDER BY o.status ASC
            """)
    List<OrderStatusSummaryProjection> summarizeOrdersByStatus(@Param("excludedStatus") OrderStatus excludedStatus);
}
