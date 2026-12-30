# Tài Liệu Sơ Đồ Thiết Kế Chi Tiết (Detail Design Diagrams) — Enterprise Order, Inventory & Backoffice Portal

## 1. Phạm Vi & Quy Ước Tài Liệu

Tài liệu này cung cấp bộ sơ đồ thiết kế chi tiết (Detail Design — Diagrams-as-Code bằng Mermaid) cho hệ thống **Enterprise Order, Inventory & Backoffice Portal**, bám sát 100% mã nguồn hiện hành tại `src/main/` và cấu trúc migration Flyway (`V1`–`V3`).

### 1.1. Danh Mục Sơ Đồ & Nguồn Đối Chiếu Mã Nguồn

| STT | Mã sơ đồ | Loại Mermaid | Nguồn đối chiếu chính trong mã nguồn |
| :---: | :--- | :--- | :--- |
| 1 | `DD-ERD-01` | `erDiagram` | `V1__init_schema.sql`, `entity/mysql/*`, `entity/mongo/*` |
| 2 | `DD-SEQ-01` | `sequenceDiagram` | `OrderController`, `OrderIdempotencyService`, `OrderServiceImpl`, `ProductCacheInvalidationListener`, `OrderLifecycleEventListener`, `OrderPostProcessDispatcher` |
| 3 | `DD-SEQ-02` | `sequenceDiagram` | `SecurityConfig`, `JwtAuthenticationFilter`, `AuthController`, `AuthServiceImpl`, `RedisTokenBlacklistService`, `RedisRefreshTokenStore`, `AdminSessionTokenController`, `admin-common.js` |
| 4 | `DD-STM-01` | `stateDiagram-v2` | `OrderStatus`, `OrderController`, `OrderServiceImpl` (`updateOrderStatus`, `cancelOrder`) |

### 1.2. Quy Ước Ký Hiệu & Giới Hạn Kỹ Thuật

- Mọi sơ đồ PHẢI phân biệt rõ **Transaction Boundary** (phạm vi giữ kết nối `OrderPortalHikariPool` của MySQL) với các thao tác chạy ngoài transaction (Redis, BCrypt, ghi MongoDB bất đồng bộ ở `AFTER_COMMIT`).
- Không chỉ thể hiện Happy Path: mỗi Sequence Diagram PHẢI mô tả tối thiểu các nhánh lỗi trọng yếu (`alt` / `opt`) gồm rollback trừ kho, xung đột `Idempotency-Key`, Fail-Closed khi Redis lỗi, và `session.invalidate()` khi tài khoản bị khóa giữa phiên.
- Tuân thủ cú pháp Mermaid chuẩn (tương thích GitHub Markdown và IDE Preview): không dùng thẻ HTML trong nhãn, tách bạch quan hệ FK cứng (`--`) và tham chiếu logic (`..`).

---

## 2. `DD-ERD-01` — Sơ Đồ Thực Thể Quan Hệ Polyglot (MySQL 8.0 & MongoDB 7.0)

### 2.1. Phạm Vi Lưu Trữ & Ranh Giới Kho Dữ Liệu

- **MySQL 8.0 (`order_portal_db`):** 6 bảng InnoDB (`roles`, `users`, `user_roles`, `products`, `orders`, `order_items`) đảm bảo ACID cho danh tính, tồn kho và hóa đơn.
- **MongoDB 7.0 (`order_portal_logs`):** 2 collection (`order_audit_logs`, `product_specifications`) liên kết logic sang MySQL qua `orderId` và `productId` (unique).
- **Redis 7.2 (`RedisKeys`):** Lưu trạng thái phân tán có TTL (`portal:cache:product:{id}`, `portal:cache:product:null:{id}`, `portal:order:idempotency:{customerId}:{key}`, `portal:auth:blacklist:{jti}`, `portal:auth:revoked-before:{userId}`, `portal:auth:refresh:{userId}:{tokenId}`); bộ đếm `@RateLimit` hiện chạy trên `InMemoryRateLimitStore` trong RAM JVM.

### 2.2. Sơ Đồ Thực Thể Quan Hệ (`erDiagram`)

```mermaid
erDiagram
    roles {
        BIGINT id PK "AUTO_INCREMENT"
        VARCHAR code UK "VARCHAR(30) NOT NULL"
    }

    users {
        BIGINT id PK "AUTO_INCREMENT"
        VARCHAR username UK "VARCHAR(50) NOT NULL"
        VARCHAR password_hash "VARCHAR(255) NOT NULL BCrypt"
        VARCHAR full_name "VARCHAR(100) NOT NULL"
        VARCHAR status "VARCHAR(20) NOT NULL DEFAULT ACTIVE"
        DATETIME created_at "DATETIME(6) NOT NULL"
    }

    user_roles {
        BIGINT user_id PK,FK "FK -> users.id"
        BIGINT role_id PK,FK "FK -> roles.id"
    }

    products {
        BIGINT id PK "AUTO_INCREMENT"
        VARCHAR sku UK "VARCHAR(50) NOT NULL idx_products_sku"
        VARCHAR name "VARCHAR(150) NOT NULL"
        VARCHAR category "VARCHAR(50) NOT NULL"
        DECIMAL price "DECIMAL(15,2) NOT NULL"
        INT stock "INT NOT NULL DEFAULT 0"
        VARCHAR status "VARCHAR(20) NOT NULL DEFAULT ACTIVE"
        BIGINT version "BIGINT NOT NULL DEFAULT 0 @Version"
        DATETIME created_at "DATETIME(6) NOT NULL"
        DATETIME updated_at "DATETIME(6) NOT NULL"
    }

    orders {
        BIGINT id PK "AUTO_INCREMENT"
        VARCHAR order_code UK "VARCHAR(32) NOT NULL idx_orders_code"
        VARCHAR idempotency_key "VARCHAR(64) NULL UK (customer_id, idempotency_key)"
        BIGINT customer_id "BIGINT NOT NULL logical -> users.id"
        VARCHAR customer_name "VARCHAR(100) NOT NULL immutable snapshot"
        VARCHAR status "VARCHAR(20) NOT NULL OrderStatus"
        DECIMAL total_amount "DECIMAL(15,2) NOT NULL"
        BIGINT version "BIGINT NOT NULL DEFAULT 0 @Version"
        DATETIME created_at "DATETIME(6) NOT NULL idx_orders_created_at"
        DATETIME updated_at "DATETIME(6) NOT NULL"
    }

    order_items {
        BIGINT id PK "AUTO_INCREMENT"
        BIGINT order_id FK "FK -> orders.id ON DELETE CASCADE"
        BIGINT product_id "BIGINT NOT NULL logical -> products.id"
        VARCHAR product_name_snapshot "VARCHAR(150) NOT NULL immutable snapshot"
        DECIMAL unit_price "DECIMAL(15,2) NOT NULL immutable snapshot"
        INT quantity "INT NOT NULL"
        DECIMAL subtotal "DECIMAL(15,2) NOT NULL immutable snapshot"
    }

    order_audit_logs {
        STRING id PK "MongoDB ObjectId"
        LONG orderId "Indexed logical -> orders.id"
        STRING orderCode "Indexed logical -> orders.order_code"
        STRING action "CREATED | STATUS_CHANGED | CANCELLED"
        STRING previousStatus "Nullable on CREATED"
        STRING newStatus "OrderStatus"
        STRING actorUsername "Username or system"
        STRING actorRole "Comma-separated role codes"
        STRING clientIp "Client IP on order placement"
        STRING traceId "MDC X-Trace-Id"
        MAP metadata "BigDecimal stored via toPlainString"
        INSTANT createdAt "UTC event timestamp"
    }

    product_specifications {
        STRING id PK "MongoDB ObjectId"
        LONG productId UK "Unique logical -> products.id"
        STRING sku "Indexed synced from MySQL"
        STRING category "Indexed synced from MySQL"
        MAP attributes "Recursive-sanitized dynamic JSON"
        ARRAY tags "Multikey index field"
        INSTANT updatedAt "UTC upsert timestamp"
    }

    users ||--|{ user_roles : "FK fk_user_roles_user"
    roles ||--o{ user_roles : "FK fk_user_roles_role"
    orders ||--|{ order_items : "FK fk_order_items_order ON DELETE CASCADE"
    users ||..o{ orders : "logical customer_id"
    products ||..o{ order_items : "logical product_id"
    orders ||..o{ order_audit_logs : "logical orderId (MongoDB)"
    products ||..o| product_specifications : "logical unique productId (MongoDB)"
```

### 2.3. Tổng Hợp Composite & Compound Index Cốt Lõi

| Kho dữ liệu | Bảng / Collection | Tên Index | Cấu trúc cột / trường | Mục đích truy vấn & tối ưu |
| :--- | :--- | :--- | :--- | :--- |
| MySQL 8.0 | `products` | `idx_products_sku` | `(sku)` (`UNIQUE`) | Chặn trùng mã SKU và tra cứu sản phẩm theo SKU |
| MySQL 8.0 | `products` | `idx_products_category_status_price` | `(category, status, price)` | Lọc catalog theo `category` + `status` kết hợp sắp xếp theo `price` không filesort |
| MySQL 8.0 | `orders` | `idx_orders_code` | `(order_code)` (`UNIQUE`) | Tra cứu đơn nhanh tại `GET /api/v1/orders/code/{orderCode}` |
| MySQL 8.0 | `orders` | `uk_orders_customer_idempotency` | `(customer_id, idempotency_key)` (`UNIQUE`) | Chốt chặn cuối ở DB chống trùng đơn khi Redis mất khóa hoặc quá thời gian chờ khóa InnoDB |
| MySQL 8.0 | `orders` | `idx_orders_customer_status_created` | `(customer_id, status, created_at)` | Lọc lịch sử đơn theo khách hàng (`GET /api/v1/orders/me`), trạng thái và Two-Step Pagination bước 1 |
| MySQL 8.0 | `orders` | `idx_orders_created_at` | `(created_at, id)` | Sắp xếp mặc định `created_at DESC, id DESC` trên danh sách đơn Backoffice không cần filesort |
| MySQL 8.0 | `order_items` | `idx_order_items_order_id` | `(order_id)` | Join `IN (:orderIds)` ở Two-Step Pagination bước 2 và `ON DELETE CASCADE` |
| MySQL 8.0 | `order_items` | `idx_order_items_product_id` | `(product_id)` | Tra cứu đơn liên quan tới sản phẩm phục vụ thống kê/đối soát |
| MongoDB 7.0 | `order_audit_logs` | `idx_order_audit_order_created` | `{ orderId: 1, createdAt: -1 }` | Xem timeline lịch sử đơn mới nhất tại `GET /api/v1/orders/{id}/audit-logs` |
| MongoDB 7.0 | `order_audit_logs` | `idx_order_audit_created_action` | `{ createdAt: -1, action: 1 }` | Stage `$match` đầu tiên trong Aggregation Pipeline thống kê theo `action` / `actorRole` |
| MongoDB 7.0 | `product_specifications` | `productId` (`@Indexed(unique = true)`) | `{ productId: 1 }` (`UNIQUE`) | Bảo đảm quan hệ 1-1 với MySQL và hỗ trợ Atomic Upsert `findAndModify` |
| MongoDB 7.0 | `product_specifications` | `idx_product_spec_cat_tags_updated` | `{ category: 1, tags: 1, updatedAt: -1 }` | Lọc thông số kỹ thuật theo ngành hàng, tag (Multikey Index) và thứ tự cập nhật mới nhất |

---

## 3. `DD-SEQ-01` — Luồng Đặt Hàng Idempotent, Trừ Tồn Kho Atomic & Hậu Xử Lý `AFTER_COMMIT`

### 3.1. Điểm Vào & Ràng Buộc Kỹ Thuật

- **Endpoint:** `POST /api/v1/orders` (header bắt buộc `Idempotency-Key`: `8–64` ký tự khớp `[A-Za-z0-9._-]`).
- **Tách biệt Transaction Boundary:** Toàn bộ bước xác thực JWT (`MGET`), `@RateLimit` (`InMemoryRateLimitStore`, 30 req/60s theo `USER_OR_IP`), kiểm tra/ghi khóa Redis `Idempotency-Key` (`SET NX EX 60s` > `50s` InnoDB lock wait -> `COMPLETED 24h`) chạy **hoàn toàn ngoài `@Transactional`** để giảm tối đa thời gian giữ kết nối `OrderPortalHikariPool`.

### 3.2. Sequence Diagram (`POST /api/v1/orders`)

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant TraceIdFilter
    participant JwtAuthFilter as JwtAuthenticationFilter
    participant RateLimitAspect
    participant OrderController
    participant IdemService as OrderIdempotencyService
    participant Redis as Redis 7.2
    participant OrderService as OrderServiceImpl
    participant MySQL as MySQL 8.0
    participant AfterCommit as AfterCommitListeners
    participant AsyncPool as orderAsyncExecutor
    participant MongoDB as MongoDB 7.0

    Client->>TraceIdFilter: POST /api/v1/orders (Bearer JWT, Idempotency-Key, items)
    TraceIdFilter->>TraceIdFilter: Sanitize/generate X-Trace-Id, put into MDC
    TraceIdFilter->>JwtAuthFilter: doFilterInternal()
    JwtAuthFilter->>Redis: MGET portal:auth:blacklist:{jti}, portal:auth:revoked-before:{userId}
    alt Redis error (DataAccessException) or token revoked
        JwtAuthFilter->>JwtAuthFilter: SecurityContextHolder.clearContext()
        JwtAuthFilter-->>Client: 401 UNAUTHORIZED via RestAuthenticationEntryPoint (Fail-Closed)
    end

    JwtAuthFilter->>RateLimitAspect: SecurityContext populated -> invoke AOP
    RateLimitAspect->>RateLimitAspect: InMemoryRateLimitStore check (30 req / 60s USER_OR_IP)
    alt Quota exceeded
        RateLimitAspect-->>Client: 429 RATE_LIMIT_EXCEEDED
    end

    RateLimitAspect->>OrderController: placeOrder(idempotencyKey, request, principal)
    OrderController->>IdemService: placeOrderIdempotently(key, request, customerId, customerName)

    Note over IdemService,Redis: Outside @Transactional (zero HikariCP connection held)
    IdemService->>IdemService: Validate key [A-Za-z0-9._-]{8,64}, canonical SHA-256 (TreeMap) & generate ownerToken UUID
    IdemService->>Redis: SET portal:order:idempotency:{customerId}:{key} IN_PROGRESS+ownerToken NX EX 60s

    alt Key already exists (acquired == false)
        IdemService->>Redis: GET portal:order:idempotency:{customerId}:{key}
        alt Missing record OR requestHash mismatch (checked first)
            IdemService-->>Client: 409 DUPLICATE_IDEMPOTENCY_KEY (payload conflict)
        else Status == IN_PROGRESS
            IdemService-->>Client: 409 DUPLICATE_IDEMPOTENCY_KEY (in progress)
        else Status == COMPLETED with cached OrderResponse
            IdemService-->>Client: 201 Created (Idempotent replay, 0 MySQL hit)
        end
    end

    IdemService->>OrderService: placeOrderWithIdempotencyKey(request, customerId, customerName, key)
    OrderService->>OrderService: mergeAndSortItems() with TreeMap (productId ASC Lock Ordering)

    rect rgba(59, 130, 246, 0.08)
        Note over OrderService,MySQL: MySQL Transaction Boundary (TransactionTemplate - HikariCP active)
        OrderService->>MySQL: findAllById(sortedProductIds) + validate ACTIVE
        loop Each productId in ASC order
            OrderService->>MySQL: UPDATE products SET status=..., stock=stock-:qty, version=version+1 WHERE id=:id AND status=ACTIVE AND stock>=:qty
            alt updatedRows == 0 (Insufficient stock or unavailable)
                OrderService->>MySQL: ROLLBACK & release HikariCP connection
                OrderService-->>IdemService: Throw BusinessException(INSUFFICIENT_STOCK / PRODUCT_NOT_AVAILABLE)
            end
        end
        OrderService->>MySQL: INSERT orders (with uk_orders_customer_idempotency) + order_items (DECIMAL(15,2) checked)
        OrderService->>OrderService: publishEvent(OrderCreatedEvent & ProductCacheInvalidationEvent)
        OrderService->>MySQL: COMMIT transaction & release HikariCP connection
    end

    alt OrderService threw DataIntegrityViolationException (DB unique key barrier)
        IdemService->>Redis: releaseSafely() -> Lua CAS DEL only if IN_PROGRESS & ownerToken matches
        IdemService->>MySQL: findWithItemsByCustomerIdAndIdempotencyKey() -> replay 201 if hash matches else 409
    else OrderService threw BusinessException (outside MySQL transaction)
        IdemService->>Redis: releaseSafely() -> Lua CAS DEL only if IN_PROGRESS & ownerToken matches
        IdemService-->>Client: 409 INSUFFICIENT_STOCK / PRODUCT_NOT_AVAILABLE (safe to retry with same key)
    else Transaction committed
        rect rgba(16, 185, 129, 0.08)
            Note over AfterCommit,MongoDB: TransactionPhase.AFTER_COMMIT (outside HikariCP connection)
            OrderService-->>AfterCommit: TransactionSynchronizationManager triggers @TransactionalEventListener
            AfterCommit->>Redis: ProductCacheInvalidationListener -> Lua DEL data/null keys & INCR portal:cache:product:ver:{id}
            AfterCommit->>AfterCommit: OrderLifecycleEventListener -> PortalBusinessMetrics.recordOrderPlaced()
            AfterCommit->>AsyncPool: OrderPostProcessDispatcher -> execute(AsyncConfig.wrapWithMdc(auditTask))
            AfterCommit->>AsyncPool: OrderPostProcessDispatcher -> execute(AsyncConfig.wrapWithMdc(notificationTask))
            AsyncPool->>MongoDB: MongoOrderAuditWriter -> insert order_audit_logs (action=CREATED, traceId)
        end

        OrderService-->>IdemService: Return OrderResponse
        IdemService->>Redis: saveCompletedSafely() -> SET COMPLETED + OrderResponse EX 24h
        Note over IdemService,Redis: Resilient: if Redis fails after MySQL commit, log ERROR and still return 201 Created
        IdemService-->>OrderController: OrderResponse
        OrderController-->>TraceIdFilter: 201 Created (ApiResponse of OrderResponse)
        TraceIdFilter->>TraceIdFilter: MDC.clear() in finally
        TraceIdFilter-->>Client: 201 Created + X-Trace-Id header
    end
```

---

## 4. `DD-SEQ-02` — Luồng Xác Thực JWT, Refresh Rotation, Redis Blacklist & Backoffice Session-to-JWT Bridge

### 4.1. `DD-SEQ-02A` — Vòng Đời Stateless JWT (`/api/v1/auth/**` & `JwtAuthenticationFilter`)

Chain 1 (`@Order(1)`, `securityMatcher("/api/**")`) vận hành thuần Stateless (`SessionCreationPolicy.STATELESS`), vô hiệu hóa CSRF/FormLogin và trả lỗi 401/403 thống nhất qua `RestAuthenticationEntryPoint` / `RestAccessDeniedHandler`.

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant JwtFilter as JwtAuthenticationFilter
    participant AuthCtrl as AuthController
    participant AuthSvc as AuthServiceImpl
    participant UserDetailsSvc as CustomUserDetailsService
    participant MySQL as MySQL 8.0
    participant Redis as Redis 7.2

    rect rgba(59, 130, 246, 0.08)
        Note over Client,Redis: Phase 1 - Login (POST /api/v1/auth/login)
        Client->>AuthCtrl: POST /api/v1/auth/login (username, password)
        AuthCtrl->>AuthSvc: login(request)
        AuthSvc->>UserDetailsSvc: loadUserByUsername() (@Transactional readOnly=true, ~1-2ms)
        UserDetailsSvc->>MySQL: SELECT user LEFT JOIN FETCH roles WHERE username = ?
        MySQL-->>UserDetailsSvc: User + roles (release HikariCP before BCrypt)
        AuthSvc->>AuthSvc: BCryptPasswordEncoder verify password (outside DB transaction)
        alt Invalid credentials or LOCKED
            AuthSvc-->>Client: 401 INVALID_CREDENTIALS or 403 ACCOUNT_DISABLED
        else Authenticated
            AuthSvc->>AuthSvc: Generate Access JWT (15m, typ=ACCESS, fn=fullName, jti) + Refresh JWT (7d, typ=REFRESH, pre-generated UUID)
            AuthSvc->>Redis: SET portal:auth:refresh:{userId}:{tokenId} ACTIVE EX 7d
            AuthSvc-->>Client: 200 OK (accessToken, refreshToken, profile)
        end
    end

    rect rgba(16, 185, 129, 0.08)
        Note over Client,Redis: Phase 2 - Authenticated REST Request (/api/v1/**)
        Client->>JwtFilter: HTTP Request with Authorization Bearer {accessToken}
        JwtFilter->>JwtFilter: JwtTokenProvider.parseAndValidate() (JJWT 0.12.6, verify typ=ACCESS)
        JwtFilter->>Redis: MGET portal:auth:blacklist:{jti}, portal:auth:revoked-before:{userId} (1 RTT)
        alt Redis throws DataAccessException (Fail-Closed)
            JwtFilter->>JwtFilter: SecurityContextHolder.clearContext() & log ERROR
            JwtFilter-->>Client: 401 UNAUTHORIZED via RestAuthenticationEntryPoint
        else Blacklisted OR issuedAt <= revokedBefore OR corrupted timestamp
            JwtFilter->>JwtFilter: SecurityContextHolder.clearContext() & log WARN
            JwtFilter-->>Client: 401 UNAUTHORIZED via RestAuthenticationEntryPoint
        else Valid & active
            JwtFilter->>JwtFilter: Create empty SecurityContext with PortalUserDetails -> proceed
        end
    end

    rect rgba(245, 158, 11, 0.08)
        Note over Client,Redis: Phase 3 - Refresh Token Rotation (POST /api/v1/auth/refresh)
        Client->>AuthCtrl: POST /api/v1/auth/refresh (refreshToken)
        AuthCtrl->>AuthSvc: refresh(request)
        AuthSvc->>AuthSvc: parseRefreshToken() (verify typ=REFRESH)
        AuthSvc->>Redis: RedisRefreshTokenStore.consume() -> atomic DEL portal:auth:refresh:{userId}:{tokenId}
        alt DEL returned 0 (already used / revoked / concurrent replay)
            AuthSvc-->>Client: 401 INVALID_TOKEN
        else Consumed once
            AuthSvc->>MySQL: findWithRolesByUsername(claims.username)
            alt User missing or status != ACTIVE
                AuthSvc-->>Client: 401 INVALID_TOKEN or 403 ACCOUNT_DISABLED
            else ACTIVE
                AuthSvc->>Redis: SET new portal:auth:refresh:{userId}:{newTokenId} ACTIVE EX 7d
                AuthSvc-->>Client: 200 OK (new accessToken + new refreshToken)
            end
        end
    end

    rect rgba(139, 92, 246, 0.08)
        Note over Client,Redis: Phase 4 - Logout (POST /api/v1/auth/logout)
        Client->>AuthCtrl: POST /api/v1/auth/logout (Bearer accessToken + optional refreshToken)
        AuthCtrl->>AuthSvc: logout(accessToken, request)
        opt refreshToken present
            AuthSvc->>AuthSvc: Verify refreshClaims.userId == accessClaims.userId (anti Cross-User Revocation)
        end
        AuthSvc->>Redis: If remainingTtl.toMillis() > 0 -> SET portal:auth:blacklist:{jti} REVOKED PX remainingTtl
        opt refreshToken present
            AuthSvc->>Redis: DEL portal:auth:refresh:{userId}:{refreshTokenId}
        end
        AuthSvc-->>Client: 200 OK (Logged out)
    end

    rect rgba(239, 68, 68, 0.08)
        Note over Client,Redis: Phase 5 - Admin Force Lock (POST /api/v1/auth/users/{userId}/lock)
        Client->>AuthCtrl: POST /api/v1/auth/users/{targetId}/lock (ROLE_ADMIN)
        AuthCtrl->>AuthSvc: lockUserAccount(targetUserId, actorUserId)
        AuthSvc->>AuthSvc: Reject self-lock (targetUserId == actorUserId -> 400 VALIDATION_ERROR)
        AuthSvc->>MySQL: UPDATE users SET status = LOCKED WHERE id = targetUserId
        AuthSvc->>Redis: SET portal:auth:revoked-before:{targetUserId} {epochMilli} PX accessTokenTtl
        AuthSvc-->>Client: 200 OK (UserProfileResponse status=LOCKED)
    end
```

### 4.2. `DD-SEQ-02B` — Cầu Nối Backoffice Session-to-JWT (`/admin/**` -> `/api/v1/**`)

Chain 3 (`@Order(3)`) phục vụ Backoffice Thymeleaf với Stateful `HttpSession`, CSRF và Security Headers (CSP không `'unsafe-inline'` trên `script-src`, `X-Frame-Options: DENY`, `Referrer-Policy`). Mọi lời gọi dữ liệu động đều đi qua cầu nối `POST /admin/session-token` để giữ Chain 1 `/api/**` thuần Stateless JWT.

```mermaid
sequenceDiagram
    autonumber
    participant Browser as Browser (Thymeleaf + jQuery)
    participant AdminJS as admin-common.js (IIFE Closure RAM)
    participant Chain3 as Chain 3 (/admin/** Session+CSRF)
    participant BridgeCtrl as AdminSessionTokenController
    participant MySQL as MySQL 8.0
    participant Chain1 as Chain 1 (/api/v1/** Stateless JWT)

    rect rgba(59, 130, 246, 0.08)
        Note over Browser,Chain3: Step 1 - Form Login & SSR Page Render
        Browser->>Chain3: POST /admin/login (username, password, _csrf)
        Chain3->>MySQL: CustomUserDetailsService + BCrypt verify
        Chain3-->>Browser: 302 Redirect /admin/dashboard (Set-Cookie JSESSIONID HttpOnly)
        Browser->>Chain3: GET /admin/products or /admin/orders (JSESSIONID -> AdminSessionRevocationFilter checks revoked-before)
        Chain3-->>Browser: SSR HTML (th:text escaped, CSP header, CSRF meta tags)
    end

    rect rgba(245, 158, 11, 0.08)
        Note over Browser,MySQL: Step 2 - Single-Flight Session-to-JWT Exchange
        Browser->>AdminJS: Multiple widgets call PortalAdmin.apiRequest()
        AdminJS->>AdminJS: Deduplicate via single-flight pendingTokenPromise
        AdminJS->>Chain3: POST /admin/session-token (JSESSIONID + X-CSRF-TOKEN, !settings.crossDomain)
        Chain3->>BridgeCtrl: issueSessionToken(principal, request)
        BridgeCtrl->>MySQL: Reload live User + roles via CustomUserDetailsService (prevent stale session)

        alt User deleted, LOCKED, or lost ADMIN/STAFF role
            BridgeCtrl->>BridgeCtrl: invalidateSession(request) -> session.invalidate() + SecurityContextHolder.clearContext()
            BridgeCtrl-->>AdminJS: 401 UNAUTHORIZED or 403 ACCOUNT_DISABLED / FORBIDDEN
            AdminJS->>AdminJS: Clear inMemoryAccessToken -> window.location.assign(/admin/login)
        else Live user ACTIVE with ADMIN or STAFF role
            BridgeCtrl-->>AdminJS: 200 OK (accessToken) + Cache-Control: no-store, Pragma: no-cache
            AdminJS->>AdminJS: Store in closure RAM variable (0 localStorage / 0 sessionStorage)
        end
    end

    rect rgba(16, 185, 129, 0.08)
        Note over AdminJS,Chain1: Step 3 - Stateless REST Call & Single 401 Retry
        AdminJS->>Chain1: AJAX /api/v1/** (Authorization Bearer {inMemoryAccessToken})
        alt Access Token expired (401) AND hasRetried == false
            Chain1-->>AdminJS: 401 UNAUTHORIZED
            AdminJS->>AdminJS: Clear inMemoryAccessToken -> ensureAccessToken(forceRefresh=true)
            AdminJS->>BridgeCtrl: POST /admin/session-token (re-validate live DB user)
            BridgeCtrl-->>AdminJS: Fresh short-lived Access Token (Cache-Control: no-store)
            AdminJS->>Chain1: Retry original AJAX call once (hasRetried=true)
        end
        Chain1-->>AdminJS: 200/201 JSON ApiResponse
        AdminJS->>Browser: Render via DocumentFragment + .text() (0 .html(), 0 onclick=)
    end
```

---

## 5. `DD-STM-01` — Sơ Đồ Trạng Thái Đơn Hàng (Order State Machine)

Toàn bộ chuyển đổi trạng thái được kiểm soát cứng bởi `OrderStatus#canTransitionTo(OrderStatus)` kết hợp khóa dòng `SELECT ... FOR UPDATE` trên bảng `orders` trong `OrderServiceImpl`.

```mermaid
stateDiagram-v2
    [*] --> PENDING : POST /api/v1/orders (deductStockAtomically)

    PENDING --> CONFIRMED : PATCH /api/v1/orders/{id}/status (ADMIN/STAFF, FOR UPDATE)
    CONFIRMED --> PAID : PATCH /api/v1/orders/{id}/status (ADMIN/STAFF, FOR UPDATE)
    PAID --> SHIPPING : PATCH /api/v1/orders/{id}/status (ADMIN/STAFF, FOR UPDATE)
    SHIPPING --> COMPLETED : PATCH /api/v1/orders/{id}/status (ADMIN/STAFF, FOR UPDATE)
    COMPLETED --> [*]

    PENDING --> CANCELLED : POST /api/v1/orders/{id}/cancel (Owner/STAFF/ADMIN, restore stock ASC)
    CONFIRMED --> CANCELLED : POST /api/v1/orders/{id}/cancel (Owner/STAFF/ADMIN, restore stock ASC)
    PAID --> CANCELLED : POST /api/v1/orders/{id}/cancel (Owner/STAFF/ADMIN, restore stock ASC)
    CANCELLED --> [*]

    note right of PENDING
        PATCH /{id}/status blocks targetStatus = CANCELLED
        (400 INVALID_ORDER_STATUS_TRANSITION).
        All cancellations must go through POST /{id}/cancel.
    end note

    note right of SHIPPING
        Point of no return for cancellation.
        Cancel from SHIPPING, COMPLETED, or CANCELLED
        returns 400 INVALID_ORDER_STATUS_TRANSITION.
    end note

    note left of CANCELLED
        Atomic cancel workflow in OrderServiceImpl:
        1. SELECT orders FOR UPDATE (block double refund)
        2. Server-side IDOR check (privileged OR owner)
        3. adjustStockAtomically by productId ASC (TreeMap)
        4. AFTER_COMMIT: evict Redis cache, recordOrderCancelled() metric, MongoDB audit CANCELLED
    end note
```

---

## 6. Bảng Đối Chiếu Invariants & Failure Modes Kiến Trúc

| Failure Mode | Cơ chế phòng thủ trong mã nguồn | Sơ đồ tham chiếu |
| :--- | :--- | :---: |
| **Overselling (tồn kho âm dưới tải cao)** | `ProductRepository#deductStockAtomically` kiểm tra điều kiện `status = 'ACTIVE' AND stock >= :quantity` và cập nhật `status` trước `stock` (trái-sang-phải MySQL) trong 1 câu `UPDATE` atomic; ngoài ra hỗ trợ `PESSIMISTIC_LOCK` và `OPTIMISTIC_LOCK` (`@Version`). | `DD-ERD-01`, `DD-SEQ-01` |
| **InnoDB Deadlock khi 2 đơn trùng sản phẩm ngược thứ tự** | Gom và sắp xếp `productId` tăng dần bằng `TreeMap` (Lock Ordering) ở cả luồng trừ kho đặt đơn (`mergeAndSortItems`) lẫn hoàn kho hủy đơn (`cancelOrder`), triệt tiêu điều kiện Circular Wait. | `DD-SEQ-01`, `DD-STM-01` |
| **Double-Click / Retry Storm tạo đơn trùng hoặc lệch payload** | `OrderIdempotencyService` cô lập key theo `{customerId}:{key}`, tính `SHA-256` canonical, khóa `SET NX EX 60s` (`IN_PROGRESS` + `ownerToken`) ngoài `@Transactional` với Lua CAS `releaseIfOwner`, chốt cuối bằng `UNIQUE KEY uk_orders_customer_idempotency` trên MySQL phục hồi replay khi Redis mất khóa. | `DD-SEQ-01`, `DD-ERD-01` |
| **Double Refund hoặc IDOR khi hủy đơn đồng thời** | `OrderServiceImpl#cancelOrder` khóa độc quyền `orders.id` bằng `SELECT ... FOR UPDATE`, xác thực `privilegedActor || order.customerId == actorUserId` phía server, chặn hủy qua `PATCH /status` và chỉ cho hủy từ `PENDING`/`CONFIRMED`/`PAID`. | `DD-STM-01` |
| **Stale Redis Cache & Audit Log ma khi MySQL Rollback** | `ProductCacheInvalidationListener` và `OrderLifecycleEventListener` gắn `@TransactionalEventListener(phase = AFTER_COMMIT)` — chỉ chạy xóa cache `DEL`, tăng Micrometer Counter và đẩy task MongoDB vào `orderAsyncExecutor` sau khi MySQL commit thành công. | `DD-SEQ-01` |
| **Lọt token đã thu hồi hoặc bị khóa khi Redis gặp sự cố** | `JwtAuthenticationFilter` kiểm tra đồng thời `blacklist:{jti}` và `revoked-before:{userId}` bằng 1 lệnh `MGET`; nếu Redis ném `DataAccessException` hoặc timestamp bị hỏng thì áp dụng **Fail-Closed** (`clearContext()` -> `401`), đồng thời `refresh` dùng atomic `DEL` chống replay. | `DD-SEQ-02A` |
| **Stale Backoffice Session & Rò rỉ JWT trên trình duyệt** | `AdminSessionTokenController` đọc lại live `User + roles` từ MySQL trên mỗi lần cấp token và gọi `session.invalidate()` + `clearContext()` ngay nếu user bị khóa/hạ quyền; trả `Cache-Control: no-store`; `admin-common.js` giữ JWT trong JS closure RAM (0 Web Storage), gửi CSRF với `!settings.crossDomain`, render bằng `.text()` + `DocumentFragment`. | `DD-SEQ-02B` |
| **Cạn kiệt HikariCP do giữ DB connection qua thao tác chậm** | Tách BCrypt (`login`), kiểm tra Redis (`MGET`, `Idempotency-Key`), đọc cache `ProductServiceImpl#getById` và ghi MongoDB async hoàn toàn ra ngoài `@Transactional`; `CustomUserDetailsService` chỉ giữ `@Transactional(readOnly = true)` 1–2ms. | `DD-SEQ-01`, `DD-SEQ-02A` |
