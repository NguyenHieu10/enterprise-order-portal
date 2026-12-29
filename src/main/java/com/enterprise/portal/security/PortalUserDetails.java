package com.enterprise.portal.security;

import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.User;
import com.enterprise.portal.entity.mysql.UserStatus;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * Authenticated principal carrying portal user metadata and granted authorities without extra DB lookups.
 */
public class PortalUserDetails implements UserDetails {

    private final Long userId;
    private final String username;
    private final String passwordHash;
    private final String fullName;
    private final UserStatus status;
    private final List<String> roleCodes;
    private final List<GrantedAuthority> authorities;

    public PortalUserDetails(
            Long userId,
            String username,
            String passwordHash,
            String fullName,
            UserStatus status,
            List<String> roleCodes) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.username = Objects.requireNonNull(username, "username must not be null");
        this.passwordHash = passwordHash == null ? "" : passwordHash;
        this.fullName = fullName == null ? "" : fullName;
        this.status = status == null ? UserStatus.ACTIVE : status;
        List<String> normalizedRoles = roleCodes == null
                ? List.of()
                : roleCodes.stream()
                        .filter(Objects::nonNull)
                        .map(String::strip)
                        .filter(role -> !role.isEmpty())
                        .distinct()
                        .sorted()
                        .toList();
        this.roleCodes = normalizedRoles;
        this.authorities = normalizedRoles.stream()
                .map(role -> (GrantedAuthority) new SimpleGrantedAuthority(role))
                .toList();
    }

    public static PortalUserDetails fromUser(User user) {
        Objects.requireNonNull(user, "user must not be null");
        List<String> roles = user.getRoles().stream()
                .map(Role::getCode)
                .toList();
        return new PortalUserDetails(
                user.getId(),
                user.getUsername(),
                user.getPasswordHash(),
                user.getFullName(),
                user.getStatus(),
                roles);
    }

    public static PortalUserDetails fromJwtClaims(JwtClaimsPayload claims) {
        Objects.requireNonNull(claims, "claims must not be null");
        // JWT stateless không mang passwordHash hay fullName; controller sẽ fallback sang username khi cần
        return new PortalUserDetails(
                claims.userId(),
                claims.username(),
                "",
                "",
                UserStatus.ACTIVE,
                claims.roles());
    }

    public Long getUserId() {
        return userId;
    }

    public String getFullName() {
        return fullName;
    }

    public UserStatus getStatus() {
        return status;
    }

    public List<String> getRoleCodes() {
        return roleCodes;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return status != UserStatus.LOCKED;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return status == UserStatus.ACTIVE;
    }
}
