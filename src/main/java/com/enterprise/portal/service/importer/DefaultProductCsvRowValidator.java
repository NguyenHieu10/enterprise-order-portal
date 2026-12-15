package com.enterprise.portal.service.importer;

import java.math.BigDecimal;
import org.springframework.stereotype.Service;

/**
 * Default validator enforcing basic SKU, price, and stock invariants for product CSV imports.
 */
@Service
public class DefaultProductCsvRowValidator implements ProductCsvRowValidator {

    @Override
    public boolean isValidRow(String sku, BigDecimal price, int stock) {
        return sku != null
                && !sku.isBlank()
                && price != null
                && price.compareTo(BigDecimal.ZERO) >= 0
                && stock >= 0;
    }
}
