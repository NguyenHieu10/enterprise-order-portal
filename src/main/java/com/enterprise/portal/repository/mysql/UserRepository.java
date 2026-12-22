package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.entity.mysql.User;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for application users ({@code users}).
 */
public interface UserRepository extends JpaRepository<User, Long> {

    boolean existsByUsername(String username);

    // Tải sẵn roles trong 1 câu SQL để tránh N+1 và LazyInitializationException khi open-in-view=false
    @EntityGraph(attributePaths = "roles")
    Optional<User> findWithRolesByUsername(String username);

    @EntityGraph(attributePaths = "roles")
    Optional<User> findWithRolesById(Long id);
}
