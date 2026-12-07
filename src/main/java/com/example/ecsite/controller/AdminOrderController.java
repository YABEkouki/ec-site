package com.example.ecsite.controller;

import com.example.ecsite.entity.AdminAccount;
import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.form.AdminAuthorizationExpiryFilter;
import com.example.ecsite.form.AdminOrderAssigneeFilter;
import com.example.ecsite.form.AdminOrderHandlingStatusForm;
import com.example.ecsite.form.AdminOrderNoteForm;
import com.example.ecsite.form.AdminOrderSearchForm;
import com.example.ecsite.form.AdminShippingPreparationFilter;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminAccountService;
import com.example.ecsite.service.AdminOrderQueryService;
import com.example.ecsite.service.OrderAssigneeHistoryService;
import com.example.ecsite.service.OrderContentChangeHistoryService;
import com.example.ecsite.service.OrderCsvService;
import com.example.ecsite.service.OrderHandlingStatusHistoryService;
import com.example.ecsite.service.OrderNoteService;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.OrderShippingAddressHistoryService;
import com.example.ecsite.service.OrderStatusHistoryService;
import com.example.ecsite.service.orderchange.AdminOrderHoldViewService;
import com.example.ecsite.util.AdminReturnUrlHelper;

import jakarta.validation.Valid;

import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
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
import org.springframework.web.util.UriComponentsBuilder;

import java.util.ArrayList;
import java.util.List;

@Controller
@RequestMapping("/admin/orders")
public class AdminOrderController {

    private final OrderService orderService;
    private final AdminOrderQueryService orderQueries;
    private final OrderCsvService orderCsvService;
    private final OrderStatusHistoryService orderStatusHistoryService;
    private final OrderNoteService orderNoteService;
    private final OrderHandlingStatusHistoryService orderHandlingStatusHistoryService;
    private final OrderShippingAddressHistoryService orderShippingAddressHistoryService;
    private final OrderAssigneeHistoryService orderAssigneeHistoryService;
    private final OrderContentChangeHistoryService orderContentChangeHistoryService;
    private final AdminAccountService adminAccountService;

    private final OrderShippingPreparationViewFactory shippingPreparationViewFactory;
    private final OrderPaymentViewReadService paymentViewReader;
    private final AdminOrderHoldViewService orderHoldViews;
    private final AdminOrderViewParts viewParts;

    public AdminOrderController(
            OrderService orderService,
            OrderCsvService orderCsvService,
            OrderStatusHistoryService orderStatusHistoryService,
            OrderNoteService orderNoteService,
            OrderHandlingStatusHistoryService orderHandlingStatusHistoryService,
            OrderShippingAddressHistoryService orderShippingAddressHistoryService,
            OrderAssigneeHistoryService orderAssigneeHistoryService,
            OrderContentChangeHistoryService orderContentChangeHistoryService,
            AdminAccountService adminAccountService,
            OrderShippingPreparationViewFactory shippingPreparationViewFactory,
            OrderPaymentViewReadService paymentViewReader,
            AdminOrderHoldViewService orderHoldViews,
            AdminOrderViewParts viewParts,
            AdminOrderQueryService orderQueries) {

        this.paymentViewReader = paymentViewReader;
        this.viewParts = viewParts;
        this.orderQueries = orderQueries;
        this.orderHoldViews = orderHoldViews;

        this.shippingPreparationViewFactory = shippingPreparationViewFactory;
        this.orderService = orderService;
        this.orderCsvService = orderCsvService;
        this.orderStatusHistoryService = orderStatusHistoryService;
        this.orderNoteService = orderNoteService;
        this.orderHandlingStatusHistoryService = orderHandlingStatusHistoryService;
        this.orderShippingAddressHistoryService = orderShippingAddressHistoryService;
        this.orderAssigneeHistoryService = orderAssigneeHistoryService;
        this.orderContentChangeHistoryService = orderContentChangeHistoryService;
        this.adminAccountService = adminAccountService;
    }

    @GetMapping
    public String list(
            @ModelAttribute("searchForm") AdminOrderSearchForm searchForm,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            Model model) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, 100);

        Page<Order> orderPage =
                orderQueries.searchOrders(searchForm, loginUser.getId(), safePage, safeSize);

        UriComponentsBuilder returnUrlBuilder = UriComponentsBuilder.fromPath("/admin/orders");

        if (searchForm.getOrderId() != null) {
            returnUrlBuilder.queryParam("orderId", searchForm.getOrderId());
        }

        if (searchForm.getUserId() != null) {
            returnUrlBuilder.queryParam("userId", searchForm.getUserId());
        }

        if (searchForm.getFrom() != null) {
            returnUrlBuilder.queryParam("from", searchForm.getFrom());
        }

        if (searchForm.getTo() != null) {
            returnUrlBuilder.queryParam("to", searchForm.getTo());
        }

        if (searchForm.getStatus() != null) {
            returnUrlBuilder.queryParam("status", searchForm.getStatus());
        }

        if (searchForm.getHandlingStatus() != null) {
            returnUrlBuilder.queryParam("handlingStatus", searchForm.getHandlingStatus());
        }

        if (searchForm.getAssigneeFilter() != null) {
            returnUrlBuilder.queryParam("assigneeFilter", searchForm.getAssigneeFilter());
        }

        if (searchForm.getAssignedAdminAccountId() != null) {
            returnUrlBuilder.queryParam(
                    "assignedAdminAccountId", searchForm.getAssignedAdminAccountId());
        }

        if (searchForm.getAuthorizationExpiry() != null) {
            returnUrlBuilder.queryParam("authorizationExpiry", searchForm.getAuthorizationExpiry());
        }

        if (searchForm.getShippingPreparation() != null) {
            returnUrlBuilder.queryParam("shippingPreparation", searchForm.getShippingPreparation());
        }

        if (safePage > 0) {
            returnUrlBuilder.queryParam("page", safePage);
        }

        returnUrlBuilder.queryParam("size", safeSize);

        String returnUrl = returnUrlBuilder.build().encode().toUriString();

        model.addAttribute("orders", orderPage.getContent());

        model.addAttribute("orderPage", orderPage);

        model.addAttribute("statuses", OrderStatus.values());

        model.addAttribute("handlingStatuses", OrderHandlingStatus.values());

        model.addAttribute("assigneeFilters", AdminOrderAssigneeFilter.values());

        model.addAttribute("adminAccounts", adminAccountService.findAll());

        model.addAttribute("returnUrl", returnUrl);

        model.addAttribute(
                "authorizationExpiryFilters",
                AdminAuthorizationExpiryFilter.values());
        model.addAttribute(
                "shippingPreparationFilters",
                AdminShippingPreparationFilter.values());
        model.addAttribute(
                "expiryBadges",
                viewParts.expiryBadges(orderPage.getContent().stream().map(Order::getId).toList()));

        return "admin/orders/list";
    }

    @GetMapping("/{id}")
    public String detail(
            @PathVariable Long id, @RequestParam(required = false) String returnUrl, Model model) {

        String safeReturnUrl = AdminReturnUrlHelper.resolveOrderListReturnUrl(returnUrl);

        Order order = orderService.findOrderWithItems(id);
        model.addAttribute("shippingPreparationView", shippingPreparationViewFactory.create(order));

        var paymentView = paymentViewReader.read(order);
        model.addAttribute("paymentView", paymentView);
        boolean canCaptureForShipment = paymentView.canCapture();

        model.addAttribute("canCaptureForShipment", canCaptureForShipment);

        model.addAttribute("order", order);
        viewParts.addDetail(id, order, model);

        model.addAttribute("statusHistories", orderStatusHistoryService.findByOrderId(id));

        model.addAttribute("orderNotes", orderNoteService.findByOrderId(id));

        model.addAttribute("orderNoteForm", new AdminOrderNoteForm());

        model.addAttribute("handlingStatuses", OrderHandlingStatus.values());

        model.addAttribute(
                "handlingStatusHistories", orderHandlingStatusHistoryService.findByOrderId(id));

        model.addAttribute(
                "shippingAddressHistories", orderShippingAddressHistoryService.findByOrderId(id));

        model.addAttribute("assigneeHistories", orderAssigneeHistoryService.findByOrderId(id));

        model.addAttribute("returnUrl", safeReturnUrl);

        AdminOrderHandlingStatusForm handlingStatusForm = new AdminOrderHandlingStatusForm();

        handlingStatusForm.setHandlingStatus(order.getHandlingStatus());

        if (order.getAssignedAdminAccount() != null) {
            handlingStatusForm.setAssignedAdminAccountId(order.getAssignedAdminAccount().getId());
        }

        List<AdminAccount> assignableAdmins =
                new ArrayList<>(adminAccountService.findAllEnabled());

        AdminAccount currentAssignedAdmin = order.getAssignedAdminAccount();

        if (currentAssignedAdmin != null
                && !currentAssignedAdmin.isEnabled()
                && assignableAdmins.stream()
                        .noneMatch(admin -> admin.getId().equals(currentAssignedAdmin.getId()))) {

            assignableAdmins.add(currentAssignedAdmin);
        }

        model.addAttribute("handlingStatusForm", handlingStatusForm);

        model.addAttribute("assignableAdmins", assignableAdmins);

        try {
            model.addAttribute("orderHoldItems", orderHoldViews.listForOrder(id));
        } catch (DataAccessException unavailable) {
            model.addAttribute("orderHoldUnavailable", true);
        }
        return "admin/orders/detail";
    }

    @GetMapping("/{id}/content-changes")
    public String contentChangeHistory(
            @PathVariable Long id, @RequestParam(required = false) String returnUrl, Model model) {

        String safeReturnUrl = AdminReturnUrlHelper.resolveOrderListReturnUrl(returnUrl);

        Order order = orderService.findOrderWithItems(id);

        model.addAttribute("order", order);

        model.addAttribute(
                "contentChangeHistories", orderContentChangeHistoryService.findByOrderId(id));

        model.addAttribute("returnUrl", safeReturnUrl);

        return "admin/orders/content-change-history";
    }

    @GetMapping("/csv")
    public ResponseEntity<byte[]> csv(
            @ModelAttribute("searchForm") AdminOrderSearchForm searchForm,
            @AuthenticationPrincipal AdminUserDetails loginUser) {

        List<Order> orders = orderQueries.searchAllOrders(searchForm, loginUser.getId());

        byte[] csvBytes = orderCsvService.createCsv(orders);

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"orders.csv\"")
                .body(csvBytes);
    }

    @PostMapping("/{id}/notes")
    public String addNote(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderNoteForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {

            String errorMessage =
                    bindingResult.getFieldError("note") != null
                            ? bindingResult.getFieldError("note").getDefaultMessage()
                            : "メモの入力内容を確認してください。";

            redirectAttributes.addFlashAttribute("errorMessage", errorMessage);

            return redirectToDetail(id, returnUrl);
        }

        orderNoteService.addNote(id, form.getNote(), loginUser.getId(), loginUser.getUsername());

        redirectAttributes.addFlashAttribute("successMessage", "注文メモを登録しました。");

        return redirectToDetail(id, returnUrl);
    }

    @PostMapping("/{id}/handling-status")
    public String changeHandlingStatus(
            @PathVariable Long id,
            @Valid @ModelAttribute AdminOrderHandlingStatusForm form,
            BindingResult bindingResult,
            @RequestParam(required = false) String returnUrl,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            RedirectAttributes redirectAttributes) {

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("errorMessage", "対応状況を選択してください。");

            return redirectToDetail(id, returnUrl);
        }

        try {

            boolean changed =
                    orderService.changeHandlingStatus(
                            id,
                            form.getHandlingStatus(),
                            form.getAssignedAdminAccountId(),
                            loginUser.getId(),
                            loginUser.getUsername());

            if (changed) {
                redirectAttributes.addFlashAttribute("successMessage", "対応状況・担当者を変更しました。");
            } else {
                redirectAttributes.addFlashAttribute("successMessage", "対応状況・担当者は変更されていません。");
            }

        } catch (IllegalArgumentException e) {

            redirectAttributes.addFlashAttribute("errorMessage", e.getMessage());
        }

        return redirectToDetail(id, returnUrl);
    }

    private String redirectToDetail(Long orderId, String returnUrl) {
        return AdminOrderRedirects.toDetail(orderId, returnUrl);
    }
}
