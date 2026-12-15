package com.enterprise.portal.service.importer;

import java.math.BigDecimal;

/**
 * Validates parsed fields of a single product CSV row before persistence.
 */
public interface ProductCsvRowValidator {

    boolean isValidRow(String sku, BigDecimal price, int stock);
}
