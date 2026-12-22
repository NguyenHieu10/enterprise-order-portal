package com.enterprise.portal.security;

/**
 * Distinguishes JWT token purposes to prevent refresh tokens from being accepted as bearer access tokens.
 */
public enum JwtTokenType {
    ACCESS,
    REFRESH
}
