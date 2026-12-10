package com.example.ecsite.service;

import java.util.HashSet;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.repository.AdminAccountRepository;
import com.example.ecsite.security.AdminUserDetails;

@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AdminAccountRepository adminAccountRepository;

    public AdminUserDetailsService(
            AdminAccountRepository adminAccountRepository) {

        this.adminAccountRepository = adminAccountRepository;
    }

    @Override
    public UserDetails loadUserByUsername(String username)
            throws UsernameNotFoundException {

        AdminAccount adminAccount = adminAccountRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException(username));

        return details(adminAccount);
    }

    /**
     * Feature163: the signed-in administrator as the database has it now, read on every admin request so that a
     * role change or a disabled account takes effect at once.
     *
     * @return {@code null} when the account is gone or disabled; {@code current} itself when nothing that
     *         matters for authorization changed; otherwise new details with the current role.
     */
    @Transactional(readOnly = true)
    public AdminUserDetails reload(AdminUserDetails current) {
        if (current == null || current.getId() == null) {
            return null;
        }
        AdminAccount account = adminAccountRepository.findById(current.getId()).orElse(null);
        if (account == null || !account.isEnabled()) {
            return null;
        }
        if (new HashSet<GrantedAuthority>(account.getRole().authorities())
                .equals(new HashSet<GrantedAuthority>(current.getAuthorities()))) {
            return current;
        }
        return new AdminUserDetails(
                current.getId(),
                current.getUsername(),
                current.getPassword(),
                true,
                account.getRole().authorities());
    }

    private static AdminUserDetails details(AdminAccount adminAccount) {
        return new AdminUserDetails(
                adminAccount.getId(),
                adminAccount.getUsername(),
                adminAccount.getPassword(),
                adminAccount.isEnabled(),
                adminAccount.getRole().authorities());
    }
}
