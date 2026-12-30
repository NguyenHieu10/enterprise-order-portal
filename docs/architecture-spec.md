# Đặc Tả Kỹ Thuật — Enterprise Order, Inventory & Backoffice Portal

## 1. Phạm Vi & Tổng Quan Kiến Trúc

Hệ thống quản trị đơn hàng, tồn kho chịu tải đồng thời cao và cổng vận hành nội bộ (Admin Backoffice) áp dụng mô hình **Polyglot Persistence** nhằm tách biệt workload giao dịch tài chính/tồn kho yêu cầu ACID khỏi dữ liệu bán cấu trúc và luồng ghi audit log tần suất cao.

### 1.1. Công Nghệ & Thành Phần Vận Hành

| Tầng hệ thống | Công nghệ / Phiên bản | Vai trò kỹ thuật |
| :--- | :--- | :--- |
| Backend Runtime | Java 17, Spring Boot 4.2.0 (Spring 7.1, Spring MVC, Spring AOP) | Cung cấp REST API, xử lý nghiệp vụ và AOP qua annotation (`@RateLimit`, `@LogExecutionTime`) |
| Cơ sở dữ liệu quan hệ (RDBMS) | MySQL 8.0 (InnoDB, `utf8mb4_unicode_ci`), Flyway 12, Hibernate 7, HikariCP | Lưu dữ liệu giao dịch lõi yêu cầu ACID (`roles`, `users`, `user_roles`, `products`, `orders`, `order_items`) |
| Cơ sở dữ liệu NoSQL (Document) | MongoDB 7.0 (WiredTiger), Spring Data MongoDB | Lưu thông số sản phẩm động (`product_specifications`) và audit log đơn hàng dạng append-only (`order_audit_logs`) |
| Cache & Distributed State | Redis 7.2 (Lettuce), Spring Data Redis | Cache-Aside chi tiết sản phẩm, khóa Idempotency đặt hàng (`SET NX EX`), JWT Blacklist và Refresh Token Rotation |
| Bảo mật | Spring Security 7, JJWT 0.12.6, BCrypt | Tách 3 `SecurityFilterChain`: Stateless JWT (`/api/**`, `/actuator/**`) và Stateful Session + CSRF (`/admin/**`) |
| Giao diện Backoffice | Thymeleaf, Bootstrap 5, jQuery 3.7 | Render layout phía server kết hợp thao tác AJAX chống DOM-XSS qua cầu nối Session-to-JWT |
| Tài liệu API & Observability | SpringDoc OpenAPI 3.0.0, Spring Boot Actuator, Micrometer, Logback MDC | Đặc tả OpenAPI `/api/v1/**`, custom health (`hikariPool`, `orderAsyncPool`), latency percentiles và `traceId` |
| Kiểm thử | JUnit 5, Mockito, AssertJ, Spring Security Test, Testcontainers 2.0.5 | Pure Unit Test (PCL), Integration Test cô lập 3 container và Concurrency Test 50 luồng |

### 1.2. Phạm Vi Triển Khai

- **Phạm vi hiện tại:** Hạ tầng Docker local qua `docker-compose.yml` (MySQL 8.0, MongoDB 7.0, Redis 7.2) và bộ Integration/Concurrency Test cô lập bằng Testcontainers 2.0.5.
- **Hạng mục mở rộng dự kiến:** Multi-stage `Dockerfile` đóng gói ứng dụng, điều phối full-stack qua Docker Compose, Reverse Proxy (Nginx) và CI/CD pipeline.

---

## 2. Cấu Trúc Package (Clean Layered Architecture)

Mã nguồn gốc đặt tại `src/main/java/com/enterprise/portal`:

```text
com.enterprise.portal
├── aop                 # @RateLimit, @LogExecutionTime, InMemoryRateLimitStore, Aspects
├── config              # SecurityConfig, AsyncConfig, OpenApiConfig, JwtProperties
├── controller
│   ├── api             # REST API (Auth, Product, ProductSpec, Order, OrderAudit)
│   └── view            # Backoffice View (/admin/**) & cầu nối Session-to-JWT (/admin/session-token)
├── core
│   └── cache           # LocalCache, InMemoryTtlCache (ConcurrentHashMap + eviction theo TTL)
├── dto
│   ├── request         # Input records + Jakarta Bean Validation (@ValidSku, @ValidPriceRange)
│   └── response        # ApiResponse<T>, PageResponse<T>, FieldErrorDetail, DTO & projection
├── entity
│   ├── mysql           # JPA Entities (User, Role, Product, Order, OrderItem) & enum trạng thái
│   └── mongo           # MongoDB Documents (ProductSpecDocument, OrderAuditLog)
├── event               # OrderCreatedEvent, OrderStatusChangedEvent, ProductCacheInvalidationEvent & listeners
├── exception           # BusinessException, ErrorCode, GlobalExceptionHandler
├── observability       # HikariPoolHealthIndicator, OrderAsyncPoolHealthIndicator, PortalBusinessMetrics, LatencyStats, MysqlSlowQueryDiagnosticsRepository
├── repository
│   ├── mysql           # JpaRepository, Two-Step Pagination, JDBC Batching, truy vấn EXPLAIN
│   └── mongo           # MongoRepository & Aggregation Pipeline trên MongoTemplate
├── security            # JwtAuthenticationFilter, JwtTokenProvider, PortalUserDetails, Redis token/blacklist stores, REST 401/403 handlers
├── service
│   ├── impl            # Xử lý nghiệp vụ (Auth, Product, Order, OrderQuery, ProductSpec, OrderAudit, RedisProductCache, RedisOrderIdempotency)
│   ├── importer        # Import CSV theo lô đa luồng (ProductBatchImportService, ProductBulkImportService)
│   └── report          # OrderStatisticsService & OrderDashboardAggregator (CompletableFuture song song)
└── util                # TraceIdFilter, RedisKeys
```

---

## 3. Thiết Kế Cơ Sở Dữ Liệu Quan Hệ (MySQL 8.0)

Cơ sở dữ liệu `order_portal_db` sử dụng InnoDB và `utf8mb4_unicode_ci`. Schema chính thức được quản lý tập trung bằng Flyway tại `src/main/resources/db/migration/` (`V1__init_schema.sql`, `V2__seed_initial_data.sql`, `V3__add_order_idempotency_and_created_index.sql`) kết hợp `spring.jpa.hibernate.ddl-auto: validate`. Dữ liệu tài khoản/sản phẩm demo cho local được cô lập tại `src/main/resources/db/local-seed/R__seed_demo_users_and_products.sql` và **chỉ chạy khi kích hoạt tường minh profile `dev`** (`SPRING_PROFILES_ACTIVE=dev`).

### 3.1. Danh Sách Bảng & Ràng Buộc Dữ Liệu

| Bảng | Khóa chính & Ràng buộc duy nhất | Cột chính & Ràng buộc dữ liệu |
| :--- | :--- | :--- |
| `roles` | PK `id`; UNIQUE `code` | `code VARCHAR(30)` — dữ liệu seed mặc định: `ROLE_ADMIN`, `ROLE_STAFF`, `ROLE_CUSTOMER`. |
| `users` | PK `id`; UNIQUE `username` | `username VARCHAR(50)`, `password_hash VARCHAR(255)` (BCrypt), `full_name VARCHAR(100)`, `status VARCHAR(20)` (`ACTIVE`, `LOCKED`), `created_at DATETIME(6)`. |
| `user_roles` | PK tổ hợp `(user_id, role_id)` | FK `fk_user_roles_user` -> `users.id`; FK `fk_user_roles_role` -> `roles.id`. |
| `products` | PK `id`; UNIQUE `idx_products_sku (sku)` | `sku VARCHAR(50)`, `name VARCHAR(150)`, `category VARCHAR(50)`, `price DECIMAL(15,2)`, `stock INT >= 0`, `status VARCHAR(20)` (`ACTIVE`, `OUT_OF_STOCK`, `DISCONTINUED`), `version BIGINT` (`@Version`), `created_at`, `updated_at`. |
| `orders` | PK `id`; UNIQUE `idx_orders_code (order_code)`; UNIQUE `uk_orders_customer_idempotency (customer_id, idempotency_key)` | `order_code VARCHAR(32)` (`ORD-YYYYMMDD-XXXXXXXX`), `idempotency_key VARCHAR(64) NULL`, `customer_id BIGINT`, `customer_name VARCHAR(100)` (snapshot họ tên thật từ JWT claim `fn`), `status VARCHAR(20)`, `total_amount DECIMAL(15,2)`, `version BIGINT` (`@Version`), `created_at`, `updated_at`. |
| `order_items` | PK `id`; FK `fk_order_items_order` -> `orders.id` (`ON DELETE CASCADE`) | `order_id BIGINT`, `product_id BIGINT`, `product_name_snapshot VARCHAR(150)`, `unit_price DECIMAL(15,2)`, `quantity INT`, `subtotal DECIMAL(15,2)`. **Ràng buộc:** PHẢI lưu snapshot `product_name_snapshot` và `unit_price` lúc đặt hàng để dữ liệu hóa đơn không bị thay đổi khi master data `products` cập nhật giá hoặc tên. |

**Quy tắc thay đổi Schema (Schema Migration Policy):** Mọi thay đổi bảng, cột hoặc constraint mới PHẢI phát hành qua Flyway migration mới từ `V4__*.sql` trở đi theo nguyên tắc backward-compatible (Expand-and-Contract); KHÔNG ĐƯỢC sửa trực tiếp các file migration đã phát hành (`V1`–`V3`).

### 3.2. Chiến Lược Đánh Index (MySQL InnoDB)

| Bảng | Tên Index | Cột đánh Index | Truy vấn phục vụ |
| :--- | :--- | :--- | :--- |
| `roles` | `UNIQUE` | `(code)` | Tra cứu vai trò theo mã quyền |
| `users` | `UNIQUE` | `(username)` | Tra cứu đăng nhập và chặn đăng ký trùng tài khoản |
| `products` | `idx_products_sku` (`UNIQUE`) | `(sku)` | Đảm bảo SKU duy nhất và phục vụ bulk upsert CSV |
| `products` | `idx_products_category_status_price` | `(category, status, price)` | Lọc theo danh mục/trạng thái và sắp xếp theo giá không phát sinh filesort |
| `orders` | `idx_orders_code` (`UNIQUE`) | `(order_code)` | Tra cứu đơn hàng theo `orderCode` |
| `orders` | `uk_orders_customer_idempotency` (`UNIQUE`) | `(customer_id, idempotency_key)` | Chốt chặn cuối ở DB chống tạo đơn trùng ngay cả khi Redis mất khóa hoặc quá thời gian chờ khóa InnoDB |
| `orders` | `idx_orders_customer_status_created` | `(customer_id, status, created_at)` | Lịch sử đơn theo khách hàng (`GET /api/v1/orders/me`) và lọc đơn trên Backoffice |
| `orders` | `idx_orders_created_at` | `(created_at, id)` | Phục vụ sắp xếp mặc định `ORDER BY created_at DESC, id DESC` ở danh sách đơn Backoffice không cần filesort |
| `order_items` | `idx_order_items_order_id`, `idx_order_items_product_id` | `(order_id)`, `(product_id)` | Tải danh sách item bằng mệnh đề `IN` trong Two-Step Pagination và tra cứu theo sản phẩm |

### 3.3. Ràng Buộc Ánh Xạ JPA (`entity/mysql/`)

- Mọi trường tiền tệ (`price`, `unitPrice`, `subtotal`, `totalAmount`) PHẢI dùng `BigDecimal` khớp `DECIMAL(15, 2)`; thời gian dùng `LocalDateTime` nhất quán theo múi giờ `Asia/Ho_Chi_Minh`.
- KHÔNG ĐƯỢC dùng `@Data` của Lombok trên `@Entity`; chỉ dùng `@Getter`/`@Setter`/`@Builder` và `equals`/`hashCode` an toàn theo định danh ổn định.
- Mọi quan hệ `@ManyToOne` và `@OneToOne` PHẢI khai báo tường minh `fetch = FetchType.LAZY`; `spring.jpa.open-in-view` PHẢI tắt (`false`) để phát hiện sớm `LazyInitializationException`.
- `Order` sở hữu `orderItems` (`cascade = CascadeType.ALL, orphanRemoval = true`) và đồng bộ quan hệ 2 chiều qua `addItem(OrderItem)`.

---

## 4. Thiết Kế Cơ Sở Dữ Liệu NoSQL (MongoDB 7.0)

Cơ sở dữ liệu `order_portal_logs` (bật `auto-index-creation: true`) lưu dữ liệu bán cấu trúc và luồng ghi append-only nhằm giảm tải ghi và truy vấn tổng hợp cho MySQL.

### 4.1. Collection `order_audit_logs` (`OrderAuditLog`)

| Trường | Kiểu dữ liệu | Index & Ghi chú |
| :--- | :--- | :--- |
| `id` | `String` (`@Id`) | ObjectId |
| `orderId` | `Long` | `@Indexed`; cột dẫn đầu của `idx_order_audit_order_created` |
| `orderCode` | `String` | `@Indexed` |
| `action` | `String` | `CREATED`, `STATUS_CHANGED`, `CANCELLED` |
| `previousStatus`, `newStatus` | `String` | Trạng thái trước và sau khi chuyển đổi |
| `actorUsername`, `actorRole` | `String` | Tài khoản và vai trò người thực hiện thao tác |
| `clientIp`, `traceId` | `String` | Ngữ cảnh truy vết request |
| `metadata` | `Map<String, Object>` | Dữ liệu mở rộng; giá trị tiền tệ (`totalAmount`) PHẢI lưu dạng chuỗi `BigDecimal#toPlainString()` |
| `createdAt` | `Instant` | Compound Indexes: `idx_order_audit_order_created { orderId: 1, createdAt: -1 }`, `idx_order_audit_created_action { createdAt: -1, action: 1 }` |

### 4.2. Collection `product_specifications` (`ProductSpecDocument`)

| Trường | Kiểu dữ liệu | Index & Ghi chú |
| :--- | :--- | :--- |
| `id` | `String` (`@Id`) | ObjectId |
| `productId` | `Long` | `@Indexed(unique = true)` — liên kết logic tới `products.id`; ghi bằng atomic upsert (`findAndModify` bật `upsert(true).returnNew(true)`) |
| `sku`, `category` | `String` | `@Indexed` |
| `attributes` | `Map<String, Object>` | Thuộc tính kỹ thuật động theo ngành hàng; PHẢI sanitize đệ quy chặn key bắt đầu bằng `$` hoặc chứa `.` (chống MongoDB Operator/Dot-Notation Injection) |
| `tags` | `List<String>` | Multikey Index |
| `updatedAt` | `Instant` | Compound Index theo quy tắc ESR: `idx_product_spec_cat_tags_updated { category: 1, tags: 1, updatedAt: -1 }` |

---

## 5. Thiết Kế Redis 7.2 & Quy Ước Key (`RedisKeys`)

Mọi Redis key tuân thủ định dạng `portal:{domain}:{entity}:{identifier}` và quản lý tập trung tại `com.enterprise.portal.util.RedisKeys`:

| Mục đích | Mẫu Key | Định dạng giá trị | TTL & Chính sách vận hành |
| :--- | :--- | :--- | :--- |
| Cache chi tiết sản phẩm | `portal:cache:product:{productId}` | JSON (`ProductResponse`) | `10 phút` + jitter ngẫu nhiên `[0, 60s]` (chống Avalanche); xóa (`DEL`) tại `AFTER_COMMIT`; JVM Single-Flight chống Stampede kể cả khi Redis `DEGRADED` |
| Cache sản phẩm rỗng | `portal:cache:product:null:{productId}` | `"NULL"` | `60 giây` (chống Penetration, đọc gộp 1 RTT bằng `MGET`) |
| Chống đặt đơn trùng (Idempotency) | `portal:order:idempotency:{customerId}:{key}` | JSON (`IdempotencyRecord`) | `30 giây` (`IN_PROGRESS` khóa bằng `SET NX EX`) -> `24 giờ` (`COMPLETED` trả lại response đã lưu); xóa khóa ngay nếu lỗi nghiệp vụ/DB |
| Blacklist JWT Access Token | `portal:auth:blacklist:{jti}` | `"REVOKED"` | Bằng thời gian sống còn lại của Access Token |
| Thu hồi toàn bộ token theo user | `portal:auth:revoked-before:{userId}` | Epoch millis | Bằng TTL Access Token tối đa; áp dụng khi `ADMIN` khóa tài khoản |
| Lưu Refresh Token | `portal:auth:refresh:{userId}:{tokenId}` | `"ACTIVE"` | `7 ngày`; hỗ trợ Refresh Token Rotation và thu hồi toàn bộ phiên của user |
| Key Rate Limit | `portal:ratelimit:{endpointKey}:{clientKey}` | Bộ đếm fixed-window | Hiện chạy trên `InMemoryRateLimitStore` (`ConcurrentHashMap` + single-flight eviction) qua interface `RateLimitStore`; sẵn sàng chuyển sang Redis cho đa node |

---

## 6. Kiến Trúc Bảo Mật & Danh Mục API

> **Lưu ý đặc tả chi tiết payload:** Toàn bộ schema request/response chi tiết và giao diện gọi thử của nhóm `/api/v1/**` được sinh tự động qua OpenAPI 3 tại `/swagger-ui/index.html` và `/v3/api-docs/portal-api-v1`. Bảng dưới đây mô tả phạm vi chức năng, phân quyền và ràng buộc kỹ thuật của từng endpoint để BA, Dev và QA đối chiếu.

### 6.1. Cô Lập 3 Chuỗi Bảo Mật (`SecurityConfig`)

| Thứ tự | Đường dẫn khớp | Session / CSRF | Cơ chế xác thực & Quy tắc truy cập |
| :---: | :--- | :--- | :--- |
| `@Order(1)` | `/api/**` | `STATELESS`, tắt CSRF | `JwtAuthenticationFilter` + JSON `401`/`403`; mở công khai `/api/v1/auth/{register,login,refresh}`; còn lại yêu cầu xác thực + `@PreAuthorize` |
| `@Order(2)` | `/actuator/**` | `STATELESS`, tắt CSRF | Zero-Trust: mở `/actuator/health{,/liveness,/readiness}` cho probe; chỉ `ROLE_ADMIN` được gọi `/actuator/info`, `/actuator/metrics/**`; chặn mọi endpoint khác bằng `.anyRequest().denyAll()` |
| `@Order(3)` | `/**` (Backoffice & Docs) | Stateful `HttpSession`, bật CSRF | Mở `/admin/login` (có `AdminLoginRateLimitFilter` 10 req/60s theo IP), `/admin/403`, `/css/**`, `/js/**`, `/v3/api-docs/**`, `/swagger-ui/**` (Swagger mặc định tắt ở `application.yml`, chỉ bật ở profile `dev`); chỉ `ROLE_ADMIN`/`ROLE_STAFF` vào `/admin/**`; `AdminSessionRevocationFilter` hủy ngay phiên SSR khi tài khoản bị khóa; áp dụng CSP (không `'unsafe-inline'` trên `script-src`), `X-Frame-Options: DENY`, `Referrer-Policy` |

### 6.2. Cấu Trúc Phản Hồi JSON Thống Nhất (`ApiResponse<T>`)

```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation completed successfully",
  "data": {},
  "traceId": "9f82a1c4",
  "timestamp": "2026-12-29T15:30:00Z"
}
```

### 6.3. Danh Mục Endpoint & Ma Trận Phân Quyền

#### 6.3.1. Nhóm Xác Thực & Tài Khoản (`/api/v1/auth`)

| Method & Endpoint | Quyền truy cập | Mô tả chức năng & Ràng buộc chính |
| :--- | :--- | :--- |
| `POST /api/v1/auth/register` | Công khai | Đăng ký tài khoản `ROLE_CUSTOMER`, băm mật khẩu BCrypt, kiểm tra trùng `username` (`409 DUPLICATE_USERNAME`), giới hạn `@RateLimit` 10 req/60s theo IP |
| `POST /api/v1/auth/login` | Công khai | Xác thực tài khoản, cấp cặp Access Token (`15 phút`, mang claim `uid`, `fn`, `roles`, `typ=ACCESS`) và Refresh Token (`7 ngày`, lưu Redis), giới hạn `@RateLimit` 10 req/60s theo IP |
| `POST /api/v1/auth/refresh` | Công khai | Xoay vòng Refresh Token (Refresh Token Rotation): thu hồi token cũ và cấp cặp token mới |
| `POST /api/v1/auth/logout` | Đã đăng nhập | Đưa `jti` của Access Token hiện tại vào Redis Blacklist và xóa Refresh Token tương ứng |
| `GET /api/v1/auth/me` | Đã đăng nhập | Trả về thông tin tài khoản hiện tại từ `@AuthenticationPrincipal PortalUserDetails` |
| `POST /api/v1/auth/users/{userId}/lock` | `ADMIN` | Khóa tài khoản trong MySQL (`LOCKED`), thu hồi toàn bộ Refresh Token và ghi mốc `revoked-before` trên Redis |

#### 6.3.2. Nhóm Sản Phẩm, Tồn Kho & Thông Số Động (`/api/v1/products`)

| Method & Endpoint | Quyền truy cập | Mô tả chức năng & Ràng buộc chính |
| :--- | :--- | :--- |
| `GET /api/v1/products` | Đã đăng nhập | Tìm kiếm, lọc (`category`, `status`, khoảng `price`, từ khóa) và phân trang (`size <= 100`, tự nối cột sắp xếp phụ `id` tránh nhảy dòng) |
| `GET /api/v1/products/{id}` | Đã đăng nhập | Xem chi tiết sản phẩm qua Redis Cache-Aside (Null-Object Cache, TTL Jitter, JVM Single-Flight) |
| `POST /api/v1/products` | `ADMIN`, `STAFF` | Tạo sản phẩm mới, validate `@ValidSku`, bắt trùng SKU (`409 DUPLICATE_SKU`) và xóa cache sau commit |
| `PUT /api/v1/products/{id}` | `ADMIN`, `STAFF` | Cập nhật thông tin sản phẩm; chặn đặt `ACTIVE` khi `stock == 0` và chặn đặt `OUT_OF_STOCK` khi `stock > 0` (`400`); chỉ `ADMIN` được đổi trạng thái vào/ra `DISCONTINUED` (`403` với `STAFF`); xóa cache & tăng version Redis ở `AFTER_COMMIT` |
| `PATCH /api/v1/products/{id}/stock` | `ADMIN`, `STAFF` | Cộng/trừ tồn kho atomic (`delta != 0`, 1 câu `UPDATE` có điều kiện `stock + delta >= 0`), tự cập nhật `OUT_OF_STOCK`/`ACTIVE` và xóa cache |
| `DELETE /api/v1/products/{id}` | `ADMIN` | Ngừng kinh doanh (soft-delete sang `DISCONTINUED`) và xóa cache Redis ở `AFTER_COMMIT` |
| `GET /api/v1/products/{productId}/specs` | Đã đăng nhập | Lấy bộ thông số kỹ thuật động của sản phẩm từ MongoDB (`product_specifications`) |
| `GET /api/v1/products/specs` | Đã đăng nhập | Tìm danh sách thông số sản phẩm theo `category` và `tag` (tận dụng Compound Index ESR) |
| `PUT /api/v1/products/{productId}/specs` | `ADMIN`, `STAFF` | Tạo mới hoặc thay thế thông số động bằng atomic upsert MongoDB kèm sanitize đệ quy chặn `$` và `.` |
| `DELETE /api/v1/products/{productId}/specs` | `ADMIN` | Xóa document thông số kỹ thuật của sản phẩm trên MongoDB |

#### 6.3.3. Nhóm Đơn Hàng & Audit Log (`/api/v1/orders`)

| Method & Endpoint | Quyền truy cập | Mô tả chức năng & Ràng buộc chính |
| :--- | :--- | :--- |
| `POST /api/v1/orders` | `CUSTOMER`, `STAFF`, `ADMIN` | Đặt đơn mới; bắt buộc header `Idempotency-Key` (`8–64` ký tự), trừ tồn kho atomic không cho âm kho, áp dụng `@RateLimit` |
| `GET /api/v1/orders` | `ADMIN`, `STAFF` | Danh sách đơn hàng phân trang dùng Two-Step Pagination (tránh N+1 và phân trang trong RAM) |
| `GET /api/v1/orders/me` | `CUSTOMER`, `STAFF`, `ADMIN` | Danh sách đơn hàng của chính người dùng đăng nhập (luôn ép `customerId` từ JWT phía server chống IDOR) |
| `GET /api/v1/orders/{id}` | Chủ đơn, `STAFF`, `ADMIN` | Xem chi tiết đơn hàng kèm toàn bộ danh sách `orderItems` (kiểm tra chống IDOR phía server với `CUSTOMER`) |
| `GET /api/v1/orders/code/{orderCode}` | `ADMIN`, `STAFF` | Tra cứu chi tiết đơn hàng theo mã đơn (`ORD-YYYYMMDD-XXXXXXXX`) |
| `PATCH /api/v1/orders/{id}/status` | `ADMIN`, `STAFF` | Chuyển trạng thái đơn theo State Machine dưới khóa bi quan `SELECT ... FOR UPDATE` (chặn truyền trực tiếp `CANCELLED`) |
| `POST /api/v1/orders/{id}/cancel` | Chủ đơn, `STAFF`, `ADMIN` | Kiểm tra chống IDOR phía server, hủy đơn và hoàn tồn kho atomic theo thứ tự `productId` tăng dần |
| `GET /api/v1/orders/{id}/audit-logs` | `ADMIN`, `STAFF` | Truy xuất lịch sử thao tác (audit log) theo thời gian của đơn hàng từ MongoDB (`order_audit_logs`) |
| `GET /api/v1/orders/audit-logs/summary` | `ADMIN`, `STAFF` | Thống kê số lượng audit log theo `action` và `actorRole` bằng MongoDB Aggregation Pipeline |

#### 6.3.4. Nhóm Giao Diện Backoffice, Giám Sát & Tài Liệu (`/admin`, `/actuator`, `/swagger-ui`)

| Method & Endpoint | Quyền truy cập | Mô tả chức năng & Ràng buộc chính |
| :--- | :--- | :--- |
| `GET /admin/login`, `GET /admin/403` | Công khai | Trang đăng nhập Backoffice (form CSRF) và trang thông báo từ chối truy cập `403` |
| `GET /admin/dashboard`, `/admin/products`, `/admin/orders` | `ADMIN`, `STAFF` | Giao diện quản trị Thymeleaf SSR (chỉ dùng `th:text`, cấm `th:utext`) kết hợp jQuery AJAX (`DocumentFragment`, Event Delegation) |
| `POST /admin/logout` | Đã đăng nhập | Đăng xuất phiên Backoffice bắt buộc kèm CSRF token, hủy `HttpSession` và xóa cookie `JSESSIONID` |
| `POST /admin/session-token` | `ADMIN`, `STAFF` | Cầu nối Session-to-JWT: đọc lại trạng thái user trực tiếp từ MySQL, cấp Access Token ngắn hạn giữ trong JS closure (`Cache-Control: no-store`) |
| `GET /actuator/health{,/liveness,/readiness}` | Công khai | Health & Kubernetes probes; ẩn chi tiết `components` với anonymous (`show-details: when_authorized`, role `ADMIN`) |
| `GET /actuator/info`, `GET /actuator/metrics/**` | `ADMIN` | Xem thông tin ứng dụng và chỉ số JVM, HikariCP, HTTP percentiles, custom business counters/gauges |
| `GET /swagger-ui/index.html`, `GET /v3/api-docs/portal-api-v1` | Công khai | Giao diện Swagger UI (hỗ trợ nút Authorize Bearer JWT) và đặc tả OpenAPI 3 JSON cho nhóm `/api/v1/**` |

---

## 7. Quy Tắc Nghiệp Vụ, Ràng Buộc Đồng Thời & NFRs

### 7.1. Luồng Trạng Thái Đơn Hàng (Order State Machine)

| Trạng thái hiện tại | Trạng thái đích hợp lệ | Xử lý đi kèm (Side Effects) |
| :--- | :--- | :--- |
| `PENDING` | `CONFIRMED`, `CANCELLED` | Chuyển sang `CANCELLED` PHẢI hoàn tồn kho atomic (cộng lại đúng số lượng đã mua) và xóa cache sản phẩm |
| `CONFIRMED` | `PAID`, `CANCELLED` | Chuyển sang `CANCELLED` PHẢI hoàn tồn kho atomic và xóa cache sản phẩm |
| `PAID` | `SHIPPING`, `CANCELLED` | Chuyển sang `CANCELLED` PHẢI hoàn tồn kho atomic và xóa cache sản phẩm |
| `SHIPPING` | `COMPLETED` | KHÔNG ĐƯỢC hủy đơn (`400 INVALID_ORDER_STATUS_TRANSITION`) |
| `COMPLETED`, `CANCELLED` | *(trạng thái kết thúc)* | Mọi yêu cầu chuyển trạng thái đều bị từ chối (`400 INVALID_ORDER_STATUS_TRANSITION`) |

### 7.2. Ràng Buộc Đồng Thời, Giao Dịch & NFRs Vận Hành

- **Chống âm kho & Triệt tiêu Deadlock:** Trừ tồn kho mặc định bằng 1 câu `UPDATE` atomic có điều kiện (`UPDATE products SET status = ..., stock = stock - :qty, version = version + 1 WHERE id = :id AND status = 'ACTIVE' AND stock >= :qty`) — kiểm tra đủ hàng và trừ kho trong cùng một bước để không bị race condition. Mọi thao tác trừ hoặc hoàn kho nhiều sản phẩm trong một đơn PHẢI sắp xếp theo `productId` tăng dần (`Lock Ordering`) để tránh Deadlock trên InnoDB. Hệ thống hỗ trợ thêm `PESSIMISTIC_LOCK` (`SELECT ... FOR UPDATE`) và `OPTIMISTIC_LOCK` (`@Version`, tối đa 5 lần retry) để đối chiếu.
- **Ranh giới Transaction ngắn:** KHÔNG ĐƯỢC thực hiện ghi MongoDB, thao tác Redis hay gọi mạng bên trong `@Transactional` của MySQL. Xóa cache sản phẩm và ghi audit log bất đồng bộ PHẢI chạy qua `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)`.
- **Cô lập Idempotency 2 tầng (Redis + MySQL):** Khóa `Idempotency-Key` trên Redis gắn tiền tố `customerId` (`{customerId}:{key}`), TTL khóa tạm `60s` (> `50s` InnoDB lock wait), gắn `ownerToken` giải phóng bằng Lua CAS (`releaseIfOwner`) kèm mã băm canonical `SHA-256`; ở tầng MySQL chốt thêm `UNIQUE KEY uk_orders_customer_idempotency (customer_id, idempotency_key)` để phục hồi replay hoặc báo `409` ngay cả khi Redis mất khóa sau commit.
- **Chống Stale Product Cache & Bảo mật cấu hình:** `RedisProductCacheService` sử dụng epoch key `portal:cache:product:ver:{id}` (Lua CAS chỉ ghi khi version chưa bị tăng trong lúc luồng đọc đang query MySQL). Cấu hình gốc `application.yml` vận hành theo nguyên tắc **Secure by Default (Fail-Closed)**: không fallback `JWT_SECRET` hay mật khẩu local, tắt `springdoc` mặc định, `server.forward-headers-strategy: none` chống giả mạo `X-Forwarded-For`.
- **Thông số Connection Pool & Giám sát (NFRs):**
  - `OrderPortalHikariPool`: cấu hình fixed-size `maximum-pool-size = minimum-idle = 10`, `connection-timeout = 5000ms`, `max-lifetime = 1740000ms` (nhỏ hơn MySQL `wait_timeout`), `keepalive-time = 300000ms`, `leak-detection-threshold = 10000ms`, bật cache server-side prepared statement của MySQL (`250`).
  - Custom Health (`hikariPool`, `orderAsyncPool`): trả trạng thái `DEGRADED` (HTTP `200`, `status.order: down,out-of-service,degraded,up,unknown`) khi có luồng đang chờ kết nối (`threadsAwaitingConnection > 0`) hoặc hàng đợi async >= `90%`; chỉ trả `DOWN` (HTTP `503`) khi pool đóng/hỏng.
  - Micrometer ghi histogram `http.server.requests` tại các phân vị `p50`, `p95`, `p99` và ngưỡng SLO `50ms`, `200ms`, `500ms`, `1s`; business counters chỉ tăng ở pha `AFTER_COMMIT` để không đếm ảo khi rollback.
- **Xử lý ngoại lệ & An toàn Log:** Toàn bộ lỗi dịch tập trung đúng 1 lần tại `GlobalExceptionHandler` (gồm `409` cho Optimistic Lock, `405` Method Not Allowed, `415` Unsupported Media Type, `400` khi tổng tiền tràn `DECIMAL(15, 2)`; 4xx log `WARN` gọn 1 dòng, 5xx log `ERROR` kèm full stack trace); KHÔNG ĐƯỢC trả raw `ex.getMessage()` cho lỗi 500, lỗi SQL hay lỗi parse JSON; luôn lọc CRLF trên `X-Trace-Id` và dọn `MDC` trong `finally`.
- **Known Trade-offs & Production Evolution:**
  - *Audit Log:* Hiện đẩy bất đồng bộ vào bounded `orderAsyncExecutor` ở `AFTER_COMMIT` để không làm chậm luồng đặt hàng; nếu yêu cầu nghiệp vụ cam kết 0% mất log khi pod crash đột ngột hoặc MongoDB gián đoạn kéo dài, cần nâng cấp sang **Transactional Outbox Table** trên MySQL kèm worker đọc/retry.
  - *Rate Limiting:* Hiện dùng `InMemoryRateLimitStore` (`ConcurrentHashMap` tự dọn bucket) cho đơn node; khi scale ngang nhiều replica cần chuyển sang triển khai Redis Lua sliding-window trên cùng interface `RateLimitStore`.

---

## 8. Cấu Hình Local (`dev`) & Dữ Liệu Khởi Tạo Demo (`V2` & `R__local-seed`)

Ứng dụng áp dụng **Secure by Default**: file `application.yml` gốc không chứa secret hay mật khẩu local và tắt Swagger UI. Để chạy local với Docker Compose, bắt buộc truyền `JWT_SECRET` (>= 256-bit Base64, xem hướng dẫn tự sinh trong `.env.example`) và kích hoạt tường minh `SPRING_PROFILES_ACTIVE=dev` (sử dụng `application-dev.yml`). Khi chạy profile `dev`, Flyway tự động nạp thêm dữ liệu mẫu từ `src/main/resources/db/local-seed/R__seed_demo_users_and_products.sql` (chỉ nạp `users`, `user_roles`, `products`; `orders = 0`).

> **Lưu ý bảo mật:** Các tài khoản mẫu bên dưới **chỉ được tạo khi bật profile `dev` ở môi trường local** và hoàn toàn không tồn tại trong `db/migration/` khi triển khai Staging/Production.

### 8.1. Tài Khoản Mẫu (`db/local-seed/R__seed_demo_users_and_products.sql` — Chỉ Profile `dev`)

| Username | Password (Local/Demo) | Role | Trạng thái | Kịch bản kiểm thử chính |
| :--- | :--- | :--- | :--- | :--- |
| `admin` | `Admin@123456` | `ROLE_ADMIN` | `ACTIVE` | Toàn quyền Backoffice (`/admin/**`), Swagger UI, Actuator (`/actuator/metrics`, `/actuator/info`), khóa tài khoản và soft-delete sản phẩm |
| `staff` | `Staff@123456` | `ROLE_STAFF` | `ACTIVE` | Đăng nhập Backoffice, CRUD sản phẩm, duyệt trạng thái đơn hàng, xem audit log; bị chặn `403` ở các endpoint chỉ dành cho `ADMIN` |
| `customer` | `Customer@123456` | `ROLE_CUSTOMER` | `ACTIVE` | Xem danh mục/chi tiết sản phẩm, đặt đơn và tự hủy đơn của chính mình; bị chặn `403` ở `/admin/**` và API quản trị |
| `locked_user` | `Locked@123456` | `ROLE_CUSTOMER` | `LOCKED` | Kiểm thử luồng từ chối đăng nhập tài khoản bị khóa (`403 ACCOUNT_DISABLED`) |

### 8.2. Danh Mục Sản Phẩm Mẫu (`V2` + `R__local-seed`, Tổng 7 Sản Phẩm ở Profile `dev`)

| SKU | Tên sản phẩm | Danh mục | Giá (VND) | Tồn kho | Trạng thái | Kịch bản kiểm thử |
| :--- | :--- | :--- | ---: | ---: | :--- | :--- |
| `LAPTOP-THINKPAD-X1` | Lenovo ThinkPad X1 Carbon Gen 11 | `LAPTOP` | `42,000,000.00` | `10` | `ACTIVE` | Đặt đơn bình thường, lọc/sắp xếp theo giá |
| `LAPTOP-MACBOOK-M3` | MacBook Pro 14 M3 Pro 18GB/512GB | `LAPTOP` | `52,000,000.00` | `8` | `ACTIVE` | So sánh/sắp xếp nhiều sản phẩm cùng danh mục `LAPTOP` |
| `PHONE-IPHONE-15PM` | iPhone 15 Pro Max 256GB | `SMARTPHONE` | `29,500,000.00` | `5` | `ACTIVE` | Kiểm thử tranh mua tồn kho giới hạn / flash-sale |
| `MONITOR-DELL-U2723QE` | Dell UltraSharp 27 4K USB-C Hub | `MONITOR` | `13,500,000.00` | `1` | `ACTIVE` | Đặt 1 sản phẩm tự chuyển trạng thái sang `OUT_OF_STOCK` |
| `ACCESSORY-KEYCHRON-Q1` | Keychron Q1 Pro Wireless Mechanical Keyboard | `ACCESSORY` | `4,500,000.00` | `25` | `ACTIVE` | Lọc phân khúc giá thấp và điều chỉnh tồn kho |
| `PHONE-GALAXY-S24U` | Samsung Galaxy S24 Ultra 256GB | `SMARTPHONE` | `31,000,000.00` | `0` | `OUT_OF_STOCK` | Đặt đơn bị từ chối do hết hàng (`409`) |
| `MONITOR-LG-LEGACY24` | LG UltraGear 24 Legacy Edition | `MONITOR` | `5,200,000.00` | `3` | `DISCONTINUED` | Đặt đơn bị từ chối do sản phẩm ngừng kinh doanh (`409 PRODUCT_NOT_AVAILABLE`) |
