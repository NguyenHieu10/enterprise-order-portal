package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.entity.mysql.Order;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.query.QueryUtils;

/**
 * Criteria-based implementation of {@link OrderRepositoryCustom} executing Step 1 of Two-Step Pagination.
 */
@RequiredArgsConstructor
public class OrderRepositoryImpl implements OrderRepositoryCustom {

    private final EntityManager entityManager;

    @Override
    public Page<Long> findOrderIds(OrderSearchRequest request, Pageable pageable) {
        if (pageable == null) {
            throw new IllegalArgumentException("pageable must not be null");
        }

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();

        // Bước 1A: Chỉ SELECT cột id với LIMIT/OFFSET dưới MySQL, không JOIN collection
        CriteriaQuery<Long> idQuery = cb.createQuery(Long.class);
        Root<Order> idRoot = idQuery.from(Order.class);
        List<Predicate> idPredicates = buildPredicates(cb, idRoot, request);
        idQuery.select(idRoot.get("id"));
        if (!idPredicates.isEmpty()) {
            idQuery.where(idPredicates.toArray(Predicate[]::new));
        }
        if (pageable.getSort().isSorted()) {
            // Dùng QueryUtils.toOrders để tránh xung đột tên class với entity Order mà vẫn không dùng Inline FQCN
            idQuery.orderBy(QueryUtils.toOrders(pageable.getSort(), idRoot, cb));
        }

        TypedQuery<Long> typedQuery = entityManager.createQuery(idQuery);
        if (pageable.isUnpaged()) {
            return new PageImpl<>(typedQuery.getResultList());
        }

        long offset = pageable.getOffset();
        if (offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Page offset exceeds maximum supported range");
        }
        typedQuery.setFirstResult((int) offset);
        typedQuery.setMaxResults(pageable.getPageSize());
        List<Long> ids = typedQuery.getResultList();

        // Bước 1B: Đếm tổng số đơn với Root riêng (bỏ qua COUNT ở trang đầu hoặc trang cuối chưa đầy như PageableExecutionUtils)
        long total;
        if (ids.size() < pageable.getPageSize() && (offset == 0 || !ids.isEmpty())) {
            total = offset + ids.size();
        } else {
            CriteriaQuery<Long> countQuery = cb.createQuery(Long.class);
            Root<Order> countRoot = countQuery.from(Order.class);
            List<Predicate> countPredicates = buildPredicates(cb, countRoot, request);
            countQuery.select(cb.count(countRoot.get("id")));
            if (!countPredicates.isEmpty()) {
                countQuery.where(countPredicates.toArray(Predicate[]::new));
            }
            total = entityManager.createQuery(countQuery).getSingleResult();
        }

        return new PageImpl<>(ids, pageable, total);
    }

    private static List<Predicate> buildPredicates(
            CriteriaBuilder cb,
            Root<Order> root,
            OrderSearchRequest request) {
        List<Predicate> predicates = new ArrayList<>();
        if (request == null) {
            return predicates;
        }
        // Chỉ gắn predicate cho filter có giá trị để khớp Leftmost Prefix của idx_orders_customer_status_created
        if (request.customerId() != null) {
            predicates.add(cb.equal(root.get("customerId"), request.customerId()));
        }
        if (request.status() != null) {
            predicates.add(cb.equal(root.get("status"), request.status()));
        }
        if (request.fromDate() != null) {
            predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), request.fromDate()));
        }
        if (request.toDate() != null) {
            predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), request.toDate()));
        }
        return predicates;
    }
}
