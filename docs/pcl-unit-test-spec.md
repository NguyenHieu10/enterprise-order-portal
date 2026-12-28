# Program Check List (PCL) — Unit Test Specification

> **Project:** Enterprise Order, Inventory & Backoffice Portal (`01-enterprise-order-portal`)  
> **Scope:** Pure Unit Tests (JUnit 5 + Mockito, zero Spring Context / zero external DB) covering Normal, Boundary, and Abnormal paths for `OrderServiceImpl`, `ProductServiceImpl`, and `InMemoryTtlCache`.  
> **Convention:** Every `PCL ID` below maps 1-to-1 to a `@DisplayName("PCL-...")` test method.

---

## 1. Test Environment & Summary

| Metric | Value |
| :--- | :--- |
| **Test Framework** | JUnit 5 (`org.junit.jupiter.api.*`), Mockito (`@ExtendWith(MockitoExtension.class)`), AssertJ |
| **Execution Command** | `.\mvnw.cmd test "-Dtest=OrderServiceImplUnitTest,ProductServiceImplUnitTest,InMemoryTtlCacheEdgeCaseUnitTest"` |
| **Total PCL Cases** | 20 (`8` OrderServiceImpl + `7` ProductServiceImpl + `5` InMemoryTtlCache) |
| **Pass / Fail** | 20 / 0 |
| **Execution Date** | 2026-12-28 |

---

## 2. Module A — `OrderServiceImpl` (`OrderServiceImplUnitTest`)

| PCL ID | Target Method | Category | Precondition & Input | Expected Result & Mock Verification | Test Method | Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `PCL-ORD-01` | `placeOrder` | Abnormal | `request == null`, null/empty `items`, `customerId <= 0`, blank `customerName`, `strategy == null`, null item, `productId <= 0`, or `quantity <= 0` | Throws `BusinessException(VALIDATION_ERROR)` (or `IllegalArgumentException` for `strategy == null`); `verifyNoInteractions` on `transactionTemplate`, repositories, mapper, and `eventPublisher` | `placeOrder_shouldRejectInvalidInputsBeforeOpeningTransaction` | `[x]` |
| `PCL-ORD-02` | `placeOrder` | Boundary | Duplicate & unsorted items (`[id=2 qty=2, id=1 qty=1, id=2 qty=3]`) with 120-char `customerName`; plus overflow `[id=1 qty=Integer.MAX_VALUE, id=1 qty=1]` | Merges duplicates & invokes `deductStockAtomically` in ascending `productId` order (`1` qty `1`, then `2` qty `5` via `InOrder`), truncates `customerName` to 100 chars, verifies `OrderCreatedEvent` (`orderId`, `customerId`, `totalAmount`) & `ProductCacheInvalidationEvent`; overflow throws `BusinessException(VALIDATION_ERROR)` | `placeOrder_shouldMergeSortTruncateAndRejectQuantityOverflow` | `[x]` |
| `PCL-ORD-03` | `placeOrder` (Atomic) | Abnormal | `deductStockAtomically` returns `0`; `findById` returns `DISCONTINUED`, `ACTIVE` (insufficient stock), or `Optional.empty()` | Resolves exact `ErrorCode`: `PRODUCT_NOT_AVAILABLE`, `INSUFFICIENT_STOCK`, or `PRODUCT_NOT_FOUND`; never invokes `orderRepository.saveAndFlush` or `eventPublisher` | `placeOrderAtomic_shouldDistinguishDiscontinuedInsufficientStockAndDeletedProduct` | `[x]` |
| `PCL-ORD-04` | `placeOrder` (Optimistic) | Boundary / Abnormal | Attempt 1 throws `ObjectOptimisticLockingFailureException`, attempt 2 succeeds; then all 5 (`MAX_OPTIMISTIC_RETRIES`) attempts throw conflict | Succeeds on attempt 2 (`times(2)` on `transactionTemplate.execute`); exhausting 5 attempts throws `BusinessException(CONCURRENT_MODIFICATION)` preserving original `cause` | `placeOrderOptimistic_shouldRetryAndFailAfterExhaustingMaxRetries` | `[x]` |
| `PCL-ORD-05` | `updateOrderStatus` | Abnormal | `orderId <= 0`, null request/targetStatus, `targetStatus == CANCELLED`, missing order (`404`), or illegal transition (`COMPLETED -> PAID`) | Rejects with `VALIDATION_ERROR`, `INVALID_ORDER_STATUS_TRANSITION`, or `ORDER_NOT_FOUND`; never calls `saveAndFlush` or `eventPublisher` | `updateOrderStatus_shouldRejectInvalidInputsCancelledShortcutAndIllegalTransitions` | `[x]` |
| `PCL-ORD-06` | `updateOrderStatus` | Normal | Valid transition `PENDING -> CONFIRMED` via `findByIdForUpdate` with padded `reason`, `actorUsername`, and `actorRole` | Updates status to `CONFIRMED`, calls `saveAndFlush`, and publishes `OrderStatusChangedEvent` with trimmed fields (`previousStatus=PENDING`, `newStatus=CONFIRMED`) | `updateOrderStatus_shouldPersistValidTransitionAndPublishEvent` | `[x]` |
| `PCL-ORD-07` | `cancelOrder` | Abnormal | `orderId <= 0`, `actorUserId <= 0`, missing order, IDOR (`privilegedActor == false` & `customerId != actorUserId`), or non-cancellable status (`SHIPPING`, `COMPLETED`) | Rejects with `VALIDATION_ERROR`, `ORDER_NOT_FOUND`, `FORBIDDEN`, or `INVALID_ORDER_STATUS_TRANSITION`; zero interactions with `productRepository` and `eventPublisher` | `cancelOrder_shouldRejectNonOwnerCustomerAndNonCancellableStatuses` | `[x]` |
| `PCL-ORD-08` | `cancelOrder` | Normal / Boundary | `CONFIRMED` order cancelled by `privilegedActor == true` with unsorted duplicate items `[id=20 qty=2, id=5 qty=1, id=20 qty=3]`; plus owner self-cancel (`privilegedActor == false`, `request == null`) | Transitions to `CANCELLED`, restores stock via `adjustStockAtomically` in ascending `productId` order (`5` `+1` before `20` `+5` via `InOrder`), publishes `OrderStatusChangedEvent` (including `reason == null` on owner cancel) and `ProductCacheInvalidationEvent` | `cancelOrder_shouldRestoreStockInLockOrderAndPublishStatusAndCacheInvalidationEvents` | `[x]` |

---

## 3. Module B — `ProductServiceImpl` (`ProductServiceImplUnitTest`)

| PCL ID | Target Method | Category | Precondition & Input | Expected Result & Mock Verification | Test Method | Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `PCL-PRD-01` | `search` | Boundary / Abnormal | `minPrice > maxPrice`, unsupported `sortBy`, invalid `sortDir`, `page = -5`, `size = 500`, `sortBy = "price"`, `request == null`, and `sortBy = "id"` | Invalid params throw `VALIDATION_ERROR`; verifies all 3 `Pageable` captures via `ArgumentCaptor`: clamped `[price: ASC, id: ASC]`, default `[createdAt: DESC, id: DESC]`, and non-duplicated `[id: DESC]` | `search_shouldValidateBoundsClampPageSizeAndAppendIdTieBreaker` | `[x]` |
| `PCL-PRD-02` | `getById` | Normal / Abnormal | `id == null` / `<= 0`; cache hit returning `Optional.of(response)`; cache miss invoking `dbLoader` callback; empty miss returning `Optional.empty()` | Invalid `id` throws `VALIDATION_ERROR` (0 cache/DB calls); cache hit has 0 DB calls; cache miss executes `dbLoader` (`productRepository.findById` + `productMapper.toResponse`); empty miss throws `PRODUCT_NOT_FOUND` | `getById_shouldValidateIdReturnCacheHitAndThrowNotFoundOnEmpty` | `[x]` |
| `PCL-PRD-03` | `create` | Abnormal | `request == null`; pre-check `existsBySku == true`; race condition `saveAndFlush` throwing `DataIntegrityViolationException` | `null` throws `IllegalArgumentException`; pre-check throws `DUPLICATE_SKU` without calling `saveAndFlush`; race translates to `BusinessException(DUPLICATE_SKU)` preserving `cause` with 0 events | `create_shouldRejectNullAndTranslateDuplicateSkuPreCheckAndConstraintViolation` | `[x]` |
| `PCL-PRD-04` | `create` | Normal | Valid `CreateProductRequest` with unique SKU | Persists via `saveAndFlush`, publishes `ProductCacheInvalidationEvent({savedId})`, and returns mapped `ProductResponse` | `create_shouldSaveAndFlushAndPublishCacheInvalidationEvent` | `[x]` |
| `PCL-PRD-05` | `update` | Abnormal / Normal | `request == null`, missing product (`404`), setting `ACTIVE` when `stock == 0`; valid update on stocked product | Throws `IllegalArgumentException`, `PRODUCT_NOT_FOUND`, or `VALIDATION_ERROR` (without saving); valid update invokes `applyUpdate`, `save`, and publishes `ProductCacheInvalidationEvent` | `update_shouldRejectActiveWithZeroStockAndPublishInvalidationOnValidUpdate` | `[x]` |
| `PCL-PRD-06` | `adjustStock` | Abnormal / Normal | `request == null` / `delta == null` / `delta == 0`; `adjustStockAtomically` returning `0` with `existsById == false` vs `true`; success returning `1` | Throws `IllegalArgumentException` / `VALIDATION_ERROR`; distinguishes `PRODUCT_NOT_FOUND` vs `INSUFFICIENT_STOCK` on `0` rows; success publishes `ProductCacheInvalidationEvent` and reloads DTO | `adjustStock_shouldValidateDeltaDistinguishNotFoundVsInsufficientAndInvalidateCache` | `[x]` |
| `PCL-PRD-07` | `discontinue` | Normal / Abnormal | Missing product (`404`); existing `ACTIVE` product | Missing product throws `PRODUCT_NOT_FOUND`; existing product soft-deletes status to `DISCONTINUED`, calls `save`, and publishes `ProductCacheInvalidationEvent` | `discontinue_shouldMarkDiscontinuedAndPublishInvalidationEvent` | `[x]` |

---

## 4. Module C — `InMemoryTtlCache` (`InMemoryTtlCacheEdgeCaseUnitTest`)

| PCL ID | Target Method | Category | Precondition & Input | Expected Result | Test Method | Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `PCL-CAC-01` | `put` / `get` | Boundary | Monotonic clock starting at `Long.MAX_VALUE - 50ms`, put entry with `100ms` TTL so `expiresAtNanos` wraps negative; advance `+60ms`, then `+40ms` | Signed subtraction `now - expiresAt >= 0L` keeps entry alive at `+60ms` (negative clock) and expires accurately at `+100ms` | `shouldHandleMonotonicClockWrapAroundAcrossLongMaxValue` | `[x]` |
| `PCL-CAC-02` | `put` | Boundary | `maxSize = 2` containing `k1` (10s) and `k2` (20s); overwrite existing `k1` with new value and 30s TTL | `size` stays `2`, `k1` updates to new value, and live `k2` is NOT evicted | `shouldNotEvictOtherKeysWhenUpdatingExistingKeyAtMaxSize` | `[x]` |
| `PCL-CAC-03` | `getOrCompute` | Abnormal | `loader` throws `IllegalStateException`, followed by a subsequent call with a healthy loader | Exception propagates unchanged, cache remains empty (not poisoned), and subsequent healthy `getOrCompute` populates and caches normally | `shouldPropagateLoaderFailureWithoutPoisoningCache` | `[x]` |
| `PCL-CAC-04` | `getOrCompute` | Boundary | `maxSize = 2` containing `k1` (10s) and `k2` (30s); `getOrCompute("k3", 5s)` where `k3` expires earliest but is `protectedKey` | `size` stays `2`, newly computed `k3` and longer-lived `k2` are retained, while earliest-expiring non-protected `k1` is evicted | `shouldEvictEarliestExpiringVictimAndProtectComputedKeyOnOverflow` | `[x]` |
| `PCL-CAC-05` | `evictExpired` & Validation | Boundary / Abnormal | Insert 3 keys (`5s`, `10s`, `30s`), advance clock `+12s`, invoke `evictExpired()` twice; pass negative TTL `Duration.ofMillis(-1)` to `put` and `getOrCompute` | First `evictExpired()` returns `2`, second returns `0`, leaving only `k3`; negative TTL throws `IllegalArgumentException` | `shouldReturnExactEvictedCountAndRejectNegativeTtl` | `[x]` |

---

## 5. Review & Sign-Off Checklist (Japanese V-Model Standard)
- [x] All unit tests run without `@SpringBootTest`, MySQL, MongoDB, or Redis (execution time < 2 seconds).
- [x] Every `PCL ID` in this document matches a passing JUnit 5 `@DisplayName`.
- [x] Zero `TODO` placeholders remain in this specification before commit.
