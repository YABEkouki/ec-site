package com.example.ecsite.controller;

import com.example.ecsite.form.AdminOrderStatusChangeForm;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.util.AdminReturnUrlHelper;

import org.springframework.security.core.context.SecurityContextHolder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Feature157-D: what the admin order controllers share. */
final class AdminOrderRedirects {

    static final String NOTE_TOO_LONG = "変更理由・備考は500文字以内で入力してください。";

    private AdminOrderRedirects() {}

    /** Back to the order detail, keeping a safe return URL to the order list. */
    static String toDetail(Long orderId, String returnUrl) {

        String safeReturnUrl = AdminReturnUrlHelper.resolveOrderListReturnUrl(returnUrl);

        String encodedReturnUrl = URLEncoder.encode(safeReturnUrl, StandardCharsets.UTF_8);

        return "redirect:/admin/orders/" + orderId + "?returnUrl=" + encodedReturnUrl;
    }

    /** The note of an operation, or null when blank. */
    static String note(AdminOrderStatusChangeForm form) {
        return form.getInternalNote() == null || form.getInternalNote().isBlank()
                ? null
                : form.getInternalNote().trim();
    }

    static Long currentAdminId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null
                        && authentication.getPrincipal() instanceof AdminUserDetails admin
                ? admin.getId()
                : null;
    }
}
