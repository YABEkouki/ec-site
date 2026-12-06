package com.example.ecsite.controller;

import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.form.AdminOrderStatusChangeForm;
import com.example.ecsite.payment.CancellationResult;
import com.example.ecsite.payment.CancellationResultStatus;
import com.example.ecsite.payment.CaptureResult;
import com.example.ecsite.payment.CaptureResultStatus;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.payment.PaymentSafetyMessages;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.payment.AdminPaymentCancellationService;
import com.example.ecsite.service.payment.AuthorizationExpiryException;
import com.example.ecsite.service.payment.ExpiredAuthorizationCancellationService;
import com.example.ecsite.service.payment.PaymentCaptureService;
import com.example.ecsite.service.payment.PaymentSafetyStopException;

import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** Feature157-D: the card payment operations of the admin order detail. */
@Controller
@RequestMapping("/admin/orders")
public class AdminOrderPaymentController {

    private final PaymentCaptureService paymentCaptureService;
    private final AdminPaymentCancellationService adminPaymentCancellationService;
    private final ExpiredAuthorizationCancellationService expiredCancellations;

    public AdminOrderPaymentController(
            PaymentCaptureService paymentCaptureService,
            AdminPaymentCancellationService adminPaymentCancellationService,
            ExpiredAuthorizationCancellationService expiredCancellations) {
        this.paymentCaptureService = paymentCaptureService;
        this.adminPaymentCancellationService = adminPaymentCancellationService;
        this.expiredCancellations = expiredCancellations;
    }

    @PostMapping("/{id}/capture-and-ship")
    public String captureAndShip(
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

        try {
            CaptureResult result =
                    paymentCaptureService.captureForShipment(
                            id, loginUser.getId(), loginUser.getUsername(), form.getInternalNote());

            if (result.status() == CaptureResultStatus.CAPTURED) {

                redirectAttributes.addFlashAttribute("successMessage", "発送処理と売上確定が完了しました。");

            } else if (result.status() == CaptureResultStatus.FAILED) {

                redirectAttributes.addFlashAttribute(
                        "errorMessage", "発送済みです。売上確定に失敗しました。決済状況を確認してください。");

            } else {

                redirectAttributes.addFlashAttribute("errorMessage", "発送済みです。売上確定結果を確認中です。");
            }

        } catch (PaymentSafetyStopException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "決済状態を安全に確認できないため、自動処理を停止しています。管理者による確認が必要です。");
        } catch (AuthorizationExpiryException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (InvalidOrderStatusException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "発送・売上確定を実行できません。発送準備・注文状態・決済状況をご確認ください。");
        } catch (PaymentGatewayException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "決済結果を確認できませんでした。失敗確定ではありません。最新の発送・決済状態をご確認ください。");
        }

        return AdminOrderRedirects.toDetail(id, returnUrl);
    }

    @PostMapping("/{id}/cancel-expired-authorization")
    public String cancelExpiredAuthorization(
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
        try {
            var outcome =
                    expiredCancellations.cancel(
                            id, loginUser.getId(), loginUser.getUsername(), form.getInternalNote());
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    outcome == ExpiredAuthorizationCancellationService.Outcome.CANCELLED
                            ? "与信期限切れのため、注文を取り消しました（PAY.JPでは与信は取消済みです）。"
                            : "この注文は既に取り消されています。");
        } catch (AuthorizationExpiryException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (PaymentGatewayException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "PAY.JPで与信の状態を確認できませんでした。注文は変更していません。時間をおいて再度お試しください。");
        } catch (InvalidOrderStatusException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "取消できません。注文変更・決済処理の状態をご確認ください。注文は変更していません。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }

    @PostMapping("/{id}/cancel")
    public String cancel(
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

        try {
            CancellationResult result =
                    adminPaymentCancellationService.cancel(
                            id, loginUser.getId(), loginUser.getUsername(), form.getInternalNote());
            if (result.status() == CancellationResultStatus.CANCELLED) {
                redirectAttributes.addFlashAttribute(
                        "successMessage",
                        result.providerTransactionId() == null
                                ? "注文をキャンセルしました。"
                                : "決済与信を取り消し、注文をキャンセルしました。");
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", "決済取消結果を確認中です。注文はまだキャンセルしていません。");
            }

        } catch (PaymentSafetyStopException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", PaymentSafetyMessages.administrator(id, e));
        } catch (InvalidOrderStatusException | IllegalStateException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (PaymentGatewayException e) {

            redirectAttributes.addFlashAttribute(
                    "errorMessage", PaymentSafetyMessages.administrator(id, e));
        }

        return AdminOrderRedirects.toDetail(id, returnUrl);
    }
}
