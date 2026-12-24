package com.enterprise.portal.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.request.UpsertProductSpecRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mongo.ProductSpecDocument;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.event.MongoOrderAuditWriter;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mongo.OrderAuditLogRepository;
import com.enterprise.portal.repository.mongo.ProductSpecRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.TraceIdFilter;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexField;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests on live MySQL 8.0 + MongoDB 7.0 verifying post-commit async audit persistence,
 * dynamic product specification CRUD, Aggregation Pipelines, RBAC, and MongoDB indexes.
 */
@SpringBootTest
@AutoConfigureMockMvc
class MongoAuditAndSpecTest {

    private static final String TEST_SKU_PREFIX = "MONGO-IT-";
    private static final String TEST_USERNAME_PREFIX = "mongo_it_";
    private static final long TEST_ORDER_ID_MIN = 930_000L;

    private final ProductRepository productRepository;
    private final OrderAuditLogRepository orderAuditLogRepository;
    private final ProductSpecRepository productSpecRepository;
    private final MongoTemplate mongoTemplate;
    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    MongoAuditAndSpecTest(
            ProductRepository productRepository,
            OrderAuditLogRepository orderAuditLogRepository,
            ProductSpecRepository productSpecRepository,
            MongoTemplate mongoTemplate,
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate) {
        this.productRepository = productRepository;
        this.orderAuditLogRepository = orderAuditLogRepository;
        this.productSpecRepository = productSpecRepository;
        this.mongoTemplate = mongoTemplate;
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    @BeforeEach
    void setUp() {
        cleanupTestData();
    }

    @AfterEach
    void tearDown() {
        cleanupTestData();
    }

    @Test
    void orderLifecycleEvents_shouldPersistAuditLogsAsynchronouslyInMongoAfterCommitAndSkipRollback()
            throws Exception {
        Product available = seedProduct(
                "MONGO-IT-AUD-1", "Audit Laptop", "LAPTOP", "1500.00", 5, ProductStatus.ACTIVE);
        Product empty = seedProduct(
                "MONGO-IT-AUD-2", "Out Of Stock Item", "LAPTOP", "100.00", 0, ProductStatus.OUT_OF_STOCK);
        AuthenticatedUser customer = registerAndLogin("mongo_it_aud_cust", "Audit Customer", null);
        AuthenticatedUser staff = registerAndLogin("mongo_it_aud_staff", "Audit Staff", Role.ROLE_STAFF);

        // 1. Đặt đơn thất bại (món 2 hết hàng) -> rollback -> không được phát sinh audit log ma trên MongoDB
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "mongo-audit-fail-01")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-mongo-rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new PlaceOrderRequest(List.of(
                                new OrderItemRequest(available.getId(), 1),
                                new OrderItemRequest(empty.getId(), 1))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.INSUFFICIENT_STOCK.getCode()));

        long rollbackAuditCount = mongoTemplate.count(
                Query.query(Criteria.where("traceId").is("trace-mongo-rollback")),
                OrderAuditLog.class);
        assertEquals(0L, rollbackAuditCount);

        // 2. Đặt đơn hợp lệ kèm X-Trace-Id -> đợi sự kiện CREATED ghi xong xuống MongoDB
        MvcResult createResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "mongo-audit-ok-01")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-mongo-it-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new PlaceOrderRequest(List.of(
                                new OrderItemRequest(available.getId(), 2))))))
                .andExpect(status().isCreated())
                .andReturn();
        long orderId = objectMapper.readTree(createResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        awaitAuditCount(orderId, 1);

        // 3. Chuyển trạng thái PENDING -> CONFIRMED -> đợi sự kiện STATUS_CHANGED ghi xong
        mockMvc.perform(patch("/api/v1/orders/{id}/status", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-mongo-it-02")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Verified by staff"))))
                .andExpect(status().isOk());
        awaitAuditCount(orderId, 2);

        // 4. Khách hủy đơn -> đợi đủ 3 sự kiện bất đồng bộ
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-mongo-it-03")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Changed my mind"))))
                .andExpect(status().isOk());
        awaitAuditCount(orderId, 3);

        // 5. Truy vấn GET /api/v1/orders/{id}/audit-logs -> xác nhận thứ tự mới nhất trước và đủ metadata/traceId
        mockMvc.perform(get("/api/v1/orders/{id}/audit-logs", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].action").value(MongoOrderAuditWriter.ACTION_CANCELLED))
                .andExpect(jsonPath("$.data[0].previousStatus").value(OrderStatus.CONFIRMED.name()))
                .andExpect(jsonPath("$.data[0].newStatus").value(OrderStatus.CANCELLED.name()))
                .andExpect(jsonPath("$.data[0].metadata.reason").value("Changed my mind"))
                .andExpect(jsonPath("$.data[1].action").value(MongoOrderAuditWriter.ACTION_STATUS_CHANGED))
                .andExpect(jsonPath("$.data[1].previousStatus").value(OrderStatus.PENDING.name()))
                .andExpect(jsonPath("$.data[1].newStatus").value(OrderStatus.CONFIRMED.name()))
                .andExpect(jsonPath("$.data[2].action").value(MongoOrderAuditWriter.ACTION_CREATED))
                .andExpect(jsonPath("$.data[2].newStatus").value(OrderStatus.PENDING.name()))
                .andExpect(jsonPath("$.data[2].traceId").value("trace-mongo-it-01"))
                .andExpect(jsonPath("$.data[2].metadata.totalAmount").value("3000.00"));
    }

    @Test
    void productSpecsCrud_shouldSupportDynamicSchemasAtomicUpsertCategoryTagSearchAndAdminDelete()
            throws Exception {
        Product laptop = seedProduct(
                "MONGO-IT-LAP-1", "MacBook Pro 14", "MONGO_LAPTOP", "2499.00", 8, ProductStatus.ACTIVE);
        Product phone = seedProduct(
                "MONGO-IT-PHN-1", "Galaxy S25 Ultra", "MONGO_SMARTPHONE", "1299.00", 12, ProductStatus.ACTIVE);
        AuthenticatedUser customer = registerAndLogin("mongo_it_spec_cust", "Spec Customer", null);
        AuthenticatedUser staff = registerAndLogin("mongo_it_spec_staff", "Spec Staff", Role.ROLE_STAFF);
        AuthenticatedUser admin = registerAndLogin("mongo_it_spec_admin", "Spec Admin", Role.ROLE_ADMIN);

        // 1. STAFF PUT thông số Laptop kèm tag dư khoảng trắng & trùng lặp -> chuẩn hóa thành ["ultrabook", "pro"]
        Map<String, Object> laptopAttrsV1 = new LinkedHashMap<>();
        laptopAttrsV1.put("cpu", "M3 Pro");
        laptopAttrsV1.put("ramGb", 36);
        laptopAttrsV1.put("ssdGb", 1024);
        UpsertProductSpecRequest laptopReqV1 = new UpsertProductSpecRequest(
                laptopAttrsV1,
                List.of("  ultrabook ", "pro", "pro", "   "));

        mockMvc.perform(put("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(laptopReqV1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.productId").value(laptop.getId()))
                .andExpect(jsonPath("$.data.sku").value("MONGO-IT-LAP-1"))
                .andExpect(jsonPath("$.data.category").value("MONGO_LAPTOP"))
                .andExpect(jsonPath("$.data.attributes.cpu").value("M3 Pro"))
                .andExpect(jsonPath("$.data.attributes.ramGb").value(36))
                .andExpect(jsonPath("$.data.tags.length()").value(2))
                .andExpect(jsonPath("$.data.tags[0]").value("ultrabook"))
                .andExpect(jsonPath("$.data.tags[1]").value("pro"));

        // 2. PUT đè lại cùng laptopId -> Atomic Upsert giữ đúng 1 document duy nhất cho laptopId
        Map<String, Object> laptopAttrsV2 = new LinkedHashMap<>();
        laptopAttrsV2.put("cpu", "M4 Max");
        laptopAttrsV2.put("ramGb", 64);
        laptopAttrsV2.put("ports", List.of("Thunderbolt 5", "HDMI 2.1"));
        mockMvc.perform(put("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpsertProductSpecRequest(laptopAttrsV2, List.of("ultrabook", "workstation")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attributes.cpu").value("M4 Max"))
                .andExpect(jsonPath("$.data.attributes.ramGb").value(64));

        long laptopDocCount = mongoTemplate.count(
                Query.query(Criteria.where("productId").is(laptop.getId())),
                ProductSpecDocument.class);
        assertEquals(1L, laptopDocCount);

        // 3. PUT thông số Smartphone với schema hoàn toàn khác Laptop
        Map<String, Object> phoneAttrs = new LinkedHashMap<>();
        phoneAttrs.put("chip", "Snapdragon 8 Gen 3");
        phoneAttrs.put("batteryMah", 5000);
        mockMvc.perform(put("/api/v1/products/{productId}/specs", phone.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpsertProductSpecRequest(phoneAttrs, List.of("flagship", "5g")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attributes.chip").value("Snapdragon 8 Gen 3"))
                .andExpect(jsonPath("$.data.attributes.batteryMah").value(5000));

        // 4. Người dùng đã đăng nhập (kể cả CUSTOMER) đọc được GET /{productId}/specs và tìm theo category + tag
        mockMvc.perform(get("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attributes.cpu").value("M4 Max"));

        mockMvc.perform(get("/api/v1/products/specs")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .param("category", "MONGO_LAPTOP")
                        .param("tag", "ultrabook"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].productId").value(laptop.getId()));

        // 5. DELETE: STAFF bị chặn 403, ADMIN xóa thành công 200 -> GET lại trả 404 RESOURCE_NOT_FOUND
        mockMvc.perform(delete("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(delete("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + admin.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        assertTrue(productSpecRepository.findByProductId(laptop.getId()).isEmpty());

        mockMvc.perform(get("/api/v1/products/{productId}/specs", laptop.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.RESOURCE_NOT_FOUND.getCode()));
    }

    @Test
    void productSpecsGuards_shouldRejectMissingMysqlProductAndUnsafeMongoAttributeKeys() throws Exception {
        Product product = seedProduct("MONGO-IT-GRD-1", "Guard Product", "GUARD_CAT", "50.00", 5, ProductStatus.ACTIVE);
        AuthenticatedUser staff = registerAndLogin("mongo_it_grd_staff", "Guard Staff", Role.ROLE_STAFF);

        // 1. productId không tồn tại trong MySQL -> 404 PRODUCT_NOT_FOUND
        mockMvc.perform(put("/api/v1/products/{productId}/specs", 999_999L)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpsertProductSpecRequest(Map.of("color", "black"), List.of("test")))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.PRODUCT_NOT_FOUND.getCode()));

        // 2. Chặn key "$", ".", blank, trùng key sau strip() và nested list vượt ngưỡng độ sâu -> 400 VALIDATION_ERROR
        Map<String, Object> duplicateAfterStrip = new LinkedHashMap<>();
        duplicateAfterStrip.put("cpu", "M4");
        duplicateAfterStrip.put(" cpu ", "M4 Pro");
        List<Object> deepNestedList = List.of(List.of(List.of(List.of(List.of("too-deep")))));

        List<Map<String, Object>> unsafePayloads = List.of(
                Map.of("$set", "malicious"),
                Map.of("cpu.cores", 12),
                Map.of("   ", "blank-key"),
                Map.of("nested", Map.of("$where", "1==1")),
                duplicateAfterStrip,
                Map.of("matrix", deepNestedList));

        for (Map<String, Object> unsafeAttributes : unsafePayloads) {
            mockMvc.perform(put("/api/v1/products/{productId}/specs", product.getId())
                            .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    new UpsertProductSpecRequest(unsafeAttributes, List.of("unsafe")))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()));
        }

        assertTrue(productSpecRepository.findByProductId(product.getId()).isEmpty());
    }

    @Test
    void auditSummaryAggregation_shouldGroupByActionAndActorRoleWithTimeRangeFilter() throws Exception {
        AuthenticatedUser staff = registerAndLogin("mongo_it_agg_staff", "Agg Staff", Role.ROLE_STAFF);

        // Dùng cửa sổ thời gian cô lập trong quá khứ để không bị nhiễu bởi event thật của các bài test khác
        Instant t1 = Instant.parse("2025-01-15T10:00:00Z");
        Instant t2 = Instant.parse("2025-01-15T11:00:00Z");

        orderAuditLogRepository.saveAll(List.of(
                OrderAuditLog.builder()
                        .orderId(930_001L)
                        .orderCode("ORD-AGG-OLD")
                        .action(MongoOrderAuditWriter.ACTION_CREATED)
                        .actorUsername("old_user")
                        .actorRole(Role.ROLE_CUSTOMER)
                        .createdAt(t1.minusSeconds(60))
                        .build(),
                OrderAuditLog.builder()
                        .orderId(930_002L)
                        .orderCode("ORD-AGG-01")
                        .action(MongoOrderAuditWriter.ACTION_CREATED)
                        .actorUsername("cust_1")
                        .actorRole(Role.ROLE_CUSTOMER)
                        .createdAt(t1.plusSeconds(10))
                        .build(),
                OrderAuditLog.builder()
                        .orderId(930_003L)
                        .orderCode("ORD-AGG-02")
                        .action(MongoOrderAuditWriter.ACTION_CREATED)
                        .actorUsername("cust_2")
                        .actorRole(Role.ROLE_CUSTOMER)
                        .createdAt(t1.plusSeconds(300))
                        .build(),
                OrderAuditLog.builder()
                        .orderId(930_002L)
                        .orderCode("ORD-AGG-01")
                        .action(MongoOrderAuditWriter.ACTION_STATUS_CHANGED)
                        .actorUsername("staff_1")
                        .actorRole(Role.ROLE_STAFF)
                        .createdAt(t1.plusSeconds(600))
                        .build(),
                OrderAuditLog.builder()
                        .orderId(930_003L)
                        .orderCode("ORD-AGG-02")
                        .action(MongoOrderAuditWriter.ACTION_CANCELLED)
                        .actorUsername("admin_1")
                        .actorRole(Role.ROLE_ADMIN)
                        .createdAt(t1.plusSeconds(900))
                        .build()));

        // $match sớm phải loại bỏ bản ghi cũ hơn t1, chỉ tổng hợp đúng 4 sự kiện trong [t1, t2]
        mockMvc.perform(get("/api/v1/orders/audit-logs/summary")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .param("from", t1.toString())
                        .param("to", t2.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalEvents").value(4))
                .andExpect(jsonPath("$.data.byAction.length()").value(3))
                .andExpect(jsonPath("$.data.byAction[0].action").value(MongoOrderAuditWriter.ACTION_CREATED))
                .andExpect(jsonPath("$.data.byAction[0].count").value(2))
                .andExpect(jsonPath("$.data.byAction[0].latestOccurredAt").value(t1.plusSeconds(300).toString()))
                .andExpect(jsonPath("$.data.byAction[1].action").value(MongoOrderAuditWriter.ACTION_CANCELLED))
                .andExpect(jsonPath("$.data.byAction[1].count").value(1))
                .andExpect(jsonPath("$.data.byAction[2].action").value(MongoOrderAuditWriter.ACTION_STATUS_CHANGED))
                .andExpect(jsonPath("$.data.byAction[2].count").value(1))
                .andExpect(jsonPath("$.data.byActorRole.length()").value(3))
                .andExpect(jsonPath("$.data.byActorRole[0].actorRole").value(Role.ROLE_CUSTOMER))
                .andExpect(jsonPath("$.data.byActorRole[0].count").value(2))
                .andExpect(jsonPath("$.data.byActorRole[1].actorRole").value(Role.ROLE_ADMIN))
                .andExpect(jsonPath("$.data.byActorRole[1].count").value(1))
                .andExpect(jsonPath("$.data.byActorRole[2].actorRole").value(Role.ROLE_STAFF))
                .andExpect(jsonPath("$.data.byActorRole[2].count").value(1));

        // from > to -> 400 VALIDATION_ERROR
        mockMvc.perform(get("/api/v1/orders/audit-logs/summary")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .param("from", t2.toString())
                        .param("to", t1.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()));
    }

    @Test
    void orderAuditEndpoints_shouldEnforceAdminOrStaffRbacAnd404ForMissingOrder() throws Exception {
        AuthenticatedUser customer = registerAndLogin("mongo_it_rbac_cust", "RBAC Customer", null);
        AuthenticatedUser staff = registerAndLogin("mongo_it_rbac_staff", "RBAC Staff", Role.ROLE_STAFF);

        mockMvc.perform(get("/api/v1/orders/{id}/audit-logs", 1L)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(get("/api/v1/orders/audit-logs/summary")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(get("/api/v1/orders/{id}/audit-logs", 999_999L)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.ORDER_NOT_FOUND.getCode()));
    }

    @Test
    void mongoCollections_shouldHaveRequiredCompoundAndUniqueIndexesCreated() {
        List<IndexInfo> auditIndexes = mongoTemplate.indexOps(OrderAuditLog.class).getIndexInfo();
        boolean hasAuditOrderCreatedIndex = auditIndexes.stream().anyMatch(index ->
                "idx_order_audit_order_created".equals(index.getName())
                        && index.getIndexFields().size() == 2
                        && isField(index.getIndexFields().get(0), "orderId", Sort.Direction.ASC)
                        && isField(index.getIndexFields().get(1), "createdAt", Sort.Direction.DESC));
        assertTrue(hasAuditOrderCreatedIndex, () -> "Missing orderId+createdAt index: " + auditIndexes);

        boolean hasAuditCreatedActionIndex = auditIndexes.stream().anyMatch(index ->
                "idx_order_audit_created_action".equals(index.getName())
                        && index.getIndexFields().size() == 2
                        && isField(index.getIndexFields().get(0), "createdAt", Sort.Direction.DESC)
                        && isField(index.getIndexFields().get(1), "action", Sort.Direction.ASC));
        assertTrue(hasAuditCreatedActionIndex, () -> "Missing createdAt+action index: " + auditIndexes);

        List<IndexInfo> specIndexes = mongoTemplate.indexOps(ProductSpecDocument.class).getIndexInfo();
        boolean hasUniqueProductIdIndex = specIndexes.stream().anyMatch(index ->
                index.isUnique()
                        && index.getIndexFields().size() == 1
                        && "productId".equals(index.getIndexFields().get(0).getKey()));
        assertTrue(hasUniqueProductIdIndex, () -> "Missing unique productId index: " + specIndexes);

        boolean hasCategoryTagsUpdatedIndex = specIndexes.stream().anyMatch(index ->
                "idx_product_spec_cat_tags_updated".equals(index.getName())
                        && index.getIndexFields().size() == 3
                        && isField(index.getIndexFields().get(0), "category", Sort.Direction.ASC)
                        && isField(index.getIndexFields().get(1), "tags", Sort.Direction.ASC)
                        && isField(index.getIndexFields().get(2), "updatedAt", Sort.Direction.DESC));
        assertTrue(hasCategoryTagsUpdatedIndex, () -> "Missing category+tags+updatedAt index: " + specIndexes);
    }

    private void awaitAuditCount(long orderId, int expectedCount) {
        // Polling có deadline dùng hiệu có dấu chống wrap-around 64-bit của System.nanoTime()
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() - deadlineNanos < 0L) {
            if (orderAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(orderId).size() >= expectedCount) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        assertEquals(
                expectedCount,
                orderAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(orderId).size(),
                "Timed out waiting for async MongoDB audit logs for orderId=" + orderId);
    }

    private static boolean isField(IndexField field, String key, Sort.Direction direction) {
        return key.equals(field.getKey()) && direction.equals(field.getDirection());
    }

    private Product seedProduct(String sku, String name, String category, String price, int stock, ProductStatus status) {
        return productRepository.saveAndFlush(Product.builder()
                .sku(sku)
                .name(name)
                .category(category)
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build());
    }

    private AuthenticatedUser registerAndLogin(String username, String fullName, String extraRole) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, "MongoPass@123", fullName))))
                .andExpect(status().isCreated());

        if (extraRole != null) {
            jdbcTemplate.update(
                    """
                    INSERT INTO user_roles (user_id, role_id)
                    SELECT u.id, r.id
                      FROM users u
                      JOIN roles r ON r.code = ?
                     WHERE u.username = ?
                    """,
                    extraRole,
                    username);
        }

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, "MongoPass@123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(loginResult.getResponse().getContentAsString()).path("data");
        return new AuthenticatedUser(data.path("user").path("id").asLong(), data.path("accessToken").asString());
    }

    private void cleanupTestData() {
        List<Long> userIds = jdbcTemplate.queryForList(
                "SELECT id FROM users WHERE username LIKE ?",
                Long.class,
                TEST_USERNAME_PREFIX + "%");
        for (Long userId : userIds) {
            List<Long> orderIds = jdbcTemplate.queryForList(
                    "SELECT id FROM orders WHERE customer_id = ?",
                    Long.class,
                    userId);
            if (!orderIds.isEmpty()) {
                mongoTemplate.remove(Query.query(Criteria.where("orderId").in(orderIds)), OrderAuditLog.class);
            }
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id = ?", userId);
            redisTemplate.delete("portal:auth:revoked-before:" + userId);
            Set<String> refreshKeys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (refreshKeys != null && !refreshKeys.isEmpty()) {
                redisTemplate.delete(refreshKeys);
            }
            Set<String> idempotencyKeys = redisTemplate.keys("portal:order:idempotency:" + userId + ":*");
            if (idempotencyKeys != null && !idempotencyKeys.isEmpty()) {
                redisTemplate.delete(idempotencyKeys);
            }
        }

        List<Long> productIds = jdbcTemplate.queryForList(
                "SELECT id FROM products WHERE sku LIKE ?",
                Long.class,
                TEST_SKU_PREFIX + "%");
        if (!productIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("productId").in(productIds)), ProductSpecDocument.class);
        }
        mongoTemplate.remove(Query.query(Criteria.where("sku").regex("^" + TEST_SKU_PREFIX)), ProductSpecDocument.class);
        mongoTemplate.remove(Query.query(Criteria.where("orderId").gte(TEST_ORDER_ID_MIN)), OrderAuditLog.class);

        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
    }

    private record AuthenticatedUser(long userId, String accessToken) {
    }
}
