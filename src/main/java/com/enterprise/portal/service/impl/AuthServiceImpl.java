package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.request.LoginRequest;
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
import com.enterprise.portal.security.JwtTokenProvider;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.AuthService;
import java.util.List;
import java.util.Locale;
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
 * Implements user registration with BCrypt hashing and stateless JWT login via
 * Spring Security.
 */
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtTokenProvider jwtTokenProvider;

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

        String accessToken = jwtTokenProvider.generateAccessToken(principal);

        UserProfileResponse profile = new UserProfileResponse(
                principal.getUserId(),
                principal.getUsername(),
                principal.getFullName(),
                principal.getStatus(),
                principal.getRoleCodes());

        return AuthTokenResponse.bearer(
                accessToken,
                jwtTokenProvider.getAccessTokenExpirationSeconds(),
                profile);
    }
}
