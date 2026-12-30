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
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Component;

/**
 * Issues and verifies stateless HS256 JWT access and refresh tokens using JJWT 0.12.x.
 */
@Component
public class JwtTokenProvider {

    public static final String CLAIM_USER_ID = "uid";
    public static final String CLAIM_FULL_NAME = "fn";
    public static final String CLAIM_ROLES = "roles";
    public static final String CLAIM_TOKEN_TYPE = "typ";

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
        if (jwtProperties.refreshTokenExpirationMs() <= 0) {
            throw new IllegalArgumentException("refreshTokenExpirationMs must be positive");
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
        // RFC 7518 yêu cầu khóa HS256 tối thiểu 256-bit (32 byte) để chống brute-force chữ ký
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
                .claim(CLAIM_FULL_NAME, userDetails.getFullName())
                .claim(CLAIM_ROLES, userDetails.getRoleCodes())
                .claim(CLAIM_TOKEN_TYPE, JwtTokenType.ACCESS.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * Generates a signed HS256 JWT refresh token carrying {@code typ=REFRESH} and a unique {@code jti}.
     */
    public String generateRefreshToken(PortalUserDetails userDetails) {
        return generateRefreshToken(userDetails, UUID.randomUUID().toString());
    }

    /**
     * Generates a signed HS256 JWT refresh token with a caller-supplied {@code jti} so the same token ID
     * can be stored in Redis without re-parsing the signed JWT.
     */
    public String generateRefreshToken(PortalUserDetails userDetails, String tokenId) {
        if (userDetails == null) {
            throw new IllegalArgumentException("userDetails must not be null");
        }
        if (tokenId == null || tokenId.isBlank()) {
            throw new IllegalArgumentException("tokenId must not be blank");
        }

        Instant now = Instant.now();
        Instant expiresAt = now.plusMillis(jwtProperties.refreshTokenExpirationMs());

        // refresh token không nhúng roles vì luồng refresh luôn đọc lại quyền mới nhất từ MySQL
        return Jwts.builder()
                .id(tokenId.strip())
                .issuer(jwtProperties.issuer().strip())
                .subject(userDetails.getUsername())
                .claim(CLAIM_USER_ID, userDetails.getUserId())
                .claim(CLAIM_TOKEN_TYPE, JwtTokenType.REFRESH.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * Parses and cryptographically verifies a JWT access token, returning its extracted claims.
     */
    public JwtClaimsPayload parseAndValidate(String token) {
        return parseToken(token, JwtTokenType.ACCESS);
    }

    /**
     * Parses and verifies a JWT refresh token, rejecting access tokens or invalid signatures.
     */
    public JwtClaimsPayload parseRefreshToken(String token) {
        return parseToken(token, JwtTokenType.REFRESH);
    }

    /**
     * Returns configured access token lifetime in whole seconds.
     */
    public long getAccessTokenExpirationSeconds() {
        return jwtProperties.accessTokenExpirationMs() / 1000L;
    }

    /**
     * Returns configured refresh token lifetime in whole seconds.
     */
    public long getRefreshTokenExpirationSeconds() {
        return jwtProperties.refreshTokenExpirationMs() / 1000L;
    }

    /**
     * Returns configured access token lifetime with millisecond precision for Redis TTL storage.
     */
    public Duration getAccessTokenTtl() {
        return Duration.ofMillis(jwtProperties.accessTokenExpirationMs());
    }

    /**
     * Returns configured refresh token lifetime with millisecond precision for Redis TTL storage.
     */
    public Duration getRefreshTokenTtl() {
        return Duration.ofMillis(jwtProperties.refreshTokenExpirationMs());
    }

    private JwtClaimsPayload parseToken(String token, JwtTokenType expectedType) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }

        try {
            Claims claims = jwtParser.parseSignedClaims(token.strip()).getPayload();

            // Chặn Token Confusion Attack: phân biệt Access Token và Refresh Token
            String tokenType = claims.get(CLAIM_TOKEN_TYPE, String.class);
            if (!expectedType.name().equals(tokenType)) {
                throw new BusinessException(ErrorCode.INVALID_TOKEN);
            }

            // JJWT giải mã số nhỏ thành Integer thay vì Long nên kiểm tra qua Number trước khi gọi longValue()
            Object userIdClaim = claims.get(CLAIM_USER_ID);
            if (!(userIdClaim instanceof Number userIdNumber)) {
                throw new BusinessException(ErrorCode.INVALID_TOKEN);
            }

            Long userId = userIdNumber.longValue();
            String username = claims.getSubject();
            String tokenId = claims.getId();
            Date issuedAt = claims.getIssuedAt();
            Date expiration = claims.getExpiration();
            if (userId <= 0
                    || username == null || username.isBlank()
                    || tokenId == null || tokenId.isBlank()
                    || issuedAt == null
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

            String fullName = claims.get(CLAIM_FULL_NAME, String.class);

            return new JwtClaimsPayload(
                    userId, username, fullName, roles, tokenId, issuedAt.toInstant(), expiration.toInstant());
        } catch (JwtException | IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "Invalid or expired JWT token", ex);
        }
    }
}
