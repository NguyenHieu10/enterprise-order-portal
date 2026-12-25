package com.enterprise.portal.controller.view;

import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.BackofficeTokenResponse;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.security.CustomUserDetailsService;
import com.enterprise.portal.security.JwtTokenProvider;
import com.enterprise.portal.security.PortalUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Session-to-JWT bridge under the stateful Backoffice chain ({@code /admin/**}) that issues short-lived
 * access tokens strictly for in-memory jQuery AJAX requests against {@code /api/v1/**}.
 */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminSessionTokenController {

    private final CustomUserDetailsService userDetailsService;
    private final JwtTokenProvider jwtTokenProvider;

    @PostMapping("/session-token")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<ApiResponse<BackofficeTokenResponse>> issueSessionToken(
            @AuthenticationPrincipal PortalUserDetails principal,
            HttpServletRequest request) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        // Tải lại trạng thái và quyền mới nhất từ MySQL để chặn tài khoản vừa bị khóa hoặc hạ quyền giữa phiên
        UserDetails loadedUser;
        try {
            loadedUser = userDetailsService.loadUserByUsername(principal.getUsername());
        } catch (UsernameNotFoundException ex) {
            invalidateSession(request);
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "User session is no longer valid", ex);
        }
        if (!(loadedUser instanceof PortalUserDetails liveUser)) {
            invalidateSession(request);
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (!liveUser.isEnabled() || !liveUser.isAccountNonLocked()) {
            invalidateSession(request);
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }
        if (!hasBackofficeRole(liveUser)) {
            invalidateSession(request);
            throw new BusinessException(ErrorCode.FORBIDDEN, "Backoffice role is required");
        }

        String accessToken = jwtTokenProvider.generateAccessToken(liveUser);
        BackofficeTokenResponse payload = new BackofficeTokenResponse(
                accessToken,
                jwtTokenProvider.getAccessTokenExpirationSeconds(),
                liveUser.getUsername(),
                liveUser.getRoleCodes());

        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.ok(payload));
    }

    private static void invalidateSession(HttpServletRequest request) {
        // Hủy ngay HttpSession và xóa SecurityContext để cookie JSESSIONID cũ không thể dùng lại cho /admin/**
        if (request != null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
        }
        SecurityContextHolder.clearContext();
    }

    private static boolean hasBackofficeRole(PortalUserDetails user) {
        return user.getRoleCodes().contains(Role.ROLE_ADMIN)
                || user.getRoleCodes().contains(Role.ROLE_STAFF);
    }
}
