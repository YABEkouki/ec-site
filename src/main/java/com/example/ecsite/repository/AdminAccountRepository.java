package com.example.ecsite.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.AdminRole;

import jakarta.persistence.LockModeType;

public interface AdminAccountRepository extends JpaRepository<AdminAccount, Long> {

    Optional<AdminAccount> findByUsername(String username);

    boolean existsByUsername(String username);

    boolean existsByUsernameAndIdNot(String username, Long id);

    List<AdminAccount> findByEnabledTrueOrderByUsernameAsc();

    List<AdminAccount> findAllByOrderByUsernameAsc();

    /** Feature163: other enabled administrators with the given role. */
    long countByRoleAndEnabledTrueAndIdNot(AdminRole role, Long id);

    /** Feature164: the account list without deleted accounts (the default view). */
    Page<AdminAccount> findByDeletedAtIsNull(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AdminAccount a WHERE a.id = :id")
    Optional<AdminAccount> findByIdForUpdate(@Param("id") Long id);
}
