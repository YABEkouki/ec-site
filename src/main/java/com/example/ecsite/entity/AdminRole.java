package com.example.ecsite.entity;

import java.util.List;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;

/**
 * Feature163: administrator roles (V124). A higher role carries every authority of the lower ones, so a
 * check for {@code ROLE_ADMIN} means "業務管理者 or above".
 */
public enum AdminRole {

    OPERATOR("運用担当者"),
    ADMIN("業務管理者"),
    SYSTEM_ADMIN("システム管理者");

    public static final String OPERATOR_AUTHORITY = "ROLE_OPERATOR";
    public static final String ADMIN_AUTHORITY = "ROLE_ADMIN";
    public static final String SYSTEM_ADMIN_AUTHORITY = "ROLE_SYSTEM_ADMIN";

    private final String label;

    AdminRole(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    /** Only 業務管理者 and システム管理者 may hold the emergency shipping permission (V124 CHECK). */
    public boolean canHoldEmergencyShipping() {
        return this != OPERATOR;
    }

    public List<GrantedAuthority> authorities() {
        return switch (this) {
            case OPERATOR -> AuthorityUtils.createAuthorityList(OPERATOR_AUTHORITY);
            case ADMIN -> AuthorityUtils.createAuthorityList(OPERATOR_AUTHORITY, ADMIN_AUTHORITY);
            case SYSTEM_ADMIN -> AuthorityUtils.createAuthorityList(
                    OPERATOR_AUTHORITY, ADMIN_AUTHORITY, SYSTEM_ADMIN_AUTHORITY);
        };
    }
}
