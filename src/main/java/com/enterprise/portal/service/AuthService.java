package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.LogoutRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.response.AuthTokenResponse;
import com.enterprise.portal.dto.response.UserProfileResponse;

/**
 * Authentication, token rotation, logout revocation, and user account security contract.
 */
public interface AuthService {

    UserProfileResponse register(RegisterRequest request);

    AuthTokenResponse login(LoginRequest request);

    AuthTokenResponse refresh(RefreshTokenRequest request);

    void logout(String accessToken, LogoutRequest request);

    UserProfileResponse lockUserAccount(Long targetUserId, Long actorUserId);
}
