package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.entity.mysql.Role;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for security roles ({@code roles}).
 */
public interface RoleRepository extends JpaRepository<Role, Long> {

    Optional<Role> findByCode(String code);
}
