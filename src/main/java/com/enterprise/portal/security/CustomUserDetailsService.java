package com.enterprise.portal.security;

import com.enterprise.portal.entity.mysql.User;
import com.enterprise.portal.repository.mysql.UserRepository;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Loads portal user credentials and roles from MySQL for Spring Security authentication.
 */
@Service
@RequiredArgsConstructor
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        if (username == null || username.isBlank()) {
            throw new UsernameNotFoundException("User not found");
        }
        String normalizedUsername = username.strip().toLowerCase(Locale.ROOT);
        User user = userRepository.findWithRolesByUsername(normalizedUsername)
                .orElseThrow(() -> new UsernameNotFoundException("User not found"));
        return PortalUserDetails.fromUser(user);
    }
}
