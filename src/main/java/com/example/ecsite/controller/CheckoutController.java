package com.example.ecsite.controller;

import com.example.ecsite.cart.Cart;
import com.example.ecsite.config.PayJpProperties;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.ShippingAddress;
import com.example.ecsite.exception.OrderValidationException;
import com.example.ecsite.form.CheckoutForm;
import com.example.ecsite.payment.AuthorizationResult;
import com.example.ecsite.payment.AuthorizationResultStatus;
import com.example.ecsite.payment.PaymentGatewayException;
import com.example.ecsite.payment.PaymentSafetyMessages;
import com.example.ecsite.security.CustomUserDetails;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.ShippingAddressService;
import com.example.ecsite.service.payment.PaymentAuthorizationPreparation;
import com.example.ecsite.service.payment.PaymentAuthorizationService;
import com.example.ecsite.service.payment.PaymentOperationSnapshotService;
import com.example.ecsite.service.pricing.OrderAmount;

import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.validation.Validator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.SessionAttributes;
import org.springframework.web.bind.support.SessionStatus;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.UUID;

@Controller
@RequestMapping("/checkout")
@SessionAttributes({"cart", "checkoutForm"})
public class CheckoutController {

    private final OrderService orderService;
    private final ShippingAddressService shippingAddressService;
    private final Validator validator;
    private final PaymentAuthorizationService paymentAuthorizationService;
    private final PayJpProperties payJpProperties;

    public CheckoutController(
            OrderService orderService,
            ShippingAddressService shippingAddressService,
            Validator validator,
            PaymentAuthorizationService paymentAuthorizationService,
            PayJpProperties payJpProperties) {

        this.orderService = orderService;
        this.shippingAddressService = shippingAddressService;
        this.validator = validator;
        this.paymentAuthorizationService = paymentAuthorizationService;
        this.payJpProperties = payJpProperties;
    }

    /** Feature139-B: optional (null in unit tests and when not wired): saved cards at checkout. */
    private com.example.ecsite.service.savedcard.CheckoutSavedCardService savedCards;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSavedCards(
            com.example.ecsite.service.savedcard.CheckoutSavedCardService savedCards) {
        this.savedCards = savedCards;
    }

    @ModelAttribute("cart")
    public Cart cart() {
        return new Cart();
    }

    @ModelAttribute("checkoutForm")
    public CheckoutForm checkoutForm() {
        return new CheckoutForm();
    }

    @GetMapping
    public String input(
            @ModelAttribute("cart") Cart cart,
            @ModelAttribute("checkoutForm") CheckoutForm checkoutForm,
            @AuthenticationPrincipal CustomUserDetails loginUser,
            @RequestParam(defaultValue = "false") boolean back,
            Model model,
            RedirectAttributes redirectAttributes) {

        try {
            orderService.validateCart(cart);

        } catch (OrderValidationException e) {

            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());

            return "redirect:/cart";
        }

        model.addAttribute(
                "shippingAddresses", shippingAddressService.findAllByUserId(loginUser.getId()));

        if (!back) {

            clearCheckoutShipping(checkoutForm);

            shippingAddressService
                    .findDefaultAddress(loginUser.getId())
                    .ifPresent(address -> selectShippingAddress(address, checkoutForm));

        } else if (isCheckoutFormEmpty(checkoutForm)) {

            shippingAddressService
                    .findDefaultAddress(loginUser.getId())
                    .ifPresent(address -> selectShippingAddress(address, checkoutForm));
        }

        return "checkout/input";
    }

    @PostMapping("/confirm")
    public String confirm(
            @ModelAttribute("checkoutForm") CheckoutForm checkoutForm,
            BindingResult bindingResult,
            @ModelAttribute("cart") Cart cart,
            @AuthenticationPrincipal CustomUserDetails loginUser,
            RedirectAttributes redirectAttributes,
            Model model,
            HttpSession session) {

        if (CheckoutForm.SHIPPING_ADDRESS_MODE_REGISTERED.equals(
                checkoutForm.getShippingAddressMode())) {

            if (checkoutForm.getShippingAddressId() == null) {

                bindingResult.rejectValue("shippingAddressId", "required", "配送先を選択してください。");

            } else {

                ShippingAddress address =
                        shippingAddressService.findByIdAndUserId(
                                checkoutForm.getShippingAddressId(), loginUser.getId());

                copyShippingAddressToCheckoutForm(address, checkoutForm);
            }
        } else if (CheckoutForm.SHIPPING_ADDRESS_MODE_DIRECT.equals(
                checkoutForm.getShippingAddressMode())) {

            checkoutForm.setShippingAddressId(null);

        } else {

            bindingResult.rejectValue("shippingAddressMode", "invalid", "配送先の指定が正しくありません。");
        }

        validator.validate(checkoutForm, bindingResult);

        if (bindingResult.hasErrors()) {

            model.addAttribute(
                    "shippingAddresses", shippingAddressService.findAllByUserId(loginUser.getId()));

            return "checkout/input";
        }

        try {
            orderService.validateCart(cart);

        } catch (OrderValidationException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());

            return "redirect:/cart";
        }

        OrderAmount orderAmount = orderService.calculateOrderAmount(cart);

        model.addAttribute("orderAmount", orderAmount);

        String checkoutToken = UUID.randomUUID().toString();

        session.setAttribute("checkoutToken", checkoutToken);

        model.addAttribute("checkoutToken", checkoutToken);

        return "checkout/confirm";
    }

    @PostMapping("/order")
    public String placeOrder(
            @Valid @ModelAttribute("checkoutForm") CheckoutForm checkoutForm,
            BindingResult bindingResult,
            @ModelAttribute("cart") Cart cart,
            @AuthenticationPrincipal CustomUserDetails loginUser,
            @RequestParam(name = "checkoutToken", required = false) String checkoutToken,
            RedirectAttributes redirectAttributes,
            HttpSession session,
            SessionStatus sessionStatus) {

        if (!consumeCheckoutToken(session, checkoutToken)) {

            redirectAttributes.addFlashAttribute(
                    "errorMessage", "注文処理が既に実行されたか、" + "確認画面の有効期限が切れています。");

            return "redirect:/cart";
        }

        if (bindingResult.hasErrors()) {
            return "checkout/input";
        }

        try {
            Order order =
                    orderService.createOrder(
                            loginUser.getId(), loginUser.getUsername(), cart, checkoutForm);

            try {
                PaymentAuthorizationPreparation preparation =
                        paymentAuthorizationService.prepareAuthorization(order);

                session.setAttribute("checkoutOrderId", order.getId());

                session.setAttribute("checkoutPaymentId", preparation.paymentId());

                session.removeAttribute("checkoutPaymentClientSecret");

                return "redirect:/checkout/payment";

            } catch (PaymentGatewayException | IllegalStateException ex) {

                redirectAttributes.addFlashAttribute(
                        "errorMessage", PaymentSafetyMessages.customer(order.getId(), ex));

                return "redirect:/orders/" + order.getId();
            }

        } catch (OrderValidationException e) {
            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());

            return "redirect:/cart";
        }
    }

    /** GET observes the saved Flow only; it never prepares a new authorization. */
    @GetMapping("/payment")
    public String payment(
            @AuthenticationPrincipal CustomUserDetails loginUser,
            HttpSession session,
            Model model) {
        session.removeAttribute(
                "checkoutPaymentClientSecret"); // Remove credentials from older sessions too.
        Object orderValue = session.getAttribute("checkoutOrderId");
        Object paymentValue = session.getAttribute("checkoutPaymentId");
        if (!(orderValue instanceof Long orderId) || !(paymentValue instanceof Long paymentId))
            return "redirect:/";
        Order order = orderService.findOrderByIdAndUserId(orderId, loginUser.getId());
        model.addAttribute("orderId", orderId);
        var target =
                paymentAuthorizationService
                        .checkoutTarget(orderId, paymentId, loginUser.getId())
                        .orElse(null);
        try {
            var recovery = paymentAuthorizationService.recoverAuthorization(order, paymentId);
            var status = recovery.result().status();
            boolean secret = recovery.clientSecret() != null && !recovery.clientSecret().isBlank();
            // Interrupted confirm/action/processing is observation-only. Never infer reconfirm
            // permission.
            if (status == AuthorizationResultStatus.REQUIRES_PAYMENT_METHOD && secret) {
                model.addAttribute("card", new CheckoutCard(publicKey(), recovery.clientSecret()));
                addSavedCards(model, loginUser.getId(), target, true);
            } else if (status == AuthorizationResultStatus.REQUIRES_CONFIRMATION
                    && target != null
                    && savedCards != null
                    && savedCards.savedCardSelected(target.transactionId())) {
                // Feature139-B: the saved card update succeeded but its confirm did not arrive;
                // confirm again.
                addSavedCards(model, loginUser.getId(), target, false);
            } else if (status == AuthorizationResultStatus.REQUIRES_ACTION
                    && secret
                    && target != null
                    && savedCards != null
                    && savedCards.serverConfirmed(target.transactionId())) {
                // Feature139-B: only an action this site's own confirm started may be continued in
                // the browser.
                model.addAttribute(
                        "nextAction", new CheckoutCard(publicKey(), recovery.clientSecret()));
            }
        } catch (PaymentGatewayException | IllegalStateException stopped) {
            // Static pending display. Do not expose provider exceptions or credentials.
        }
        model.addAttribute("confirmationTarget", target);
        return "checkout/payment";
    }

    private String publicKey() {
        if (payJpProperties.publicKey() == null || payJpProperties.publicKey().isBlank())
            throw new IllegalStateException("PAY.JP公開鍵が設定されていません。");
        return payJpProperties.publicKey();
    }

    private void addSavedCards(
            Model model,
            long userId,
            PaymentOperationSnapshotService.CheckoutTarget target,
            boolean newCardAllowed) {
        if (savedCards == null || target == null) return;
        savedCards
                .options(userId)
                .ifPresent(
                        options -> {
                            model.addAttribute("savedCards", options.usable());
                            model.addAttribute(
                                    "cardRegistrationAllowed",
                                    newCardAllowed && options.canRegister());
                        });
    }

    /**
     * Feature139-B: pay with a saved card (update + confirm by this site, then the usual
     * observation).
     */
    @PostMapping("/payment/saved-card")
    public String paymentWithSavedCard(
            @AuthenticationPrincipal CustomUserDetails loginUser,
            HttpSession session,
            SessionStatus sessionStatus,
            RedirectAttributes redirectAttributes,
            @RequestParam(required = false) Long expectedOrderId,
            @RequestParam(required = false) Long expectedPaymentId,
            @RequestParam(required = false) Long expectedTransactionId,
            @RequestParam(required = false) String paymentMethodId) {
        var pair = checkoutPair(session);
        if (pair == null) return "redirect:/";
        if (savedCards == null
                || !java.util.Objects.equals(expectedOrderId, pair.order())
                || !java.util.Objects.equals(expectedPaymentId, pair.payment())
                || expectedTransactionId == null) return "redirect:/checkout/payment/wait";
        orderService.findOrderByIdAndUserId(pair.order(), loginUser.getId());
        var outcome =
                savedCards.pay(
                        loginUser.getId(),
                        pair.order(),
                        pair.payment(),
                        expectedTransactionId,
                        paymentMethodId);
        switch (outcome) {
            case AUTHORIZED -> {
                if (clearCheckoutPaymentSession(session, pair)) sessionStatus.setComplete();
                redirectAttributes.addFlashAttribute("orderId", pair.order());
                return "redirect:/checkout/complete";
            }
            case REQUIRES_ACTION -> {
                return "redirect:/checkout/payment";
            }
            case DECLINED ->
                    redirectAttributes.addFlashAttribute(
                            "errorMessage", "このカードはご利用いただけませんでした。別のカードを選んでください。");
            case CONFIRM_NOT_SENT ->
                    redirectAttributes.addFlashAttribute(
                            "errorMessage", "決済を完了できませんでした。もう一度「このカードで支払う」を押してください。");
            case CARD_NOT_USABLE ->
                    redirectAttributes.addFlashAttribute(
                            "errorMessage", "選択したカードは使えません。別のカードを選んでください。");
            case LIMIT_REACHED -> {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", "登録済みのカードでの決済を続けられません。お手数ですが、もう一度注文してください。");
                return "redirect:/checkout/payment/wait";
            }
            case FAILED -> {
                clearCheckoutPaymentSession(session, pair);
                redirectAttributes.addFlashAttribute(
                        "errorMessage", "カードの与信に失敗しました。カード情報をご確認のうえ、もう一度注文してください。");
                return "redirect:/cart";
            }
            case PENDING -> {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", "決済処理を確認中です。しばらくしてからもう一度お試しください。");
                return "redirect:/checkout/payment/wait";
            }
        }
        return "redirect:/checkout/payment";
    }

    /**
     * Feature139-B: called by the payment page before the browser confirms a new card the user
     * wants to register.
     */
    @PostMapping("/payment/register-intent")
    @org.springframework.web.bind.annotation.ResponseBody
    public org.springframework.http.ResponseEntity<java.util.Map<String, Object>>
            paymentRegisterIntent(
                    @AuthenticationPrincipal CustomUserDetails loginUser,
                    HttpSession session,
                    @RequestParam(required = false) Long expectedOrderId,
                    @RequestParam(required = false) Long expectedPaymentId,
                    @RequestParam(required = false) Long expectedTransactionId) {
        var pair = checkoutPair(session);
        var refused =
                org.springframework.http.ResponseEntity.status(409)
                        .<java.util.Map<String, Object>>body(
                                java.util.Map.of(
                                        "ready",
                                        false,
                                        "message",
                                        "カードを登録する準備ができませんでした。登録しない場合はチェックを外してお支払いください。"));
        if (pair == null
                || savedCards == null
                || !java.util.Objects.equals(expectedOrderId, pair.order())
                || !java.util.Objects.equals(expectedPaymentId, pair.payment())
                || expectedTransactionId == null) return refused;
        orderService.findOrderByIdAndUserId(pair.order(), loginUser.getId());
        return switch (savedCards.prepareRegistration(
                loginUser.getId(), pair.order(), pair.payment(), expectedTransactionId)) {
            case READY ->
                    org.springframework.http.ResponseEntity.ok(java.util.Map.of("ready", true));
            case LIMIT ->
                    org.springframework.http.ResponseEntity.status(409)
                            .body(
                                    java.util.Map.of(
                                            "ready",
                                            false,
                                            "message",
                                            "登録できるカードは 5 枚までです。登録しない場合はチェックを外してお支払いください。"));
            case FAILED -> refused;
        };
    }

    public record CheckoutCard(String publicKey, String clientSecret) {
        @Override
        public String toString() {
            return "CheckoutCard[redacted]";
        }
    }

    @GetMapping("/payment/return")
    public String paymentReturn(
            @AuthenticationPrincipal CustomUserDetails loginUser,
            HttpSession session,
            Model model) {
        return confirmationPage(loginUser, session, model, true);
    }

    @GetMapping("/payment/wait")
    public String paymentWait(
            @AuthenticationPrincipal CustomUserDetails loginUser,
            HttpSession session,
            Model model) {
        return confirmationPage(loginUser, session, model, false);
    }

    private String confirmationPage(
            CustomUserDetails user, HttpSession session, Model model, boolean automatic) {
        session.removeAttribute("checkoutPaymentClientSecret");
        var pair = checkoutPair(session);
        if (pair == null) return "redirect:/";
        orderService.findOrderByIdAndUserId(pair.order(), user.getId());
        var target =
                paymentAuthorizationService
                        .checkoutTarget(pair.order(), pair.payment(), user.getId())
                        .orElse(null);
        model.addAttribute("orderId", pair.order());
        model.addAttribute("confirmationTarget", target);
        model.addAttribute("autoCheckAllowed", automatic && target != null);
        return "checkout/payment-return";
    }

    private record CheckoutPair(long order, long payment) {}

    private CheckoutPair checkoutPair(HttpSession session) {
        synchronized (session) {
            Object order = session.getAttribute("checkoutOrderId"),
                    payment = session.getAttribute("checkoutPaymentId");
            return order instanceof Long o && payment instanceof Long p
                    ? new CheckoutPair(o, p)
                    : null;
        }
    }

    @PostMapping("/payment/continue")
    public String paymentContinue(
            @AuthenticationPrincipal CustomUserDetails loginUser,
            HttpSession session,
            SessionStatus sessionStatus,
            RedirectAttributes redirectAttributes,
            @RequestParam(required = false) Long expectedOrderId,
            @RequestParam(required = false) Long expectedPaymentId,
            @RequestParam(required = false) Long expectedTransactionId) {

        var pair = checkoutPair(session);
        if (pair == null) return "redirect:/";
        if (!java.util.Objects.equals(expectedOrderId, pair.order())
                || !java.util.Objects.equals(expectedPaymentId, pair.payment()))
            return "redirect:/checkout/payment/wait";
        orderService.findOrderByIdAndUserId(pair.order(), loginUser.getId());
        var target =
                paymentAuthorizationService
                        .checkoutTarget(pair.order(), pair.payment(), loginUser.getId())
                        .orElse(null);
        if (target == null
                || !java.util.Objects.equals(expectedTransactionId, target.transactionId()))
            return "redirect:/checkout/payment/wait";
        long orderId = pair.order(), paymentId = pair.payment();

        session.removeAttribute("checkoutPaymentClientSecret");

        final AuthorizationResult result;

        try {
            result = paymentAuthorizationService.refreshAuthorization(orderId, paymentId);

        } catch (PaymentGatewayException
                | com.example.ecsite.service.payment.PaymentSafetyStopException e) {

            redirectAttributes.addFlashAttribute(
                    "errorMessage", PaymentSafetyMessages.customer(orderId, e));

            return "redirect:/checkout/payment/wait";
        }

        if (result.status() == AuthorizationResultStatus.AUTHORIZED) {

            if (savedCards != null) {
                // Feature139-B: register the new card the user asked for; never affects the order.
                String message =
                        switch (savedCards.completeRegistration(
                                loginUser.getId(), orderId, paymentId)) {
                            case NONE -> null;
                            case REGISTERED -> "お支払いに使ったカードを登録しました。";
                            case DUPLICATE -> "お支払いに使ったカードは、すでに登録されています。";
                            case LIMIT -> "登録できるカードは 5 枚までのため、お支払いに使ったカードは登録しませんでした。";
                            case FAILED -> "カードを登録できませんでした。マイページから登録してください。";
                        };
                if (message != null)
                    redirectAttributes.addFlashAttribute("cardRegistrationMessage", message);
            }

            if (clearCheckoutPaymentSession(session, pair)) sessionStatus.setComplete();

            redirectAttributes.addFlashAttribute("orderId", orderId);

            return "redirect:/checkout/complete";
        }

        if (result.status() == AuthorizationResultStatus.FAILED) {

            clearCheckoutPaymentSession(session, pair);

            redirectAttributes.addFlashAttribute(
                    "errorMessage", "カードの与信に失敗しました。" + "カード情報をご確認のうえ、" + "もう一度注文してください。");

            return "redirect:/cart";
        }

        if (result.status() == AuthorizationResultStatus.REQUIRES_PAYMENT_METHOD) {

            redirectAttributes.addFlashAttribute("errorMessage", "カード情報を確認して、もう一度お試しください。");

            return "redirect:/checkout/payment/wait";
        }

        if (result.status() == AuthorizationResultStatus.REQUIRES_CONFIRMATION) {

            redirectAttributes.addFlashAttribute("errorMessage", "カード決済を続けてください。");

            return "redirect:/checkout/payment/wait";
        }

        if (result.status() == AuthorizationResultStatus.REQUIRES_ACTION) {

            redirectAttributes.addFlashAttribute(
                    "errorMessage", "カード認証が完了していません。" + "認証を完了してください。");

            return "redirect:/checkout/payment/wait";
        }

        redirectAttributes.addFlashAttribute(
                "errorMessage", "決済処理を確認中です。" + "しばらくしてからもう一度お試しください。");

        return "redirect:/checkout/payment/wait";
    }

    @GetMapping("/complete")
    public String complete(Model model) {

        if (!model.containsAttribute("orderId")) {
            return "redirect:/";
        }

        return "checkout/complete";
    }

    @GetMapping("/confirm")
    public String confirmByGet() {

        return "redirect:/checkout";
    }

    private boolean isCheckoutFormEmpty(CheckoutForm checkoutForm) {

        return isBlank(checkoutForm.getShippingName())
                && isBlank(checkoutForm.getShippingPostalCode())
                && isBlank(checkoutForm.getShippingPrefecture())
                && isBlank(checkoutForm.getShippingCity())
                && isBlank(checkoutForm.getShippingAddressLine())
                && isBlank(checkoutForm.getShippingPhone());
    }

    private boolean isBlank(String value) {

        return value == null || value.isBlank();
    }

    private void copyShippingAddressToCheckoutForm(
            ShippingAddress address, CheckoutForm checkoutForm) {

        checkoutForm.setShippingAddressId(address.getId());

        checkoutForm.setShippingAddressMode(CheckoutForm.SHIPPING_ADDRESS_MODE_REGISTERED);

        checkoutForm.setShippingName(address.getRecipientName());

        checkoutForm.setShippingPostalCode(address.getPostalCode());

        checkoutForm.setShippingPrefecture(address.getPrefecture());

        checkoutForm.setShippingCity(address.getCity());

        checkoutForm.setShippingAddressLine(address.getAddressLine());

        checkoutForm.setShippingPhone(address.getPhone());
    }

    private boolean consumeCheckoutToken(HttpSession session, String submittedToken) {

        if (submittedToken == null) {
            return false;
        }

        synchronized (session) {
            Object sessionToken = session.getAttribute("checkoutToken");

            if (!(sessionToken instanceof String) || !sessionToken.equals(submittedToken)) {

                return false;
            }

            session.removeAttribute("checkoutToken");

            return true;
        }
    }

    private void selectShippingAddress(ShippingAddress address, CheckoutForm checkoutForm) {

        checkoutForm.setShippingAddressMode(CheckoutForm.SHIPPING_ADDRESS_MODE_REGISTERED);

        checkoutForm.setShippingAddressId(address.getId());

        checkoutForm.setShippingName(null);
        checkoutForm.setShippingPostalCode(null);
        checkoutForm.setShippingPrefecture(null);
        checkoutForm.setShippingCity(null);
        checkoutForm.setShippingAddressLine(null);
        checkoutForm.setShippingPhone(null);
    }

    private void clearCheckoutShipping(CheckoutForm checkoutForm) {

        checkoutForm.setShippingAddressMode(null);
        checkoutForm.setShippingAddressId(null);

        checkoutForm.setShippingName(null);
        checkoutForm.setShippingPostalCode(null);
        checkoutForm.setShippingPrefecture(null);
        checkoutForm.setShippingCity(null);
        checkoutForm.setShippingAddressLine(null);
        checkoutForm.setShippingPhone(null);
    }

    private boolean clearCheckoutPaymentSession(HttpSession session, CheckoutPair expected) {
        synchronized (session) {
            if (!expected.equals(checkoutPair(session))) return false;
            session.removeAttribute("checkoutOrderId");
            session.removeAttribute("checkoutPaymentId");
            session.removeAttribute("checkoutPaymentClientSecret");
            return true;
        }
    }
}
