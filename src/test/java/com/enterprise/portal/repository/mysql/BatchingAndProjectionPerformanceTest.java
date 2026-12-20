package com.enterprise.portal.repository.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.dto.response.OrderStatusSummaryProjection;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductCatalogProjection;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.service.CatalogReadService;
import com.enterprise.portal.service.impl.CatalogReadServiceImpl;
import com.enterprise.portal.service.importer.DefaultProductCsvRowValidator;
import com.enterprise.portal.service.importer.ProductBulkImportService;
import com.enterprise.portal.service.importer.ProductImportContext;
import com.enterprise.portal.service.importer.ProductImportSummary;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;

/**
 * Integration tests against MySQL verifying JDBC bulk product batching and zero-entity-load DTO projections.
 */
@DataJpaTest(properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.jdbc.batch_size=50",
        "spring.jpa.properties.hibernate.order_inserts=true",
        "spring.jpa.properties.hibernate.order_updates=true",
        "spring.jpa.properties.hibernate.batch_versioned_data=true"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        ProductBulkJdbcRepository.class,
        ProductBulkImportService.class,
        DefaultProductCsvRowValidator.class,
        ProductImportContext.class,
        CatalogReadServiceImpl.class
})
class BatchingAndProjectionPerformanceTest {

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final ProductBulkJdbcRepository productBulkJdbcRepository;
    private final ProductBulkImportService productBulkImportService;
    private final CatalogReadService catalogReadService;
    private final EntityManager entityManager;
    private final EntityManagerFactory entityManagerFactory;

    @Autowired
    BatchingAndProjectionPerformanceTest(
            ProductRepository productRepository,
            OrderRepository orderRepository,
            ProductBulkJdbcRepository productBulkJdbcRepository,
            ProductBulkImportService productBulkImportService,
            CatalogReadService catalogReadService,
            EntityManager entityManager,
            EntityManagerFactory entityManagerFactory) {
        this.productRepository = productRepository;
        this.orderRepository = orderRepository;
        this.productBulkJdbcRepository = productBulkJdbcRepository;
        this.productBulkImportService = productBulkImportService;
        this.catalogReadService = catalogReadService;
        this.entityManager = entityManager;
        this.entityManagerFactory = entityManagerFactory;
    }

    @Test
    void jdbcBatchInsertPersists120ProductsInChunksOf50() {
        // Tạo 120 sản phẩm để ép JdbcTemplate chia đúng 3 lô (50 + 50 + 20)
        List<Product> products = new ArrayList<>();
        List<String> expectedSkus = new ArrayList<>();
        for (int i = 1; i <= 120; i++) {
            String sku = String.format("BATCH-SKU-%03d", i);
            expectedSkus.add(sku);
            products.add(Product.builder()
                    .sku(sku)
                    .name("Batch Product " + i)
                    .category("BATCH_TEST")
                    .price(new BigDecimal("199.90"))
                    .stock(i)
                    .status(ProductStatus.ACTIVE)
                    .build());
        }

        // Kiểm chứng Fail-Fast cho các tham số không hợp lệ và danh sách rỗng
        assertThrows(IllegalArgumentException.class, () -> productBulkJdbcRepository.batchInsertProducts(null, 50));
        assertThrows(IllegalArgumentException.class, () -> productBulkJdbcRepository.batchInsertProducts(products, 0));
        assertEquals(0, productBulkJdbcRepository.batchInsertProducts(List.of(), 50));

        // Xác minh đếm đúng 120 dòng kể cả khi MySQL rewriteBatchedStatements=true trả Statement.SUCCESS_NO_INFO (-2)
        int insertedCount = productBulkJdbcRepository.batchInsertProducts(products, 50);
        assertEquals(120, insertedCount);

        // Kiểm chứng toàn bộ 120 SKU (đầu lô 1, đầu lô 2, cuối lô 3) đã thực sự ghi xuống MySQL
        Set<String> persistedSkus = productRepository.findExistingSkus(expectedSkus);
        assertEquals(120, persistedSkus.size());
        assertTrue(persistedSkus.contains("BATCH-SKU-001"));
        assertTrue(persistedSkus.contains("BATCH-SKU-051"));
        assertTrue(persistedSkus.contains("BATCH-SKU-120"));
    }

    @Test
    void bulkImportServiceDeduplicatesCsvAndDbSkusWithoutNPlusOneQueries() {
        // Seed sẵn 1 sản phẩm trong MySQL để kiểm tra nhánh lọc trùng SKU với DB
        productRepository.save(Product.builder()
                .sku("EXISTING-SKU-01")
                .name("Existing Monitor")
                .category("MONITORS")
                .price(new BigDecimal("299.00"))
                .stock(10)
                .status(ProductStatus.ACTIVE)
                .build());
        flushAndClear();

        List<String> csvLines = List.of(
                // 2 dòng hợp lệ: 1 dòng còn hàng (ACTIVE, làm tròn giá HALF_UP) và 1 dòng hết hàng (OUT_OF_STOCK)
                "IMP-SKU-001,Mechanical Keyboard,ACCESSORIES,129.995,15",
                "IMP-SKU-002,USB-C Hub,accessories,49.5,0",
                // Trùng SKU ngay trong cùng lô CSV
                "IMP-SKU-001,Duplicate In CSV,ACCESSORIES,99.00,5",
                // Trùng SKU đã tồn tại sẵn trong MySQL
                "EXISTING-SKU-01,Already In DB,MONITORS,299.00,10",
                // Sai định dạng thiếu cột
                "BAD-ROW-ONLY-3,Broken Row,ACCESSORIES",
                // Giá âm bị ProductCsvRowValidator từ chối
                "NEG-PRICE-01,Invalid Price,ACCESSORIES,-10.00,5");

        Statistics statistics = hibernateStatistics();
        statistics.clear();

        ProductImportSummary summary = productBulkImportService.importAndPersist(csvLines);

        // Xác minh kết quả tổng hợp: 2 thành công, 4 thất bại đúng từng nguyên nhân
        assertEquals(6, summary.totalRows());
        assertEquals(2, summary.successCount());
        assertEquals(4, summary.failureCount());
        assertEquals(4, summary.errors().size());
        assertTrue(summary.errors().stream().anyMatch(err -> err.contains("Duplicate SKU in batch: IMP-SKU-001")));
        assertTrue(summary.errors().stream().anyMatch(err -> err.contains("SKU already exists: EXISTING-SKU-01")));

        // Hibernate chỉ được bắn đúng 1 câu SELECT findExistingSkus IN (...) thay vì N+1 existsBySku từng dòng
        assertEquals(1L, statistics.getPrepareStatementCount());

        // Kiểm chứng 2 bản ghi mới đã lưu chuẩn hóa vào MySQL
        Product firstSaved = productRepository.findBySku("IMP-SKU-001").orElseThrow();
        assertEquals(ProductStatus.ACTIVE, firstSaved.getStatus());
        assertEquals(0, new BigDecimal("130.00").compareTo(firstSaved.getPrice()));
        assertEquals("ACCESSORIES", firstSaved.getCategory());

        Product secondSaved = productRepository.findBySku("IMP-SKU-002").orElseThrow();
        assertEquals(ProductStatus.OUT_OF_STOCK, secondSaved.getStatus());
        assertEquals(0, new BigDecimal("49.50").compareTo(secondSaved.getPrice()));
        assertEquals("ACCESSORIES", secondSaved.getCategory());

        // Kiểm chứng nhánh 100% dòng lỗi (kể cả name > 150 ký tự): short-circuit không bắn SQL nào và không nổ DataTruncation
        String oversizedName = "X".repeat(151);
        statistics.clear();
        ProductImportSummary allInvalidSummary = productBulkImportService.importAndPersist(List.of(
                "   ",
                "OVER-LEN-01," + oversizedName + ",ACCESSORIES,50.00,5"));
        assertEquals(2, allInvalidSummary.totalRows());
        assertEquals(0, allInvalidSummary.successCount());
        assertEquals(2, allInvalidSummary.failureCount());
        assertTrue(allInvalidSummary.errors().stream().anyMatch(err -> err.contains("Column length exceeds schema limit")));
        assertEquals(0L, statistics.getPrepareStatementCount());
    }

    @Test
    void catalogDtoProjectionLoadsZeroEntitiesIntoPersistenceContext() {
        // Seed 3 sản phẩm ACTIVE giá xáo trộn (300, 100, 200) và 1 sản phẩm DISCONTINUED
        productRepository.saveAll(List.of(
                buildProduct("PROJ-SKU-01", "Item 300", "PROJECTION_TEST", "300.00", 5, ProductStatus.ACTIVE),
                buildProduct("PROJ-SKU-02", "Item 100", "PROJECTION_TEST", "100.00", 8, ProductStatus.ACTIVE),
                buildProduct("PROJ-SKU-03", "Item 200", "PROJECTION_TEST", "200.00", 3, ProductStatus.ACTIVE),
                buildProduct("PROJ-SKU-04", "Item Old", "PROJECTION_TEST", "50.00", 1, ProductStatus.DISCONTINUED)));
        flushAndClear();

        Statistics statistics = hibernateStatistics();
        statistics.clear();

        // Truyền category có khoảng trắng + chữ thường để kiểm chứng chuẩn hóa Locale.ROOT
        PageResponse<ProductCatalogProjection> page = catalogReadService.findCatalogByCategoryAndStatus(
                "  projection_test  ", ProductStatus.ACTIVE, 0, 2);

        // DTO Projection bỏ qua hoàn toàn Persistence Context -> 0 Entity Product bị nạp vào First-Level Cache
        assertEquals(0L, statistics.getEntityLoadCount());
        assertEquals(3L, page.totalElements());
        assertEquals(2, page.items().size());
        assertTrue(page.hasNext());
        assertEquals(0, new BigDecimal("100.00").compareTo(page.items().get(0).price()));
        assertEquals(0, new BigDecimal("200.00").compareTo(page.items().get(1).price()));

        // Kiểm chứng Fail-Fast khi category rỗng hoặc status null
        BusinessException blankCategoryEx = assertThrows(
                BusinessException.class,
                () -> catalogReadService.findCatalogByCategoryAndStatus("   ", ProductStatus.ACTIVE, 0, 10));
        assertEquals(ErrorCode.VALIDATION_ERROR, blankCategoryEx.getErrorCode());

        BusinessException nullStatusEx = assertThrows(
                BusinessException.class,
                () -> catalogReadService.findCatalogByCategoryAndStatus("PROJECTION_TEST", null, 0, 10));
        assertEquals(ErrorCode.VALIDATION_ERROR, nullStatusEx.getErrorCode());
    }

    @Test
    void orderStatusSummaryProjectionPushesGroupByToMysqlWithSingleQueryAndZeroEntityLoad() {
        // Xóa sạch bảng orders trong transaction test (tự rollback sau test) để tổng doanh thu chính xác tuyệt đối
        orderRepository.deleteAll();
        entityManager.flush();

        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 10, 0);
        orderRepository.saveAll(List.of(
                buildOrder("ORD-SUM-001", OrderStatus.CONFIRMED, "100.00", now),
                buildOrder("ORD-SUM-002", OrderStatus.CONFIRMED, "250.50", now.plusMinutes(5)),
                buildOrder("ORD-SUM-003", OrderStatus.COMPLETED, "500.00", now.plusMinutes(10)),
                buildOrder("ORD-SUM-004", OrderStatus.CANCELLED, "999.00", now.plusMinutes(15))));
        flushAndClear();

        Statistics statistics = hibernateStatistics();
        statistics.clear();

        List<OrderStatusSummaryProjection> summary = catalogReadService.summarizeActiveOrdersByStatus();

        // Đẩy toàn bộ GROUP BY / COUNT / SUM xuống MySQL -> đúng 1 câu SQL và 0 Entity Order nạp vào RAM
        assertEquals(1L, statistics.getPrepareStatementCount());
        assertEquals(0L, statistics.getEntityLoadCount());
        assertEquals(2, summary.size());

        // Cột status lưu dạng VARCHAR nên ORDER BY o.status ASC trả COMPLETED trước CONFIRMED theo bảng chữ cái
        OrderStatusSummaryProjection completed = summary.get(0);
        assertEquals(OrderStatus.COMPLETED, completed.status());
        assertEquals(1L, completed.orderCount());
        assertEquals(0, new BigDecimal("500.00").compareTo(completed.totalRevenue()));

        OrderStatusSummaryProjection confirmed = summary.get(1);
        assertEquals(OrderStatus.CONFIRMED, confirmed.status());
        assertEquals(2L, confirmed.orderCount());
        assertEquals(0, new BigDecimal("350.50").compareTo(confirmed.totalRevenue()));
    }

    private Product buildProduct(
            String sku,
            String name,
            String category,
            String price,
            int stock,
            ProductStatus status) {
        return Product.builder()
                .sku(sku)
                .name(name)
                .category(category)
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build();
    }

    private Order buildOrder(String orderCode, OrderStatus status, String totalAmount, LocalDateTime createdAt) {
        return Order.builder()
                .orderCode(orderCode)
                .customerId(3001L)
                .customerName("Projection Test Customer")
                .status(status)
                .totalAmount(new BigDecimal(totalAmount))
                .createdAt(createdAt)
                .updatedAt(createdAt)
                .build();
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    private Statistics hibernateStatistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }
}
