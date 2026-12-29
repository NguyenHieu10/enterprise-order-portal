# Program Check List (PCL) — Unit Test Specification

- **System:** Enterprise Order, Inventory & Backoffice Portal (`01-enterprise-order-portal`)
- **Scope:** Pure Unit Tests (JUnit 5 + Mockito + AssertJ; zero Spring Context, zero Docker/DB) covering Normal, Boundary, and Abnormal paths for `OrderServiceImpl`, `ProductServiceImpl`, and `InMemoryTtlCache`.
- **Traceability Rule:** Every `PCL ID` maps 1-to-1 to a `@DisplayName("PCL-...")` test method listed in Section 5.

---

## 1. Test Environment & Summary

| Metric            | Value                                                                                                  |
| :---------------- | :----------------------------------------------------------------------------------------------------- |
| Test Framework    | JUnit 5 (`org.junit.jupiter.api.*`), Mockito (`@ExtendWith(MockitoExtension.class)`), AssertJ          |
| Execution Command | `.\mvnw.cmd test "-Dtest=OrderServiceImplUnitTest,ProductServiceImplUnitTest,InMemoryTtlCacheEdgeCaseUnitTest"` |
| Total PCL Cases   | 20 (`8` OrderServiceImpl + `7` ProductServiceImpl + `5` InMemoryTtlCache)                              |
| Result            | 20 PASS / 0 FAIL (`< 2s`)                                                                              |
| Last Verified     | 2026-12-29                                                                                             |

---

## 2. Module A — `OrderServiceImpl` (`OrderServiceImplUnitTest`)

| PCL ID       | Method              | Category   | Precondition & Input                                                                  | Expected Result & Verification                                                                           | Status |
| :----------- | :------------------ | :--------- | :------------------------------------------------------------------------------------ | :------------------------------------------------------------------------------------------------------- | :----: |
| `PCL-ORD-01` | `placeOrder`        | Abnormal   | Null/empty request or items, `customerId <= 0`, blank name, `strategy == null`, bad item | Throws `VALIDATION_ERROR` (or `IllegalArgumentException`); zero interactions on tx, repos, mapper, events | `[x]`  |
| `PCL-ORD-02` | `placeOrder`        | Boundary   | Unsorted duplicates `[2:2, 1:1, 2:3]`, 120-char name; overflow `[1:MAX_INT, 1:1]`     | Deducts in order `1 (qty 1)` -> `2 (qty 5)` (`InOrder`), truncates name to 100, asserts events; overflow -> `400` | `[x]`  |
| `PCL-ORD-03` | `placeOrder` (Atom) | Abnormal   | `deductStockAtomically == 0`; `findById` returns `DISCONTINUED`, low stock, or empty  | Maps exact `ErrorCode`: `PRODUCT_NOT_AVAILABLE`, `INSUFFICIENT_STOCK`, `PRODUCT_NOT_FOUND`; 0 saves/events | `[x]`  |
| `PCL-ORD-04` | `placeOrder` (Opt)  | Bound/Abn  | Attempt 1 optimistic lock conflict -> attempt 2 OK; then all 5 retries fail           | Succeeds on retry 2 (`times(2)`); exhausting 5 attempts throws `CONCURRENT_MODIFICATION` preserving `cause` | `[x]`  |
| `PCL-ORD-05` | `updateOrderStatus` | Abnormal   | `orderId <= 0`, null payload, `target == CANCELLED`, missing order, `COMPLETED->PAID` | Rejects with `VALIDATION_ERROR`, `INVALID_ORDER_STATUS_TRANSITION`, or `ORDER_NOT_FOUND`; 0 saves/events | `[x]`  |
| `PCL-ORD-06` | `updateOrderStatus` | Normal     | Valid `PENDING -> CONFIRMED` via `findByIdForUpdate` with padded reason/actor fields  | Persists `CONFIRMED` via `saveAndFlush`; publishes trimmed `OrderStatusChangedEvent`                     | `[x]`  |
| `PCL-ORD-07` | `cancelOrder`       | Abnormal   | Bad IDs, missing order, IDOR (`privileged=false`, other customer), `SHIPPING`/`COMPLETED` | Rejects with `VALIDATION_ERROR`, `ORDER_NOT_FOUND`, `FORBIDDEN`, or `INVALID_ORDER_STATUS_TRANSITION`  | `[x]`  |
| `PCL-ORD-08` | `cancelOrder`       | Norm/Bound | Privileged cancel on `CONFIRMED` `[20:2, 5:1, 20:3]`; owner self-cancel (`req == null`) | Restores stock in order `5 (+1)` -> `20 (+5)` (`InOrder`); publishes status (`reason == null` on owner) & cache events | `[x]`  |

---

## 3. Module B — `ProductServiceImpl` (`ProductServiceImplUnitTest`)

| PCL ID       | Method        | Category   | Precondition & Input                                                                  | Expected Result & Verification                                                                           | Status |
| :----------- | :------------ | :--------- | :------------------------------------------------------------------------------------ | :------------------------------------------------------------------------------------------------------- | :----: |
| `PCL-PRD-01` | `search`      | Bound/Abn  | `min > max`, invalid `sortBy`/`sortDir`; `page=-5, size=500`, `req == null`, `sort=id` | Invalid params throw `VALIDATION_ERROR`; captures 3 `Pageable`s: `[price,id]`, `[createdAt,id]`, `[id]`  | `[x]`  |
| `PCL-PRD-02` | `getById`     | Norm/Abn   | `id <= 0`/null; cache hit; cache miss executing `dbLoader`; empty miss                | Bad ID -> `VALIDATION_ERROR` (0 DB); hit -> 0 DB; miss runs `findById` + mapper; empty -> `PRODUCT_NOT_FOUND` | `[x]`  |
| `PCL-PRD-03` | `create`      | Abnormal   | `req == null`; `existsBySku == true`; race `DataIntegrityViolationException` on flush | Null -> `IllegalArgumentException`; duplicate pre-check/race -> `DUPLICATE_SKU` preserving `cause`, 0 events | `[x]`  |
| `PCL-PRD-04` | `create`      | Normal     | Valid `CreateProductRequest` with unique SKU                                          | Calls `saveAndFlush`, publishes `ProductCacheInvalidationEvent({savedId})`, returns mapped DTO           | `[x]`  |
| `PCL-PRD-05` | `update`      | Norm/Abn   | `req == null`, missing product, `ACTIVE` with `stock == 0`; valid stocked update      | Rejects invalid cases without saving; valid update persists and publishes `ProductCacheInvalidationEvent` | `[x]`  |
| `PCL-PRD-06` | `adjustStock` | Norm/Abn   | Null/`delta == 0`; `adjustStockAtomically == 0` (`exists` false vs true); success `1` | Distinguishes `PRODUCT_NOT_FOUND` vs `INSUFFICIENT_STOCK`; success evicts cache and reloads fresh DTO    | `[x]`  |
| `PCL-PRD-07` | `discontinue` | Norm/Abn   | Missing product (`404`); existing `ACTIVE` product                                    | Missing -> `PRODUCT_NOT_FOUND`; existing transitions to `DISCONTINUED`, saves, and evicts cache          | `[x]`  |

---

## 4. Module C — `InMemoryTtlCache` (`InMemoryTtlCacheEdgeCaseUnitTest`)

| PCL ID       | Method             | Category   | Precondition & Input                                                                  | Expected Result & Verification                                                                           | Status |
| :----------- | :----------------- | :--------- | :------------------------------------------------------------------------------------ | :------------------------------------------------------------------------------------------------------- | :----: |
| `PCL-CAC-01` | `put` / `get`      | Boundary   | Fake clock at `Long.MAX_VALUE - 50ms`, TTL `100ms` (wraps negative); advance `+60ms`, `+40ms` | Signed subtraction `now - expiresAt >= 0L` keeps entry alive at `+60ms` and expires accurately at `+100ms` | `[x]`  |
| `PCL-CAC-02` | `put`              | Boundary   | `maxSize = 2` (`k1:10s`, `k2:20s`); update existing `k1` with new value & `30s` TTL   | Size remains `2`, `k1` updates in place, live `k2` is NOT evicted                                        | `[x]`  |
| `PCL-CAC-03` | `getOrCompute`     | Abnormal   | Failing loader throws `IllegalStateException`, followed by a healthy loader           | Exception propagates unchanged, cache is not poisoned, subsequent healthy load succeeds and caches       | `[x]`  |
| `PCL-CAC-04` | `getOrCompute`     | Boundary   | `maxSize = 2` (`k1:10s`, `k2:30s`); compute `k3` (`5s` TTL, protected key)            | Size remains `2`, retains protected `k3` and longer-lived `k2`, evicts earliest non-protected `k1`       | `[x]`  |
| `PCL-CAC-05` | `evictExpired`/TTL | Bound/Abn  | 3 keys (`5s`, `10s`, `30s`), advance `+12s`, call `evictExpired()` twice; TTL `-1ms`  | Returns `2` then `0` leaving only `k3`; negative TTL throws `IllegalArgumentException`                   | `[x]`  |

---

## 5. Traceability Matrix (PCL ID to JUnit 5 Method)

| PCL ID       | Test Class                         | JUnit 5 Test Method                                                                         |
| :----------- | :--------------------------------- | :------------------------------------------------------------------------------------------ |
| `PCL-ORD-01` | `OrderServiceImplUnitTest`         | `placeOrder_shouldRejectInvalidInputsBeforeOpeningTransaction`                              |
| `PCL-ORD-02` | `OrderServiceImplUnitTest`         | `placeOrder_shouldMergeSortTruncateAndRejectQuantityOverflow`                               |
| `PCL-ORD-03` | `OrderServiceImplUnitTest`         | `placeOrderAtomic_shouldDistinguishDiscontinuedInsufficientStockAndDeletedProduct`          |
| `PCL-ORD-04` | `OrderServiceImplUnitTest`         | `placeOrderOptimistic_shouldRetryAndFailAfterExhaustingMaxRetries`                          |
| `PCL-ORD-05` | `OrderServiceImplUnitTest`         | `updateOrderStatus_shouldRejectInvalidInputsCancelledShortcutAndIllegalTransitions`         |
| `PCL-ORD-06` | `OrderServiceImplUnitTest`         | `updateOrderStatus_shouldPersistValidTransitionAndPublishEvent`                             |
| `PCL-ORD-07` | `OrderServiceImplUnitTest`         | `cancelOrder_shouldRejectNonOwnerCustomerAndNonCancellableStatuses`                         |
| `PCL-ORD-08` | `OrderServiceImplUnitTest`         | `cancelOrder_shouldRestoreStockInLockOrderAndPublishStatusAndCacheInvalidationEvents`       |
| `PCL-PRD-01` | `ProductServiceImplUnitTest`       | `search_shouldValidateBoundsClampPageSizeAndAppendIdTieBreaker`                             |
| `PCL-PRD-02` | `ProductServiceImplUnitTest`       | `getById_shouldValidateIdReturnCacheHitAndThrowNotFoundOnEmpty`                             |
| `PCL-PRD-03` | `ProductServiceImplUnitTest`       | `create_shouldRejectNullAndTranslateDuplicateSkuPreCheckAndConstraintViolation`             |
| `PCL-PRD-04` | `ProductServiceImplUnitTest`       | `create_shouldSaveAndFlushAndPublishCacheInvalidationEvent`                                 |
| `PCL-PRD-05` | `ProductServiceImplUnitTest`       | `update_shouldRejectActiveWithZeroStockAndPublishInvalidationOnValidUpdate`                 |
| `PCL-PRD-06` | `ProductServiceImplUnitTest`       | `adjustStock_shouldValidateDeltaDistinguishNotFoundVsInsufficientAndInvalidateCache`        |
| `PCL-PRD-07` | `ProductServiceImplUnitTest`       | `discontinue_shouldMarkDiscontinuedAndPublishInvalidationEvent`                             |
| `PCL-CAC-01` | `InMemoryTtlCacheEdgeCaseUnitTest` | `shouldHandleMonotonicClockWrapAroundAcrossLongMaxValue`                                    |
| `PCL-CAC-02` | `InMemoryTtlCacheEdgeCaseUnitTest` | `shouldNotEvictOtherKeysWhenUpdatingExistingKeyAtMaxSize`                                   |
| `PCL-CAC-03` | `InMemoryTtlCacheEdgeCaseUnitTest` | `shouldPropagateLoaderFailureWithoutPoisoningCache`                                         |
| `PCL-CAC-04` | `InMemoryTtlCacheEdgeCaseUnitTest` | `shouldEvictEarliestExpiringVictimAndProtectComputedKeyOnOverflow`                          |
| `PCL-CAC-05` | `InMemoryTtlCacheEdgeCaseUnitTest` | `shouldReturnExactEvictedCountAndRejectNegativeTtl`                                         |

---

## 6. Sign-Off Checklist (V-Model Verification)

- [x] All 20 unit tests execute without `@SpringBootTest`, MySQL, MongoDB, or Redis (`< 2s`).
- [x] Every `PCL ID` in Sections 2–4 maps 1-to-1 to a passing `@DisplayName` in Section 5.
- [x] Zero unresolved placeholders remain in this specification.
