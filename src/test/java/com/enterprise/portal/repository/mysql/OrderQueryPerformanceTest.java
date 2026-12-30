package com.enterprise.portal.repository.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.controller.api.OrderController;
import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.exception.GlobalExceptionHandler;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.OrderMapper;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.service.OrderQueryService;
import com.enterprise.portal.service.OrderService;
import com.enterprise.portal.service.impl.OrderQueryServiceImpl;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Integration tests against MySQL verifying N+1 elimination ({@code JOIN FETCH} and {@code @EntityGraph})
 * and Two-Step Pagination using Hibernate query statistics.
 */
@DataJpaTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OrderQueryServiceImpl.class, OrderMapper.class})
class OrderQueryPerformanceTest {

    private final OrderRepository orderRepository;
    private final OrderQueryService orderQueryService;
    private final EntityManager entityManager;
    private final EntityManagerFactory entityManagerFactory;

    @Autowired
    OrderQueryPerformanceTest(
            OrderRepository orderRepository,
            OrderQueryService orderQueryService,
            EntityManager entityManager,
            EntityManagerFactory entityManagerFactory) {
        this.orderRepository = orderRepository;
        this.orderQueryService = orderQueryService;
        this.entityManager = entityManager;
        this.entityManagerFactory = entityManagerFactory;
    }

    @Test
    void joinFetchAndEntityGraphLoadOrderDetailsInSingleSqlQueryWithoutNPlusOne() {
        // Xóa sạch bảng trong transaction test (tự rollback sau test) để số đếm SQL chính xác tuyệt đối
        orderRepository.deleteAll();
        entityManager.flush();

        List<Order> seeded = new ArrayList<>();
        LocalDateTime baseTime = LocalDateTime.of(2026, 12, 1, 10, 0);
        for (int i = 1; i <= 5; i++) {
            seeded.add(saveOrderWithItems(
                    "ORD-N1-000" + i, 1001L, OrderStatus.CONFIRMED,
                    new BigDecimal(i * 100 + ".00"), 2, baseTime.plusHours(i)));
        }
        flushAndClear();

        Statistics statistics = hibernateStatistics();

        // 1. Chứng minh N+1 khi làm ngây thơ: findAll() (1 SQL) + chạm lazy orderItems của 5 đơn (5 SQL) = 6 SQL!
        statistics.clear();
        List<Order> naiveOrders = orderRepository.findAll();
        int totalItems = naiveOrders.stream().mapToInt(order -> order.getOrderItems().size()).sum();
        assertEquals(10, totalItems);
        assertEquals(6L, statistics.getPrepareStatementCount());

        // 2. Lấy chi tiết bằng LEFT JOIN FETCH (getById) -> chỉ đúng 1 câu SQL, không N+1
        Long firstId = seeded.get(0).getId();
        String firstCode = seeded.get(0).getOrderCode();
        entityManager.clear();
        statistics.clear();

        OrderResponse byId = orderQueryService.getById(firstId);
        assertEquals(firstCode, byId.orderCode());
        assertEquals(2, byId.items().size());
        assertEquals(1L, statistics.getPrepareStatementCount());

        // 3. Lấy chi tiết bằng @EntityGraph (getByOrderCode) -> chỉ đúng 1 câu SQL, không N+1
        entityManager.clear();
        statistics.clear();

        OrderResponse byCode = orderQueryService.getByOrderCode(firstCode);
        assertEquals(firstId, byCode.id());
        assertEquals(2, byCode.items().size());
        assertEquals(1L, statistics.getPrepareStatementCount());
    }

    @Test
    void twoStepPaginationPreservesSortOrderAndRunsConstantQueryCount() {
        orderRepository.deleteAll();
        entityManager.flush();

        LocalDateTime baseTime = LocalDateTime.of(2026, 12, 5, 9, 0);
        for (int i = 1; i <= 5; i++) {
            saveOrderWithItems(
                    "ORD-2STEP-000" + i, 2001L, OrderStatus.CONFIRMED,
                    new BigDecimal(i * 100 + ".00"), 2, baseTime.plusHours(i));
        }
        flushAndClear();

        Statistics statistics = hibernateStatistics();
        statistics.clear();

        // Trang 0 (size=3) trên tổng 5 đơn, sort theo totalAmount giảm dần -> kỳ vọng [500, 400, 300]
        OrderSearchRequest request = new OrderSearchRequest(
                2001L, OrderStatus.CONFIRMED, null, null, 0, 3, "totalAmount", "desc");
        PageResponse<OrderResponse> page = orderQueryService.searchOrders(request);

        // Two-Step Pagination chạy cố định đúng 3 câu SQL: (1) SELECT id LIMIT, (2) COUNT, (3) LEFT JOIN FETCH WHERE id IN
        assertEquals(3L, statistics.getPrepareStatementCount());
        assertEquals(5L, page.totalElements());
        assertEquals(2, page.totalPages());
        assertTrue(page.hasNext());
        assertFalse(page.hasPrevious());
        assertEquals(3, page.items().size());

        // Chứng minh đã khôi phục chính xác thứ tự sort sau Bước 2 (vì SQL WHERE id IN không giữ thứ tự)
        assertEquals(0, new BigDecimal("500.00").compareTo(page.items().get(0).totalAmount()));
        assertEquals(0, new BigDecimal("400.00").compareTo(page.items().get(1).totalAmount()));
        assertEquals(0, new BigDecimal("300.00").compareTo(page.items().get(2).totalAmount()));
        assertTrue(page.items().stream().allMatch(order -> order.items().size() == 2));

        // Trang cuối chưa đầy (page=1, size=3 -> còn 2 phần tử [200, 100]): bỏ qua COUNT, chỉ tốn đúng 2 câu SQL!
        entityManager.clear();
        statistics.clear();
        OrderSearchRequest lastPageRequest = new OrderSearchRequest(
                2001L, OrderStatus.CONFIRMED, null, null, 1, 3, "totalAmount", "desc");
        PageResponse<OrderResponse> lastPage = orderQueryService.searchOrders(lastPageRequest);

        assertEquals(2L, statistics.getPrepareStatementCount());
        assertEquals(5L, lastPage.totalElements());
        assertEquals(2, lastPage.totalPages());
        assertFalse(lastPage.hasNext());
        assertTrue(lastPage.hasPrevious());
        assertEquals(2, lastPage.items().size());
        assertEquals(0, new BigDecimal("200.00").compareTo(lastPage.items().get(0).totalAmount()));
        assertEquals(0, new BigDecimal("100.00").compareTo(lastPage.items().get(1).totalAmount()));
    }

    @Test
    void twoStepPaginationHandlesZeroItemOrdersFiltersAndOutOfRangeEmptyPage() {
        orderRepository.deleteAll();
        entityManager.flush();

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 10, 8, 0);
        LocalDateTime t2 = LocalDateTime.of(2026, 12, 10, 12, 0);
        LocalDateTime t3 = LocalDateTime.of(2026, 12, 12, 15, 0);

        // Customer 3001: 1 đơn 0 item + 1 đơn có 2 items khớp filter, và 1 đơn khác status (CANCELLED)
        saveOrderWithItems("ORD-ZERO-01", 3001L, OrderStatus.PENDING, BigDecimal.ZERO, 0, t1);
        saveOrderWithItems("ORD-WITH-02", 3001L, OrderStatus.PENDING, new BigDecimal("250.00"), 2, t2);
        saveOrderWithItems("ORD-CANC-03", 3001L, OrderStatus.CANCELLED, new BigDecimal("999.00"), 1, t2);
        // Customer khác (3002) để xác nhận filter customerId hoạt động chính xác
        saveOrderWithItems("ORD-OTHER-04", 3002L, OrderStatus.PENDING, new BigDecimal("500.00"), 1, t3);
        flushAndClear();

        Statistics statistics = hibernateStatistics();
        statistics.clear();

        // 1. Lọc theo customerId=3001, status=PENDING và khoảng thời gian [t1, t2] -> đơn 0 item KHÔNG bị rớt nhờ LEFT JOIN FETCH
        OrderSearchRequest filterRequest = new OrderSearchRequest(
                3001L, OrderStatus.PENDING, t1, t2, 0, 10, "createdAt", "asc");
        PageResponse<OrderResponse> filtered = orderQueryService.searchOrders(filterRequest);

        assertEquals(2L, filtered.totalElements());
        assertEquals(2, filtered.items().size());
        assertEquals("ORD-ZERO-01", filtered.items().get(0).orderCode());
        assertTrue(filtered.items().get(0).items().isEmpty());
        assertEquals("ORD-WITH-02", filtered.items().get(1).orderCode());
        assertEquals(2, filtered.items().get(1).items().size());
        // Vì offset=0 và kết quả (2) < pageSize (10) nên bỏ qua COUNT -> chỉ tốn 2 câu SQL (IDs + LEFT JOIN FETCH)
        assertEquals(2L, statistics.getPrepareStatementCount());

        // 2. Trang vượt biên (page=5, size=3) -> short-circuit bỏ qua Bước 2 (không lỗi SQL IN ()), vẫn giữ totalElements = 2
        entityManager.clear();
        statistics.clear();
        OrderSearchRequest outOfRangeRequest = new OrderSearchRequest(
                3001L, OrderStatus.PENDING, t1, t2, 5, 3, "createdAt", "desc");
        PageResponse<OrderResponse> emptyPage = orderQueryService.searchOrders(outOfRangeRequest);

        assertTrue(emptyPage.items().isEmpty());
        assertEquals(2L, emptyPage.totalElements());
        assertEquals(1, emptyPage.totalPages());
        assertFalse(emptyPage.hasNext());
        assertTrue(statistics.getPrepareStatementCount() <= 2L);
    }

    @Test
    void queryServiceRejectsInvalidDateRangeSortFieldAndUnknownOrder() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 10, 0);

        // 1. fromDate > toDate -> 400 VALIDATION_ERROR
        OrderSearchRequest invalidDates = new OrderSearchRequest(
                null, null, now.plusDays(1), now, 0, 20, "createdAt", "desc");
        BusinessException dateEx = assertThrows(
                BusinessException.class, () -> orderQueryService.searchOrders(invalidDates));
        assertEquals(ErrorCode.VALIDATION_ERROR, dateEx.getErrorCode());

        // 2. sortBy ngoài whitelist ("customerName") và sortDir sai -> 400 VALIDATION_ERROR
        OrderSearchRequest invalidSort = new OrderSearchRequest(
                null, null, null, null, 0, 20, "customerName", "desc");
        BusinessException sortEx = assertThrows(
                BusinessException.class, () -> orderQueryService.searchOrders(invalidSort));
        assertEquals(ErrorCode.VALIDATION_ERROR, sortEx.getErrorCode());

        OrderSearchRequest invalidDir = new OrderSearchRequest(
                null, null, null, null, 0, 20, "createdAt", "up");
        BusinessException dirEx = assertThrows(
                BusinessException.class, () -> orderQueryService.searchOrders(invalidDir));
        assertEquals(ErrorCode.VALIDATION_ERROR, dirEx.getErrorCode());

        // 3. Không tìm thấy đơn hàng theo id hoặc orderCode -> 404 ORDER_NOT_FOUND
        BusinessException notFoundById = assertThrows(
                BusinessException.class, () -> orderQueryService.getById(999_999L));
        assertEquals(ErrorCode.ORDER_NOT_FOUND, notFoundById.getErrorCode());

        BusinessException notFoundByCode = assertThrows(
                BusinessException.class, () -> orderQueryService.getByOrderCode("ORD-MISSING"));
        assertEquals(ErrorCode.ORDER_NOT_FOUND, notFoundByCode.getErrorCode());

        // 4. Tham số biên id <= 0 hoặc orderCode blank -> 400 VALIDATION_ERROR
        BusinessException invalidId = assertThrows(
                BusinessException.class, () -> orderQueryService.getById(0L));
        assertEquals(ErrorCode.VALIDATION_ERROR, invalidId.getErrorCode());

        BusinessException blankCode = assertThrows(
                BusinessException.class, () -> orderQueryService.getByOrderCode("   "));
        assertEquals(ErrorCode.VALIDATION_ERROR, blankCode.getErrorCode());
    }

    @Test
    void orderControllerExposesSearchDetailAndCodeEndpointsWithStandardEnvelope() throws Exception {
        orderRepository.deleteAll();
        entityManager.flush();

        Order saved = saveOrderWithItems(
                "ORD-WEB-001", 4001L, OrderStatus.CONFIRMED,
                new BigDecimal("350.00"), 2, LocalDateTime.of(2026, 12, 18, 14, 0));
        flushAndClear();

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new OrderController(
                                this.orderQueryService,
                                mock(OrderService.class),
                                mock(OrderIdempotencyService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new TraceIdFilter())
                .build();

        PortalUserDetails adminPrincipal = new PortalUserDetails(
                1L, "perf_admin", "", "Perf Admin", UserStatus.ACTIVE, List.of(Role.ROLE_ADMIN));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminPrincipal, null, adminPrincipal.getAuthorities()));
        try {
            // 1. GET /api/v1/orders -> 200 kèm PageResponse và traceId
            mockMvc.perform(get("/api/v1/orders")
                            .header(TraceIdFilter.TRACE_ID_HEADER, "trace-ord-web")
                            .param("customerId", "4001")
                            .param("page", "0")
                            .param("size", "5"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.traceId").value("trace-ord-web"))
                    .andExpect(jsonPath("$.data.items.length()").value(1))
                    .andExpect(jsonPath("$.data.items[0].orderCode").value("ORD-WEB-001"))
                    .andExpect(jsonPath("$.data.items[0].items.length()").value(2));

            // 2. GET /api/v1/orders/{id} và /code/{orderCode} -> 200 kèm đủ items
            mockMvc.perform(get("/api/v1/orders/" + saved.getId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.orderCode").value("ORD-WEB-001"))
                    .andExpect(jsonPath("$.data.items.length()").value(2));

            mockMvc.perform(get("/api/v1/orders/code/ORD-WEB-001"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(saved.getId()))
                    .andExpect(jsonPath("$.data.items.length()").value(2));

            // 3. Không tồn tại -> 404 ORDER_NOT_FOUND qua GlobalExceptionHandler
            mockMvc.perform(get("/api/v1/orders/999999"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.code").value(ErrorCode.ORDER_NOT_FOUND.getCode()));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Order saveOrderWithItems(
            String orderCode,
            Long customerId,
            OrderStatus status,
            BigDecimal totalAmount,
            int itemCount,
            LocalDateTime createdAt) {
        Order order = Order.builder()
                .orderCode(orderCode)
                .customerId(customerId)
                .customerName("Customer " + customerId)
                .status(status)
                .totalAmount(totalAmount)
                .createdAt(createdAt)
                .updatedAt(createdAt)
                .build();

        for (int i = 1; i <= itemCount; i++) {
            OrderItem item = OrderItem.builder()
                    .productId((long) i)
                    .productNameSnapshot("Product #" + i)
                    .unitPrice(new BigDecimal("50.00"))
                    .quantity(1)
                    .subtotal(new BigDecimal("50.00"))
                    .build();
            order.addItem(item);
        }
        return orderRepository.save(order);
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    private Statistics hibernateStatistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }
}
