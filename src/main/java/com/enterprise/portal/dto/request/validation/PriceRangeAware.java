package com.enterprise.portal.dto.request.validation;

import java.math.BigDecimal;

/**
 * Contract for request DTOs exposing an optional price range to be validated by {@link ValidPriceRange}.
 */
public interface PriceRangeAware {

    BigDecimal minPrice();

    BigDecimal maxPrice();
}
