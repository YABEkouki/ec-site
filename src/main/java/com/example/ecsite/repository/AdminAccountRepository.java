package com.example.ecsite.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.AdminRole;

public interface AdminAccountRepository extends JpaRepository<AdminAccount, Long> {

    Optional<AdminAccount> findByUsername(String username);

    boolean existsByUsername(String username);

    boolean existsByUsernameAndIdNot(String username, Long id);

    List<AdminAccount> findByEnabledTrueOrderByUsernameAsc();

    List<AdminAccount> findAllByOrderByUsernameAsc();

    /** Feature163: other enabled administrators with the given role. */
    long countByRoleAndEnabledTrueAndIdNot(AdminRole role, Long id);

}
