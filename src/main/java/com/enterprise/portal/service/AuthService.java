package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.response.AuthTokenResponse;
import com.enterprise.portal.dto.response.UserProfileResponse;

/**
 * Authentication, token rotation, and user onboarding service contract.
 */
public interface AuthService {

    UserProfileResponse register(RegisterRequest request);

    AuthTokenResponse login(LoginRequest request);

    AuthTokenResponse refresh(RefreshTokenRequest request);
}
