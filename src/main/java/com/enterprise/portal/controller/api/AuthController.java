package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.RateLimit;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.LogoutRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.AuthTokenResponse;
import com.enterprise.portal.dto.response.UserProfileResponse;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for user registration, stateless JWT login/refresh/logout,
 * admin account locking, and authenticated profile inspection.
 */
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication", description = "User registration, stateless JWT lifecycle, and account locking")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/register")
    @RateLimit(maxRequests = 10, windowSeconds = 60, key = "auth.register", keyBy = RateLimit.KeyStrategy.IP)
    @Operation(summary = "Register a new customer account", description = "Public endpoint creating a customer account with BCrypt password hashing.")
    @SecurityRequirements
    public ResponseEntity<ApiResponse<UserProfileResponse>> register(@Valid @RequestBody RegisterRequest request) {
        UserProfileResponse created = authService.register(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(created, "User registered successfully"));
    }

    @PostMapping("/login")
    @RateLimit(maxRequests = 10, windowSeconds = 60, key = "auth.login", keyBy = RateLimit.KeyStrategy.IP)
    @Operation(summary = "Authenticate and issue JWT tokens", description = "Public endpoint returning short-lived access token and rotatable refresh token.")
    @SecurityRequirements
    public ResponseEntity<ApiResponse<AuthTokenResponse>> login(@Valid @RequestBody LoginRequest request) {
        AuthTokenResponse tokenResponse = authService.login(request);
        return ResponseEntity.ok(
                ApiResponse.ok(tokenResponse, "Login successful"));
    }

    @PostMapping("/refresh")
    @Operation(summary = "Rotate refresh token", description = "Public endpoint exchanging a valid refresh token for a fresh token pair.")
    @SecurityRequirements
    public ResponseEntity<ApiResponse<AuthTokenResponse>> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        AuthTokenResponse tokenResponse = authService.refresh(request);
        return ResponseEntity.ok(ApiResponse.ok(tokenResponse, "Token refreshed successfully"));
    }

    @PostMapping("/logout")
    @Operation(summary = "Logout and revoke active tokens", description = "Blacklists the current access token in Redis for its remaining TTL and revokes the refresh token.")
    public ResponseEntity<ApiResponse<Void>> logout(
            @Parameter(hidden = true)
            @RequestHeader(name = JwtAuthenticationFilter.AUTHORIZATION_HEADER, required = false)
            String authorizationHeader,
            @RequestBody(required = false) LogoutRequest request) {
        if (authorizationHeader == null || !authorizationHeader.startsWith(JwtAuthenticationFilter.BEARER_PREFIX)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String accessToken = authorizationHeader.substring(JwtAuthenticationFilter.BEARER_PREFIX.length()).strip();
        if (accessToken.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        authService.logout(accessToken, request);
        return ResponseEntity.ok(ApiResponse.ok(null, "Logged out successfully"));
    }

    @PostMapping("/users/{userId}/lock")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Lock a user account", description = "ADMIN-only endpoint locking an account in MySQL and revoking all issued JWTs via Redis.")
    public ResponseEntity<ApiResponse<UserProfileResponse>> lockUserAccount(
            @PathVariable Long userId,
            @AuthenticationPrincipal PortalUserDetails actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        UserProfileResponse lockedUser = authService.lockUserAccount(userId, actor.getUserId());
        return ResponseEntity.ok(ApiResponse.ok(lockedUser, "User account locked successfully"));
    }

    @GetMapping("/me")
    @Operation(summary = "Get current authenticated user profile")
    public ResponseEntity<ApiResponse<UserProfileResponse>> currentUser(
            @AuthenticationPrincipal PortalUserDetails principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        UserProfileResponse profile = new UserProfileResponse(
                principal.getUserId(),
                principal.getUsername(),
                principal.getFullName(),
                principal.getStatus(),
                principal.getRoleCodes());

        return ResponseEntity.ok(ApiResponse.ok(profile));
    }
}
