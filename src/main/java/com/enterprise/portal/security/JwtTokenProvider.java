package com.enterprise.portal.security;

import com.enterprise.portal.config.JwtProperties;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.io.DecodingException;
import io.jsonwebtoken.security.Keys;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Component;

/**
 * Issues and verifies stateless HS256 JWT access tokens using JJWT 0.12.x.
 */
@Component
public class JwtTokenProvider {

    public static final String CLAIM_USER_ID = "uid";
    public static final String CLAIM_ROLES = "roles";

    private static final int MIN_SECRET_KEY_BYTES = 32;

    private final JwtProperties jwtProperties;
    private final SecretKey signingKey;
    private final JwtParser jwtParser;

    public JwtTokenProvider(JwtProperties jwtProperties) {
        if (jwtProperties == null) {
            throw new IllegalArgumentException("jwtProperties must not be null");
        }
        if (jwtProperties.secret() == null || jwtProperties.secret().isBlank()) {
            throw new IllegalArgumentException("JWT secret must not be blank");
        }
        if (jwtProperties.accessTokenExpirationMs() <= 0) {
            throw new IllegalArgumentException("accessTokenExpirationMs must be positive");
        }
        if (jwtProperties.issuer() == null || jwtProperties.issuer().isBlank()) {
            throw new IllegalArgumentException("JWT issuer must not be blank");
        }

        byte[] keyBytes;
        try {
            keyBytes = Decoders.BASE64.decode(jwtProperties.secret().strip());
        } catch (DecodingException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("JWT secret must be valid Base64", ex);
        }
        if (keyBytes.length < MIN_SECRET_KEY_BYTES) {
            throw new IllegalArgumentException("JWT secret must be at least 32 bytes for HS256");
        }

        this.jwtProperties = jwtProperties;
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        // JwtParser trong JJWT 0.12.x bất biến và thread-safe nên dựng sẵn 1 lần để tái sử dụng mọi request
        this.jwtParser = Jwts.parser()
                .verifyWith(this.signingKey)
                .requireIssuer(jwtProperties.issuer().strip())
                .build();
    }

    /**
     * Generates a signed HS256 JWT access token with unique {@code jti}, {@code uid}, and {@code roles} claims.
     */
    public String generateAccessToken(PortalUserDetails userDetails) {
        if (userDetails == null) {
            throw new IllegalArgumentException("userDetails must not be null");
        }

        Instant now = Instant.now();
        Instant expiresAt = now.plusMillis(jwtProperties.accessTokenExpirationMs());

        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer(jwtProperties.issuer().strip())
                .subject(userDetails.getUsername())
                .claim(CLAIM_USER_ID, userDetails.getUserId())
                .claim(CLAIM_ROLES, userDetails.getRoleCodes())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * Parses and cryptographically verifies a JWT access token, returning its extracted claims.
     */
    public JwtClaimsPayload parseAndValidate(String token) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }

        try {
            Claims claims = jwtParser.parseSignedClaims(token.strip()).getPayload();
            Object rawUserId = claims.get(CLAIM_USER_ID);
            if (!(rawUserId instanceof Number number)) {
                throw new BusinessException(ErrorCode.INVALID_TOKEN);
            }

            Long userId = number.longValue();
            String username = claims.getSubject();
            String tokenId = claims.getId();
            Date expiration = claims.getExpiration();
            if (userId <= 0
                    || username == null || username.isBlank()
                    || tokenId == null || tokenId.isBlank()
                    || expiration == null) {
                throw new BusinessException(ErrorCode.INVALID_TOKEN);
            }

            List<String> roles = claims.get(CLAIM_ROLES) instanceof List<?> rawRoles
                    ? rawRoles.stream()
                            .filter(Objects::nonNull)
                            .map(Object::toString)
                            .map(String::strip)
                            .filter(role -> !role.isBlank())
                            .toList()
                    : List.of();

            return new JwtClaimsPayload(userId, username, roles, tokenId, expiration.toInstant());
        } catch (JwtException | IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "Invalid or expired JWT token", ex);
        }
    }

    /**
     * Returns configured access token lifetime in whole seconds.
     */
    public long getAccessTokenExpirationSeconds() {
        return jwtProperties.accessTokenExpirationMs() / 1000L;
    }
}
