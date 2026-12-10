package com.example.ecsite.service;

import java.time.Clock;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.dto.AdminAccountInfo;
import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.AdminRole;
import com.example.ecsite.exception.IncorrectCurrentPasswordException;
import com.example.ecsite.exception.SameAsCurrentPasswordException;
import com.example.ecsite.form.AdminAccountCreateForm;
import com.example.ecsite.form.AdminAccountEditForm;
import com.example.ecsite.repository.AdminAccountRepository;

@Service
public class AdminAccountService {
    private final Clock clock;

    private final AdminAccountRepository adminAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final JdbcTemplate jdbcTemplate;

    static final String LAST_SYSTEM_ADMIN_MESSAGE =
            "有効なシステム管理者が1人もいなくなるため、変更できません。";
    static final String EMERGENCY_ROLE_MESSAGE =
            "運用担当者には緊急出荷の権限を付けられません。";
    static final String SELF_ROLE_MESSAGE =
            "ログイン中の管理者アカウントの権限と緊急出荷の権限は変更できません。";
    public static final String DELETED_ACCOUNT_MESSAGE =
            "削除済みの管理者アカウントは変更できません。";

    public AdminAccountService(
            AdminAccountRepository adminAccountRepository,
            PasswordEncoder passwordEncoder,
            Clock clock,
            JdbcTemplate jdbcTemplate) {
        this.clock = clock;
        this.adminAccountRepository = adminAccountRepository;
        this.passwordEncoder = passwordEncoder;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public List<AdminAccount> findAll() {
        return adminAccountRepository.findAll();
    }

    @Transactional(readOnly = true)
    public Page<AdminAccount> findPage(int page) {
        return findPage(page, true);
    }

    /** Feature164: deleted accounts are listed only when asked for. */
    @Transactional(readOnly = true)
    public Page<AdminAccount> findPage(int page, boolean includeDeleted) {
        PageRequest request = PageRequest.of(
                page,
                10,
                Sort.by(AdminAccount::getId).ascending());
        return includeDeleted
                ? adminAccountRepository.findAll(request)
                : adminAccountRepository.findByDeletedAtIsNull(request);
    }

    @Transactional(readOnly = true)
    public AdminAccount findById(Long id) {
        return adminAccountRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "管理者アカウントが見つかりません。id=" + id));
    }

    public List<AdminAccount> findAllEnabled() {
        return adminAccountRepository.findByEnabledTrueOrderByUsernameAsc();
    }

    @Transactional(readOnly = true)
    public List<AdminAccount> findAllOrderByUsernameAsc() {
        return adminAccountRepository.findAllByOrderByUsernameAsc();
    }

    @Transactional(readOnly = true)
    public AdminAccountInfo getAccountInfo(Long adminAccountId) {

        AdminAccount adminAccount = findById(adminAccountId);

        return new AdminAccountInfo(
                adminAccount.getUsername(),
                adminAccount.getCreatedAt(),
                adminAccount.getUpdatedAt(),
                adminAccount.getPreviousLoginAt(),
                adminAccount.getLastLoginAt());
    }

    @Transactional(readOnly = true)
    public boolean usernameExists(String username) {
        return adminAccountRepository.existsByUsername(normalizeUsername(username));
    }

    @Transactional(readOnly = true)
    public boolean usernameExistsForOtherAccount(String username, Long id) {
        return adminAccountRepository.existsByUsernameAndIdNot(
                normalizeUsername(username), id);
    }

    @Transactional
    public AdminAccount create(AdminAccountCreateForm form, Long actorAdminId) {
        String username = normalizeUsername(form.getUsername());
        AdminRole role = form.getRole() == null ? AdminRole.OPERATOR : form.getRole();

        if (form.isEmergencyShippingAllowed() && !role.canHoldEmergencyShipping()) {
            throw new IllegalArgumentException(EMERGENCY_ROLE_MESSAGE);
        }

        if (adminAccountRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("このユーザー名は既に使用されています。");
        }

        AdminAccount adminAccount = new AdminAccount();
        adminAccount.setUsername(username);
        adminAccount.setPassword(passwordEncoder.encode(form.getPassword()));
        adminAccount.setEnabled(true);
        adminAccount.setRole(role);
        adminAccount.setEmergencyShippingAllowed(form.isEmergencyShippingAllowed());

        LocalDateTime now = LocalDateTime.now(clock);

        adminAccount.setCreatedAt(now);
        adminAccount.setUpdatedAt(now);

        markActor(actorAdminId);
        try {
            return adminAccountRepository.saveAndFlush(adminAccount);
        } catch (DataIntegrityViolationException e) {
            throw translate(e);
        }
    }

    @Transactional
    public AdminAccount update(
            Long id,
            AdminAccountEditForm form,
            Long loginAdminId) {

        AdminAccount adminAccount = findById(id);
        if (adminAccount.isDeleted()) {
            throw new IllegalArgumentException(DELETED_ACCOUNT_MESSAGE);
        }
        String username = normalizeUsername(form.getUsername());

        if (adminAccountRepository.existsByUsernameAndIdNot(username, id)) {
            throw new IllegalArgumentException("このユーザー名は既に使用されています。");
        }

        if (id.equals(loginAdminId) && !form.isEnabled()) {
            throw new IllegalArgumentException(
                    "ログイン中の管理者アカウントを無効化することはできません。");
        }

        boolean self = id.equals(loginAdminId);
        AdminRole role = form.getRole() == null ? adminAccount.getRole() : form.getRole();
        boolean emergency = self && form.getRole() == null
                ? adminAccount.isEmergencyShippingAllowed()
                : form.isEmergencyShippingAllowed();

        if (self && (role != adminAccount.getRole()
                || emergency != adminAccount.isEmergencyShippingAllowed())) {
            throw new IllegalArgumentException(SELF_ROLE_MESSAGE);
        }
        if (emergency && !role.canHoldEmergencyShipping()) {
            throw new IllegalArgumentException(EMERGENCY_ROLE_MESSAGE);
        }
        boolean losesSystemAdmin = adminAccount.getRole() == AdminRole.SYSTEM_ADMIN && adminAccount.isEnabled()
                && (role != AdminRole.SYSTEM_ADMIN || !form.isEnabled());
        if (losesSystemAdmin
                && adminAccountRepository.countByRoleAndEnabledTrueAndIdNot(AdminRole.SYSTEM_ADMIN, id) == 0) {
            throw new IllegalArgumentException(LAST_SYSTEM_ADMIN_MESSAGE);
        }

        adminAccount.setUsername(username);
        adminAccount.setEnabled(form.isEnabled());
        adminAccount.setRole(role);
        adminAccount.setEmergencyShippingAllowed(emergency);

        if (form.getPassword() != null && !form.getPassword().isBlank()) {
            adminAccount.setPassword(passwordEncoder.encode(form.getPassword()));
        }

        adminAccount.setUpdatedAt(LocalDateTime.now(clock));

        markActor(loginAdminId);
        try {
            return adminAccountRepository.saveAndFlush(adminAccount);
        } catch (DataIntegrityViolationException e) {
            throw translate(e);
        }
    }

    /** Feature163: V124 triggers record this administrator as the one who changed role / emergency permission. */
    private void markActor(Long actorAdminId) {
        if (actorAdminId == null) {
            return;
        }
        jdbcTemplate.queryForObject(
                "select set_config('ecsite.actor_admin_account_id', ?, true)",
                String.class,
                String.valueOf(actorAdminId));
    }

    private static IllegalArgumentException translate(DataIntegrityViolationException e) {
        String message = String.valueOf(e.getMostSpecificCause().getMessage());
        if (message.contains("f163_keep_system_admin")
                || message.contains("At least one enabled SYSTEM_ADMIN")) {
            return new IllegalArgumentException(LAST_SYSTEM_ADMIN_MESSAGE, e);
        }
        if (message.contains("f164_deleted_account_frozen")
                || message.contains("deleted administrator account cannot be changed")) {
            return new IllegalArgumentException(DELETED_ACCOUNT_MESSAGE, e);
        }
        if (message.contains("admin_accounts_emergency_role_check")) {
            return new IllegalArgumentException(EMERGENCY_ROLE_MESSAGE, e);
        }
        return new IllegalArgumentException("このユーザー名は既に使用されています。", e);
    }

    @Transactional
    public void recordSuccessfulLogin(Long adminAccountId) {

        AdminAccount adminAccount = findById(adminAccountId);

        LocalDateTime now = LocalDateTime.now(clock);

        adminAccount.setPreviousLoginAt(adminAccount.getLastLoginAt());
        adminAccount.setLastLoginAt(now);
    }

    @Transactional
    public void changePassword(
            Long adminAccountId,
            String currentPassword,
            String newPassword) {

        AdminAccount adminAccount = findById(adminAccountId);

        if (!passwordEncoder.matches(
                currentPassword,
                adminAccount.getPassword())) {

            throw new IncorrectCurrentPasswordException();
        }

        if (passwordEncoder.matches(
                newPassword,
                adminAccount.getPassword())) {

            throw new SameAsCurrentPasswordException();
        }

        adminAccount.setPassword(
                passwordEncoder.encode(newPassword));

        adminAccount.setUpdatedAt(LocalDateTime.now(clock));
    }

    private String normalizeUsername(String username) {
        return username == null ? null : username.trim();
    }
}
