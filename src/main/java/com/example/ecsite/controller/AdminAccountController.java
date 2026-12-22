package com.example.ecsite.controller;

import com.example.ecsite.security.throttle.AccountLoginFailures;

import java.util.Objects;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.AdminRole;
import com.example.ecsite.form.AdminAccountCreateForm;
import com.example.ecsite.form.AdminAccountEditForm;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminAccountDeletionService;
import com.example.ecsite.service.AdminAccountService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@Controller
@RequestMapping("/admin/accounts")
public class AdminAccountController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdminAccountController.class);


    private final AdminAccountService adminAccountService;
    private final AdminAccountDeletionService adminAccountDeletionService;
    private final AccountLoginFailures loginFailures;

    public AdminAccountController(
            AdminAccountService adminAccountService,
            AdminAccountDeletionService adminAccountDeletionService,
            AccountLoginFailures loginFailures) {
        this.adminAccountService = adminAccountService;
        this.adminAccountDeletionService = adminAccountDeletionService;
        this.loginFailures = loginFailures;
    }

    @GetMapping
    public String list(
            @AuthenticationPrincipal AdminUserDetails loginUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "false") boolean includeDeleted,
            Model model) {

        model.addAttribute(
                "adminAccountPage",
                adminAccountService.findPage(page, includeDeleted));

        model.addAttribute("includeDeleted", includeDeleted);

        // Feature182: administrator accounts locked after repeated login failures (id → end of the lock)
        model.addAttribute("loginLocks", loginFailures.locked(AccountLoginFailures.Kind.ADMIN));

        model.addAttribute(
                "loginAdminId",
                loginUser.getId());

        return "admin/accounts/list";
    }

    @ModelAttribute("adminRoles")
    public AdminRole[] adminRoles() {
        return AdminRole.values();
    }

    @GetMapping("/new")
    public String newForm(Model model) {
        model.addAttribute("adminAccountCreateForm", new AdminAccountCreateForm());
        return "admin/accounts/new";
    }

    @PostMapping
    public String create(
            @AuthenticationPrincipal AdminUserDetails loginUser,
            @Valid @ModelAttribute AdminAccountCreateForm adminAccountCreateForm,
            BindingResult bindingResult,
            RedirectAttributes redirectAttributes) {

        if (!Objects.equals(
                adminAccountCreateForm.getPassword(),
                adminAccountCreateForm.getConfirmPassword())) {
            bindingResult.rejectValue(
                    "confirmPassword",
                    "passwordMismatch",
                    "パスワードが一致しません。");
        }

        if (bindingResult.hasErrors()) {
            return "admin/accounts/new";
        }

        try {
            adminAccountService.create(adminAccountCreateForm, loginUser == null ? null : loginUser.getId());
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("ユーザー名")) {
                bindingResult.rejectValue(
                        "username",
                        "duplicateUsername",
                        e.getMessage());
            } else {
                bindingResult.reject("adminAccountCreateError", e.getMessage());
            }
            return "admin/accounts/new";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "管理者アカウントを登録しました。");

        return "redirect:/admin/accounts";
    }

    @GetMapping("/{id}/edit")
    public String editForm(
            @PathVariable Long id,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            Model model,
            RedirectAttributes redirectAttributes) {

        AdminAccount adminAccount = adminAccountService.findById(id);

        if (adminAccount.isDeleted()) {
            redirectAttributes.addFlashAttribute("errorMessage", "削除済みの管理者アカウントは編集できません。");
            return "redirect:/admin/accounts";
        }

        AdminAccountEditForm form = new AdminAccountEditForm();
        form.setUsername(adminAccount.getUsername());
        form.setEnabled(adminAccount.isEnabled());
        form.setRole(adminAccount.getRole());
        form.setEmergencyShippingAllowed(adminAccount.isEmergencyShippingAllowed());

        model.addAttribute("adminAccountEditForm", form);
        model.addAttribute("adminAccount", adminAccount);
        model.addAttribute("adminAccountId", id);
        model.addAttribute("loginAdminId", loginUser.getId());

        return "admin/accounts/edit";
    }

    @PostMapping("/{id}/edit")
    public String update(
            @PathVariable Long id,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            @Valid @ModelAttribute AdminAccountEditForm adminAccountEditForm,
            BindingResult bindingResult,
            HttpServletRequest request,
            Model model,
            RedirectAttributes redirectAttributes) {

        String password = adminAccountEditForm.getPassword();
        String confirmPassword = adminAccountEditForm.getConfirmPassword();

        boolean passwordEntered = password != null && !password.isBlank();

        boolean confirmPasswordEntered = confirmPassword != null && !confirmPassword.isBlank();

        if (password != null && !password.isBlank() && password.length() < 8) {
            bindingResult.rejectValue(
                    "password",
                    "passwordTooShort",
                    "パスワードは8文字以上で入力してください。");
        }

        if (passwordEntered || confirmPasswordEntered) {
            if (password == null
                    || confirmPassword == null
                    || password.isBlank()
                    || confirmPassword.isBlank()
                    || !password.equals(confirmPassword)) {

                bindingResult.rejectValue(
                        "confirmPassword",
                        "passwordMismatch",
                        "パスワードが一致しません。");
            }
        }

        if (bindingResult.hasErrors()) {
            model.addAttribute("adminAccount", adminAccountService.findById(id));
            model.addAttribute("adminAccountId", id);
            model.addAttribute("loginAdminId", loginUser.getId());
            return "admin/accounts/edit";
        }

        AdminAccount before = adminAccountService.findById(id);

        boolean selfEdit = id.equals(loginUser.getId());

        boolean usernameChanged = id.equals(loginUser.getId())
                && !before.getUsername()
                        .equals(adminAccountEditForm.getUsername().trim());

        if (selfEdit && !adminAccountEditForm.isEnabled()) {
            adminAccountEditForm.setEnabled(true);
        }

        try {
            adminAccountService.update(
                    id,
                    adminAccountEditForm,
                    loginUser.getId());
        } catch (IllegalArgumentException e) {

            if (e.getMessage().contains("ユーザー名")) {
                bindingResult.rejectValue(
                        "username",
                        "duplicateUsername",
                        e.getMessage());
            } else {
                bindingResult.reject(
                        "adminAccountUpdateError",
                        e.getMessage());
            }

            model.addAttribute("adminAccount", adminAccountService.findById(id));
            model.addAttribute("adminAccountId", id);
            model.addAttribute("loginAdminId", loginUser.getId());

            return "admin/accounts/edit";
        }

        if (usernameChanged) {
            request.getSession().invalidate();

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "ユーザー名を変更しました。新しいユーザー名で再度ログインしてください。");

            return "redirect:/admin/login";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "管理者アカウントを更新しました。");

        return "redirect:/admin/accounts";
    }

    /** Feature182: a システム管理者 ends a login lock at once (only システム管理者 reach /admin/accounts/**). */
    @PostMapping("/{id}/unlock")
    public String unlockLogin(
            @PathVariable Long id,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {
        boolean wasLocked = loginFailures.unlock(AccountLoginFailures.Kind.ADMIN, id);
        if (wasLocked) {
            log.info("LOGIN_ACCOUNT_UNLOCKED kind=ADMIN adminAccountId={} by adminAccountId={}", id, loginUser.getId());
        }
        redirectAttributes.addFlashAttribute(
                wasLocked ? "successMessage" : "errorMessage",
                wasLocked ? "ログインの停止を解除しました。" : "このアカウントは、ログインを止められていません。");
        return "redirect:/admin/accounts";
    }

    /** Feature164: only a システム管理者 reaches /admin/accounts/**; システム管理者 accounts are refused by the service. */
    @PostMapping("/{id}/delete")
    public String delete(
            @PathVariable Long id,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        try {
            AdminAccountDeletionService.Result result =
                    adminAccountDeletionService.delete(id, loginUser.getId(), loginUser.getUsername());
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "管理者アカウント「" + result.username() + "」を削除しました。担当を外した注文: "
                            + result.unassignedOrderCount() + " 件");
            return "redirect:/admin/accounts";
        } catch (IllegalArgumentException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
            boolean backToEdit = AdminAccountDeletionService.SYSTEM_ADMIN_MESSAGE.equals(e.getMessage())
                    || AdminAccountDeletionService.SELF_MESSAGE.equals(e.getMessage());
            return backToEdit
                    ? "redirect:/admin/accounts/" + id + "/edit"
                    : "redirect:/admin/accounts";
        }
    }
}
