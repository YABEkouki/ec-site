package com.example.ecsite.form;

import com.example.ecsite.entity.AdminRole;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public class AdminAccountCreateForm {

    @NotBlank
    @Size(max = 100)
    private String username;

    @NotBlank
    @Size(min = 8, max = 100)
    private String password;

    @NotBlank
    @Size(min = 8, max = 100)
    private String confirmPassword;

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

    public String getConfirmPassword() {
        return confirmPassword;
    }

    public void setConfirmPassword(String confirmPassword) {
        this.confirmPassword = confirmPassword;
    }

    /** Feature163 */
    @NotNull
    private AdminRole role = AdminRole.OPERATOR;

    /** Feature163: only for 業務管理者 and システム管理者. */
    private boolean emergencyShippingAllowed;

    public AdminRole getRole() {
        return role;
    }

    public void setRole(AdminRole role) {
        this.role = role;
    }

    public boolean isEmergencyShippingAllowed() {
        return emergencyShippingAllowed;
    }

    public void setEmergencyShippingAllowed(boolean emergencyShippingAllowed) {
        this.emergencyShippingAllowed = emergencyShippingAllowed;
    }
}
