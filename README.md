# Enterprise Order, Inventory & Backoffice Portal

[![CI](https://github.com/NguyenHieu10/enterprise-order-portal/actions/workflows/ci.yml/badge.svg)](https://github.com/NguyenHieu10/enterprise-order-portal/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot 4.2.0](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?logo=springboot&logoColor=white)
![MySQL 8.0](https://img.shields.io/badge/MySQL-8.0-4479A1?logo=mysql&logoColor=white)
![MongoDB 7.0](https://img.shields.io/badge/MongoDB-7.0-47A248?logo=mongodb&logoColor=white)
![Redis 7.2](https://img.shields.io/badge/Redis-7.2-DC382D?logo=redis&logoColor=white)
![Testcontainers 2.0.5](https://img.shields.io/badge/Testcontainers-2.0.5-2496ED?logo=docker&logoColor=white)

High-concurrency order placement, anti-overselling inventory management, and RBAC backoffice system built on Java 17 and Spring Boot 4.2.0. Designed around MySQL 8.0 ACID transactions with InnoDB lock ordering, Redis 7.2 two-layer idempotency and versioned Cache-Aside, MongoDB 7.0 append-only audit logs and flexible product specifications, and fail-closed security across three isolated `SecurityFilterChain`s.

---

## 1. System Architecture & Tech Stack

```mermaid
flowchart LR
    RestClient["REST / Swagger Client"] --> Chain1["Chain 1: /api/** (Stateless JWT + MGET Blacklist)"]
    OpsClient["Ops / K8s Probes"] --> Chain2["Chain 2: /actuator/** (Zero-Trust + Probes)"]
    AdminBrowser["Backoffice Browser"] --> Chain3["Chain 3: /admin/** (Session + CSRF + CSP)"]

    Chain3 -. "POST /admin/session-token (no-store)" .-> Chain1

    Chain1 --> AppCore["Application Layer (Idempotency, Atomic Stock, Versioned Cache-Aside)"]
    Chain3 --> AppCore
    Chain2 --> Observability["Actuator HealthIndicators & Micrometer"]

    AppCore --> MySQL[("MySQL 8.0 (ACID + Flyway V1-V3)")]
    AppCore --> Redis[("Redis 7.2 (Idempotency, Lua CAS Cache, Token Revocation)")]
    AppCore --> Mongo[("MongoDB 7.0 (product_specifications)")]

    AppCore -- "AFTER_COMMIT (sync: evict + bump)" --> Redis
    AppCore -- "AFTER_COMMIT (sync: counters)" --> Observability
    AppCore -- "AFTER_COMMIT (async)" --> AsyncPool["Bounded orderAsyncExecutor (MDC traceId)"]
    AsyncPool --> MongoAudit[("MongoDB 7.0 (order_audit_logs)")]
```

### Tech Stack

| Layer | Technology & Version | Role in System |
| :--- | :--- | :--- |
| Runtime & Language | Java 17 (Temurin) | Core runtime, records, `BigDecimal` monetary math |
| Application Framework | Spring Boot 4.2.0 (Spring Framework 7, Jackson 3, AOP) | Web MVC, transaction boundaries, AOP aspects |
| Security & Auth | Spring Security 7, JJWT 0.12.6 (`HS256`) | 3 isolated `SecurityFilterChain`s, JWT rotation, RBAC |
| Relational Persistence | MySQL 8.0, Hibernate 7 / Spring Data JPA, Flyway 12, HikariCP | ACID orders/inventory, versioned schema migrations (`V1`–`V3`) |
| Document Store | MongoDB 7.0, Spring Data MongoDB | Append-only `order_audit_logs` & dynamic `product_specifications` |
| Cache & Distributed Lock | Redis 7.2 (`redis:7.2-alpine`), Spring Data Redis | Idempotency locks, versioned Cache-Aside, token revocation |
| Observability & API Docs | Spring Boot Actuator, Micrometer, SpringDoc OpenAPI 3.0.0 | Health probes (`DEGRADED`/`DOWN`), `p50/p95/p99` histograms, Swagger UI |
| Backoffice UI | Thymeleaf, Bootstrap 5, jQuery 3.7 | SSR layout + DOM-XSS-safe AJAX console (`DocumentFragment`, `.text()`) |
| Testing & Packaging | JUnit 5, Mockito, Spring Security Test, Testcontainers 2.0.5, Docker | 175 automated tests, layered production JRE Alpine image |

### Technical Specifications

- [Architecture & Business Specification (`docs/architecture-spec.md`)](docs/architecture-spec.md) — Polyglot data ownership, API catalog, order state machine, HikariCP NFRs, and fail-closed config rules.
- [Detail Design Diagrams (`docs/detail-design-diagrams.md`)](docs/detail-design-diagrams.md) — Mermaid ERD (`DD-ERD-01`), order & idempotency sequence (`DD-SEQ-01`), JWT/Backoffice revocation flows (`DD-SEQ-02A/B`), state machine (`DD-STM-01`), index inventory, and failure-mode matrix.
- [Program Check List — Unit Test Spec (`docs/pcl-unit-test-spec.md`)](docs/pcl-unit-test-spec.md) — 20 Japanese-style PCL test cases mapped 1-to-1 to pure JUnit 5 + Mockito unit test methods.

---

## 2. Key Engineering Highlights

### High-Concurrency Order Placement & Inventory Consistency
- **Atomic Stock Deduction & Deadlock Prevention:** Deducts inventory via a single conditional `UPDATE` evaluating `status` before `stock` (`WHERE id = :id AND status = 'ACTIVE' AND stock >= :qty`). Multi-item orders normalize and lock rows in deterministic `productId ASC` order (`TreeMap` + `ORDER BY p.id ASC`) to prevent InnoDB circular-wait deadlocks. Benchmarked alongside `PESSIMISTIC_LOCK` (`SELECT ... FOR UPDATE`) and `OPTIMISTIC_LOCK` (`@Version` with bounded retry and jitter).
- **Two-Layer Idempotency (Redis + MySQL):** Acquires a per-customer Redis lock (`SET NX EX 60s`, exceeding MySQL's 50s `innodb_lock_wait_timeout`) paired with a canonical `SHA-256` payload hash and an owner-safe Lua CAS release script (`releaseIfOwner`). Backed by MySQL `V3` `UNIQUE KEY uk_orders_customer_idempotency (customer_id, idempotency_key)` to guarantee idempotent replay or `409` conflict recovery even if Redis drops right after commit.
- **Short Transaction Boundaries & Monetary Guards:** Keeps all Redis and MongoDB network I/O outside `TransactionTemplate` so `OrderPortalHikariPool` connections are released immediately; rejects order totals exceeding `DECIMAL(15, 2)` (`9,999,999,999,999.99`) with `400` before persistence.

### Polyglot Persistence & Versioned Caching
- **MySQL 8.0 Tuning & Query Hygiene:** Enforces `spring.jpa.hibernate.ddl-auto: validate` and `open-in-view: false`; eliminates pagination-join memory blowups via Two-Step Pagination (`idx_orders_created_at (created_at, id)`), uses JPQL record DTO projections (`SELECT new ...`, `entityLoadCount == 0`), and supports MySQL JDBC batching (`rewriteBatchedStatements=true`).
- **Versioned Redis Cache-Aside:** Protects product catalog reads with Null-Object Caching, TTL jitter, JVM Single-Flight coalescing, and an atomic Lua versioned CAS epoch key (`portal:cache:product:ver:{id}`). Write paths bump the epoch version while deleting the cache entry so concurrent slow reads cannot overwrite fresh data with stale snapshots.
- **MongoDB 7.0 Audit & Flexible Specs:** Persists `order_audit_logs` asynchronously at `TransactionPhase.AFTER_COMMIT` via a bounded `orderAsyncExecutor` preserving `MDC traceId`. Upserts `product_specifications` atomically (`MongoTemplate#findAndModify` with `upsert(true).returnNew(true)`) with recursive key sanitization rejecting `$` and `.` operator injection.

### Defense-in-Depth Security & Backoffice Portal
- **Fail-Closed Configuration:** Base `application.yml` contains no default `JWT_SECRET`, database credentials, demo accounts, or enabled Swagger UI. Startup fails fast if `JWT_SECRET` is absent or shorter than 256 bits. Local demo fixtures are isolated to `application-dev.yml` and `src/main/resources/db/local-seed/R__seed_demo_users_and_products.sql`.
- **Three Isolated `SecurityFilterChain`s:**
  - `@Order(1)` `/api/**`: Stateless JWT (`HS256` with embedded `fn` full-name claim), 1-RTT Redis `MGET` checking per-token `jti` blacklist and user-wide `revoked-before` timestamp in Fail-Closed mode.
  - `@Order(2)` `/actuator/**`: Zero-Trust filter chain exposing only `/health{,/liveness,/readiness}` (hiding details unless `ADMIN`), restricting `/info` and `/metrics/**` to `ADMIN`, and terminating with `.anyRequest().denyAll()`.
  - `@Order(3)` `/admin/**`: Stateful `HttpSession` + CSRF + strict CSP + `AdminSessionRevocationFilter` (immediately invalidating live SSR sessions when `revoked-before` exceeds `session.getCreationTime()`) + Session-to-JWT Bridge (`POST /admin/session-token` with `Cache-Control: no-store` and live DB status/role reload into a private JS IIFE closure).
- **Abuse & Privilege Controls:** Fixed-window rate limiting (`10 req/60s` per `remoteAddr`) on `/api/v1/auth/login`, `/api/v1/auth/register`, and `POST /admin/login` (`AdminLoginRateLimitFilter`) with `server.forward-headers-strategy: none` blocking `X-Forwarded-For` spoofing. Blocks `STAFF` from transitioning products into/out of `DISCONTINUED` (`403`) or setting `OUT_OF_STOCK` while `stock > 0` (`400`); enforces server-side anti-IDOR on `GET /api/v1/orders/me`, `GET /api/v1/orders/{id}`, and `POST /api/v1/orders/{id}/cancel`.

### Observability, Resilience & Container Packaging
- **Pool Sizing & Health Semantics:** Fixed-size `OrderPortalHikariPool` (`minimum-idle == maximum-pool-size == 10`, `max-lifetime: 29m`, `keepalive-time: 5m`, `leak-detection-threshold: 10s`). Custom `hikariPool` and `orderAsyncPool` HealthIndicators emit `DEGRADED` (HTTP `200`) under saturation/queue pressure and `DOWN` (HTTP `503`) only when closed/terminated, preventing cascading pod eviction. Micrometer records `p50/p95/p99` HTTP latency histograms and `AFTER_COMMIT`-only business counters.
- **Hardened Layered Docker Image:** Multi-stage `17-jdk-alpine` to `17-jre-alpine` build using Spring Boot 4.2 `-Djarmode=tools` (`4` cache-ordered layers, ~149 MB content size, `1.34 MB` application layer), non-root `appuser`, `no-new-privileges:true`, `mem_limit: 768m` with `-XX:MaxRAMPercentage=75.0`, and `exec java` as PID 1 achieving clean `SIGTERM` graceful shutdown (`ExitCode 143` in ~300 ms).

---

## 3. Core Building Blocks & Standalone Modules

The repository intentionally preserves four reusable core/performance building blocks verified by dedicated automated test suites rather than forcing artificial UI controllers onto them:

| Module & Package | Engineering Responsibility | Verification Suite |
| :--- | :--- | :--- |
| `InMemoryTtlCache` (`core/cache`) | Bounded thread-safe local TTL cache with 64-bit `System.nanoTime()` wrap-around arithmetic and daemon cleanup | `InMemoryTtlCacheTest`, `InMemoryTtlCacheEdgeCaseUnitTest` (PCL) |
| `ProductBatchImportService`, `ProductBulkImportService`, `ProductBulkJdbcRepository` (`service/importer`, `repository/mysql`) | Prototype bean resolution via `ObjectProvider` and MySQL JDBC batching (`rewriteBatchedStatements=true`) | `SpringCoreInternalsTest`, `BatchingAndProjectionPerformanceTest` |
| `OrderStatisticsService`, `OrderDashboardAggregator` (`service/report`) | Stream/`BigDecimal` revenue aggregation and parallel `CompletableFuture` fan-out with per-source timeout/degradation | `OrderStatisticsServiceTest`, `OrderDashboardAggregatorTest` |
| `CatalogReadServiceImpl`, `QueryExplainRepository` (`service/impl`, `repository/mysql`) | JPQL record DTO projections (`SELECT new ...`, `entityLoadCount == 0`) and MySQL `EXPLAIN` / `EXPLAIN ANALYZE` assertions | `BatchingAndProjectionPerformanceTest`, `MysqlIndexExplainAnalyzeTest` |

---

## 4. Verification & Concurrency Benchmarks

The automated verification suite passes **175 / 175 tests** with **0 deprecation warnings** (`./mvnw clean test "-Dmaven.compiler.showDeprecation=true"`) across three tiers:

1. **Pure Unit & Standalone Suite (13 classes, 71 tests, 0 Docker, < 10s):** Fast feedback covering business logic, AOP aspects, exception contracts, fail-closed config assertions, and all 20 Japanese PCL cases (`docs/pcl-unit-test-spec.md`).
2. **Local Infrastructure Integration & Security Hardening Suite:** Exercises Flyway migrations, MySQL `EXPLAIN ANALYZE`, Redis Lua CAS caching, MongoDB audit/spec queries, Actuator probes, OpenAPI docs, Backoffice AJAX bridge, and RBAC/anti-IDOR/rate-limit rules.
3. **Isolated Testcontainers 2.0.5 Suite:** `AbstractTestcontainersIntegrationTest` boots `mysql:8.0`, `mongo:7.0`, and `redis:7.2-alpine` in parallel via `Startables.deepStart` once per JVM, achieving 100% Spring Test Context Cache reuse across `PortalApplicationTests`, `PortalTestcontainersIntegrationTest`, and `OrderFlashSaleConcurrencyTestcontainersTest`.

### Measured Concurrency & Profiling Results

| Scenario & Test Case | Concurrency Setup | Verified Invariants & Measured Outcome |
| :--- | :--- | :--- |
| Flash Sale End-to-End HTTP (`CONC-TC-01`) | 50 threads via `MockMvc` (`CountDownLatch` 3-phase barrier), `stock = 5` | Exactly `5` x `201 Created`, `45` x `409 Conflict`, `0` oversell, `0` deadlocks, `p50 ~205 ms` / `p95 ~267 ms` / `p99 ~270 ms`, `activeConnections == 0` |
| Mixed Retry Storm (`CONC-TC-02`) | 50 threads (10 buyers x 5 double-clicks sharing `Idempotency-Key`), `stock = 5` | `COUNT(DISTINCT customer_id) == 5`, `0` duplicate orders, `0` HTTP `500`, MongoDB audit logs match exact created orders |
| Concurrent Buy vs Cancel (`CONC-TC-03`) | 20 concurrent buyers + 5 concurrent cancellations, initial `stock = 10` | Stock Conservation Law holds (`finalStock + totalActivePurchasedQty == 10`), `ProductStatus` matches `finalStock` |
| Lock Strategy Comparison (`CONC-TC-04`) | 50 threads `PESSIMISTIC_LOCK` + 20 threads `OPTIMISTIC_LOCK`, `stock = 5` | `PESSIMISTIC`: `5` success / `45` `INSUFFICIENT_STOCK`; `OPTIMISTIC`: `0` leaked raw `ObjectOptimisticLockingFailureException` |
| HikariCP Stress Profiling (`OrderLoadTestAndProfilingTest`) | 40 threads across 2 products (`A->B` and `B->A`), `stock = 8`, fixed pool `10/10` | `8` success / `32` `INSUFFICIENT_STOCK`, `0` deadlocks, `p50 ~133 ms` / `p95 ~165 ms` / `p99 ~168 ms`, `0` active connection leaks post-run |

---

## 5. Quick Start (Run Locally in 2 Steps)

Prerequisites: Docker Desktop (or Docker Engine with Compose v2), and JDK 17 if running outside Docker.

### Option A — Full-Stack Docker Compose (Recommended — 2 Commands)

1. Copy `.env.example` to `.env` and populate `JWT_SECRET` with a Base64-encoded secret (>= 256 bits):

```bash
# Linux / macOS (bash)
cp .env.example .env
JWT_VAL=$(openssl rand -base64 48 | tr -d '\n')
sed -i.bak "s|^JWT_SECRET=.*|JWT_SECRET=${JWT_VAL}|" .env && rm -f .env.bak
```

```powershell
# Windows PowerShell
Copy-Item .env.example .env
$b = New-Object byte[] 48; [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
$secret = [Convert]::ToBase64String($b)
(Get-Content .env) -replace '^JWT_SECRET=.*', "JWT_SECRET=$secret" | Set-Content .env
```

2. Build and start all four services (`mysql-db`, `mongo-db`, `redis-cache`, `portal-app`), then confirm `4/4 healthy`:

```bash
docker compose up -d --build
docker compose ps
```

### Option B — Local JVM (`dev` Profile) + Docker Infrastructure

1. Start the three backing datastores and wait for health checks:

```bash
docker compose up -d mysql-db mongo-db redis-cache --wait
```

2. Export `JWT_SECRET` and `SPRING_PROFILES_ACTIVE=dev`, then boot Spring Boot locally:

```bash
# Linux / macOS (bash)
export JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
export SPRING_PROFILES_ACTIVE=dev
./mvnw spring-boot:run
```

```powershell
# Windows PowerShell
$b = New-Object byte[] 48; [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
$env:JWT_SECRET = [Convert]::ToBase64String($b)
$env:SPRING_PROFILES_ACTIVE = "dev"
.\mvnw.cmd spring-boot:run
```

### Key Local URLs

| Endpoint | Access | Notes |
| :--- | :--- | :--- |
| `http://localhost:8080/admin/login` | Public (`ADMIN`, `STAFF` post-login) | Thymeleaf + jQuery Backoffice portal |
| `http://localhost:8080/swagger-ui/index.html` | Public (enabled in `dev` profile only) | OpenAPI 3 UI with Bearer JWT authorization |
| `http://localhost:8080/actuator/health/readiness` | Public (details hidden unless `ADMIN`) | Readiness probe aggregating DB, Redis, Mongo, Hikari, Async pool |
| `http://localhost:8080/actuator/metrics` | `ROLE_ADMIN` (Bearer JWT) | JVM, HikariCP, HTTP percentile & custom business metrics |

### Demo Accounts (`dev` Profile Only)

Seeded exclusively from `src/main/resources/db/local-seed/R__seed_demo_users_and_products.sql` when `SPRING_PROFILES_ACTIVE=dev` is explicitly enabled. Excluded from `db/migration/` so default/staging/production environments never create known credentials.

| Username | Password | Role | Status | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `admin` | `Admin@123456` | `ROLE_ADMIN` | `ACTIVE` | Full Backoffice, Actuator metrics, product discontinue, user lock |
| `staff` | `Staff@123456` | `ROLE_STAFF` | `ACTIVE` | Product CRUD (blocked from `DISCONTINUED`), order status, audit logs |
| `customer` | `Customer@123456` | `ROLE_CUSTOMER` | `ACTIVE` | Catalog read, self-service orders (`/me`, `/{id}`, `/cancel`), blocked from `/admin/**` |
| `locked_user` | `Locked@123456` | `ROLE_CUSTOMER` | `LOCKED` | Verifies login rejection (`403 ACCOUNT_DISABLED`) |

### Running Tests

```bash
# Fast pure unit & standalone tests (13 classes, 71 tests, 0 Docker, < 10s)
./mvnw -B test "-Dtest=DataFoundationUnitTest,GlobalExceptionHandlerTest,InMemoryTtlCacheEdgeCaseUnitTest,InMemoryTtlCacheTest,OrderAsyncProcessingTest,OrderDashboardAggregatorTest,OrderServiceImplUnitTest,OrderStatisticsServiceTest,PortalAopAspectsTest,ProductCrudApiTest,ProductServiceImplUnitTest,SecureDefaultsConfigTest,SpringCoreInternalsTest"

# Full 175-test suite (requires local Docker Compose infra + Docker daemon for Testcontainers 2.0.5)
docker compose up -d mysql-db mongo-db redis-cache --wait
./mvnw -B clean test "-Dmaven.compiler.showDeprecation=true"
```

---

## 6. Known Trade-offs & Future Roadmap

1. **Single-Node Rate Limiter Storage:** Rate limiting currently uses `InMemoryRateLimitStore` (`ConcurrentHashMap` with bounded auto-eviction) behind the `RateLimitStore` abstraction. Scaling horizontally across multiple application replicas requires swapping in a Redis Lua sliding-window or token-bucket implementation.
2. **Backoffice Session Store:** `/admin/**` uses container-managed `HttpSession` paired with `AdminSessionRevocationFilter` querying Redis `revoked-before` on every request. Multi-replica deployments require externalizing sessions to `spring-session-data-redis` for failover without sticky sessions.
3. **Reverse Proxy & TLS Termination:** `server.forward-headers-strategy` defaults to `none` to block `X-Forwarded-For` spoofing when exposed directly. Production deployments behind Nginx or AWS ALB should switch to `native` with explicit `server.tomcat.remoteip.internal-proxies` CIDR allowlists plus TLS termination and HSTS.
4. **Flyway Migration Execution:** Running Flyway on application startup fits single-service Compose setups. Multi-pod Kubernetes rollouts should extract migrations into a Pre-Upgrade Job running under dedicated DDL credentials (Least Privilege) following an Expand-and-Contract schema workflow.
5. **Async Audit Delivery Semantics:** `order_audit_logs` are dispatched via a bounded JVM `orderAsyncExecutor` at `AFTER_COMMIT`, keeping checkout latency low at the trade-off of potential log loss if the JVM crashes immediately after MySQL commits. Zero-loss delivery requires upgrading to a MySQL Transactional Outbox table consumed by a message broker such as Kafka.
