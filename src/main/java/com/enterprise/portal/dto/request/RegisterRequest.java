package com.enterprise.portal.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Payload for registering a new portal user account.
 */
public record RegisterRequest(
        @NotBlank(message = "Username is required")
        @Pattern(
                regexp = "^[a-zA-Z0-9._-]{4,50}$",
                message = "Username must be 4-50 characters using letters, digits, '.', '_' or '-'")
        String username,

        @NotBlank(message = "Password is required")
        // BCrypt chỉ xử lý tối đa 72 byte đầu tiên nên giới hạn độ dài để tránh cắt ngầm mật khẩu
        @Size(min = 8, max = 72, message = "Password must be between 8 and 72 characters")
        String password,

        @NotBlank(message = "Full name is required")
        @Size(max = 100, message = "Full name must not exceed 100 characters")
        String fullName) {
}
