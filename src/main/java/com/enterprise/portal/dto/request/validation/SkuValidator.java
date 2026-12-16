package com.enterprise.portal.dto.request.validation;

import java.util.regex.Pattern;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Constraint validator for {@link ValidSku}.
 */
public class SkuValidator implements ConstraintValidator<ValidSku, String> {
    private static final int MIN_LENGTH = 3;
    private static final int MAX_LENGTH = 50;
    private static final Pattern SKU_PATTERN = Pattern.compile("^[A-Z0-9]+(?:-[A-Z0-9]+)*$");

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        // Nhường kiểm tra null cho @NotNull/@NotBlank theo chuẩn Jakarta Bean Validation để tránh báo trùng lỗi
        if (value == null) {
            return true;
        }
        return value.length() >= MIN_LENGTH
                && value.length() <= MAX_LENGTH
                && SKU_PATTERN.matcher(value).matches();
    }
}
