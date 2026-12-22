package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.LogoutRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.response.AuthTokenResponse;
import com.enterprise.portal.dto.response.UserProfileResponse;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.User;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.RoleRepository;
import com.enterprise.portal.repository.mysql.UserRepository;
import com.enterprise.portal.security.JwtClaimsPayload;
import com.enterprise.portal.security.JwtTokenProvider;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.security.RefreshTokenStore;
import com.enterprise.portal.security.TokenBlacklistService;
import com.enterprise.portal.service.AuthService;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Implements user registration with BCrypt hashing, stateless JWT login, atomic refresh token rotation,
 * Redis-backed logout blacklisting, and admin account locking.
 */
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtTokenProvider jwtTokenProvider;
    private final RefreshTokenStore refreshTokenStore;
    private final TokenBlacklistService tokenBlacklistService;

    @Override
    @Transactional
    public UserProfileResponse register(RegisterRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }

        String username = request.username().strip().toLowerCase(Locale.ROOT);
        String fullName = request.fullName().strip();

        if (userRepository.existsByUsername(username)) {
            throw new BusinessException(ErrorCode.DUPLICATE_USERNAME);
        }

        Role customerRole = roleRepository.findByCode(Role.ROLE_CUSTOMER)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "Default role ROLE_CUSTOMER is missing"));

        String passwordHash = passwordEncoder.encode(request.password());

        User user = User.builder()
                .username(username)
                .fullName(fullName)
                .passwordHash(passwordHash)
                .status(UserStatus.ACTIVE)
                .build();

        user.addRole(customerRole);

        User savedUser;
        try {
            // Dùng saveAndFlush để ép lỗi UNIQUE KEY nổi ngay trong try/catch thay vì bị hoãn tới lúc commit
            savedUser = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException(
                    ErrorCode.DUPLICATE_USERNAME,
                    "Username already exists",
                    ex);
        }

        List<String> roles = savedUser.getRoles().stream()
                .map(Role::getCode)
                .sorted()
                .toList();

        return new UserProfileResponse(
                savedUser.getId(),
                savedUser.getUsername(),
                savedUser.getFullName(),
                savedUser.getStatus(),
                roles);
    }

    @Override
    public AuthTokenResponse login(LoginRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }

        String username = request.username().strip().toLowerCase(Locale.ROOT);
        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(
                            username,
                            request.password()));
        } catch (DisabledException | LockedException ex) {
            throw new BusinessException(
                    ErrorCode.ACCOUNT_DISABLED,
                    ErrorCode.ACCOUNT_DISABLED.getDefaultMessage(),
                    ex);
        } catch (AuthenticationException ex) {
            // Gom chung sai username và sai mật khẩu về 1 mã lỗi để chống lỗ hổng User Enumeration
            throw new BusinessException(
                    ErrorCode.INVALID_CREDENTIALS,
                    ErrorCode.INVALID_CREDENTIALS.getDefaultMessage(),
                    ex);
        }

        if (!(authentication.getPrincipal() instanceof PortalUserDetails principal)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        return issueTokenPair(principal);
    }

    @Override
    public AuthTokenResponse refresh(RefreshTokenRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }

        JwtClaimsPayload claims = jwtTokenProvider.parseRefreshToken(request.refreshToken());

        // Tiêu hủy nguyên tử refresh token cũ trước khi phát hành cặp mới để chặn replay/race condition
        boolean consumed = refreshTokenStore.consume(claims.userId(), claims.tokenId());
        if (!consumed) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "Refresh token has been revoked or already used");
        }

        // Tải lại User + roles mới nhất từ MySQL để phản ánh tức thì thay đổi quyền hoặc khóa tài khoản
        User user = userRepository.findWithRolesByUsername(claims.username())
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TOKEN));
        if (!claims.userId().equals(user.getId())) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }

        PortalUserDetails freshPrincipal = PortalUserDetails.fromUser(user);
        return issueTokenPair(freshPrincipal);
    }

    @Override
    public void logout(String accessToken, LogoutRequest request) {
        JwtClaimsPayload accessClaims = jwtTokenProvider.parseAndValidate(accessToken);

        JwtClaimsPayload refreshClaims = null;
        if (request != null && request.refreshToken() != null && !request.refreshToken().isBlank()) {
            refreshClaims = jwtTokenProvider.parseRefreshToken(request.refreshToken());
            // Chặn Cross-User Revocation: không cho User A thu hồi Refresh Token thuộc về User B
            if (!refreshClaims.userId().equals(accessClaims.userId())) {
                throw new BusinessException(ErrorCode.INVALID_TOKEN, "Refresh token does not belong to current user");
            }
        }

        tokenBlacklistService.blacklistToken(accessClaims.tokenId(), accessClaims.expiresAt());
        if (refreshClaims != null) {
            refreshTokenStore.revoke(refreshClaims.userId(), refreshClaims.tokenId());
        }
    }

    @Override
    @Transactional
    public UserProfileResponse lockUserAccount(Long targetUserId, Long actorUserId) {
        if (targetUserId == null || targetUserId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "targetUserId must be positive");
        }
        if (actorUserId == null || actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive");
        }
        if (targetUserId.equals(actorUserId)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Cannot lock your own account");
        }

        User user = userRepository.findWithRolesById(targetUserId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "User not found"));
        user.setStatus(UserStatus.LOCKED);
        User savedUser = userRepository.saveAndFlush(user);

        // Ghi mốc thu hồi toàn bộ Access Token cũ của user lên Redis với TTL bằng vòng đời tối đa của Access Token
        tokenBlacklistService.revokeAllUserTokensBefore(
                savedUser.getId(),
                Instant.now(),
                jwtTokenProvider.getAccessTokenTtl());

        List<String> roles = savedUser.getRoles().stream()
                .map(Role::getCode)
                .sorted()
                .toList();

        return new UserProfileResponse(
                savedUser.getId(),
                savedUser.getUsername(),
                savedUser.getFullName(),
                savedUser.getStatus(),
                roles);
    }

    private AuthTokenResponse issueTokenPair(PortalUserDetails principal) {
        String accessToken = jwtTokenProvider.generateAccessToken(principal);
        // Sinh sẵn jti để truyền thẳng cho cả JWT lẫn Redis, tránh tốn 1 vòng verify/parse thừa ngay sau khi ký
        String refreshTokenId = UUID.randomUUID().toString();
        String refreshToken = jwtTokenProvider.generateRefreshToken(principal, refreshTokenId);
        refreshTokenStore.store(principal.getUserId(), refreshTokenId, jwtTokenProvider.getRefreshTokenTtl());

        UserProfileResponse profile = new UserProfileResponse(
                principal.getUserId(),
                principal.getUsername(),
                principal.getFullName(),
                principal.getStatus(),
                principal.getRoleCodes());

        return AuthTokenResponse.bearer(
                accessToken,
                refreshToken,
                jwtTokenProvider.getAccessTokenExpirationSeconds(),
                jwtTokenProvider.getRefreshTokenExpirationSeconds(),
                profile);
    }
}
