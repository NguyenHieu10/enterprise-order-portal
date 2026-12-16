package com.enterprise.portal.dto.request.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Cross-field constraint verifying that {@code minPrice} does not exceed {@code maxPrice}.
 */
@Documented
@Constraint(validatedBy = PriceRangeValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidPriceRange {

    String message() default "maxPrice must be greater than or equal to minPrice";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
