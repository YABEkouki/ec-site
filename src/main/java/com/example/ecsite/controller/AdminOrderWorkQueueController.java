package com.example.ecsite.controller;

import com.example.ecsite.dto.AdminActionRequiredOrderDto;
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.entity.OrderStatus;
import com.example.ecsite.form.ActionRequiredOrderSort;
import com.example.ecsite.form.AdminActionRequiredOrderSearchForm;
import com.example.ecsite.form.AdminOrderAssigneeFilter;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.AdminAccountService;
import com.example.ecsite.service.AdminOrderQueryService;

import org.springframework.data.domain.Page;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/** Feature157-D: the lists of orders that need action (all, mine, unassigned). */
@Controller
@RequestMapping("/admin/orders")
public class AdminOrderWorkQueueController {

    private final AdminOrderQueryService orderQueries;
    private final AdminAccountService adminAccountService;

    public AdminOrderWorkQueueController(
            AdminOrderQueryService orderQueries, AdminAccountService adminAccountService) {
        this.orderQueries = orderQueries;
        this.adminAccountService = adminAccountService;
    }

    @GetMapping("/action-required")
    public String actionRequiredOrders(
            @ModelAttribute("searchForm") AdminActionRequiredOrderSearchForm searchForm,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            Model model) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, 100);

        Page<AdminActionRequiredOrderDto> orderPage =
                orderQueries.searchActionRequiredOrderDetails(
                        searchForm, loginUser.getId(), safePage, safeSize);

        model.addAttribute("orders", orderPage.getContent());
        model.addAttribute("orderPage", orderPage);
        model.addAttribute("statuses", OrderStatus.values());
        model.addAttribute(
                "handlingStatuses",
                List.of(OrderHandlingStatus.NEEDS_ACTION, OrderHandlingStatus.IN_PROGRESS));
        model.addAttribute("actionRequiredOrderSorts", ActionRequiredOrderSort.values());
        model.addAttribute("assigneeFilters", AdminOrderAssigneeFilter.values());

        model.addAttribute("adminAccounts", adminAccountService.findAll());

        return "admin/orders/action-required";
    }

    @GetMapping("/my-assigned")
    public String myAssignedOrders(
            @ModelAttribute("searchForm") AdminActionRequiredOrderSearchForm searchForm,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @AuthenticationPrincipal AdminUserDetails loginUser,
            Model model) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, 100);

        Page<AdminActionRequiredOrderDto> orderPage =
                orderQueries.searchMyAssignedOrderDetails(
                        searchForm, loginUser.getId(), safePage, safeSize);

        model.addAttribute("orders", orderPage.getContent());

        model.addAttribute("orderPage", orderPage);

        model.addAttribute("statuses", OrderStatus.values());

        model.addAttribute(
                "handlingStatuses",
                List.of(OrderHandlingStatus.NEEDS_ACTION, OrderHandlingStatus.IN_PROGRESS));

        model.addAttribute("actionRequiredOrderSorts", ActionRequiredOrderSort.values());

        return "admin/orders/my-assigned";
    }

    @GetMapping("/unassigned")
    public String unassignedOrders(
            @ModelAttribute("searchForm") AdminActionRequiredOrderSearchForm searchForm,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            Model model) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.clamp(size, 1, 100);

        Page<AdminActionRequiredOrderDto> orderPage =
                orderQueries.searchUnassignedOrderDetails(searchForm, safePage, safeSize);

        model.addAttribute("orders", orderPage.getContent());

        model.addAttribute("orderPage", orderPage);

        model.addAttribute("statuses", OrderStatus.values());

        model.addAttribute(
                "handlingStatuses",
                List.of(OrderHandlingStatus.NEEDS_ACTION, OrderHandlingStatus.IN_PROGRESS));

        model.addAttribute("actionRequiredOrderSorts", ActionRequiredOrderSort.values());

        return "admin/orders/unassigned";
    }
}
