package com.enterprise.portal.event;

import com.enterprise.portal.service.ProductCacheService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Evicts Redis product cache entries strictly after the originating MySQL transaction commits,
 * preventing stale repopulation from concurrent readers and unnecessary evictions on rollback.
 */
@Component
@RequiredArgsConstructor
public class ProductCacheInvalidationListener {

    private final ProductCacheService productCacheService;

    // Xóa cache đồng bộ ở pha AFTER_COMMIT (DEL < 0.5ms) để request kế tiếp thấy dữ liệu mới ngay và bỏ qua nếu rollback
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onProductChanged(ProductCacheInvalidationEvent event) {
        if (event == null || event.productIds().isEmpty()) {
            return;
        }
        productCacheService.evictAll(event.productIds());
    }
}
