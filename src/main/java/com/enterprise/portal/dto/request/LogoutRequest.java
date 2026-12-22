package com.enterprise.portal.dto.request;

/**
 * Optional logout payload carrying the current device's refresh token to revoke alongside the access token.
 */
public record LogoutRequest(String refreshToken) {
}
