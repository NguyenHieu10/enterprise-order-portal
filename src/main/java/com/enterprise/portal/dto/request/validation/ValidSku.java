package com.enterprise.portal.dto.request.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a product SKU uses uppercase alphanumeric segments separated by single hyphens.
 */
@Documented
@Constraint(validatedBy = SkuValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidSku {

    String message() default "SKU must be 3-50 uppercase alphanumeric characters separated by single hyphens (e.g. LAP-MBP-16)";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
