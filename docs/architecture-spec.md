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