package com.enterprise.portal.dto.response;

import com.enterprise.portal.entity.mysql.UserStatus;
import java.util.List;

/**
 * Public user profile projection returned by authentication endpoints without exposing password hashes.
 */
public record UserProfileResponse(
        Long id,
        String username,
        String fullName,
        UserStatus status,
        List<String> roles) {

    public UserProfileResponse {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
