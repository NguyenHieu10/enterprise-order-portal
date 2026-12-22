package com.enterprise.portal.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Token pair response returned after authentication or refresh token rotation.
 */
public record AuthTokenResponse(
        String accessToken,
        @JsonInclude(JsonInclude.Include.NON_NULL) String refreshToken,
        String tokenType,
        long expiresInSeconds,
        long refreshExpiresInSeconds,
        UserProfileResponse user) {

    public static final String BEARER_TOKEN_TYPE = "Bearer";

    public static AuthTokenResponse bearer(String accessToken, long expiresInSeconds, UserProfileResponse user) {
        return new AuthTokenResponse(accessToken, null, BEARER_TOKEN_TYPE, expiresInSeconds, 0L, user);
    }

    public static AuthTokenResponse bearer(
            String accessToken,
            String refreshToken,
            long expiresInSeconds,
            long refreshExpiresInSeconds,
            UserProfileResponse user) {
        return new AuthTokenResponse(
                accessToken,
                refreshToken,
                BEARER_TOKEN_TYPE,
                expiresInSeconds,
                refreshExpiresInSeconds,
                user);
    }
}
