package com.enterprise.portal.dto.response;

/**
 * Token response returned after successful user authentication.
 */
public record AuthTokenResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        UserProfileResponse user) {

    public static final String BEARER_TOKEN_TYPE = "Bearer";

    public static AuthTokenResponse bearer(String accessToken, long expiresInSeconds, UserProfileResponse user) {
        return new AuthTokenResponse(accessToken, BEARER_TOKEN_TYPE, expiresInSeconds, user);
    }
}
