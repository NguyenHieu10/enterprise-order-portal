package com.enterprise.portal.dto.request.validation;

import java.math.BigDecimal;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Cross-field constraint validator for {@link ValidPriceRange}.
 */
public class PriceRangeValidator implements ConstraintValidator<ValidPriceRange, PriceRangeAware> {

    @Override
    public boolean isValid(PriceRangeAware value, ConstraintValidatorContext context) {
        if (value == null || value.minPrice() == null || value.maxPrice() == null) {
            return true;
        }
        BigDecimal minPrice = value.minPrice();
        BigDecimal maxPrice = value.maxPrice();
        // Dùng compareTo thay vì equals để 100.00 và 100.000 được coi là bằng nhau
        if (minPrice.compareTo(maxPrice) <= 0) {
            return true;
        }
        // Tắt default violation cấp class để gắn chính xác lỗi vào field maxPrice, tránh sinh 2 lỗi trùng
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(context.getDefaultConstraintMessageTemplate())
                .addPropertyNode("maxPrice")
                .addConstraintViolation();
        return false;
    }
}
