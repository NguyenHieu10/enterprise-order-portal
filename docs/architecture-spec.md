# TECHNICAL SPECIFICATION: ENTERPRISE ORDER, INVENTORY & BACKOFFICE PORTAL

## 1. TỔNG QUAN HỆ THỐNG & MỤC TIÊU KIẾN TRÚC
Hệ thống Quản trị Đơn hàng, Tồn kho chịu tải cao và Cổng nội bộ (Admin Backoffice) được thiết kế theo tiêu chuẩn Enterprise / Japanese Outsourcing (V-Model: Basic Design & Detail Design). Hệ thống kết hợp mô hình **Polyglot Persistence** (MySQL + MongoDB + Redis) để giải quyết đồng thời bài toán giao dịch tài chính/tồn kho nghiêm ngặt (ACID) và bài toán lưu trữ dữ liệu linh hoạt/truy vết lịch sử tần suất cao.

### Tech Stack Cốt Lõi:
- **Backend Core:** Java 17, Spring Boot 4.2.0, Spring MVC, Spring AOP
- **Persistence & Caching:**
  - **MySQL 8.0 (InnoDB):** Lưu trữ dữ liệu giao dịch lõi (`users`, `roles`, `products`, `orders`, `order_items`)
  - **MongoDB 7.0 (WiredTiger):** Lưu trữ thông số sản phẩm động (`product_specifications`) và nhật ký kiểm toán (`order_audit_logs`)
  - **Redis 7.2 (Lettuce):** Quản lý JWT Blacklist, Refresh Token, Product Cache (Cache-Aside), Idempotency Key và Rate Limiting
  - **ORM & Migration:** Spring Data JPA (Hibernate 7), HikariCP, Flyway
- **Security:** Spring Security 7, Stateless JWT (Access Token + Refresh Token Rotation), RBAC (`@PreAuthorize`)
- **Frontend Backoffice:** HTML5, CSS3, Bootstrap 5, JavaScript (ES6+), jQuery 3.7 (`$.ajax`, `$.ajaxSetup`, Event Delegation), Thymeleaf
- **Testing & Quality:** JUnit 5, Mockito, Spring Boot Test (`MockMvc`), Testcontainers (MySQL, MongoDB, Redis)
- **DevOps & Observability:** Docker (Multi-stage), Docker Compose, Nginx (Reverse Proxy), GitHub Actions, Logback MDC (`traceId`), Spring Boot Actuator + Prometheus

---

## 2. CẤU TRÚC PACKAGE CHUẨN (CLEAN LAYERED ARCHITECTURE)

Thư mục mã nguồn gốc: `projects/01-enterprise-order-portal/src/main/java/com/enterprise/portal`

```text
com.enterprise.portal
├── aop                 # Custom Annotations & Aspects (@RateLimit, @LogExecutionTime)
├── config              # SecurityConfig, RedisConfig, AsyncConfig, OpenApiConfig
├── controller
│   ├── api             # RESTful APIs (/api/v1/orders, /api/v1/products, /api/v1/auth)
│   └── view            # Backoffice View Controllers (/admin/orders, /admin/products)
├── core
│   └── cache           # Custom In-Memory TTL Cache Engine (ConcurrentHashMap + Daemon Cleaner)
├── dto
│   ├── request         # Input DTOs kèm Jakarta Bean Validation (@Valid, Custom Validators)
│   └── response        # ApiResponse<T>, PageResponse<T>, ProblemDetail ErrorResponse
├── entity
│   ├── mysql           # JPA Entities (@Entity: User, Role, Product, Order, OrderItem)
│   └── mongo           # Mongo Documents (@Document: ProductSpecDocument, OrderAuditLog)
├── event               # Domain Events & Listeners (OrderCreatedEvent, AuditLogEventListener)
├── exception           # BusinessException, ErrorCode Enum, GlobalExceptionHandler
├── repository
│   ├── mysql           # JpaRepository + Custom JPQL / Native Queries
│   └── mongo           # MongoRepository + MongoTemplate Aggregation
├── security            # JwtAuthenticationFilter, JwtTokenProvider, CustomUserDetailsService
├── service
│   ├── importer        # Batch CSV Importer đa luồng (ThreadPoolExecutor + CompletableFuture)
│   ├── report          # OrderStatisticsService (Stream API & Functional Processing)
│   └── impl            # Business Logic Implementations (OrderServiceImpl, ProductServiceImpl)
└── util                # TraceIdFilter, JsonUtils, DateTimeUtils
```

---

## 3. THIẾT KẾ CƠ SỞ DỮ LIỆU QUAN HỆ (MYSQL 8.0) & JPA ENTITIES

Cơ sở dữ liệu `order_portal_db` (InnoDB, `utf8mb4_unicode_ci`) lưu trữ toàn bộ dữ liệu giao dịch cốt lõi yêu cầu tính nhất quán ACID. Schema baseline được quản lý tập trung qua Flyway tại `src/main/resources/db/migration/V1__init_schema.sql` (schema) và `V2__seed_initial_data.sql` (seed data), kết hợp Hibernate `ddl-auto: validate` và đồng bộ 100% dưới đây.

### 3.1. Danh sách Bảng & Mối Quan Hệ

1. **`roles`** — Danh mục vai trò phân quyền hệ thống
   - `id` (`BIGINT`, PK, Auto Increment)
   - `code` (`VARCHAR(30)`, UNIQUE, NOT NULL — seed sẵn: `ROLE_ADMIN`, `ROLE_STAFF`, `ROLE_CUSTOMER`)

2. **`users`** — Tài khoản người dùng
   - `id` (`BIGINT`, PK, Auto Increment)
   - `username` (`VARCHAR(50)`, UNIQUE, NOT NULL)
   - `password_hash` (`VARCHAR(255)`, NOT NULL)
   - `full_name` (`VARCHAR(100)`, NOT NULL)
   - `status` (`VARCHAR(20)`, NOT NULL, DEFAULT `'ACTIVE'`)
   - `created_at` (`DATETIME(6)`, NOT NULL, DEFAULT `CURRENT_TIMESTAMP(6)`)

3. **`user_roles`** — Bảng trung gian phân quyền N-N giữa `users` và `roles`
   - `user_id` (`BIGINT`, NOT NULL, FK `fk_user_roles_user` → `users.id`)
   - `role_id` (`BIGINT`, NOT NULL, FK `fk_user_roles_role` → `roles.id`)
   - Khóa chính tổ hợp: `PRIMARY KEY (user_id, role_id)`

4. **`products`** — Kho sản phẩm & tồn kho giao dịch
   - `id` (`BIGINT`, PK, Auto Increment)
   - `sku` (`VARCHAR(50)`, NOT NULL — `UNIQUE KEY idx_products_sku`)
   - `name` (`VARCHAR(150)`, NOT NULL)
   - `category` (`VARCHAR(50)`, NOT NULL — ví dụ: `LAPTOP`, `SMARTPHONE`, `MONITOR`)
   - `price` (`DECIMAL(15, 2)`, NOT NULL)
   - `stock` (`INT`, NOT NULL, DEFAULT `0`)
   - `status` (`VARCHAR(20)`, NOT NULL, DEFAULT `'ACTIVE'` — Enum `ProductStatus`: `ACTIVE`, `OUT_OF_STOCK`, `DISCONTINUED`)
   - `version` (`BIGINT`, NOT NULL, DEFAULT `0` — phục vụ JPA `@Version` Optimistic Locking)
   - `created_at` (`DATETIME(6)`, NOT NULL, DEFAULT `CURRENT_TIMESTAMP(6)`)
   - `updated_at` (`DATETIME(6)`, NOT NULL, DEFAULT `CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)`)

5. **`orders`** — Đơn hàng chính
   - `id` (`BIGINT`, PK, Auto Increment)
   - `order_code` (`VARCHAR(32)`, NOT NULL — `UNIQUE KEY idx_orders_code`, định dạng `ORD-YYYYMMDD-XXXXXX`)
   - `customer_id` (`BIGINT`, NOT NULL — mã khách hàng đặt đơn)
   - `customer_name` (`VARCHAR(100)`, NOT NULL — snapshot tên khách hàng tại thời điểm đặt)
   - `status` (`VARCHAR(20)`, NOT NULL — Enum `OrderStatus`: `PENDING`, `CONFIRMED`, `PAID`, `SHIPPING`, `COMPLETED`, `CANCELLED`)
   - `total_amount` (`DECIMAL(15, 2)`, NOT NULL)
   - `version` (`BIGINT`, NOT NULL, DEFAULT `0` — phục vụ JPA `@Version` Optimistic Locking)
   - `created_at` (`DATETIME(6)`, NOT NULL, DEFAULT `CURRENT_TIMESTAMP(6)`)
   - `updated_at` (`DATETIME(6)`, NOT NULL, DEFAULT `CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)`)

6. **`order_items`** — Chi tiết dòng sản phẩm trong từng đơn hàng
   - `id` (`BIGINT`, PK, Auto Increment)
   - `order_id` (`BIGINT`, NOT NULL — FK `fk_order_items_order` → `orders.id` `ON DELETE CASCADE`)
   - `product_id` (`BIGINT`, NOT NULL — tham chiếu logic tới `products.id`)
   - `product_name_snapshot` (`VARCHAR(150)`, NOT NULL — snapshot tên sản phẩm tại thời điểm đặt)
   - `unit_price` (`DECIMAL(15, 2)`, NOT NULL — snapshot đơn giá tại thời điểm đặt)
   - `quantity` (`INT`, NOT NULL)
   - `subtotal` (`DECIMAL(15, 2)`, NOT NULL)

> **Lưu ý mở rộng Schema:** Các cột/bảng bổ sung ở các chặng sau (nếu cần, ví dụ `idempotency_key` ở bảng `orders` khi bổ sung lớp bảo vệ DB ở Tuần 6) sẽ được nâng cấp có kiểm soát qua Flyway migration (`V2__...`) để không phá vỡ schema baseline.

### 3.2. Chiến lược Đánh Index (MySQL InnoDB)
- `roles`: `UNIQUE(code)`.
- `users`: `UNIQUE(username)`.
- `products`: `UNIQUE KEY idx_products_sku (sku)`, Composite Index `idx_products_category_status_price (category, status, price)`.
- `orders`: `UNIQUE KEY idx_orders_code (order_code)`, Composite Index `idx_orders_customer_status_created (customer_id, status, created_at)`.
- `order_items`: `idx_order_items_order_id (order_id)`, `idx_order_items_product_id (product_id)`.

### 3.3. Quy chuẩn Ánh xạ JPA Entity (`entity/mysql/`)
- Các Entity cốt lõi đặt tại `com.enterprise.portal.entity.mysql`: `OrderStatus`, `ProductStatus`, `Product`, `Order`, `OrderItem` (và bổ sung `User`, `Role` ở Tuần 5 — Security).
- Dùng `BigDecimal` cho mọi cột tiền tệ (`price`, `unitPrice`, `subtotal`, `totalAmount`); dùng `LocalDateTime` hoặc `Instant` nhất quán theo múi giờ cấu hình `Asia/Ho_Chi_Minh` (khớp kiểu `DATETIME(6)` trong MySQL).
- Không sử dụng `@Data` của Lombok trên `@Entity` (chỉ dùng `@Getter`, `@Setter`, `@NoArgsConstructor`, `@AllArgsConstructor`, `@Builder` và tự định nghĩa `equals`/`hashCode` an toàn theo business key hoặc `id`).
- Mọi quan hệ `@ManyToOne` và `@OneToOne` bắt buộc khai báo `fetch = FetchType.LAZY`.
- `Order` quản lý danh sách `orderItems` (`@OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)`) kèm helper method `addItem(OrderItem item)` để đồng bộ quan hệ 2 chiều.

---

## 4. THIẾT KẾ CƠ SỞ DỮ LIỆU NOSQL (MONGODB 7.0)

Cơ sở dữ liệu `order_portal_logs` lưu trữ dữ liệu có cấu trúc linh hoạt (schema-less) và dữ liệu ghi nối tiếp khối lượng lớn nhằm giảm tải cho MySQL.

### 4.1. Collection `order_audit_logs` (`entity/mongo/OrderAuditLog.java`)
Lưu vết toàn bộ sự kiện vòng đời của đơn hàng để phục vụ truy xuất lịch sử trên Backoffice và đối soát sự cố:
- `id` (`String`, `@Id`)
- `orderId` (`Long`, `@Indexed`)
- `orderCode` (`String`, `@Indexed`)
- `action` (`String` — `CREATED`, `STATUS_CHANGED`, `CANCELLED`, `PAYMENT_CONFIRMED`)
- `previousStatus` (`String`)
- `newStatus` (`String`)
- `actorUsername` (`String`)
- `actorRole` (`String`)
- `clientIp` (`String`)
- `traceId` (`String`)
- `metadata` (`Map<String, Object>` — dữ liệu động: lý do hủy, payload chênh lệch, ghi chú vận hành)
- `createdAt` (`Instant`, Compound Index `{ orderId: 1, createdAt: -1 }`)

### 4.2. Collection `product_specifications` (`entity/mongo/ProductSpecDocument.java`)
Lưu thông số kỹ thuật biến thiên theo từng ngành hàng (ví dụ: Laptop có RAM/CPU/SSD, Smartphone có Chip/Pin/Camera) mà không cần thay đổi schema bảng `products` trong MySQL:
- `id` (`String`, `@Id`)
- `productId` (`Long`, `@Indexed(unique = true)` — liên kết logic với `products.id`)
- `sku` (`String`, `@Indexed`)
- `category` (`String`, `@Indexed` — khớp `products.category`)
- `attributes` (`Map<String, Object>` — cặp thuộc tính kỹ thuật linh hoạt)
- `tags` (`List<String>`)
- `updatedAt` (`Instant`)

---

## 5. THIẾT KẾ REDIS 7.2 & QUY ƯỚC KEY (`util/RedisKeys.java`)

Tất cả Redis key được quản lý tập trung tại class `com.enterprise.portal.util.RedisKeys` theo định dạng phân cấp `portal:{domain}:{entity}:{identifier}` để tránh xung đột và dễ giám sát bộ nhớ:

| Mục đích | Pattern Key | Kiểu dữ liệu | TTL mặc định |
| :--- | :--- | :--- | :--- |
| Cache chi tiết sản phẩm | `portal:cache:product:{productId}` | String (JSON) | 10 phút (+ jitter ngẫu nhiên tránh Cache Avalanche) |
| Cache sản phẩm rỗng (chống Penetration) | `portal:cache:product:null:{productId}` | String (`"NULL"`) | 60 giây |
| Chống trùng lặp đơn hàng (Idempotency) | `portal:order:idempotency:{idempotencyKey}` | String (Order Code / Status) | 24 giờ |
| Thu hồi JWT khi đăng xuất / khóa tài khoản | `portal:auth:blacklist:{jti}` | String (`"REVOKED"`) | Bằng thời gian sống còn lại của Token |
| Lưu Refresh Token đang hoạt động | `portal:auth:refresh:{userId}:{tokenId}` | String | 7 ngày |
| Giới hạn tần suất gọi API (`@RateLimit`) | `portal:ratelimit:{endpointKey}:{clientKey}` | String (Counter / `INCR`) | Theo cửa sổ cấu hình (mặc định 60 giây) |

---

## 6. THIẾT KẾ GIAO DIỆN API (RESTFUL API & BACKOFFICE ROUTES)

### 6.1. Chuẩn Phản Hồi API Thống Nhất (`ApiResponse<T>`)
Mọi REST endpoint đều trả về JSON theo cấu trúc đồng nhất:
```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation completed successfully",
  "data": {},
  "traceId": "9f82a1c4",
  "timestamp": "2026-12-03T15:30:00Z"
}
```

### 6.2. Danh Mục Endpoints Chính

#### 1. Xác thực (`/api/v1/auth`)
- `POST /api/v1/auth/register` — Đăng ký tài khoản mới
- `POST /api/v1/auth/login` — Đăng nhập, trả về Access Token & Refresh Token
- `POST /api/v1/auth/refresh` — Cấp lại Access Token mới
- `POST /api/v1/auth/logout` — Đưa JWT hiện tại vào Redis Blacklist và thu hồi Refresh Token

#### 2. Sản phẩm & Kho (`/api/v1/products`)
- `GET /api/v1/products` — Danh sách sản phẩm có phân trang, lọc theo `category` / `status` / khoảng `price` / từ khóa
- `GET /api/v1/products/{id}` — Chi tiết sản phẩm (kết hợp Cache-Aside Redis + thông số động từ MongoDB)
- `POST /api/v1/products` — Tạo sản phẩm mới (`ADMIN`, `STAFF`)
- `PUT /api/v1/products/{id}` — Cập nhật thông tin & làm mới cache (`ADMIN`, `STAFF`)
- `PATCH /api/v1/products/{id}/stock` — Điều chỉnh tồn kho (`stock`) an toàn đồng thời & làm mới cache (`ADMIN`, `STAFF`)

#### 3. Đơn hàng (`/api/v1/orders`)
- `POST /api/v1/orders` — Đặt đơn hàng mới (bắt buộc header `Idempotency-Key`, kiểm tra & trừ kho an toàn đồng thời)
- `GET /api/v1/orders` — Danh sách đơn hàng phân trang (Two-Step Pagination, lọc theo khách hàng / trạng thái / thời gian)
- `GET /api/v1/orders/{id}` — Chi tiết đơn hàng kèm danh sách `OrderItem`
- `PATCH /api/v1/orders/{id}/status` — Chuyển trạng thái đơn hàng theo luồng hợp lệ (`ADMIN`, `STAFF`)
- `POST /api/v1/orders/{id}/cancel` — Hủy đơn hàng & hoàn trả tồn kho nguyên tử
- `GET /api/v1/orders/{id}/audit-logs` — Xem lịch sử kiểm toán đơn hàng từ MongoDB (`ADMIN`, `STAFF`)

#### 4. Thống kê & Báo cáo (`/api/v1/reports`)
- `GET /api/v1/reports/orders/summary` — Thống kê doanh thu, số lượng đơn theo trạng thái và Top N sản phẩm (`ADMIN`, `STAFF`)

#### 5. Giao diện Backoffice (`/admin/**` — Thymeleaf + jQuery)
- `GET /admin/login` — Trang đăng nhập quản trị
- `GET /admin/dashboard` — Bảng điều khiển tổng quan đơn hàng & doanh thu
- `GET /admin/products` — Màn hình quản trị danh mục sản phẩm & tồn kho
- `GET /admin/orders` — Màn hình theo dõi, lọc, duyệt trạng thái và xem audit log đơn hàng

---

## 7. QUY TẮC NGHIỆP VỤ CỐT LÕI & TIÊU CHUẨN KỸ THUẬT

### 7.1. Luồng Trạng Thái Đơn Hàng Hợp Lệ (State Transition)
- `PENDING` → `CONFIRMED` hoặc `CANCELLED`
- `CONFIRMED` → `PAID` hoặc `CANCELLED`
- `PAID` → `SHIPPING` hoặc `CANCELLED` (kèm hoàn kho)
- `SHIPPING` → `COMPLETED`

Mọi chuyển trạng thái ngoài quy tắc trên phải ném `BusinessException(ErrorCode.INVALID_ORDER_STATUS_TRANSITION)`.

### 7.2. Nguyên Tắc Xử Lý Đồng Thời & Giao Dịch (Concurrency & Transaction)
- **Chống âm kho (Zero Overselling):** Trừ tồn kho bằng câu lệnh nguyên tử tại MySQL (`UPDATE products SET stock = stock - :qty WHERE id = :id AND stock >= :qty`) hoặc khóa bi quan (`SELECT ... FOR UPDATE`) theo thứ tự `productId` tăng dần khi đơn có nhiều sản phẩm để triệt tiêu Deadlock.
- **Ranh giới `@Transactional` gọn nhẹ:** Không thực hiện tác vụ ghi MongoDB, gọi mạng hoặc xử lý nặng bên trong transaction MySQL. Phát sự kiện nội bộ (`ApplicationEvent`) và lắng nghe qua `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` kết hợp `@Async` để ghi `OrderAuditLog` vào MongoDB.
- **Chống tạo đơn trùng (Idempotency):** Kiểm tra `Idempotency-Key` trên Redis (`SET NX EX` với key `portal:order:idempotency:{idempotencyKey}`) trước khi mở transaction DB; có thể bổ sung ràng buộc `UNIQUE(idempotency_key)` dưới MySQL qua migration ở Tuần 6 làm lớp bảo vệ cuối cùng.

### 7.3. Quản Lý Ngoại Lệ, Logging & Quy Chuẩn Mã Nguồn
- **Exception:** Phân tách rạch ròi lỗi nghiệp vụ (`BusinessException` kèm `ErrorCode` và HTTP Status tương ứng) với lỗi hệ thống không mong muốn (`500 Internal Server Error`, ẩn chi tiết stack trace khỏi client).
- **Logging:** Ghi log có ngữ cảnh (`orderId`, `productId`, `traceId`, `actor`), không log mật khẩu/JWT thô, và chỉ log ngoại lệ tại một điểm xử lý tập trung (`GlobalExceptionHandler`) để tránh trùng lặp stack trace.
- **Coding Conventions:** Bắt buộc dùng Constructor Injection (`@RequiredArgsConstructor`), cấm dùng Inline FQCN trong thân code, tắt `spring.jpa.open-in-view=false` để phát hiện sớm lỗi `LazyInitializationException` trong lúc phát triển.