package com.example.ecsite.controller;

import com.example.ecsite.form.AdminOrderStatusChangeForm;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.changeclosure.AbortCancelConfirmationService;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureException;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureService;
import com.example.ecsite.service.changeclosure.ChangeFlowClosureStore;
import com.example.ecsite.service.changeclosure.ExpiredChangeClosureService;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureException;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureService;
import com.example.ecsite.service.unpaidclosure.UnpaidOrderClosureStore;

import jakarta.validation.Valid;

import org.springframework.dao.DataAccessException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Feature157-D: the administrator's closing of an order or order change that did not finish
 * (Feature142, Feature143, Feature144, Feature156-C).
 */
@Controller
@RequestMapping("/admin/orders")
public class AdminOrderClosureController {

    private final UnpaidOrderClosureService unpaidClosureService;
    private final ChangeFlowClosureService changeClosureService;
    private final ExpiredChangeClosureService expiredChangeClosures;
    private final AbortCancelConfirmationService abortCancelConfirmations;

    public AdminOrderClosureController(
            UnpaidOrderClosureService unpaidClosureService,
            ChangeFlowClosureService changeClosureService,
            ExpiredChangeClosureService expiredChangeClosures,
            AbortCancelConfirmationService abortCancelConfirmations) {
        this.unpaidClosureService = unpaidClosureService;
        this.changeClosureService = changeClosureService;
        this.expiredChangeClosures = expiredChangeClosures;
        this.abortCancelConfirmations = abortCancelConfirmations;
    }

    @PostMapping("/{id}/close-unfinished-change")
    public String closeUnfinishedChange(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderStatusChangeForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("errorMessage", AdminOrderRedirects.NOTE_TOO_LONG);
            return AdminOrderRedirects.toDetail(id, returnUrl);
        }
        String note = AdminOrderRedirects.note(form);
        try {
            var outcome =
                    changeClosureService.close(
                            id,
                            new ChangeFlowClosureStore.Actor(
                                    loginUser.getId(), loginUser.getUsername(), note));
            boolean success = outcome == ChangeFlowClosureService.Outcome.CLOSED;
            redirectAttributes.addFlashAttribute(
                    success ? "successMessage" : "errorMessage",
                    switch (outcome) {
                        case CLOSED ->
                                "完了しなかった注文変更を終了しました。新しいカード決済は取り消され、確保していた在庫を戻しました。注文は変更前の内容のままです。";
                        case AUTHORIZED -> "PAY.JPで新しいカード決済の与信が成立しているため、終了しませんでした。";
                        case PROCESSING -> "PAY.JPで決済を処理中のため、終了しませんでした。時間をおいて再度お試しください。";
                        case UNREADABLE -> "PAY.JPで決済の状態を確認できませんでした。注文変更は変わっていません。時間をおいて再度お試しください。";
                        case CHANGED -> "確認中に注文変更または決済の状態が変わったため、終了しませんでした。最新の状態をご確認ください。";
                        case REJECTED -> "PAY.JPが決済の取消を受け付けなかったため、終了しませんでした。最新の状態をご確認ください。";
                        case UNCONFIRMED -> "決済の取消結果を確認中です。注文変更はまだ終了していません。自動で確認を続けます。";
                    });
        } catch (ChangeFlowClosureException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (DataAccessException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "終了処理の結果を確認できませんでした。最新の注文変更・決済の状態をご確認ください。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }

    @PostMapping("/{id}/close-expired-change")
    public String closeExpiredChange(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderStatusChangeForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("errorMessage", AdminOrderRedirects.NOTE_TOO_LONG);
            return AdminOrderRedirects.toDetail(id, returnUrl);
        }
        String note = AdminOrderRedirects.note(form);
        try {
            var outcome =
                    expiredChangeClosures.close(
                            id, loginUser.getId(), loginUser.getUsername(), note);
            boolean success = outcome == ExpiredChangeClosureService.Outcome.CLOSED;
            redirectAttributes.addFlashAttribute(
                    success ? "successMessage" : "errorMessage",
                    switch (outcome) {
                        case CLOSED -> "新しい与信が期限切れになった注文変更を終了しました。確保していた在庫を戻しました。注文は変更前の内容のままです。";
                        case NOT_EXPIRED ->
                                "PAY.JPで新しい与信が期限切れによる取消になっていないため、終了しませんでした。時間をおいて再度お試しください。";
                        case UNREADABLE -> "PAY.JPで決済の状態を確認できませんでした。注文変更は変わっていません。時間をおいて再度お試しください。";
                        case CHANGED -> "確認中に注文変更または決済の状態が変わったため、終了しませんでした。最新の状態をご確認ください。";
                    });
        } catch (ChangeFlowClosureException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (DataAccessException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "終了処理の結果を確認できませんでした。最新の注文変更・決済の状態をご確認ください。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }

    @PostMapping("/{id}/confirm-abort-cancel")
    public String confirmAbortCancel(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderStatusChangeForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("errorMessage", AdminOrderRedirects.NOTE_TOO_LONG);
            return AdminOrderRedirects.toDetail(id, returnUrl);
        }
        String note = AdminOrderRedirects.note(form);
        try {
            var outcome =
                    abortCancelConfirmations.confirm(
                            id, loginUser.getId(), loginUser.getUsername(), note);
            boolean success = outcome == AbortCancelConfirmationService.Outcome.CONFIRMED;
            redirectAttributes.addFlashAttribute(
                    success ? "successMessage" : "errorMessage",
                    switch (outcome) {
                        case CONFIRMED ->
                                "PAY.JPで新しい与信の取消を確認しました。注文変更を取消済みにして在庫を戻します（反映されていない場合は数分後に再度ご確認ください）。受付は変更期限＋5分の最終判定のあとに自動で終了します。注文は変更前の内容のままです。";
                        case NOT_CANCELED ->
                                "PAY.JPで新しい与信が取消済みになっていないため、何も変更しませんでした。PAY.JPの状態をご確認のうえ、開発担当へ連絡してください。";
                        case UNREADABLE -> "PAY.JPで決済の状態を確認できませんでした。注文変更は変わっていません。時間をおいて再度お試しください。";
                        case CHANGED ->
                                "確認中に注文変更または決済の状態が変わったか、確認した内容がこの注文変更と一致しなかったため、何も変更しませんでした。最新の状態をご確認ください。";
                    });
        } catch (ChangeFlowClosureException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (DataAccessException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "確認の結果を確認できませんでした。最新の注文変更・決済の状態をご確認ください。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }

    @PostMapping("/{id}/close-unpaid")
    public String closeUnpaid(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderStatusChangeForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("errorMessage", AdminOrderRedirects.NOTE_TOO_LONG);
            return AdminOrderRedirects.toDetail(id, returnUrl);
        }
        String note = AdminOrderRedirects.note(form);
        try {
            var outcome =
                    unpaidClosureService.close(
                            id,
                            new UnpaidOrderClosureStore.Actor(
                                    loginUser.getId(), loginUser.getUsername(), note));
            boolean success = outcome == UnpaidOrderClosureService.Outcome.CLOSED;
            redirectAttributes.addFlashAttribute(
                    success ? "successMessage" : "errorMessage",
                    switch (outcome) {
                        case CLOSED -> "決済未完了の注文を終了しました。PAY.JPの決済は取り消され、在庫を戻しました。";
                        case ACCEPTED -> "カードの与信が完了していたため、注文を終了せず正式受注にしました。";
                        case PROCESSING -> "PAY.JPで決済を処理中のため、終了しませんでした。時間をおいて再度お試しください。";
                        case UNREADABLE -> "PAY.JPで決済の状態を確認できませんでした。注文は変更していません。時間をおいて再度お試しください。";
                        case CHANGED -> "確認中に注文または決済の状態が変わったため、終了しませんでした。最新の状態をご確認ください。";
                        case REJECTED -> "PAY.JPが決済の取消を受け付けなかったため、終了しませんでした。最新の状態をご確認ください。";
                        case UNCONFIRMED -> "決済の取消結果を確認中です。注文はまだ終了していません。自動で確認を続けます。";
                    });
        } catch (UnpaidOrderClosureException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (DataAccessException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "終了処理の結果を確認できませんでした。最新の注文・決済の状態をご確認ください。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }
}
