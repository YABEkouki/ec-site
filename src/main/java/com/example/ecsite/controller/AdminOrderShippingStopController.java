package com.example.ecsite.controller;

import com.example.ecsite.exception.InvalidOrderStatusException;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.shippingstop.ShippingStopException;
import com.example.ecsite.service.shippingstop.ShippingStopService;

import org.springframework.dao.DataAccessException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.function.Supplier;

/** Feature157-D: the shipping stop of a prepared order (Feature146). */
@Controller
@RequestMapping("/admin/orders")
public class AdminOrderShippingStopController {

    private final ShippingStopService shippingStops;

    public AdminOrderShippingStopController(ShippingStopService shippingStops) {
        this.shippingStops = shippingStops;
    }

    @PostMapping("/{id}/stop-shipment")
    public String stopShipment(
            @PathVariable Long id,
            @RequestParam(required = false) String reason,
            @RequestParam(defaultValue = "false") boolean warehouseContacted,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {
        return shippingStopAction(
                id,
                returnUrl,
                redirectAttributes,
                () ->
                        shippingStops.stop(
                                id,
                                loginUser.getId(),
                                loginUser.getUsername(),
                                reason,
                                warehouseContacted));
    }

    @PostMapping("/{id}/stop-shipment/recheck")
    public String recheckShippingStop(
            @PathVariable Long id,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {
        return shippingStopAction(
                id,
                returnUrl,
                redirectAttributes,
                () -> shippingStops.recheck(id, loginUser.getId()));
    }

    @PostMapping("/{id}/stop-shipment/withdraw")
    public String withdrawShippingStop(
            @PathVariable Long id,
            @RequestParam(required = false) String reason,
            @RequestParam(defaultValue = "false") boolean warehouseContacted,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {
        return shippingStopAction(
                id,
                returnUrl,
                redirectAttributes,
                () ->
                        shippingStops.withdraw(
                                id,
                                loginUser.getId(),
                                loginUser.getUsername(),
                                reason,
                                warehouseContacted));
    }

    private String shippingStopAction(
            Long id,
            String returnUrl,
            RedirectAttributes redirectAttributes,
            Supplier<ShippingStopService.Outcome> action) {
        try {
            var outcome = action.get();
            String message =
                    switch (outcome) {
                        case STOPPED -> "出荷を中止し、注文を取り消しました。";
                        case ALREADY_CANCELLED -> "この注文は既に取り消されています。";
                        case REQUESTED ->
                                "PAY.JPに与信の取消を依頼しました。結果はまだ確認できていません。注文は発送準備済みのままです。しばらくしてから「PAY.JPで再確認」を押してください。";
                        case REJECTED_BY_PAYJP ->
                                "PAY.JPが与信の取消を受け付けませんでした。注文は発送準備済みのままです。PAY.JPで状態を確認し、出荷を続ける場合は「出荷中止を取りやめる」を行ってください。";
                        case STILL_REQUESTED -> "PAY.JP上で与信はまだ取り消されていません。注文は発送準備済みのままです。";
                        case WITHDRAWN -> "出荷中止を取りやめました。注文は発送準備済みのままで、通常どおり出荷できます。";
                    };
            boolean done =
                    outcome == ShippingStopService.Outcome.STOPPED
                            || outcome == ShippingStopService.Outcome.ALREADY_CANCELLED
                            || outcome == ShippingStopService.Outcome.WITHDRAWN;
            redirectAttributes.addFlashAttribute(done ? "successMessage" : "errorMessage", message);
        } catch (ShippingStopException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        } catch (PaymentGatewayException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "PAY.JPで与信の状態を確認できませんでした。注文は変更していません。時間をおいて再度お試しください。");
        } catch (InvalidOrderStatusException | IllegalStateException | DataAccessException e) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "出荷中止の操作ができませんでした。注文・決済・出荷の状態をご確認ください。");
        }
        return AdminOrderRedirects.toDetail(id, returnUrl);
    }
}
