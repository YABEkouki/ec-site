package com.example.ecsite.controller;

import com.example.ecsite.dto.ActionRequiredAgingSummary;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminPaymentDiscrepancyService;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.service.ProductService;
import com.example.ecsite.service.emergency.AdminEmergencyShippingQueries;
import com.example.ecsite.service.notification.AdminCustomerNotificationQueries;
import com.example.ecsite.service.orderchange.AdminOrderHoldViewService;
import com.example.ecsite.service.payment.AdminAuthorizationExpiryQueries;
import com.example.ecsite.service.unpaidclosure.AdminUnpaidOrderQueries;
import com.example.ecsite.service.warehouse.WarehouseFileOutputStore;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import java.time.Duration;

@Controller
public class AdminController {

    private final OrderService orderService;
    private final ProductService productService;
    private final AdminPaymentDiscrepancyService adminPaymentDiscrepancyService;
    private final AdminOrderHoldViewService orderHoldViewService;

    public AdminController(
            OrderService orderService,
            ProductService productService,
            AdminPaymentDiscrepancyService adminPaymentDiscrepancyService,
            AdminOrderHoldViewService orderHoldViewService) {

        this.orderService = orderService;
        this.productService = productService;
        this.adminPaymentDiscrepancyService = adminPaymentDiscrepancyService;
        this.orderHoldViewService = orderHoldViewService;
    }

    @GetMapping("/admin")
    public String index(
            @AuthenticationPrincipal AdminUserDetails loginUser,
            Model model) {

        model.addAttribute("orderedCount",
                orderService.countOrdersByStatus(OrderStatus.ORDERED));

        model.addAttribute("paidCount",
                orderService.countOrdersByStatus(OrderStatus.PAID));

        model.addAttribute("shippedCount",
                orderService.countOrdersByStatus(OrderStatus.SHIPPED));

        model.addAttribute("cancelledCount",
                orderService.countOrdersByStatus(OrderStatus.CANCELLED));

        model.addAttribute("normalHandlingCount",
                orderService.countOrdersByHandlingStatus(OrderHandlingStatus.NONE));

        model.addAttribute("needsActionCount",
                orderService.countOrdersByHandlingStatus(OrderHandlingStatus.NEEDS_ACTION));

        model.addAttribute("inProgressCount",
                orderService.countOrdersByHandlingStatus(OrderHandlingStatus.IN_PROGRESS));

        model.addAttribute("resolvedCount",
                orderService.countOrdersByHandlingStatus(OrderHandlingStatus.RESOLVED));

        long myAssignedOrderCount = orderService.countMyAssignedActionRequiredOrders(loginUser.getId());

        model.addAttribute(
                "myAssignedOrderCount",
                myAssignedOrderCount);

        long unassignedActionRequiredOrderCount = orderService.countUnassignedActionRequiredOrders();

        model.addAttribute(
                "unassignedActionRequiredOrderCount",
                unassignedActionRequiredOrderCount);

        ActionRequiredAgingSummary unassignedAgingSummary = orderService.getUnassignedActionRequiredAgingSummary();

        model.addAttribute(
                "unassignedActionRequiredAgingSummary",
                unassignedAgingSummary);

        ActionRequiredAgingSummary myAssignedAgingSummary = orderService.getMyAssignedActionRequiredAgingSummary(
                loginUser.getId());

        model.addAttribute(
                "myAssignedActionRequiredAgingSummary",
                myAssignedAgingSummary);

        ActionRequiredAgingSummary agingSummary = orderService.getActionRequiredAgingSummary();

        model.addAttribute(
                "actionRequiredAgingSummary",
                agingSummary);

        model.addAttribute(
                "assigneeActionRequiredSummaries",
                orderService.getActionRequiredOrderCountsByAssignee());

        int lowStockThreshold = 5;

        model.addAttribute(
                "lowStockProducts",
                productService.findLowStockProducts(
                        lowStockThreshold));

        model.addAttribute(
                "lowStockThreshold",
                lowStockThreshold);

        model.addAttribute(
                "openPaymentDiscrepancyCount",
                adminPaymentDiscrepancyService.countOpen());

        // The hold summary must never prevent the dashboard itself from rendering.
        AdminOrderHoldViewService.Summary orderHoldSummary = null;
        try {
            orderHoldSummary = orderHoldViewService.summary();
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable"; the dedicated hold list reports the failure itself.
        }
        model.addAttribute("orderHoldSummary", orderHoldSummary);

        // Feature133-C: like the hold summary, an unavailable count must not break the dashboard.
        Long customerNotificationActionCount = null;
        try {
            if (customerNotifications != null) customerNotificationActionCount = customerNotifications.countActionRequired();
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable".
        }
        model.addAttribute("customerNotificationActionCount", customerNotificationActionCount);

        // Feature135-C1: card authorization expiry counts; unavailable counts must not break the dashboard.
        AdminAuthorizationExpiryQueries.Summary authorizationExpirySummary = null;
        try {
            if (authorizationExpiries != null) authorizationExpirySummary = authorizationExpiries.summary();
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable".
        }
        model.addAttribute("authorizationExpirySummary", authorizationExpirySummary);

        // Feature136-C3: emergency shipping counts; unavailable counts must not break the dashboard.
        AdminEmergencyShippingQueries.Summary emergencyShippingSummary = null;
        try {
            if (emergencyShippings != null) emergencyShippingSummary = emergencyShippings.summary();
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable".
        }
        model.addAttribute("emergencyShippingSummary", emergencyShippingSummary);

        // Feature137-C: warehouse file outputs; unavailable counts must not break the dashboard.
        WarehouseFileOutputStore.Summary warehouseFileSummary = null;
        try {
            if (warehouseFileOutputs != null) warehouseFileSummary = warehouseFileOutputs.summary(WAREHOUSE_FILE_STALE_AFTER);
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable".
        }
        model.addAttribute("warehouseFileSummary", warehouseFileSummary);

        // Feature142-B: unpaid orders; unavailable counts must not break the dashboard.
        AdminUnpaidOrderQueries.Summary unpaidOrderSummary = null;
        try {
            if (unpaidOrders != null) unpaidOrderSummary = unpaidOrders.summary();
        } catch (DataAccessException unavailable) {
            // Rendered as "unavailable".
        }
        model.addAttribute("unpaidOrderSummary", unpaidOrderSummary);

        return "admin/index";
    }

    private AdminUnpaidOrderQueries unpaidOrders;

    /** Feature142-B. Spring always injects it; hand-built unit fixtures predate it. */
    @Autowired
    void setUnpaidOrders(AdminUnpaidOrderQueries unpaidOrders) {
        this.unpaidOrders = unpaidOrders;
    }

    private AdminEmergencyShippingQueries emergencyShippings;

    /** Feature137-C: a warehouse file output still pending this long is shown on the dashboard. */
    static final Duration WAREHOUSE_FILE_STALE_AFTER = Duration.ofMinutes(30);

    private WarehouseFileOutputStore warehouseFileOutputs;

    /** Feature137-C. Spring always injects it; hand-built unit fixtures predate it. */
    @Autowired
    void setWarehouseFileOutputs(WarehouseFileOutputStore warehouseFileOutputs) {
        this.warehouseFileOutputs = warehouseFileOutputs;
    }

    /** Feature136-C3. Spring always injects it; hand-built unit fixtures predate it. */
    @Autowired
    void setEmergencyShippings(AdminEmergencyShippingQueries emergencyShippings) {
        this.emergencyShippings = emergencyShippings;
    }

    private AdminAuthorizationExpiryQueries authorizationExpiries;

    /** Feature135-C1. Spring always injects it; hand-built unit fixtures predate it. */
    @Autowired
    void setAuthorizationExpiries(AdminAuthorizationExpiryQueries authorizationExpiries) {
        this.authorizationExpiries = authorizationExpiries;
    }

    private AdminCustomerNotificationQueries customerNotifications;

    /** Feature133-C. Spring always injects it; hand-built unit fixtures predate it. */
    @Autowired
    void setCustomerNotifications(AdminCustomerNotificationQueries customerNotifications) {
        this.customerNotifications = customerNotifications;
    }
}