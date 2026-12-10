package com.example.ecsite.entity;

import java.time.LocalDateTime;

import org.hibernate.annotations.DynamicUpdate;

import jakarta.persistence.Column;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@DynamicUpdate
@Table(name = "admin_accounts")
public class AdminAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 100)
    private String username;

    @Column(nullable = false, length = 255)
    private String password;

    @Column(nullable = false)
    private boolean enabled = true;

    /**
     * Feature136 / Feature163: changed by a システム管理者 on the account screen or by operator SQL; V97 records every
     * change, V124 allows it only for 業務管理者 and システム管理者.
     */
    @Column(name = "emergency_shipping_allowed", nullable = false)
    private boolean emergencyShippingAllowed;

    /** Feature163 (V124); every change is recorded by trigger. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AdminRole role = AdminRole.OPERATOR;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "previous_login_at")
    private LocalDateTime previousLoginAt;

    @Column(name = "last_login_at")
    private LocalDateTime lastLoginAt;

    /** Feature164 (V125): set once by a システム管理者; a deleted row can no longer be changed. */
    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

    @Column(name = "deleted_by_admin_account_id")
    private Long deletedByAdminAccountId;

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEmergencyShippingAllowed() {
        return emergencyShippingAllowed;
    }

    public void setEmergencyShippingAllowed(boolean emergencyShippingAllowed) {
        this.emergencyShippingAllowed = emergencyShippingAllowed;
    }

    public AdminRole getRole() {
        return role;
    }

    public void setRole(AdminRole role) {
        this.role = role;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public LocalDateTime getPreviousLoginAt() {
        return previousLoginAt;
    }

    public void setPreviousLoginAt(LocalDateTime previousLoginAt) {
        this.previousLoginAt = previousLoginAt;
    }

    public LocalDateTime getLastLoginAt() {
        return lastLoginAt;
    }

    public void setLastLoginAt(LocalDateTime lastLoginAt) {
        this.lastLoginAt = lastLoginAt;
    }


    public LocalDateTime getDeletedAt() {
        return deletedAt;
    }

    public Long getDeletedByAdminAccountId() {
        return deletedByAdminAccountId;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    /** Feature164: the state V125 requires of a deleted account. */
    public void markDeleted(Long actorAdminAccountId, LocalDateTime now) {
        this.enabled = false;
        this.emergencyShippingAllowed = false;
        this.deletedAt = now;
        this.deletedByAdminAccountId = actorAdminAccountId;
        this.updatedAt = now;
    }
}
